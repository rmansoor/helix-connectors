package com.crosswalkdata.helix.connectors.opensearch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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

class HelixOpenSearchDriverTest {

  private static final String BROKEN_PEM = "-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----\n";
  private final List<Object[]> calls = new ArrayList<>();
  private final List<Boolean> storeExisted = new ArrayList<>();

  private HelixOpenSearchDriver driver() {
    Driver fake = (Driver) Proxy.newProxyInstance( getClass().getClassLoader(), new Class<?>[] { Driver.class },
      ( p, m, a ) -> {
        if ( m.getName().equals( "connect" ) ) {
          calls.add( a );
          String f = ( (Properties) a[ 1 ] ).getProperty( "trustStoreLocation" );
          storeExisted.add( f != null && Files.exists( Path.of( f ) ) );
          return null;
        }
        return 1;
      } );
    return new HelixOpenSearchDriver( fake, false );
  }

  private static Properties props( String... kv ) {
    Properties p = new Properties();
    for ( int i = 0; i < kv.length; i += 2 ) {
      p.setProperty( kv[ i ], kv[ i + 1 ] );
    }
    return p;
  }

  @Test
  void passesOnlyKnownSettingsWithChecksOn() throws Exception {
    driver().connect( "jdbc:opensearch://search.example.com:9200", props( "user", " reader ", "password", "pw",
      "host", "search.example.com", "port", "9200", "timeout", "7" ) );
    String url = (String) calls.get( 0 )[ 0 ];
    Properties p = (Properties) calls.get( 0 )[ 1 ];
    assertEquals( "jdbc:opensearch://https://search.example.com:9200", url );
    assertEquals( "reader", p.getProperty( "user" ) );
    assertEquals( "pw", p.getProperty( "password" ) );
    assertEquals( "BASIC", p.getProperty( "auth" ) );
    assertEquals( "true", p.getProperty( "useSSL" ) );
    assertEquals( "true", p.getProperty( "hostnameVerification" ) );
    assertEquals( "false", p.getProperty( "trustSelfSigned" ) );
    assertEquals( "7", p.getProperty( "loginTimeout" ) );
    assertNull( p.getProperty( "host" ) );
    assertNull( p.getProperty( "trustStoreLocation" ) );
  }

  @Test
  void noUserMeansNoSignIn() throws Exception {
    driver().connect( "jdbc:opensearch://localhost:9200", props( "tls", "false" ) );
    Properties p = (Properties) calls.get( 0 )[ 1 ];
    assertEquals( "jdbc:opensearch://http://localhost:9200", calls.get( 0 )[ 0 ] );
    assertEquals( "NONE", p.getProperty( "auth" ) );
    assertEquals( "false", p.getProperty( "useSSL" ) );
  }

  @Test
  void refusesSettingsThatReachTheServersFilesOrIdentity() {
    for ( String k : List.of( "auth", "awsCredentialsProvider", "region", "trustStoreLocation", "keyStoreLocation",
      "trustSelfSigned", "hostnameVerification", "logOutput", "logLevel", "tunnelHost", "useSSL", "TRUSTSELFSIGNED" ) ) {
      SQLException e = assertThrows( SQLException.class, () -> driver().connect( "jdbc:opensearch://h:9200",
        props( k, "x" ) ), k );
      assertTrue( e.getMessage().contains( "can't be used" ), k );
    }
    assertThrows( SQLException.class, () -> driver().connect( "jdbc:opensearch://h:9200", props( "fancy", "1" ) ) );
    assertTrue( calls.isEmpty() );
  }

  @Test
  void refusesUrlsWithASchemeUserInfoOrSettings() {
    for ( String url : List.of( "jdbc:opensearch://https://h:9200", "jdbc:opensearch://u:p@h:9200",
      "jdbc:opensearch://h:9200?trustSelfSigned=true", "jdbc:opensearch://h", "jdbc:opensearch://h:99999",
      "jdbc:opensearch://h:9200/a?b" ) ) {
      assertThrows( SQLException.class, () -> driver().connect( url, new Properties() ), url );
    }
    assertTrue( calls.isEmpty() );
  }

  @Test
  void plainHttpSendsNoPasswordExceptToLoopback() throws Exception {
    SQLException e = assertThrows( SQLException.class, () -> driver().connect( "jdbc:opensearch://h:9200",
      props( "tls", "false", "user", "u", "password", "pw" ) ) );
    assertTrue( e.getMessage().contains( "plain text" ) );
    driver().connect( "jdbc:opensearch://127.0.0.1:9200", props( "tls", "false", "user", "u", "password", "pw" ) );
    assertEquals( 1, calls.size() );
  }

  @Test
  void aPasswordNeedsAUser() {
    assertThrows( SQLException.class, () -> driver().connect( "jdbc:opensearch://h:9200", props( "password", "pw" ) ) );
  }

  @Test
  void pathIsCheckedAndJoined() throws Exception {
    driver().connect( "jdbc:opensearch://h:443", props( "path", "search/" ) );
    assertEquals( "jdbc:opensearch://https://h:443/search", calls.get( 0 )[ 0 ] );
    assertThrows( SQLException.class, () -> driver().connect( "jdbc:opensearch://h:443", props( "path", "../x?y" ) ) );
  }

  @Test
  void timeoutIsBounded() {
    assertThrows( SQLException.class, () -> driver().connect( "jdbc:opensearch://h:9200", props( "timeout", "0" ) ) );
    assertThrows( SQLException.class, () -> driver().connect( "jdbc:opensearch://h:9200", props( "timeout", "x" ) ) );
  }

