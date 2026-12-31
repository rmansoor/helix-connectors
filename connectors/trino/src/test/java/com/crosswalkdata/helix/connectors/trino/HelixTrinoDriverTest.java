package com.crosswalkdata.helix.connectors.trino;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Driver;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import org.junit.jupiter.api.Test;

class HelixTrinoDriverTest {

  private static final String PEM = "-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----\n";

  /** What reached Trino's driver, and the CA file's content and mode while it connected. */
  private final List<Object[]> calls = new ArrayList<>();
  private final List<String> seen = new ArrayList<>();
  private final List<String> onConnection = new ArrayList<>();

  private HelixTrinoDriver driver() {
    Driver fake = (Driver) Proxy.newProxyInstance( getClass().getClassLoader(), new Class<?>[] { Driver.class },
      ( p, m, a ) -> {
        if ( m.getName().equals( "connect" ) ) {
          calls.add( a );
          String path = ( (Properties) a[ 1 ] ).getProperty( "SSLTrustStorePath" );
          if ( path != null ) {
            seen.add( Files.readString( Path.of( path ) ) );
            seen.add( java.nio.file.attribute.PosixFilePermissions.toString(
              Files.getPosixFilePermissions( Path.of( path ) ) ) );
          }
          return Proxy.newProxyInstance( getClass().getClassLoader(), new Class<?>[] { java.sql.Connection.class },
            ( cp, cm, ca ) -> {
              onConnection.add( cm.getName() + ( ca == null ? "" : java.util.Arrays.toString( ca ) ) );
              if ( cm.getReturnType() == java.sql.Statement.class ) {
                return Proxy.newProxyInstance( getClass().getClassLoader(), new Class<?>[] { java.sql.Statement.class },
                  ( sp, sm, sa ) -> sm.getReturnType() == boolean.class ? Boolean.FALSE : null );
              }
              return cm.getReturnType() == boolean.class ? Boolean.FALSE : null;
            } );
        }
        return 4;
      } );
    return new HelixTrinoDriver( fake );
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
  void urlParametersBecomeProperties() throws SQLException {
    driver().connect( "jdbc:trino://trino.example.com:8443/hive/sales?SSL=true&source=x%20y", props( "user", "u" ) );
    assertEquals( "jdbc:trino://trino.example.com:8443/hive/sales", calls.get( 0 )[ 0 ] );
    assertEquals( "true", reached().getProperty( "SSL" ) );
    assertEquals( "x y", reached().getProperty( "source" ) );
    assertEquals( "true", reached().getProperty( "disallowLocalRedirect" ) );
    assertNull( reached().getProperty( "SSLTrustStorePath" ) );
  }

  @Test
  void localRedirectsStayOff() throws SQLException {
    driver().connect( "jdbc:trino://t:8443/hive?DisallowLocalRedirect=false", props( "disallowLocalRedirect", "false" ) );
    assertEquals( "true", reached().getProperty( "disallowLocalRedirect" ) );
    assertNull( reached().getProperty( "DisallowLocalRedirect" ) );
  }

  @Test
  void theCaCertificateIsAnOwnerOnlyFileOnlyWhileConnecting() throws SQLException {
    driver().connect( "jdbc:trino://t:8443/hive", props( "CACERTIFICATE", PEM ) );
    Properties p = reached();
    assertNull( p.getProperty( "caCertificate" ) );
    assertNull( p.getProperty( "CACERTIFICATE" ) );
    assertEquals( "FULL", p.getProperty( "SSLVerification" ) );
    assertEquals( List.of( PEM, "rw-------" ), seen );
    assertFalse( Files.exists( Path.of( p.getProperty( "SSLTrustStorePath" ) ) ) );
    assertThrows( SQLException.class, () -> driver().connect( "jdbc:trino://t:8443/hive",
      props( "caCertificate", "/etc/passwd" ) ) );
  }

  @Test
  void localFilesClassesAndBrowserSignInAreRefused() {
    HelixTrinoDriver d = driver();
    for ( String k : new String[] { "SSLTrustStorePath", "ssltruststorepath", "SSLKeyStorePath", "KerberosKeytabPath",
      "KerberosConfigPath", "KerberosCredentialCachePath", "externalAuthentication", "externalAuthenticationTokenCache",
      "dnsResolver", "httpLoggingLevel" } ) {
      assertThrows( SQLException.class, () -> d.connect( "jdbc:trino://t:8443/hive", props( k, "x" ) ), k );
      assertThrows( SQLException.class, () -> d.connect( "jdbc:trino://t:8443/hive?" + k + "=x", new Properties() ),
        k + " in the URL" );
    }
    assertTrue( calls.isEmpty() );
  }

  @Test
  void certificateChecksStayOn() throws SQLException {
    HelixTrinoDriver d = driver();
    assertThrows( SQLException.class, () -> d.connect( "jdbc:trino://t:8443/hive", props( "SSLVerification",
      "NONE" ) ) );
    d.connect( "jdbc:trino://t:8443/hive", props( "SSLVerification", "ca" ) );
    assertEquals( "ca", reached().getProperty( "SSLVerification" ) );
  }

  @Test
  void theUrlIsHostPortCatalogSchema() {
    HelixTrinoDriver d = driver();
    for ( String url : new String[] { "jdbc:trino://user@evil.example/", "jdbc:trino://t/a/b/c",
      "jdbc:trino://a b/", "jdbc:trino:///" } ) {
      assertThrows( SQLException.class, () -> d.connect( url, new Properties() ), url );
    }
    assertFalse( d.acceptsURL( "jdbc:postgresql://x/y" ) );
  }

  @Test
  void aSilentCoordinatorFailsWithinTheTimeout() throws SQLException {
    driver().connect( "jdbc:trino://t:8443/hive", props( "timeout", "15s" ) );
    assertEquals( List.of( "setNetworkTimeout[null, 15000]" ), onConnection );
    onConnection.clear();
    driver().connect( "jdbc:trino://t:8443/hive", new Properties() );
    assertEquals( List.of( "setNetworkTimeout[null, 30000]" ), onConnection );
    assertEquals( 500, HelixTrinoDriver.millis( "500ms" ) );
    assertEquals( 120_000, HelixTrinoDriver.millis( "2m" ) );
    assertEquals( 1_500, HelixTrinoDriver.millis( "1.5s" ) );
    assertEquals( -1, HelixTrinoDriver.millis( "soon" ) );
  }

  @Test
  void writesTakeEffectAsTheyRunAndTheMetadataSaysSo() throws SQLException {
    java.sql.Connection c = driver().connect( "jdbc:trino://t:8443/hive", new Properties() );
    onConnection.clear();
    c.setAutoCommit( false );
    assertFalse( c.getAutoCommit() );
    c.commit();
    c.rollback();
    c.setAutoCommit( true );
    assertTrue( c.getAutoCommit() );
    assertEquals( List.of(), onConnection, "Trino itself stays in autocommit" );
  }

  @Test
  void validMeansSignedIn() throws SQLException {
    java.sql.Connection c = driver().connect( "jdbc:trino://t:8443/hive", new Properties() );
    onConnection.clear();
    assertTrue( c.isValid( 5 ) );
    assertEquals( List.of( "isClosed", "createStatement" ), onConnection, "SELECT 1, not Trino's unsigned /v1/info" );
  }
}
