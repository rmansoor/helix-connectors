package org.pentaho.helix.connectors.pinot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.SQLException;
import java.util.Properties;
import org.junit.jupiter.api.Test;

class HelixPinotDriverTest {

  private static Properties props( String... kv ) {
    Properties p = new Properties();
    for ( int i = 0; i < kv.length; i += 2 ) {
      p.setProperty( kv[ i ], kv[ i + 1 ] );
    }
    return p;
  }

  @Test
  void passesOnlyItsOwnSettingsAndSetsTheLimits() throws Exception {
    HelixPinotDriver.Prepared p = HelixPinotDriver.prepare( "jdbc:pinot://pinot.example.com:9443",
      props( "user", "ana", "password", "s3cret", "tenant", "analytics", "multistage", "true" ) );
    assertEquals( "jdbc:pinot://pinot.example.com:9443", p.url() );
    assertEquals( "https", p.props().getProperty( "scheme" ) );
    assertEquals( "ana", p.props().getProperty( "user" ) );
    assertEquals( "analytics", p.props().getProperty( "tenant" ) );
    assertEquals( "true", p.props().getProperty( "useMultistageEngine" ) );
    assertEquals( "enableNullHandling=true", p.props().getProperty( "queryOptions" ) );
    assertEquals( "15000", p.props().getProperty( "controllerConnectTimeoutMs" ) );
    assertEquals( "15000", p.props().getProperty( "brokerHandshakeTimeoutMs" ) );
    assertEquals( "3600000", p.props().getProperty( "brokerReadTimeoutMs" ) );
    assertFalse( p.props().containsKey( "multistage" ) );
    assertFalse( p.props().containsKey( "tls" ) );
  }

  @Test
  void aHostCantCarryDriverSettings() {
    for ( String url : new String[] { "jdbc:pinot://h:9000?brokers=evil:8099", "jdbc:pinot://h:9000/x",
      "jdbc:pinot://user@h:9000", "jdbc:pinot://h", "jdbc:pinot://h:0", "jdbc:pinot://h;x=y:9000" } ) {
      assertThrows( SQLException.class, () -> HelixPinotDriver.prepare( url, new Properties() ), url );
    }
  }

  @Test
  void refusesSettingsThatReachOtherServersOrFiles() {
    for ( String k : new String[] { "brokers", "headers.Authorization", "headers.X-Forwarded-For", "scheme",
      "pinot.jdbc.tls.keystore.path", "queryOptions", "appId", "controllerReadTimeoutMs" } ) {
      SQLException e = assertThrows( SQLException.class, () -> HelixPinotDriver.prepare( "jdbc:pinot://h:9000",
        props( k, "x" ) ), k );
      assertTrue( e.getMessage().contains( "can't be used from Helix" ), e.getMessage() );
    }
    assertThrows( SQLException.class, () -> HelixPinotDriver.prepare( "jdbc:pinot://h:9000",
      props( "tenant", "a&brokers=x" ) ) );
  }

  @Test
  void aPasswordTravelsOnlyOverTlsExceptToThisComputer() throws Exception {
    assertThrows( SQLException.class, () -> HelixPinotDriver.prepare( "jdbc:pinot://pinot.example.com:9000",
      props( "tls", "false", "user", "ana", "password", "s3cret" ) ) );
    assertEquals( "http", HelixPinotDriver.prepare( "jdbc:pinot://localhost:9000", props( "tls", "false", "user",
      "ana", "password", "x" ) ).props().getProperty( "scheme" ) );
  }
}
