package com.crosswalkdata.helix.connectors.opensearch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLDataException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;

class AdaptedTest {

  @Test
  void readsOpenSearchDateTextAsUtc() throws Exception {
    assertEquals( LocalDateTime.of( 2026, 12, 22, 10, 15, 30, 123_000_000 ),
      Adapted.time( "2026-12-22 10:15:30.123", LocalDateTime.class ) );
    assertEquals( OffsetDateTime.of( 2026, 12, 22, 10, 15, 30, 0, ZoneOffset.UTC ),
      Adapted.time( "2026-12-22 10:15:30", OffsetDateTime.class ) );
    assertEquals( LocalDate.of( 2026, 12, 22 ), Adapted.time( "2026-12-22 00:00:00", LocalDate.class ) );
    assertEquals( LocalDate.of( 2026, 12, 22 ), Adapted.time( "2026-12-22", LocalDate.class ) );
    assertEquals( LocalTime.of( 10, 15, 30 ), Adapted.time( "10:15:30", LocalTime.class ) );
    assertEquals( LocalTime.of( 10, 15, 30 ), Adapted.time( "2026-12-22 10:15:30", LocalTime.class ) );
    assertNull( Adapted.time( null, LocalDateTime.class ) );
    assertThrows( SQLDataException.class, () -> Adapted.time( "soon", LocalDateTime.class ) );
  }

  private static Connection fake( List<String> values ) {
    int[] at = { -1 };
    ResultSet rs = (ResultSet) Proxy.newProxyInstance( AdaptedTest.class.getClassLoader(),
      new Class<?>[] { ResultSet.class }, ( p, m, a ) -> switch ( m.getName() ) {
        case "next" -> ++at[ 0 ] < values.size();
        case "getString" -> values.get( at[ 0 ] );
        case "getObject" -> throw new NullPointerException( "the driver's own conversion" );
        default -> null;
      } );
    PreparedStatement ps = (PreparedStatement) Proxy.newProxyInstance( AdaptedTest.class.getClassLoader(),
      new Class<?>[] { PreparedStatement.class }, ( p, m, a ) -> m.getName().equals( "executeQuery" ) ? rs : null );
    return (Connection) Proxy.newProxyInstance( AdaptedTest.class.getClassLoader(),
      new Class<?>[] { Connection.class }, ( p, m, a ) -> m.getName().equals( "prepareStatement" ) ? ps : null );
  }

  @Test
  void timeColumnsAndMissingValuesReadThroughTheAdapter() throws Exception {
    Connection c = Adapted.wrap( fake( java.util.Arrays.asList( "2026-12-22 10:15:30", null ) ) );
    try ( PreparedStatement ps = c.prepareStatement( "SELECT ts FROM t" ); ResultSet rs = ps.executeQuery() ) {
      assertTrue( rs.next() );
      assertEquals( LocalDateTime.of( 2026, 12, 22, 10, 15, 30 ), rs.getObject( 1, LocalDateTime.class ) );
      assertTrue( rs.next() );
      assertNull( rs.getObject( 1, LocalDateTime.class ) );
      assertFalse( rs.next() );
      assertEquals( c, ps.getConnection() );
    }
  }

  @Test
  void maxRowsStopsTheResultSet() throws Exception {
    Connection c = Adapted.wrap( fake( List.of( "a", "b", "c" ) ) );
    try ( PreparedStatement ps = c.prepareStatement( "SELECT x FROM t" ) ) {
      ps.setMaxRows( 2 );
      assertEquals( 2, ps.getMaxRows() );
      ResultSet rs = ps.executeQuery();
      assertTrue( rs.next() );
      assertTrue( rs.next() );
      assertFalse( rs.next() );
      assertThrows( java.sql.SQLException.class, () -> ps.setMaxRows( -1 ) );
    }
  }

  @Test
  void autocommitIsOnlyRemembered() throws Exception {
    Connection c = Adapted.wrap( fake( List.of() ) );
    assertTrue( c.getAutoCommit() );
    c.setAutoCommit( false );
    assertFalse( c.getAutoCommit() );
    c.commit();
    c.rollback();
    assertThrows( java.sql.SQLFeatureNotSupportedException.class, () -> c.setSavepoint() );
  }

  @Test
  void numbersReadAsDecimals() throws Exception {
    assertEquals( new java.math.BigDecimal( "0.25" ), Adapted.decimal( "0.25", null ) );
    assertEquals( new java.math.BigDecimal( "1" ), Adapted.decimal( "1", null ) );
    assertEquals( new java.math.BigDecimal( "0.3" ), Adapted.decimal( "0.25", 1 ) );
    assertNull( Adapted.decimal( null, null ) );
    assertThrows( SQLDataException.class, () -> Adapted.decimal( "NaN", null ) );
    Connection c = Adapted.wrap( fake( java.util.Arrays.asList( "12345678901234567890", null ) ) );
    ResultSet rs = c.prepareStatement( "SELECT n FROM t" ).executeQuery();
    rs.next();
    assertEquals( new java.math.BigDecimal( "12345678901234567890" ), rs.getBigDecimal( 1 ) );
    rs.next();
    assertNull( rs.getBigDecimal( 1 ) );
  }
}
