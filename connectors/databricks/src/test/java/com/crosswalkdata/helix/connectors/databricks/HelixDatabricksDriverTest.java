package com.crosswalkdata.helix.connectors.databricks;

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

class HelixDatabricksDriverTest {

  private static final String URL = "jdbc:databricks://dbc-1.cloud.databricks.com:443/default";
  private final List<Object[]> calls = new ArrayList<>();

  private HelixDatabricksDriver driver() {
    Driver fake = (Driver) Proxy.newProxyInstance( getClass().getClassLoader(), new Class<?>[] { Driver.class },
      ( p, m, a ) -> {
        if ( m.getName().equals( "connect" ) ) {
          calls.add( a );
          return null;
        }
        return 3;
      } );
    return new HelixDatabricksDriver( fake );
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
  void urlParametersBecomePropertiesAndATokenIsTheDefault() throws SQLException {
    driver().connect( URL + ";httpPath=/sql/1.0/warehouses/abc;ConnCatalog=main", props( "user", "token",
      "password", "dapi-x" ) );
    assertEquals( URL, calls.get( 0 )[ 0 ] );
    Properties p = reached();
    assertEquals( "/sql/1.0/warehouses/abc", p.getProperty( "httpPath" ) );
    assertEquals( "main", p.getProperty( "ConnCatalog" ) );
    assertEquals( "3", p.getProperty( "AuthMech" ) );
  }

  @Test
  void aClientIdMeansTheServicePrincipalFlow() throws SQLException {
    driver().connect( URL, props( "OAuth2ClientId", "id", "OAuth2Secret", "s" ) );
    assertEquals( "11", reached().getProperty( "AuthMech" ) );
    assertEquals( "1", reached().getProperty( "Auth_Flow" ) );
  }

  @Test
  void theBrowserFlowAndOtherSignInsAreRefused() {
    HelixDatabricksDriver d = driver();
    assertThrows( SQLException.class, () -> d.connect( URL, props( "AuthMech", "11", "Auth_Flow", "2" ) ) );
    assertThrows( SQLException.class, () -> d.connect( URL + ";AuthMech=11;Auth_Flow=2", new Properties() ) );
    assertThrows( SQLException.class, () -> d.connect( URL, props( "authmech", "1" ) ) );
    assertTrue( calls.isEmpty() );
  }

  @Test
  void localPathsTokenCacheAndTelemetryAreAlwaysOff() throws SQLException {
    driver().connect( URL + ";VolumeOperationAllowedLocalPaths=/", props( "stagingallowedlocalpaths", "/etc",
      "EnableTokenCache", "1", "enabletelemetry", "1" ) );
    Properties p = reached();
    assertEquals( "", p.getProperty( "VolumeOperationAllowedLocalPaths" ) );
    assertEquals( "", p.getProperty( "StagingAllowedLocalPaths" ) );
    assertNull( p.getProperty( "stagingallowedlocalpaths" ) );
    assertEquals( "0", p.getProperty( "EnableTokenCache" ) );
    assertEquals( "0", p.getProperty( "EnableTelemetry" ) );
    assertNull( p.getProperty( "enabletelemetry" ) );
    assertEquals( "1", p.getProperty( "IgnoreTransactions" ) );
  }

  @Test
  void localFilesLogsAndCertificateShortcutsAreRefused() {
    HelixDatabricksDriver d = driver();
    for ( String[] kv : new String[][] { { "LogPath", "/tmp" }, { "LogLevel", "6" }, { "Auth_JWT_Key_File", "/k" },
      { "GoogleCredentialsFile", "/g" }, { "SSLTrustStore", "/t" }, { "SSLKeyStore", "/k" }, { "ssl", "0" },
      { "AllowSelfSignedCerts", "1" }, { "OAuth2RedirectUrlPort", "8020" } } ) {
      assertThrows( SQLException.class, () -> d.connect( URL, props( kv[ 0 ], kv[ 1 ] ) ), kv[ 0 ] );
      assertThrows( SQLException.class, () -> d.connect( URL + ";" + kv[ 0 ] + "=" + kv[ 1 ], new Properties() ),
        kv[ 0 ] + " in the URL" );
    }
    assertTrue( calls.isEmpty() );
  }

  @Test
  void theHostIsAHostName() {
    HelixDatabricksDriver d = driver();
    for ( String url : new String[] { "jdbc:databricks://user@evil/", "jdbc:databricks://a b/x",
      "jdbc:databricks://h/a/b" } ) {
      assertThrows( SQLException.class, () -> d.connect( url, new Properties() ), url );
    }
    assertFalse( d.acceptsURL( "jdbc:spark://x" ) );
  }

  @Test
  void aWrongTokenIsASignInFailureNotANetworkOne() {
    // CWBA-1041: the driver reports HTTP 403 Invalid access token as a connection error (08000)
    SQLException fromDriver = new SQLException( "Communication link failure. Failed to connect to server.",
      "CONNECTION_ERROR", new SQLException( "HTTP 403 Forbidden: Invalid access token", "08000" ) );
    Driver failing = (Driver) Proxy.newProxyInstance( getClass().getClassLoader(), new Class<?>[] { Driver.class },
      ( p, m, a ) -> {
        if ( m.getName().equals( "connect" ) ) {
          throw fromDriver;
        }
        return 3;
      } );
    SQLException e = assertThrows( SQLException.class, () -> new HelixDatabricksDriver( failing ).connect( URL,
      props( "user", "token", "password", "dapi-wrong" ) ) );
    assertEquals( "28000", e.getSQLState() );
    assertEquals( fromDriver, e.getCause() );
    org.junit.jupiter.api.Assertions.assertFalse( e.getMessage().contains( "dapi-wrong" ) );
  }

  @Test
  void aNetworkFailureStaysOne() {
    SQLException fromDriver = new SQLException( "Connection refused", "08001",
      new java.net.ConnectException( "Connection refused" ) );
    Driver failing = (Driver) Proxy.newProxyInstance( getClass().getClassLoader(), new Class<?>[] { Driver.class },
      ( p, m, a ) -> {
        if ( m.getName().equals( "connect" ) ) {
          throw fromDriver;
        }
        return 3;
      } );
    SQLException e = assertThrows( SQLException.class, () -> new HelixDatabricksDriver( failing ).connect( URL,
      props( "user", "token", "password", "dapi-x" ) ) );
    assertEquals( "08001", e.getSQLState() );
  }
}
