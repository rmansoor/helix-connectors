package com.crosswalkdata.helix.connectors.duckdb;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Random;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * CWBA-790: the vetted extensions, S3 from the connection only, and the confinement after the lock. The test JVM has
 * the server's own credentials set (AWS_* variables, a credentials file, instance and container metadata at
 * 127.0.0.1:47911; the module's surefire settings): a fake S3 server and a fake metadata server log every request,
 * and the tests show neither the server's key nor its session token is ever sent, and the metadata server is never
 * asked.
 */
class DuckDBExtensionsTest {

  static final int METADATA_PORT = 47911;
  static HttpServer s3;
  static HttpServer metadata;
  static final List<Map<String, String>> requests = Collections.synchronizedList( new ArrayList<>() );

  @TempDir
  Path tmp;
  Path root;
  final Map<String, String> config = new HashMap<>();
  HelixDuckDBDriver driver;
  static String platform = Extensions.platform( System.getProperty( "os.name" ), System.getProperty( "os.arch" ) );

  static HttpServer fake( int port, String name ) throws IOException {
    HttpServer h = HttpServer.create( new InetSocketAddress( InetAddress.getLoopbackAddress(), port ), 0 );
    h.createContext( "/", x -> {
      Map<String, String> r = new HashMap<>();
      r.put( "server", name );
      r.put( "path", x.getRequestURI().toString() );
      r.put( "auth", String.valueOf( x.getRequestHeaders().getFirst( "Authorization" ) ) );
      r.put( "token", String.valueOf( x.getRequestHeaders().getFirst( "x-amz-security-token" ) ) );
      requests.add( r );
      byte[] b = "a\n1\n".getBytes( StandardCharsets.UTF_8 );
      x.getResponseHeaders().set( "Content-Type", "text/csv" );
      x.getResponseHeaders().set( "Last-Modified", "Sat, 26 Dec 2026 00:00:00 GMT" );
      x.getResponseHeaders().set( "ETag", "\"abc\"" );
      boolean head = x.getRequestMethod().equals( "HEAD" );
      x.sendResponseHeaders( 200, head ? -1 : b.length );
      if ( !head ) {
        x.getResponseBody().write( b );
      }
      x.close();
    } );
    h.start();
    return h;
  }

  @BeforeAll
  static void servers() throws IOException {
    s3 = fake( 0, "s3" );
    metadata = fake( METADATA_PORT, "metadata" );
  }

  @AfterAll
  static void stop() {
    s3.stop( 0 );
    metadata.stop( 0 );
  }

  @BeforeEach
  void setUp() throws Exception {
    requests.clear();
    root = Files.createDirectories( tmp.resolve( "duck" ) ).toRealPath();
    config.put( HelixDuckDBDriver.ROOT_ENV, root.toString() );
    config.put( Extensions.DIR_PROPERTY, Path.of( System.getProperty( "duckdb.extensions" ), platform ).toString() );
    config.put( S3.ENDPOINTS_PROPERTY, "aws,fake=http://127.0.0.1:" + s3.getAddress().getPort() );
    driver = new HelixDuckDBDriver( new org.duckdb.DuckDBDriver(), config::get );
  }

  Connection open( String file, String... settings ) throws SQLException {
    Properties p = new Properties();
    for ( int i = 0; i < settings.length; i += 2 ) {
      p.setProperty( settings[ i ], settings[ i + 1 ] );
    }
    return driver.connect( HelixDuckDBDriver.PREFIX + file, p );
  }

  static String one( Connection c, String sql ) throws SQLException {
    try ( Statement st = c.createStatement(); ResultSet r = st.executeQuery( sql ) ) {
      StringBuilder b = new StringBuilder();
      while ( r.next() ) {
        b.append( r.getString( 1 ) ).append( ';' );
      }
      return b.toString();
    }
  }

  static String refused( Connection c, String sql ) throws SQLException {
    try ( Statement st = c.createStatement() ) {
      return assertThrows( SQLException.class, () -> st.execute( sql ), sql ).getMessage();
    }
  }

