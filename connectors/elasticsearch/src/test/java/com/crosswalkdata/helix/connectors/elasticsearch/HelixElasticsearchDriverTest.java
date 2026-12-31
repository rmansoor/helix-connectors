package com.crosswalkdata.helix.connectors.elasticsearch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.sql.Driver;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.logging.Level;
import org.junit.jupiter.api.Test;

/** The wrapper with a fake of Elastic's driver: CI uses no Elastic software (CWBA-792). */
class HelixElasticsearchDriverTest {

  private static final String BROKEN_PEM = "-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----\n";
  private final List<Object[]> calls = new ArrayList<>();
  private final List<Boolean> storeExisted = new ArrayList<>();
  private SQLException failWith;
  private int major = 9;
  private int minor = 6;

  private HelixElasticsearchDriver driver() {
    return driver( false );
  }

  private HelixElasticsearchDriver driver( boolean probe ) {
    Driver fake = (Driver) Proxy.newProxyInstance( getClass().getClassLoader(), new Class<?>[] { Driver.class },
      ( p, m, a ) -> {
        if ( m.getName().equals( "connect" ) ) {
          calls.add( a );
          String f = ( (Properties) a[ 1 ] ).getProperty( "ssl.truststore.location" );
          storeExisted.add( f != null && Files.exists( Path.of( f ) ) );
          if ( failWith != null ) {
            throw failWith;
          }
          return null;
        }
        return m.getName().equals( "getMajorVersion" ) ? major : minor;
      } );
    return new HelixElasticsearchDriver( fake, probe );
  }

  private static Properties props( String... kv ) {
    Properties p = new Properties();
    for ( int i = 0; i < kv.length; i += 2 ) {
      p.setProperty( kv[ i ], kv[ i + 1 ] );
    }
    return p;
  }

  @Test
  void passesOnlyKnownSettingsWithTlsOn() throws Exception {
    driver().connect( "jdbc:es://search.example.com:9200", props( "user", " reader ", "password", "pw",
      "host", "search.example.com", "port", "9200", "timeout", "7", "page.size", "500" ) );
    String url = (String) calls.get( 0 )[ 0 ];
    Properties p = (Properties) calls.get( 0 )[ 1 ];
    assertEquals( "jdbc:es://https://search.example.com:9200", url );
    assertEquals( "reader", p.getProperty( "user" ) );
    assertEquals( "pw", p.getProperty( "password" ) );
    assertEquals( "true", p.getProperty( "ssl" ) );
    assertEquals( "7000", p.getProperty( "connect.timeout" ) );
    assertEquals( "UTC", p.getProperty( "timezone" ) );
    assertEquals( "500", p.getProperty( "page.size" ) );
    assertNull( p.getProperty( "host" ) );
    assertNull( p.getProperty( "timeout" ) );
    assertNull( p.getProperty( "ssl.truststore.location" ) );
  }

  @Test
  void aGivenTimeZoneIsKept() throws Exception {
    driver().connect( "jdbc:es://h:9200", props( "timezone", "Europe/Paris" ) );
    assertEquals( "Europe/Paris", ( (Properties) calls.get( 0 )[ 1 ] ).getProperty( "timezone" ) );
  }

  @Test
  void tlsOffIsPlainHttp() throws Exception {
    driver().connect( "jdbc:es://localhost:9200", props( "tls", "false" ) );
    assertEquals( "jdbc:es://http://localhost:9200", calls.get( 0 )[ 0 ] );
    assertEquals( "false", ( (Properties) calls.get( 0 )[ 1 ] ).getProperty( "ssl" ) );
  }

  @Test
  void refusesSettingsThatReachTheServersFilesOrOtherHosts() {
    for ( String k : List.of( "ssl", "ssl.keystore.location", "ssl.keystore.pass", "ssl.truststore.location",
      "ssl.truststore.pass", "ssl.truststore.type", "ssl.protocol", "proxy.http", "proxy.socks", "debug",
      "debug.output", "debug.flushAlways", "validate.properties", "connect.timeout", "DEBUG.OUTPUT" ) ) {
      SQLException e = assertThrows( SQLException.class, () -> driver().connect( "jdbc:es://h:9200",
        props( k, "x" ) ), k );
      assertTrue( e.getMessage().contains( "can't be used" ), k + ": " + e.getMessage() );
    }
    SQLException e = assertThrows( SQLException.class, () -> driver().connect( "jdbc:es://h:9200",
      props( "fancy", "1" ) ) );
    assertTrue( e.getMessage().contains( "unknown setting" ) );
    assertTrue( calls.isEmpty() );
  }

