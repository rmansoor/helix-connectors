package com.crosswalkdata.helix.connectors.duckdb;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.Properties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class HelixDuckDBDriverTest {

  @TempDir
  Path tmp;
  Path root;
  Path outside;
  HelixDuckDBDriver driver;

  @BeforeEach
  void setUp() throws Exception {
    root = Files.createDirectories( tmp.resolve( "duck" ) ).toRealPath();
    outside = Files.createDirectories( tmp.resolve( "outside" ) ).toRealPath();
    driver = new HelixDuckDBDriver( new org.duckdb.DuckDBDriver(), Map.of( HelixDuckDBDriver.ROOT_ENV,
      root.toString() )::get );
  }

  private Connection open( String database, String... settings ) throws SQLException {
    Properties p = new Properties();
    for ( int i = 0; i < settings.length; i += 2 ) {
      p.setProperty( settings[ i ], settings[ i + 1 ] );
    }
    return driver.connect( HelixDuckDBDriver.PREFIX + database, p );
  }

  /** The error of {@code sql}, on a statement of its own: DuckDB closes a statement that failed. */
  private static String refusal( Statement given, String sql ) throws SQLException {
    try ( Statement st = given.getConnection().createStatement() ) {
      SQLException e = assertThrows( SQLException.class, () -> st.execute( sql ), sql );
      return e.getMessage();
    }
  }

  @Test
  void otherUrlsAreNotMine() throws Exception {
    assertNull( driver.connect( "jdbc:postgresql://h/d", new Properties() ) );
  }

  @Test
  void withoutAFolderNothingOpens() {
    HelixDuckDBDriver none = new HelixDuckDBDriver( new org.duckdb.DuckDBDriver(), n -> null );
    SQLException e = assertThrows( SQLException.class, () -> none.connect( "jdbc:duckdb:a.duckdb", new Properties() ) );
    assertTrue( e.getMessage().contains( "HELIX_DUCKDB_ROOT" ), e.getMessage() );
  }

  @Test
  void theDatabaseStaysInsideTheFolder() throws Exception {
    for ( String bad : new String[] { "", "/etc/x.duckdb", outside + "/x.duckdb", "../x.duckdb", "a/../../x.duckdb",
      "~/x.duckdb", "md:shared", "s3://b/x.duckdb", "a.duckdb?access_mode=read_write", ":memory:" } ) {
      SQLException e = assertThrows( SQLException.class, () -> open( bad ), bad );
      // CWBA-1407: its own state, so the connection test says "path", not "no database answers"
      assertEquals( HelixDuckDBDriver.PATH_REFUSED, e.getSQLState(), bad );
    }
    Files.createSymbolicLink( root.resolve( "link" ), outside );
    assertEquals( HelixDuckDBDriver.PATH_REFUSED, assertThrows( SQLException.class, () -> open( "link/x.duckdb" ) ).getSQLState() );
    assertTrue( Files.notExists( outside.resolve( "x.duckdb" ) ) );
    try ( Connection c = open( "sales/s.duckdb" ) ) {
      assertTrue( c.isValid( 2 ) );
    }
    assertTrue( Files.exists( root.resolve( "sales/s.duckdb" ) ) );
    try ( Connection c = driver.connect( HelixDuckDBDriver.PREFIX, props( HelixDuckDBDriver.FILE, "sales/p.duckdb" ) ) ) {
      assertTrue( c.isValid( 2 ), "the file can come as a property, as the server and Kettle pass it" );
    }
    assertThrows( SQLException.class, () -> driver.connect( HelixDuckDBDriver.PREFIX, props( HelixDuckDBDriver.FILE,
      "../p.duckdb" ) ) );
    assertThrows( SQLException.class, () -> driver.connect( HelixDuckDBDriver.PREFIX, new Properties() ) );
  }

  @Test
  void sqlReachesOnlyTheFilesFolder() throws Exception {
    Files.writeString( outside.resolve( "secret.csv" ), "a\n1\n" );
    Files.createDirectories( root.resolve( "sales/files" ) );
    Files.writeString( root.resolve( "sales/files/ok.csv" ), "a\n7\n" );
    Files.writeString( root.resolve( "sales/other.csv" ), "a\n8\n" );
    try ( Connection c = open( "sales/s.duckdb", "files", "sales/files" ); Statement st = c.createStatement() ) {
      try ( ResultSet rs = st.executeQuery( "SELECT a FROM read_csv('" + root + "/sales/files/ok.csv')" ) ) {
        rs.next();
        assertEquals( 7, rs.getInt( 1 ) );
      }
      st.execute( "CREATE TABLE t AS SELECT 1 AS i" );
      st.execute( "COPY t TO '" + root + "/sales/files/out.parquet'" );
      assertTrue( Files.exists( root.resolve( "sales/files/out.parquet" ) ) );
      for ( String sql : new String[] { "SELECT * FROM read_csv('" + outside + "/secret.csv')",
        "SELECT * FROM read_csv('" + root + "/sales/other.csv')", "SELECT * FROM read_csv('/etc/hosts')",
        "COPY t TO '" + outside + "/leak.csv'", "ATTACH '" + outside + "/x.duckdb' AS x",
        "SELECT * FROM read_csv('https://example.com/a.csv')", "INSTALL httpfs", "LOAD httpfs" } ) {
        String why = refusal( st, sql );
        assertTrue( why.contains( "Permission" ) || why.contains( "disabled" ), sql + ": " + why );
      }
      for ( String sql : new String[] { "SET enable_external_access = true", "SET allowed_directories = ['/']",
        "SET lock_configuration = false", "SET memory_limit = '100GB'" } ) {
        assertTrue( refusal( st, sql ).contains( "locked" ), sql );
      }
    }
    try ( Connection c = open( "sales/s.duckdb" ); Statement st = c.createStatement() ) {
      refusal( st, "SELECT * FROM read_csv('" + root + "/sales/files/ok.csv')" );
    }
  }

  @Test
  void onlyKnownSettingsReachDuckDB() throws Exception {
    Properties p = driver.settings( root, root.resolve( "a.duckdb" ), props( "user", "u", "password", "p",
      "memory_limit", "512MB", "threads", "2", "access_mode", "read_only", "allowed_directories", "['/']",
      "enable_external_access", "true" ) );
    assertNull( p.getProperty( "user" ) );
    assertNull( p.getProperty( "password" ) );
    assertNull( p.getProperty( "allowed_directories" ) );
    assertEquals( "false", p.getProperty( "enable_external_access" ) );
    assertEquals( "true", p.getProperty( "lock_configuration" ) );
    assertEquals( "512MB", p.getProperty( "memory_limit" ) );
    assertEquals( "2", p.getProperty( "threads" ) );
    assertEquals( "READ_ONLY", p.getProperty( "access_mode" ) );
    for ( String[] bad : new String[][] { { "memory_limit", "1GB'; SET x=1" }, { "memory_limit", "80%" },
      { "threads", "0" }, { "threads", "many" }, { "access_mode", "read_write" } } ) {
      assertThrows( SQLException.class, () -> driver.settings( root, root.resolve( "a.duckdb" ), props( bad ) ),
        String.join( "=", bad ) );
    }
  }

  @Test
  void readOnlyCannotWrite() throws Exception {
    try ( Connection c = open( "r.duckdb" ); Statement st = c.createStatement() ) {
      st.execute( "CREATE TABLE t (i INT)" );
    }
    try ( Connection c = open( "r.duckdb", "access_mode", "read_only" ); Statement st = c.createStatement() ) {
      assertThrows( SQLException.class, () -> st.execute( "INSERT INTO t VALUES (1)" ) );
    }
  }

  private static Properties props( String... kv ) {
    Properties p = new Properties();
    for ( int i = 0; i < kv.length; i += 2 ) {
      p.setProperty( kv[ i ], kv[ i + 1 ] );
    }
    return p;
  }
}