  private void noServerCredentials() {
    for ( Map<String, String> r : requests ) {
      assertFalse( r.get( "auth" ).contains( "AKIASERVER" ), "the server's key was sent: " + r );
      assertEquals( "null", r.get( "token" ), "a session token was sent: " + r );
    }
    assertTrue( requests.stream().noneMatch( r -> r.get( "server" ).equals( "metadata" ) ), "metadata asked: " + requests );
  }

  // ---- the reviewer's must-have: never the server's credentials

  @Test
  void withoutAKeyS3IsAnonymousNeverTheServersCredentials() throws Exception {
    try ( Connection c = open( "a.duckdb", "extensions", "httpfs", "s3_prefixes", "s3://bucket/lake/", "s3_endpoint",
      "fake" ) ) {
      assertEquals( "1;", one( c, "SELECT * FROM read_csv('s3://bucket/lake/a.csv')" ) );
    }
    assertFalse( requests.isEmpty() );
    assertTrue( requests.stream().allMatch( r -> r.get( "auth" ).equals( "null" ) ), "anonymous: " + requests );
    noServerCredentials();
  }

  @Test
  void withAKeyOnlyTheConnectionsKeyIsSent() throws Exception {
    try ( Connection c = open( "b.duckdb", "extensions", "httpfs", "s3_prefixes", "s3://bucket/lake/", "s3_endpoint",
      "fake", "s3_key_id", "AKIACONNECTION", "s3_secret", "conn-Secret-123" ) ) {
      assertEquals( "1;", one( c, "SELECT * FROM read_csv('s3://bucket/lake/a.csv')" ) );
      String secrets = one( c, "SELECT secret_string FROM duckdb_secrets()" );
      assertFalse( secrets.contains( "conn-Secret-123" ), secrets );
      assertTrue( secrets.contains( "redacted" ), secrets );
      assertEquals( "Permission Error", refused( c, "SELECT * FROM read_csv('s3://bucket/lake2/a.csv')" )
        .substring( 0, 16 ) );
    }
    assertTrue( requests.stream().allMatch( r -> r.get( "auth" ).contains( "Credential=AKIACONNECTION/" ) ), "" + requests );
    noServerCredentials();
  }

  // ---- confinement after the lock

  @Test
  void nothingEscapesAfterTheLock() throws Exception {
    try ( Connection c = open( "c.duckdb", "extensions", "httpfs,iceberg", "s3_prefixes", "s3://bucket/lake/",
      "s3_endpoint", "fake" ) ) {
      for ( String sql : List.of( "SELECT * FROM read_csv('s3://bucket/lake2/a.csv')",
        "SELECT * FROM read_csv('s3://bucket/lake/../secret/a.csv')", "SELECT * FROM read_csv('s3://other/a.csv')",
        "SELECT * FROM read_csv('http://169.254.169.254/latest/meta-data/')", "SELECT * FROM read_csv('https://example.com/a')",
        "SELECT * FROM read_csv('gcs://bucket/lake/a.csv')", "SELECT * FROM read_csv('/etc/passwd')",
        "SELECT * FROM iceberg_scan('s3://other/table')", "ATTACH 's3://other/x.duckdb' AS x",
        "COPY (SELECT 1) TO 's3://other/out.csv'",
        "ATTACH 'wh' AS cat (TYPE iceberg, ENDPOINT 'http://127.0.0.1:" + METADATA_PORT + "', AUTHORIZATION_TYPE 'none')",
        "INSTALL aws", "LOAD aws", "SET enable_external_access=true", "SET s3_endpoint='evil.example.com'",
        "SET allowed_directories=['s3://']", "SET s3_access_key_id='x'",
        "CREATE PERSISTENT SECRET p (TYPE s3, KEY_ID 'k', SECRET 's')" ) ) {
        refused( c, sql );
      }
      assertEquals( ";", one( c, "SELECT current_setting('s3_secret_access_key')" ) );
    }
    noServerCredentials();
  }

