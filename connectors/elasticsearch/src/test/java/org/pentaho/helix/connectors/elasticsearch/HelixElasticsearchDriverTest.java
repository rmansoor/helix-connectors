package org.pentaho.helix.connectors.elasticsearch;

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

  private HelixElasticsearchDriver driver() {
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
        return m.getName().equals( "getMajorVersion" ) ? 9 : 6;
      } );
    return new HelixElasticsearchDriver( fake, false );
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
  void apiKeysAreNotSupportedYet() {
    for ( String k : List.of( "apiKey", "apikey", "APIKEY" ) ) {
      SQLException e = assertThrows( SQLException.class, () -> driver().connect( "jdbc:es://h:9200",
        props( k, "abc" ) ), k );
      assertTrue( e.getMessage().contains( "API keys aren't supported" ), e.getMessage() );
    }
    assertTrue( calls.isEmpty() );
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
        silent.getLocalPort(), 1, true ) );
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
      5, false ) );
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
    for ( JsonNode c : d.at( "/capabilities" ) ) {
      assertFalse( List.of( "write", "replace", "upsert", "transactions" ).contains( c.asText() ), c.asText() );
    }
  }
}
