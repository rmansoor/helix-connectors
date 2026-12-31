package com.crosswalkdata.helix.connectors.snowflake;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import org.junit.jupiter.api.Test;

class HelixSnowflakeDriverTest {

  /** What reached Snowflake's driver. */
  private final List<Object[]> calls = new ArrayList<>();

  private HelixSnowflakeDriver driver() {
    Driver fake = (Driver) Proxy.newProxyInstance( getClass().getClassLoader(), new Class<?>[] { Driver.class },
      ( p, m, a ) -> {
        if ( m.getName().equals( "connect" ) ) {
          calls.add( a );
          return null;
        }
        return m.getName().equals( "getMajorVersion" ) || m.getName().equals( "getMinorVersion" ) ? 4 : null;
      } );
    return new HelixSnowflakeDriver( fake );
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
  void putAndGetAreAlwaysOff() throws SQLException {
    HelixSnowflakeDriver d = driver();
    d.connect( "jdbc:snowflake://acme.snowflakecomputing.com:443/?db=SALES&enablePutGet=true", props( "ENABLEPUTGET",
      "true", "user", "u" ) );
    assertEquals( "jdbc:snowflake://acme.snowflakecomputing.com:443/", calls.get( 0 )[ 0 ] );
    Properties p = reached();
    assertEquals( "false", p.getProperty( "enableputget" ) );
    assertNull( p.getProperty( "enablePutGet" ) );
    assertNull( p.getProperty( "ENABLEPUTGET" ) );
    assertEquals( "SALES", p.getProperty( "db" ) );
    assertEquals( "u", p.getProperty( "user" ) );
  }

  @Test
  void onlyPasswordAndKeyPairSignIn() throws SQLException {
    HelixSnowflakeDriver d = driver();
    d.connect( "jdbc:snowflake://acme.snowflakecomputing.com:443/", props( "authenticator", "SNOWFLAKE_JWT" ) );
    for ( String a : new String[] { "externalbrowser", "https://acme.okta.com", "oauth", "OAUTH_AUTHORIZATION_CODE" } ) {
      SQLException e = assertThrows( SQLException.class, () -> d.connect(
        "jdbc:snowflake://acme.snowflakecomputing.com:443/", props( "authenticator", a ) ), a );
      assertTrue( e.getMessage().contains( "password or a key pair" ), e.getMessage() );
    }
    // in the URL too, URL-encoded
    assertThrows( SQLException.class, () -> d.connect(
      "jdbc:snowflake://acme.snowflakecomputing.com:443/?db=x&authenticator=extern%61lbrowser", new Properties() ) );
  }

  @Test
  void localFilesAndCertificateChecksAreRefused() {
    HelixSnowflakeDriver d = driver();
    for ( String k : new String[] { "private_key_file", "PRIVATE_KEY_FILE", "client_config_file", "insecureMode",
      "disableOCSPChecks", "JAVA_LOGGING_CONSOLE_STD_OUT" } ) {
      assertThrows( SQLException.class, () -> d.connect( "jdbc:snowflake://acme.snowflakecomputing.com:443/",
        props( k, "x" ) ), k );
      assertThrows( SQLException.class, () -> d.connect( "jdbc:snowflake://acme.snowflakecomputing.com:443/?" + k
        + "=x", new Properties() ), k + " in the URL" );
    }
    assertTrue( calls.isEmpty() );
  }

  @Test
  void theHostIsAHostName() {
    HelixSnowflakeDriver d = driver();
    for ( String url : new String[] { "jdbc:snowflake://user@evil.example/", "jdbc:snowflake://acme.example/other/",
      "jdbc:snowflake://a b/", "jdbc:snowflake:///" } ) {
      assertThrows( SQLException.class, () -> d.connect( url, new Properties() ), url );
    }
  }

  @Test
  void otherUrlsAreNotOurs() throws SQLException {
    HelixSnowflakeDriver d = driver();
    assertFalse( d.acceptsURL( "jdbc:postgresql://x/y" ) );
    Connection c = d.connect( "jdbc:postgresql://x/y", new Properties() );
    assertNull( c );
    assertTrue( calls.isEmpty() );
  }
}