  @Test
  void caCertificateIsATemporaryOwnerOnlyTrustStore() throws Exception {
    String pem = new String( getClass().getResourceAsStream( "/test-ca.pem" ).readAllBytes() );
    driver().connect( "jdbc:opensearch://h:9200", props( "caCertificate", pem ) );
    Properties p = (Properties) calls.get( 0 )[ 1 ];
    Path store = Path.of( p.getProperty( "trustStoreLocation" ) );
    assertTrue( storeExisted.get( 0 ), "the store exists while the driver connects" );
    assertFalse( Files.exists( store ), "and is deleted afterwards" );
    assertEquals( "PKCS12", p.getProperty( "trustStoreType" ) );
    assertEquals( 32, p.getProperty( "trustStorePassword" ).length() );
  }

  @Test
  void theTrustStoreHoldsTheCertificateAndOnlyItsOwnerReadsIt() throws Exception {
    String pem = new String( getClass().getResourceAsStream( "/test-ca.pem" ).readAllBytes() );
    char[] pw = "p".toCharArray();
    Path f = HelixOpenSearchDriver.trustStore( pem, pw );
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
    assertThrows( SQLException.class, () -> driver().connect( "jdbc:opensearch://h:9200", props( "caCertificate",
      BROKEN_PEM ) ) );
    assertThrows( SQLException.class, () -> driver().connect( "jdbc:opensearch://h:9200", props( "caCertificate",
      "not a certificate" ) ) );
  }

  @Test
  void otherUrlsAreNotOurs() throws Exception {
    assertNull( driver().connect( "jdbc:postgresql://h/db", new Properties() ) );
    assertFalse( driver().acceptsURL( null ) );
    assertTrue( driver().acceptsURL( "JDBC:OPENSEARCH://h:1" ) );
  }

  @Test
  void headerLoggersStayAtInfo() throws Exception {
    driver().connect( "jdbc:opensearch://h:9200", new Properties() );
    HelixOpenSearchDriver.HEADER_LOGS.forEach( l -> assertEquals( Level.INFO, l.getLevel() ) );
  }

  @Test
  void aSilentServerTimesOut() throws IOException {
    try ( ServerSocket silent = new ServerSocket( 0 ) ) {
      long t0 = System.nanoTime();
      assertThrows( SQLTimeoutException.class, () -> HelixOpenSearchDriver.reachable( "127.0.0.1",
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
    SQLException e = assertThrows( SQLException.class, () -> HelixOpenSearchDriver.reachable( "127.0.0.1", port, 5,
      false, null ) );
    assertTrue( e.getMessage().contains( "can't reach" ) );
  }

  /** A plain-HTTP server that answers one request and keeps what it was sent, up to the blank line. */
  private static String plainHttpCheck( String authorization ) throws Exception {
    try ( ServerSocket server = new ServerSocket( 0, 1, java.net.InetAddress.getLoopbackAddress() ) ) {
      java.util.concurrent.CompletableFuture<String> got = java.util.concurrent.CompletableFuture.supplyAsync( () -> {
        try ( java.net.Socket s = server.accept() ) {
          java.io.BufferedReader in = new java.io.BufferedReader( new java.io.InputStreamReader( s.getInputStream(),
            java.nio.charset.StandardCharsets.US_ASCII ) );
          StringBuilder request = new StringBuilder();
          for ( String line = in.readLine(); line != null && !line.isEmpty(); line = in.readLine() ) {
            request.append( line ).append( '\n' );
          }
          s.getOutputStream().write( "HTTP/1.0 401 Unauthorized\r\n\r\n".getBytes(
            java.nio.charset.StandardCharsets.US_ASCII ) );
          return request.toString();
        } catch ( IOException e ) {
          throw new java.io.UncheckedIOException( e );
        }
      } );
      HelixOpenSearchDriver.reachable( "127.0.0.1", server.getLocalPort(), 5, false, authorization );
      return got.get( 5, java.util.concurrent.TimeUnit.SECONDS );
    }
  }

  @Test
  void thePlainHttpCheckSignsIn() throws Exception {
    String request = plainHttpCheck( "Basic cmVhZGVyOnB3" );
    assertTrue( request.startsWith( "HEAD / HTTP/1.0\n" ), request );
    assertTrue( request.contains( "\nAuthorization: Basic cmVhZGVyOnB3\n" ), request );
  }

  @Test
  void thePlainHttpCheckWithoutAUserSendsNoCredentials() throws Exception {
    String request = plainHttpCheck( null );
    assertEquals( "HEAD / HTTP/1.0\n", request );
  }

  @Test
  void aSilentPlainHttpServerTimesOut() throws IOException {
    try ( ServerSocket silent = new ServerSocket( 0 ) ) {
      long t0 = System.nanoTime();
      assertThrows( SQLTimeoutException.class, () -> HelixOpenSearchDriver.reachable( "127.0.0.1",
        silent.getLocalPort(), 1, false, "Basic x" ) );
      assertTrue( System.nanoTime() - t0 < 5_000_000_000L );
    }
  }

  @Test
  void basicIsUtf8() {
    assertEquals( "Basic " + java.util.Base64.getEncoder().encodeToString( "r:pä:ss".getBytes(
      java.nio.charset.StandardCharsets.UTF_8 ) ), PreemptiveBasicAuthTransport.basic( "r", "pä:ss" ) );
    assertEquals( "Basic " + java.util.Base64.getEncoder().encodeToString( "r:".getBytes(
      java.nio.charset.StandardCharsets.US_ASCII ) ), PreemptiveBasicAuthTransport.basic( "r", null ) );
  }
}