  @Test
  void sqlCantMakeChangeOrDropASecret() throws Exception {
    try ( Connection c = open( "d.duckdb", "extensions", "httpfs", "s3_prefixes", "s3://bucket/lake/", "s3_endpoint",
      "fake", "s3_key_id", "AKIACONNECTION", "s3_secret", "conn-Secret-123" ) ) {
      for ( String sql : List.of( "CREATE TEMPORARY SECRET u (TYPE s3, KEY_ID 'AKIAUSER', SECRET 'u')",
        "create or replace secret u (type s3)", "CREATE /* hidden */ TEMP -- x\n SECRET u (TYPE s3)",
        "DROP SECRET helix_s3_0", "DROP TEMPORARY SECRET IF EXISTS helix_s3_0", "ALTER SECRET helix_s3_0 SET x",
        "SELECT 1; CREATE SECRET u (TYPE s3)", "PREPARE p AS CREATE SECRET u (TYPE s3)", "SELECT 'unclosed" ) ) {
        try ( Statement st = c.createStatement() ) {
          SQLException e = assertThrows( SQLException.class, () -> st.execute( sql ), sql );
          assertTrue( e.getMessage().startsWith( "DuckDB:" ), sql + ": " + e.getMessage() );
        }
        assertThrows( SQLException.class, () -> c.prepareStatement( sql ), sql );
      }
      assertEquals( "1;", one( c, "SELECT * FROM read_csv('s3://bucket/lake/a.csv')" ), "the connection's secret stays" );
      assertEquals( "CREATE SECRET;", one( c, "SELECT 'CREATE SECRET' -- create secret\n" ) );
    }
  }

  /** iceberg's catalogs (REST, Glue, S3 Tables) go through its own AWS SDK: with iceberg, no ATTACH at all. */
  @Test
  void withIcebergNoCatalogIsAttached() throws Exception {
    try ( Connection c = open( "i.duckdb", "extensions", "iceberg", "s3_prefixes", "s3://bucket/lake/", "s3_endpoint",
      "fake", "s3_key_id", "AKIACONNECTION", "s3_secret", "conn-Secret-123" ) ) {
      for ( String sql : List.of( "ATTACH '123456789012' AS g (TYPE iceberg, ENDPOINT_TYPE glue, SECRET helix_s3_0)",
        "ATTACH 'arn:aws:s3tables:us-east-1:123456789012:bucket/b' AS t (TYPE iceberg, ENDPOINT_TYPE s3_tables)",
        "ATTACH 'wh' AS r (TYPE 'iceberg', ENDPOINT 'https://glue.us-east-1.amazonaws.com/iceberg')",
        "attach /* x */ 'a.duckdb' as a" ) ) {
        try ( Statement st = c.createStatement() ) {
          SQLException e = assertThrows( SQLException.class, () -> st.execute( sql ), sql );
          assertTrue( e.getMessage().startsWith( "DuckDB: with the iceberg extension, ATTACH is refused" ), e.getMessage() );
        }
      }
      refused( c, "SELECT * FROM iceberg_scan('s3://other/t')" );
    }
    noServerCredentials();
    assertTrue( requests.isEmpty(), "nothing left the server: " + requests );
  }

  // ---- the vetted files

  @Test
  void onlyThePinnedBuildLoads() throws Exception {
    Path bad = Files.createDirectories( tmp.resolve( "bad" ) );
    Path good = Path.of( config.get( Extensions.DIR_PROPERTY ), "httpfs.duckdb_extension" );
    byte[] b = Files.readAllBytes( good );
    b[ b.length / 2 ] ^= 1;
    Files.write( bad.resolve( "httpfs.duckdb_extension" ), b );
    config.put( Extensions.DIR_PROPERTY, bad.toString() );
    SQLException e = assertThrows( SQLException.class, () -> open( "e.duckdb", "extensions", "httpfs" ) );
    assertTrue( e.getMessage().contains( "isn't the vetted build" ), e.getMessage() );
    Files.delete( bad.resolve( "httpfs.duckdb_extension" ) );
    e = assertThrows( SQLException.class, () -> open( "e.duckdb", "extensions", "httpfs" ) );
    assertTrue( e.getMessage().contains( "Install the package connector-duckdb-extensions-" + platform.replace( '_', '-' ) ), e.getMessage() );
  }