  @Test
  void anApiKeyIsPassedAsTheDriversSettingOnly() throws Exception {
    driver().connect( "jdbc:es://h:9200", props( "apiKey", " c2VjcmV0OmtleQ== " ) );
    assertEquals( "jdbc:es://https://h:9200", calls.get( 0 )[ 0 ] );
    Properties p = (Properties) calls.get( 0 )[ 1 ];
    assertEquals( "c2VjcmV0OmtleQ==", p.getProperty( "apiKey" ) );
    assertNull( p.getProperty( "user" ) );
    assertNull( p.getProperty( "password" ) );
    assertFalse( ( (String) calls.get( 0 )[ 0 ] ).contains( "c2VjcmV0" ) );
  }

  @Test
  void anApiKeyIsGivenInAnyCase() throws Exception {
    driver().connect( "jdbc:es://h:9200", props( "APIKEY", "k" ) );
    assertEquals( "k", ( (Properties) calls.get( 0 )[ 1 ] ).getProperty( "apiKey" ) );
  }

  @Test
  void anApiKeyAndAUserOrPasswordAreRefused() {
    for ( Properties p : List.of( props( "apiKey", "k", "user", "u" ), props( "apiKey", "k", "password", "pw" ),
      props( "apiKey", "k", "user", "u", "password", "pw" ) ) ) {
      SQLException e = assertThrows( SQLException.class, () -> driver().connect( "jdbc:es://h:9200", p ) );
      assertTrue( e.getMessage().contains( "not both" ), e.getMessage() );
    }
    assertTrue( calls.isEmpty() );
  }

  @Test
  void anApiKeyIsNeverInAnError() {
    String key = "c2VjcmV0OmtleQ-unique";
    for ( Properties p : List.of( props( "apiKey", key, "user", "u" ), props( "apiKey", key, "tls", "false" ),
      props( "apiKey", key, "fancy", "1" ) ) ) {
      SQLException e = assertThrows( SQLException.class, () -> driver().connect( "jdbc:es://h:9200", p ) );
      assertFalse( e.getMessage().contains( key ), e.getMessage() );
    }
    major = 9;
    minor = 2;
    SQLException e = assertThrows( SQLException.class, () -> driver().connect( "jdbc:es://h:9200",
      props( "apiKey", key ) ) );
    assertFalse( e.getMessage().contains( key ), e.getMessage() );
  }

  @Test
  void anApiKeyNeedsDriver94() throws Exception {
    major = 9;
    minor = 3;
    SQLException e = assertThrows( SQLException.class, () -> driver().connect( "jdbc:es://h:9200",
      props( "apiKey", "k" ) ) );
    assertTrue( e.getMessage().contains( "needs Elastic's JDBC driver 9.4 or later (installed: 9.3)" ), e.getMessage() );
    major = 8;
    minor = 19;
    assertThrows( SQLException.class, () -> driver().connect( "jdbc:es://h:9200", props( "apiKey", "k" ) ) );
    assertTrue( calls.isEmpty() );
    // a user and password work with any accepted driver
    driver().connect( "jdbc:es://h:9200", props( "user", "u", "password", "pw" ) );
    assertEquals( 1, calls.size() );
    major = 9;
    minor = 4;
    driver().connect( "jdbc:es://h:9200", props( "apiKey", "k" ) );
    major = 10;
    minor = 0;
    driver().connect( "jdbc:es://h:9200", props( "apiKey", "k" ) );
    assertEquals( 3, calls.size() );
  }

  @Test
  void plainHttpSendsNoApiKeyExceptToLoopback() throws Exception {
    SQLException e = assertThrows( SQLException.class, () -> driver().connect( "jdbc:es://h:9200",
      props( "tls", "false", "apiKey", "k" ) ) );
    assertTrue( e.getMessage().contains( "API key would travel in plain text" ), e.getMessage() );
    driver().connect( "jdbc:es://localhost:9200", props( "tls", "false", "apiKey", "k" ) );
    assertEquals( 1, calls.size() );
  }

