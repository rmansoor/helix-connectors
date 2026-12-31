package com.crosswalkdata.helix.connectors.druid;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.SQLException;
import java.util.Properties;
import org.junit.jupiter.api.Test;

class HelixDruidDriverTest {

  private static Properties props( String... kv ) {
    Properties p = new Properties();
    for ( int i = 0; i < kv.length; i += 2 ) {
      p.setProperty( kv[ i ], kv[ i + 1 ] );
    }
    return p;
  }

  @Test
  void buildsAvaticasUrlOverHttpsWithBasicSignIn() throws Exception {
    HelixDruidDriver.Prepared p = HelixDruidDriver.prepare( "jdbc:druid://druid.example.com:9088",
      props( "user", "ana", "password", "s3cret", "timeZone", "UTC" ) );
    assertEquals( "jdbc:avatica:remote:url=https://druid.example.com:9088/druid/v2/sql/avatica/", p.url() );
    assertEquals( "BASIC", p.props().getProperty( "authentication" ) );
    assertEquals( "ana", p.props().getProperty( "avatica_user" ) );
    assertEquals( "s3cret", p.props().getProperty( "avatica_password" ) );
    assertEquals( "UTC", p.props().getProperty( "timeZone" ) );
    assertEquals( "json", p.props().getProperty( "serialization" ) );
    assertEquals( "15000", p.props().getProperty( "http_connection_timeout" ) );
    assertFalse( p.props().containsKey( "user" ) );
    assertFalse( p.props().containsKey( "password" ) );
  }

  @Test
  void noSignInSendsNoAuthentication() throws Exception {
    HelixDruidDriver.Prepared p = HelixDruidDriver.prepare( "jdbc:druid://127.0.0.1:8888", props( "tls", "false" ) );
    assertEquals( "jdbc:avatica:remote:url=http://127.0.0.1:8888/druid/v2/sql/avatica/", p.url() );
    assertFalse( p.props().containsKey( "authentication" ) );
  }

  @Test
  void aHostCantCarryAvaticaSettings() {
    // after a ";" Avatica reads settings, some of which load classes or files
    for ( String url : new String[] { "jdbc:druid://h:8888;httpclient_impl=x.Evil", "jdbc:druid://h;x=y:8888",
      "jdbc:druid://h:8888/other", "jdbc:druid://user@h:8888", "jdbc:druid://h", "jdbc:druid://h:99999" } ) {
      assertThrows( SQLException.class, () -> HelixDruidDriver.prepare( url, new Properties() ), url );
    }
  }

  @Test
  void onlyKnownSettingsReachAvatica() {
    for ( String k : new String[] { "httpclient_impl", "httpclient_factory", "token_provider_class", "truststore",
      "keystore", "keytab", "lb_urls", "url", "factory" } ) {
      SQLException e = assertThrows( SQLException.class, () -> HelixDruidDriver.prepare( "jdbc:druid://h:8888",
        props( k, "x" ) ), k );
      assertTrue( e.getMessage().contains( "can't be used from Helix" ), e.getMessage() );
    }
    assertThrows( SQLException.class, () -> HelixDruidDriver.prepare( "jdbc:druid://h:8888",
      props( "timeZone", "UTC;httpclient_impl=x" ) ) );
  }

  @Test
  void aPasswordTravelsOnlyOverTlsExceptToThisComputer() throws Exception {
    assertThrows( SQLException.class, () -> HelixDruidDriver.prepare( "jdbc:druid://druid.example.com:8888",
      props( "tls", "false", "user", "ana", "password", "s3cret" ) ) );
    HelixDruidDriver.prepare( "jdbc:druid://localhost:8888", props( "tls", "false", "user", "ana", "password", "x" ) );
  }

  @Test
  void aPathIsChecked() throws Exception {
    assertEquals( "jdbc:avatica:remote:url=https://h:8888/sql/avatica/", HelixDruidDriver.prepare(
      "jdbc:druid://h:8888", props( "path", "sql/avatica" ) ).url() );
    assertThrows( SQLException.class, () -> HelixDruidDriver.prepare( "jdbc:druid://h:8888",
      props( "path", "/x;httpclient_impl=y" ) ) );
  }

  @Test
  void aSilentHostTimesOut() throws Exception {
    try ( java.net.ServerSocket silent = new java.net.ServerSocket( 0, 5, java.net.InetAddress.getLoopbackAddress() ) ) {
      long t = System.nanoTime();
      assertThrows( java.sql.SQLTimeoutException.class, () -> HelixDruidDriver.reachable( "127.0.0.1",
        silent.getLocalPort(), false ) );
      assertTrue( System.nanoTime() - t < 20_000_000_000L );
    }
  }
}