  @Test
  void extensionsAreChosenAndAllowed() throws Exception {
    assertEquals( List.of( "httpfs", "avro", "iceberg" ), Extensions.chosen( "iceberg", n -> null ) );
    assertEquals( List.of(), Extensions.chosen( " ", n -> null ) );
    assertThrows( SQLException.class, () -> Extensions.chosen( "aws", n -> null ) );
    assertThrows( SQLException.class, () -> Extensions.chosen( "spatial", n -> null ) );
    assertThrows( SQLException.class, () -> Extensions.chosen( "iceberg", Map.of( Extensions.ALLOWED_PROPERTY, "httpfs" )::get ) );
    assertEquals( "linux_amd64", Extensions.platform( "Linux", "amd64" ) );
    assertEquals( "osx_arm64", Extensions.platform( "Mac OS X", "aarch64" ) );
    assertNull( Extensions.platform( "Mac OS X", "x86_64" ) );
    assertEquals( 4, Extensions.PINS.size() );
    Extensions.PINS.values().forEach( m -> assertEquals( 3, m.size() ) );
  }

  // ---- endpoints and prefixes

  @Test
  void endpointsComeFromTheAdministratorsList() throws Exception {
    assertThrows( SQLException.class, () -> open( "f.duckdb", "extensions", "httpfs", "s3_prefixes", "s3://b/x/",
      "s3_endpoint", "https://evil.example.com" ) );
    assertThrows( SQLException.class, () -> open( "f.duckdb", "extensions", "httpfs", "s3_prefixes", "s3://bucket/x/",
      "s3_endpoint", "other" ) );
    for ( String bad : List.of( "x=http://evil.example.com", "x=https://h/path", "x=https://user@h", "x=ftp://h",
      "=https://h", "x=https://h?a=1" ) ) {
      assertThrows( SQLException.class, () -> S3.endpoints( Map.of( S3.ENDPOINTS_PROPERTY, bad )::get ), bad );
    }
    assertEquals( List.of( "aws" ), List.copyOf( S3.endpoints( n -> null ).keySet() ), "the default: AWS only" );
    S3.Endpoint minio = S3.endpoints( Map.of( S3.ENDPOINTS_PROPERTY, "minio=http://localhost:9000" )::get ).get( "minio" );
    assertEquals( "localhost:9000", minio.hostPort() );
    assertFalse( minio.tls() );
    assertTrue( S3.endpoints( Map.of( S3.ENDPOINTS_PROPERTY, "r2=https://acct.r2.cloudflarestorage.com" )::get ).get( "r2" )
      .tls() );
  }

  @Test
  void prefixesAndKeysAreChecked() {
    for ( String[] bad : List.of( new String[] { "s3_prefixes", "s3://bucket/lake" }, new String[] { "s3_prefixes",
      "https://bucket/" }, new String[] { "s3_prefixes", "s3://bucket/a/../b/" }, new String[] { "s3_prefixes",
      "s3://bucket//x/" }, new String[] { "s3_prefixes", "s3://B/x/" }, new String[] { "s3_key_id", "AKIAX" } ) ) {
      Properties p = new Properties();
      p.setProperty( bad[ 0 ], bad[ 1 ] );
      assertThrows( SQLException.class, () -> S3.settings( p, config::get ), String.join( "=", bad ) );
    }
    Properties half = new Properties();
    half.setProperty( "s3_prefixes", "s3://bucket/lake/" );
    half.setProperty( "s3_key_id", "AKIACONNECTION" );
    assertThrows( SQLException.class, () -> S3.settings( half, config::get ), "a key id needs its secret" );
    assertThrows( SQLException.class, () -> open( "g.duckdb", "s3_prefixes", "s3://bucket/lake/" ), "S3 needs httpfs" );
  }

