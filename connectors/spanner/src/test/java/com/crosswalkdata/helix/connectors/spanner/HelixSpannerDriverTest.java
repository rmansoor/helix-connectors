package com.crosswalkdata.helix.connectors.spanner;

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

class HelixSpannerDriverTest {

  private static final String URL = "jdbc:cloudspanner://spanner.googleapis.com:443/projects/p1/instances/i1/databases/d1";
  private static final String KEY = "{\"type\":\"service_account\",\"client_email\":\"sa@p1.iam.gserviceaccount.com\"}";
  private final List<Object[]> calls = new ArrayList<>();
  private final List<Boolean> keyFileExisted = new ArrayList<>();

  private HelixSpannerDriver driver() {
    Driver fake = (Driver) Proxy.newProxyInstance( getClass().getClassLoader(), new Class<?>[] { Driver.class },
      ( p, m, a ) -> {
        if ( m.getName().equals( "connect" ) ) {
          calls.add( a );
          String f = ( (Properties) a[ 1 ] ).getProperty( "credentials" );
          keyFileExisted.add( f != null && Files.readString( Path.of( f ) ).equals( KEY ) );
          return null;
        }
        return 1;
      } );
    return new HelixSpannerDriver( fake, false );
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
  void aKeyReachesTheDriverAsAFileThatIsGoneAfterwards() throws Exception {
    driver().connect( URL + ";databaseRole=reader", props( "serviceAccountKey", KEY, "user", "u", "password", "x" ) );
    assertEquals( URL, calls.get( 0 )[ 0 ] );
    Properties p = reached();
    assertTrue( keyFileExisted.get( 0 ), "the driver could read the key while connecting" );
    assertFalse( Files.exists( Path.of( p.getProperty( "credentials" ) ) ), "the key file is deleted" );
    assertEquals( "reader", p.getProperty( "databaseRole" ) );
    assertEquals( "false", p.getProperty( "enableApiTracing" ) );
    assertNull( p.getProperty( "serviceAccountKey" ) );
    assertNull( p.getProperty( "user" ) );
    assertNull( p.getProperty( "password" ) );
  }

  @Test
  void aTokenIsPassedOn() throws SQLException {
    driver().connect( URL, props( "oauthToken", "ya29.x" ) );
    assertEquals( "ya29.x", reached().getProperty( "oauthToken" ) );
    assertNull( reached().getProperty( "credentials" ) );
  }

  @Test
  void noSignInMeansTheServersOwnIdentityAndIsRefused() {
    HelixSpannerDriver d = driver();
    assertThrows( SQLException.class, () -> d.connect( URL, new Properties() ) );
    assertThrows( SQLException.class, () -> d.connect( URL, props( "serviceAccountKey",
      "{\"type\":\"external_account\",\"credential_source\":{\"executable\":{\"command\":\"/bin/x\"}}}" ) ) );
    assertThrows( SQLException.class, () -> d.connect( URL, props( "serviceAccountKey", "/etc/key.json" ) ) );
    assertTrue( calls.isEmpty() );
  }

  @Test
  void credentialFilesProvidersAndEmulatorSettingsAreRefused() {
    HelixSpannerDriver d = driver();
    for ( String[] kv : new String[][] { { "credentials", "/k.json" }, { "encodedCredentials", "e30=" },
      { "credentialsProvider", "x.Y" }, { "channelProvider", "x.Y" }, { "grpc_interceptor_provider", "x.Y" },
      { "autoConfigEmulator", "true" }, { "endpoint", "h:1" }, { "clientCertificate", "/c" },
      { "username", "u" }, { "isExperimentalHost", "true" } } ) {
      assertThrows( SQLException.class, () -> d.connect( URL, props( "oauthToken", "t", kv[ 0 ], kv[ 1 ] ) ), kv[ 0 ] );
      assertThrows( SQLException.class, () -> d.connect( URL + ";" + kv[ 0 ] + "=" + kv[ 1 ],
        props( "oauthToken", "t" ) ), kv[ 0 ] + " in the URL" );
    }
    assertTrue( calls.isEmpty() );
  }

  @Test
  void plainTextOnlyToLoopbackAndTheEmulatorNeedsNoSignIn() throws SQLException {
    HelixSpannerDriver d = driver();
    d.connect( "jdbc:cloudspanner://127.0.0.1:9010/projects/p/instances/i/databases/d", props( "tls", "false" ) );
    assertEquals( "true", reached().getProperty( "usePlainText" ) );
    assertThrows( SQLException.class, () -> d.connect( URL, props( "oauthToken", "t", "tls", "false" ) ) );
    assertThrows( SQLException.class, () -> d.connect( URL, props( "oauthToken", "t", "usePlainText", "true" ) ) );
  }

  @Test
  void aClosedPortFailsAtOnce() throws Exception {
    int closed;
    try ( java.net.ServerSocket s = new java.net.ServerSocket( 0 ) ) {
      closed = s.getLocalPort();
    }
    int port = closed;
    long t0 = System.nanoTime();
    SQLException e = assertThrows( SQLException.class, () -> HelixSpannerDriver.reachable( "127.0.0.1", port, 5 ) );
    assertEquals( "08001", e.getSQLState() );
    assertTrue( System.nanoTime() - t0 < 5_000_000_000L );
    assertThrows( SQLException.class, () -> HelixSpannerDriver.seconds( props( "timeout", "0" ) ) );
    assertEquals( 15, HelixSpannerDriver.seconds( new Properties() ) );
  }

  @Test
  void theUrlIsChecked() {
    HelixSpannerDriver d = driver();
    for ( String url : new String[] { "jdbc:cloudspanner:/projects/p/instances/i/databases/d",
      "jdbc:cloudspanner://user@h:443/projects/p/instances/i/databases/d",
      "jdbc:cloudspanner://h:443/projects/p/instances/i/databases/d/x" } ) {
      assertThrows( SQLException.class, () -> d.connect( url, props( "oauthToken", "t" ) ), url );
    }
    assertFalse( d.acceptsURL( "jdbc:bigquery://x" ) );
  }
}
