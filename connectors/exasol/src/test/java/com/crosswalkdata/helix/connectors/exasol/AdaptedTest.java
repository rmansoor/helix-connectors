package com.crosswalkdata.helix.connectors.exasol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.junit.jupiter.api.Test;

class AdaptedTest {

  /** A stand-in for the driver's objects: answers from a map by method name and records the calls. */
  private static <T> T fake( Class<T> type, Map<String, Object> answers, List<String> calls ) {
    return type.cast( Proxy.newProxyInstance( AdaptedTest.class.getClassLoader(), new Class<?>[] { type },
      ( p, m, a ) -> {
        calls.add( m.getName() + ( a == null ? "" : java.util.Arrays.asList( a ).toString() ) );
        if ( m.getName().equals( "wasNull" ) ) {
          return answers.getOrDefault( "wasNull", false );
        }
        Object v = answers.get( m.getName() );
        if ( v == null && m.getReturnType().isPrimitive() ) {
          return m.getReturnType() == boolean.class ? false : m.getReturnType() == long.class ? 0L
            : m.getReturnType() == short.class ? (short) 0 : 0;
        }
        return v;
      } ) );
  }

  @Test
  void readsDatesAndTimestampsAsJavaTime() throws Exception {
    List<String> calls = new ArrayList<>();
    ResultSet rs = fake( ResultSet.class, Map.of( "getDate", Date.valueOf( "2026-12-22" ), "getTimestamp",
      Timestamp.valueOf( "2026-12-22 10:15:30" ) ), calls );
    assertEquals( LocalDate.of( 2026, 12, 22 ), Adapted.read( rs, 1, LocalDate.class ) );
    assertEquals( LocalDateTime.of( 2026, 12, 22, 10, 15, 30 ), Adapted.read( rs, "at_ts", LocalDateTime.class ) );
    assertEquals( OffsetDateTime.of( 2026, 12, 22, 10, 15, 30, 0, ZoneOffset.UTC ),
      Adapted.read( rs, 2, OffsetDateTime.class ) );
    assertNull( Adapted.read( fake( ResultSet.class, Map.of(), calls ), 1, LocalDate.class ) );
  }

  @Test
  void leavesOtherTypesToTheDriver() throws Exception {
    ResultSet rs = fake( ResultSet.class, Map.of(), new ArrayList<>() );
    Object mine = Adapted.read( rs, 1, String.class );
    assertFalse( mine instanceof String );
    assertFalse( Adapted.bind( fake( PreparedStatement.class, Map.of(), new ArrayList<>() ), 1, "text" ) );
  }

  @Test
  void bindsJavaTimeAsSqlTypes() throws Exception {
    List<String> calls = new ArrayList<>();
    PreparedStatement ps = fake( PreparedStatement.class, Map.of(), calls );
    assertTrue( Adapted.bind( ps, 1, LocalDate.of( 2026, 12, 22 ) ) );
    assertTrue( Adapted.bind( ps, 2, LocalDateTime.of( 2026, 12, 22, 10, 15, 30 ) ) );
    assertTrue( Adapted.bind( ps, 3, OffsetDateTime.of( 2026, 12, 22, 15, 45, 30, 0, ZoneOffset.ofHoursMinutes( 5,
      30 ) ) ) );
    assertTrue( Adapted.bind( ps, 4, Instant.parse( "2026-12-22T10:15:30Z" ) ) );
    assertEquals( List.of( "setDate[1, 2026-12-22]", "setTimestamp[2, 2026-12-22 10:15:30.0]",
      "setTimestamp[3, 2026-12-22 10:15:30.0]", "setTimestamp[4, 2026-12-22 10:15:30.0]" ), calls );
  }

  @Test
  void wholeDecimalsUpTo18DigitsAreBigint() {
    assertTrue( Adapted.wholeNumber( Types.DECIMAL, 18, 0 ) );
    assertTrue( Adapted.wholeNumber( Types.DECIMAL, 9, 0 ) );
    assertFalse( Adapted.wholeNumber( Types.DECIMAL, 19, 0 ) );
    assertFalse( Adapted.wholeNumber( Types.DECIMAL, 10, 2 ) );
    assertFalse( Adapted.wholeNumber( Types.DOUBLE, 18, 0 ) );
  }