  @Test
  void refusesUrlsWithASchemeUserInfoOrSettings() {
    for ( String url : List.of( "jdbc:es://https://h:9200", "jdbc:es://u:p@h:9200", "jdbc:es://h:9200?debug=true",
      "jdbc:es://h:9200/?apiKey=x", "jdbc:es://h", "jdbc:es://h:99999", "jdbc:es://h:9200/a?b",
      "jdbc:es:h:9200" ) ) {
      assertThrows( SQLException.class, () -> driver().connect( url, new Properties() ), url );
    }
    assertTrue( calls.isEmpty() );
  }

  @Test
  void plainHttpSendsNoPasswordExceptToLoopback() throws Exception {
    SQLException e = assertThrows( SQLException.class, () -> driver().connect( "jdbc:es://h:9200",
      props( "tls", "false", "user", "u", "password", "pw" ) ) );
    assertTrue( e.getMessage().contains( "plain text" ) );
    driver().connect( "jdbc:es://127.0.0.1:9200", props( "tls", "false", "user", "u", "password", "pw" ) );
    assertEquals( 1, calls.size() );
  }

  @Test
  void aPasswordNeedsAUser() {
    assertThrows( SQLException.class, () -> driver().connect( "jdbc:es://h:9200", props( "password", "pw" ) ) );
  }

  @Test
  void pathIsCheckedAndJoined() throws Exception {
    driver().connect( "jdbc:es://h:443", props( "path", "search/" ) );
    assertEquals( "jdbc:es://https://h:443/search", calls.get( 0 )[ 0 ] );
    assertThrows( SQLException.class, () -> driver().connect( "jdbc:es://h:443", props( "path", "../x?y" ) ) );
  }

  @Test
  void timeoutIsBounded() {
    assertThrows( SQLException.class, () -> driver().connect( "jdbc:es://h:9200", props( "timeout", "0" ) ) );
    assertThrows( SQLException.class, () -> driver().connect( "jdbc:es://h:9200", props( "timeout", "601" ) ) );
    assertThrows( SQLException.class, () -> driver().connect( "jdbc:es://h:9200", props( "timeout", "x" ) ) );
  }

  @Test
  void caCertificateIsATemporaryOwnerOnlyTrustStore() throws Exception {
    String pem = new String( getClass().getResourceAsStream( "/test-ca.pem" ).readAllBytes() );
    driver().connect( "jdbc:es://h:9200", props( "caCertificate", pem ) );
    Properties p = (Properties) calls.get( 0 )[ 1 ];
    Path store = Path.of( p.getProperty( "ssl.truststore.location" ) );
    assertTrue( storeExisted.get( 0 ), "the store exists while the driver connects" );
    assertFalse( Files.exists( store ), "and is deleted afterwards" );
    assertEquals( "PKCS12", p.getProperty( "ssl.truststore.type" ) );
    assertEquals( 32, p.getProperty( "ssl.truststore.pass" ).length() );
  }

  @Test
  void theTrustStoreIsDeletedWhenTheDriverFails() throws Exception {
    String pem = new String( getClass().getResourceAsStream( "/test-ca.pem" ).readAllBytes() );
    failWith = new SQLException( "refused" );
    assertThrows( SQLException.class, () -> driver().connect( "jdbc:es://h:9200", props( "caCertificate", pem ) ) );
    Path store = Path.of( ( (Properties) calls.get( 0 )[ 1 ] ).getProperty( "ssl.truststore.location" ) );
    assertFalse( Files.exists( store ) );
  }

  @Test
  void theTrustStoreHoldsTheCertificateAndOnlyItsOwnerReadsIt() throws Exception {
    String pem = new String( getClass().getResourceAsStream( "/test-ca.pem" ).readAllBytes() );
    char[] pw = "p".toCharArray();
    Path f = HelixElasticsearchDriver.trustStore( pem, pw );
    try {
      KeyStore ks = KeyStore.getInstance( "PKCS12" );
      try ( var in = Files.newInputStream( f ) ) {
        ks.load( in, pw );
      }
      assertTrue( ks.isCertificateEntry( "ca0" ) );
      assertEquals( "rw-------", java.nio.file.attribute.PosixFilePermissions.toString(
        Files.getPosixFilePermissions( f ) ) );
    } finally {
      Files.deleteIfExists( f );
    }
  }