  @Test
  void twoConnectionsToOneFileMustAgree() throws Exception {
    try ( Connection a = open( "h.duckdb", "extensions", "httpfs", "s3_prefixes", "s3://bucket/lake/", "s3_endpoint",
      "fake" ) ) {
      try ( Connection same = open( "h.duckdb", "extensions", "httpfs", "s3_prefixes", "s3://bucket/lake/", "s3_endpoint",
        "fake" ) ) {
        assertEquals( "1;", one( same, "SELECT * FROM read_csv('s3://bucket/lake/a.csv')" ) );
        assertEquals( ";", one( same, "SELECT current_setting('s3_access_key_id')" ), "blank on every connection" );
      }
      noServerCredentials();
      assertTrue( requests.stream().allMatch( r -> r.get( "auth" ).equals( "null" ) ), "anonymous: " + requests );
      SQLException e = assertThrows( SQLException.class, () -> open( "h.duckdb", "extensions", "httpfs", "s3_prefixes",
        "s3://bucket/other/", "s3_endpoint", "fake" ) );
      assertTrue( e.getMessage().contains( "same settings" ), e.getMessage() );
    }
  }

  /** The server's settings are read as documented: -Dhelix.duckdb.* system properties, HELIX_DUCKDB_ROOT from the environment. */
  @Test
  void theServersSettingsAreSystemProperties() {
    String before = System.getProperty( S3.ENDPOINTS_PROPERTY );
    try {
      System.setProperty( S3.ENDPOINTS_PROPERTY, "minio=http://localhost:9000" );
      assertEquals( "minio=http://localhost:9000", HelixDuckDBDriver.fromSystem( S3.ENDPOINTS_PROPERTY ) );
      assertEquals( System.getenv( "PATH" ), HelixDuckDBDriver.fromSystem( "PATH" ) );
    } finally {
      if ( before == null ) {
        System.clearProperty( S3.ENDPOINTS_PROPERTY );
      } else {
        System.setProperty( S3.ENDPOINTS_PROPERTY, before );
      }
    }
  }

  // ---- the guard, fuzzed

  @Test
  void theGuardReadsSqlAsDuckDBDoes() throws Exception {
    for ( String ok : List.of( "SELECT 'CREATE SECRET x'", "SELECT \"create secret\" FROM t", "SELECT $$DROP SECRET a$$",
      "SELECT $q$ALTER SECRET$q$", "-- CREATE SECRET\nSELECT 1", "/* CREATE /* nested */ SECRET */ SELECT 1",
      "SELECT E'\\' CREATE SECRET'", "SELECT secret FROM create_t", "CREATE TABLE secret (a INT)", "SELECT $1" ) ) {
      SecretGuard.check( ok );
    }
    Random r = new Random( 790 );
    String[] verbs = { "CREATE", "create", "Create", "DROP", "ALTER" };
    String[] gaps = { " ", "\n", "\t", " /* c */ ", " -- c\n ", "/**/", " /* a /* b */ c */ " };
    String[] mids = { "", "OR REPLACE ", "TEMPORARY ", "temp ", "PERSISTENT ", "IF EXISTS ", "OR REPLACE TEMPORARY " };
    for ( int i = 0; i < 5000; i++ ) {
      String sql = ( r.nextBoolean() ? "SELECT 1;" + gaps[ r.nextInt( gaps.length ) ] : "" ) + verbs[ r.nextInt( verbs.length ) ]
        + gaps[ r.nextInt( gaps.length ) ] + mids[ r.nextInt( mids.length ) ].replace( " ", gaps[ r.nextInt( gaps.length ) ] )
        + ( r.nextBoolean() ? "SECRET" : "secret" ) + gaps[ r.nextInt( gaps.length ) ] + "x (TYPE s3)";
      assertThrows( SQLException.class, () -> SecretGuard.check( sql ), sql );
    }
  }
}
