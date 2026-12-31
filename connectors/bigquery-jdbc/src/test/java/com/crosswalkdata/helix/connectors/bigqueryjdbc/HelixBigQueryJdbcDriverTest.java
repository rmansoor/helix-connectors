package com.crosswalkdata.helix.connectors.bigqueryjdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.sql.Driver;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import org.junit.jupiter.api.Test;

class HelixBigQueryJdbcDriverTest {

  private static final String URL = "jdbc:bigquery://bigquery.googleapis.com:443;ProjectId=p1";
  private static final String KEY = "{\"type\":\"service_account\",\"client_email\":\"sa@p1.iam.gserviceaccount.com\"}";
  private final List<Object[]> calls = new ArrayList<>();

  private HelixBigQueryJdbcDriver driver() {
    Driver fake = (Driver) Proxy.newProxyInstance( getClass().getClassLoader(), new Class<?>[] { Driver.class },
      ( p, m, a ) -> {
        if ( m.getName().equals( "connect" ) ) {
          calls.add( a );
          return null;
        }
        return 1;
      } );
    return new HelixBigQueryJdbcDriver( fake );
  }

  private Properties reached() {
    return (Properties) calls.get( calls.size() - 1 )[ 1 ];
  }

  private static Properties props( String... kv ) {
    Properties p = new Properties();
    for ( int i = 0; i < kv.length; i += 2 ) {
      p.setProperty( kv[ i ], kv[ i + 1 ] );
    }
    return p;
  }

  @Test
  void aKeyIsAServiceAccountSignInAndTelemetryIsOff() throws SQLException {
    driver().connect( URL, props( "OAuthPvtKey", KEY, "user", "u", "password", "", "timeout", "20" ) );
    assertEquals( HelixBigQueryJdbcDriver.GOOGLE_URL, calls.get( 0 )[ 0 ] );
    Properties p = reached();
    assertEquals( "p1", p.getProperty( "ProjectId" ) );
    assertEquals( "0", p.getProperty( "OAuthType" ) );
    assertEquals( "sa@p1.iam.gserviceaccount.com", p.getProperty( "OAuthServiceAcctEmail" ) );
    assertEquals( "false", p.getProperty( "EnableDiagnosticTelemetry" ) );
    assertEquals( "false", p.getProperty( "enableGcpLogExporter" ) );
    assertEquals( "20000", p.getProperty( "HttpReadTimeout" ) );
    assertEquals( "20", p.getProperty( "Timeout" ) );
    assertNull( p.getProperty( "EndpointOverrides" ) );
    assertNull( p.getProperty( "user" ) );
    assertNull( p.getProperty( "timeout" ) );
  }

  @Test
  void enableSessionIsRecognised() {
    assertTrue( HelixBigQueryJdbcDriver.session( props( "enablesession", "1" ) ) );
    assertTrue( HelixBigQueryJdbcDriver.session( props( "EnableSession", "TRUE" ) ) );
    assertFalse( HelixBigQueryJdbcDriver.session( props( "EnableSession", "false" ) ) );
    assertFalse( HelixBigQueryJdbcDriver.session( new Properties() ) );
  }

  @Test
  void aTokenIsATokenSignIn() throws SQLException {
    driver().connect( URL, props( "OAuthAccessToken", "ya29.x" ) );
    assertEquals( "2", reached().getProperty( "OAuthType" ) );
  }

  @Test
  void otherSignInsAreRefused() {
    HelixBigQueryJdbcDriver d = driver();
    for ( String type : new String[] { "1", "3", "4", "" } ) {
      assertThrows( SQLException.class, () -> d.connect( URL, props( "OAuthType", type ) ), type );
    }
    assertThrows( SQLException.class, () -> d.connect( URL + ";OAuthType=3", new Properties() ) );
    assertThrows( SQLException.class, () -> d.connect( URL, props( "OAuthType", "2" ) ) );
    assertTrue( calls.isEmpty() );
  }

  @Test
  void aKeyThatIsntJsonTextIsRefused() {
    HelixBigQueryJdbcDriver d = driver();
    assertThrows( SQLException.class, () -> d.connect( URL, props( "OAuthPvtKey", "/etc/passwd" ) ) );
    assertThrows( SQLException.class, () -> d.connect( URL, props( "OAuthType", "0", "OAuthPvtKey", "key.p12" ) ) );
    assertTrue( calls.isEmpty() );
  }

  @Test
  void localFilesLogsProxiesAndEndpointsAreRefused() {
    HelixBigQueryJdbcDriver d = driver();
    for ( String[] kv : new String[][] { { "OAuthPvtKeyPath", "/k.json" }, { "LogPath", "/tmp" },
      { "LogLevel", "6" }, { "SSLTrustStore", "/t" }, { "gcpTelemetryCredentials", "/c" },
      { "BYOID_CredentialSource", "{}" }, { "OAuthRefreshToken", "r" }, { "EndpointOverrides", "OAUTH2=http://x" },
      { "ProxyHost", "p" } } ) {
      assertThrows( SQLException.class, () -> d.connect( URL, props( "OAuthAccessToken", "t", kv[ 0 ], kv[ 1 ] ) ),
        kv[ 0 ] );
      assertThrows( SQLException.class, () -> d.connect( URL + ";" + kv[ 0 ] + "=" + kv[ 1 ],
        props( "OAuthAccessToken", "t" ) ), kv[ 0 ] + " in the URL" );
    }
    assertTrue( calls.isEmpty() );
  }

  @Test
  void anotherHostIsTheEndpointAndPlainHttpOnlyToLoopback() throws SQLException {
    HelixBigQueryJdbcDriver d = driver();
    d.connect( "jdbc:bigquery://bq.private.example:8443;ProjectId=p", props( "OAuthAccessToken", "t" ) );
    assertEquals( "BIGQUERY=https://bq.private.example:8443", reached().getProperty( "EndpointOverrides" ) );
    d.connect( "jdbc:bigquery://127.0.0.1:9050;ProjectId=p", props( "OAuthAccessToken", "t", "tls", "false" ) );
    assertEquals( "BIGQUERY=http://127.0.0.1:9050", reached().getProperty( "EndpointOverrides" ) );
    assertThrows( SQLException.class, () -> d.connect( "jdbc:bigquery://evil.example:80;ProjectId=p",
      props( "OAuthAccessToken", "t", "tls", "false" ) ) );
    assertThrows( SQLException.class, () -> d.connect( "jdbc:bigquery://user@h:443", props( "OAuthAccessToken",
      "t" ) ) );
    assertFalse( d.acceptsURL( "jdbc:spanner://x" ) );
  }
}