  @Test
  void badPemAndPemWithoutTlsAreRefused() {
    assertThrows( SQLException.class, () -> driver().connect( "jdbc:es://h:9200", props( "caCertificate",
      BROKEN_PEM ) ) );
    assertThrows( SQLException.class, () -> driver().connect( "jdbc:es://h:9200", props( "caCertificate",
      "not a certificate" ) ) );
    assertThrows( SQLException.class, () -> driver().connect( "jdbc:es://localhost:9200", props( "tls", "false",
      "caCertificate", "x" ) ) );
  }

  @Test
  void aVersionRefusalSaysTheDriverMustBeTheClustersVersionOrOlder() {
    failWith = new SQLException( "This version of the driver (9.6.0) is not compatible with Elasticsearch version 9.2.1",
      "08001" );
    SQLException e = assertThrows( SQLException.class, () -> driver().connect( "jdbc:es://h:9200", new Properties() ) );
    assertTrue( e.getMessage().startsWith( "Elasticsearch: the driver (9.6) must be the cluster's version or older." ),
      e.getMessage() );
    assertTrue( e.getMessage().contains( "9.2.1" ) );
    assertEquals( "08001", e.getSQLState() );
    assertSame( failWith, e.getCause() );
  }

  @Test
  void otherRefusalsAreUnchanged() {
    failWith = new SQLException( "security_exception: unable to authenticate user", "28000" );
    SQLException e = assertThrows( SQLException.class, () -> driver().connect( "jdbc:es://h:9200", new Properties() ) );
    assertSame( failWith, e );
  }

  @Test
  void otherUrlsAreNotOurs() throws Exception {
    assertNull( driver().connect( "jdbc:postgresql://h/db", new Properties() ) );
    assertNull( driver().connect( "jdbc:elasticsearch://h:9200", new Properties() ) );
    assertFalse( driver().acceptsURL( null ) );
    assertTrue( driver().acceptsURL( "JDBC:ES://h:1" ) );
  }

  @Test
  void headerLoggersStayAtInfo() throws Exception {
    driver().connect( "jdbc:es://h:9200", new Properties() );
    HelixElasticsearchDriver.HEADER_LOGS.forEach( l -> assertEquals( Level.INFO, l.getLevel() ) );
  }

  @Test
  void withoutTheCustomersDriverTheMessageSaysToInstallIt() {
    IllegalStateException e = assertThrows( IllegalStateException.class, HelixElasticsearchDriver::new );
    assertTrue( e.getMessage().contains( "Connector drivers" ), e.getMessage() );
  }

  @Test
  void aSilentServerTimesOut() throws IOException {
    try ( ServerSocket silent = new ServerSocket( 0 ) ) {
      long t0 = System.nanoTime();
      assertThrows( SQLTimeoutException.class, () -> HelixElasticsearchDriver.reachable( "127.0.0.1",
        silent.getLocalPort(), 1, true, null ) );
      assertTrue( System.nanoTime() - t0 < 5_000_000_000L );
    }
  }

  @Test
  void nothingListeningFailsAtOnce() throws IOException {
    int port;
    try ( ServerSocket s = new ServerSocket( 0 ) ) {
      port = s.getLocalPort();
    }
    SQLException e = assertThrows( SQLException.class, () -> HelixElasticsearchDriver.reachable( "127.0.0.1", port,
      5, false, null ) );
    assertTrue( e.getMessage().contains( "can't reach" ) );
  }