  @Test
  void connectionWrapsMetadataAndResults() throws Exception {
    List<String> calls = new ArrayList<>();
    ResultSet columns = fake( ResultSet.class, Map.of( "getInt", Types.DECIMAL ), calls );
    ResultSetMetaData rsmd = fake( ResultSetMetaData.class, Map.of( "getColumnType", Types.DECIMAL, "getPrecision",
      18, "getScale", 0 ), calls );
    ResultSet rows = fake( ResultSet.class, Map.of( "getMetaData", rsmd ), calls );
    DatabaseMetaData md = fake( DatabaseMetaData.class, Map.of( "getColumns", columns ), calls );
    PreparedStatement ps = fake( PreparedStatement.class, Map.of( "executeQuery", rows ), calls );
    Connection c = Adapted.wrap( fake( Connection.class, Map.of( "getMetaData", md, "prepareStatement", ps ),
      calls ) );

    ResultSet cols = c.getMetaData().getColumns( null, "KIT", "kit_types", "%" );
    // the fake answers every getInt with DECIMAL (3), so DECIMAL_DIGITS is 3 too: a column with decimals stays DECIMAL
    assertEquals( Types.DECIMAL, cols.getInt( "DATA_TYPE" ) );
    PreparedStatement wrapped = c.prepareStatement( "SELECT 1" );
    assertSame( c, wrapped.getConnection() );
    ResultSet r = wrapped.executeQuery();
    assertEquals( Types.BIGINT, r.getMetaData().getColumnType( 1 ) );
    assertEquals( Long.class.getName(), r.getMetaData().getColumnClassName( 1 ) );
    assertSame( wrapped, r.getStatement() );
    wrapped.setObject( 1, LocalDate.of( 2026, 1, 2 ) );
    assertTrue( calls.contains( "setDate[1, 2026-01-02]" ) );
  }

  @Test
  void refusesSettingsThatReachServerFiles() {
    Properties p = new Properties();
    p.setProperty( "debug", "1" );
    assertThrows( SQLException.class, () -> HelixExasolDriver.check( "jdbc:exa:h:8563", p ) );
    assertThrows( SQLException.class, () -> HelixExasolDriver.check( "jdbc:exa:h:8563;logdir=/tmp", new Properties() ) );
    Properties ok = new Properties();
    ok.setProperty( "schema", "KIT" );
    ok.setProperty( "connecttimeout", "15000" );
    org.junit.jupiter.api.Assertions.assertDoesNotThrow( () -> HelixExasolDriver.check( "jdbc:exa:h:8563", ok ) );
  }

  @Test
  void aTypelessNullTakesTheTypeBoundBefore() throws Exception {
    List<String> calls = new ArrayList<>();
    PreparedStatement ps = fake( PreparedStatement.class, Map.of(), calls );
    Connection c = Adapted.wrap( fake( Connection.class, Map.of( "prepareStatement", ps ), calls ) );
    PreparedStatement w = c.prepareStatement( "INSERT INTO t VALUES (?, ?)" );
    w.setObject( 1, 7L );
    w.setNull( 1, Types.NULL );
    w.setNull( 2, Types.NULL );
    assertTrue( calls.contains( "setNull[1, " + Types.BIGINT + "]" ), calls.toString() );
    assertTrue( calls.contains( "setNull[2, " + Types.VARCHAR + "]" ), calls.toString() );
  }

  @Test
  void aSilentHostTimesOut() throws Exception {
    try ( java.net.ServerSocket silent = new java.net.ServerSocket( 0, 5, java.net.InetAddress.getLoopbackAddress() ) ) {
      Properties p = new Properties();
      p.setProperty( "connecttimeout", "1000" );
      long t = System.nanoTime();
      assertThrows( java.sql.SQLTimeoutException.class, () -> HelixExasolDriver.reachable( "jdbc:exa:127.0.0.1:"
        + silent.getLocalPort(), p ) );
      assertTrue( System.nanoTime() - t < 5_000_000_000L );
    }
  }

  @Test
  void aClosedPortIsUnreachable() throws Exception {
    int port;
    try ( java.net.ServerSocket s = new java.net.ServerSocket( 0, 5, java.net.InetAddress.getLoopbackAddress() ) ) {
      port = s.getLocalPort();
    }
    SQLException e = assertThrows( SQLException.class, () -> HelixExasolDriver.reachable( "jdbc:exa:127.0.0.1:" + port,
      new Properties() ) );
    assertFalse( e instanceof java.sql.SQLTimeoutException );
    assertEquals( "08001", e.getSQLState() );
  }

  @Test
  void rangesAndListsAreLeftToTheDriver() {
    org.junit.jupiter.api.Assertions.assertDoesNotThrow( () -> HelixExasolDriver.reachable(
      "jdbc:exa:192.0.2.1..3:8563", new Properties() ) );
    org.junit.jupiter.api.Assertions.assertDoesNotThrow( () -> HelixExasolDriver.reachable(
      "jdbc:exa:a.example,b.example:8563", new Properties() ) );
  }
}
