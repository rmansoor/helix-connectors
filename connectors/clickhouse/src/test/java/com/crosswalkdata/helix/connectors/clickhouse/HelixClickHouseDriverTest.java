package com.crosswalkdata.helix.connectors.clickhouse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.Properties;
import org.junit.jupiter.api.Test;

class HelixClickHouseDriverTest {

  @Test
  void theJvmsZoneIsUsedUnlessTheConnectionNamesOne() {
    Properties in = new Properties();
    in.setProperty( "user", "u" );
    Properties p = HelixClickHouseDriver.withZone( "jdbc:clickhouse://h:8123/d", in, "America/New_York" );
    assertEquals( "false", p.getProperty( HelixClickHouseDriver.USE_SERVER_ZONE ) );
    assertEquals( "America/New_York", p.getProperty( HelixClickHouseDriver.USE_ZONE ) );
    assertEquals( "America/New_York", p.getProperty( HelixClickHouseDriver.SESSION_ZONE ) );
    assertEquals( "u", p.getProperty( "user" ) );
    assertFalse( in.containsKey( HelixClickHouseDriver.USE_ZONE ), "the caller's properties are not changed" );

    Properties own = new Properties();
    own.setProperty( HelixClickHouseDriver.USE_ZONE, "UTC" );
    assertNull( HelixClickHouseDriver.withZone( "jdbc:clickhouse://h:8123/d", own, "Europe/Paris" )
      .getProperty( HelixClickHouseDriver.SESSION_ZONE ) );
    assertNull( HelixClickHouseDriver.withZone( "jdbc:clickhouse://h:8123/d?use_time_zone=UTC", null, "Europe/Paris" )
      .getProperty( HelixClickHouseDriver.SESSION_ZONE ) );
  }
}