  @Test
  void theDescriptorAsksForTheCustomersDriverAndAcceptsSupportedVersions() throws Exception {
    JsonNode d = new ObjectMapper().readTree( Path.of( "src/main/connector/elasticsearch/connector.json" ).toFile() );
    assertEquals( "customer", d.at( "/driver/source" ).asText() );
    assertEquals( ">=8.17.0 <10.0.0", d.at( "/driver/accepted/versions" ).asText() );
    assertEquals( HelixElasticsearchDriver.ES_DRIVER, d.at( "/driver/className" ).asText() );
    assertEquals( "MYSQL", d.at( "/jdbc/platformDialect" ).asText() );
    assertTrue( d.at( "/description" ).asText().contains( "the cluster's version or older" ) );
    boolean secretKey = false;
    for ( JsonNode p : d.at( "/properties" ) ) {
      if ( p.path( "name" ).asText().equals( "apiKey" ) ) {
        secretKey = p.path( "secret" ).asBoolean();
      }
    }
    assertTrue( secretKey, "apiKey is a secret setting, stored like the password" );
    boolean keySignIn = false;
    for ( JsonNode a : d.at( "/auth" ) ) {
      if ( a.path( "properties" ).toString().equals( "[\"apiKey\"]" ) ) {
        keySignIn = true;
      }
      if ( a.path( "id" ).asText().equals( "password" ) ) {
        assertFalse( a.path( "properties" ).toString().contains( "apiKey" ) );
      }
    }
    assertTrue( keySignIn, "an API-key sign-in with only the key" );
    for ( JsonNode c : d.at( "/capabilities" ) ) {
      assertFalse( List.of( "write", "replace", "upsert", "transactions" ).contains( c.asText() ), c.asText() );
    }
  }

  /**
   * Connects through the wrapper with its reachability check on, TLS off, to a loopback server that answers the check
   * and keeps what it was sent, up to the blank line (CWBA-1265).
   */
  private String plainHttpCheck( Properties props ) throws Exception {
    try ( ServerSocket server = new ServerSocket( 0, 1, java.net.InetAddress.getLoopbackAddress() ) ) {
      java.util.concurrent.CompletableFuture<String> got = java.util.concurrent.CompletableFuture.supplyAsync( () -> {
        try ( java.net.Socket s = server.accept() ) {
          java.io.BufferedReader in = new java.io.BufferedReader( new java.io.InputStreamReader( s.getInputStream(),
            java.nio.charset.StandardCharsets.US_ASCII ) );
          StringBuilder request = new StringBuilder();
          for ( String line = in.readLine(); line != null && !line.isEmpty(); line = in.readLine() ) {
            request.append( line ).append( '\n' );
          }
          s.getOutputStream().write( "HTTP/1.0 200 OK\r\n\r\n".getBytes( java.nio.charset.StandardCharsets.US_ASCII ) );
          return request.toString();
        } catch ( IOException e ) {
          throw new java.io.UncheckedIOException( e );
        }
      } );
      props.setProperty( "tls", "false" );
      driver( true ).connect( "jdbc:es://127.0.0.1:" + server.getLocalPort(), props );
      return got.get( 5, java.util.concurrent.TimeUnit.SECONDS );
    }
  }

  @Test
  void thePlainHttpCheckSignsInLikeTheDriver() throws Exception {
    Properties p = new Properties();
    p.setProperty( "user", "elastic" );
    p.setProperty( "password", "pä:ss" );
    String request = plainHttpCheck( p );
    assertTrue( request.startsWith( "HEAD / HTTP/1.0\n" ), request );
    assertTrue( request.contains( "\nAuthorization: Basic " + java.util.Base64.getEncoder().encodeToString(
      "elastic:pä:ss".getBytes( java.nio.charset.StandardCharsets.UTF_8 ) ) + "\n" ), request );
  }

  @Test
  void thePlainHttpCheckSendsTheApiKey() throws Exception {
    Properties p = new Properties();
    p.setProperty( "apiKey", "a2V5OnNlY3JldA==" );
    String request = plainHttpCheck( p );
    assertTrue( request.contains( "\nAuthorization: ApiKey a2V5OnNlY3JldA==\n" ), request );
  }

  @Test
  void thePlainHttpCheckWithoutSignInSendsNoCredentials() throws Exception {
    assertEquals( "HEAD / HTTP/1.0\n", plainHttpCheck( new Properties() ) );
  }

  @Test
  void aSilentPlainHttpServerTimesOut() throws IOException {
    try ( ServerSocket silent = new ServerSocket( 0 ) ) {
      long t0 = System.nanoTime();
      assertThrows( SQLTimeoutException.class, () -> HelixElasticsearchDriver.reachable( "127.0.0.1",
        silent.getLocalPort(), 1, false, "Basic x" ) );
      assertTrue( System.nanoTime() - t0 < 5_000_000_000L );
    }
  }
}
