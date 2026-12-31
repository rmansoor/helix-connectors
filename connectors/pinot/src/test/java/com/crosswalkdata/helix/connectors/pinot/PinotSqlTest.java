package com.crosswalkdata.helix.connectors.pinot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.pentaho.helix.connector.spi.ConnectorException;
import org.pentaho.helix.connector.spi.Filter;

class PinotSqlTest {

  @Test
  void buildsASelectWithFiltersAndALimit() {
    String sql = PinotSql.select( "kit_types", List.of( "id", "name" ), List.of( Filter.eq( "id", 3L ),
      Filter.of( "name", Filter.Op.IN, "a", "b'c" ), Filter.of( "ratio", Filter.Op.IS_NULL ) ), 10 );
    assertEquals( "SELECT \"id\", \"name\" FROM \"kit_types\" WHERE \"id\" = 3 AND \"name\" IN ('a', 'b''c') AND "
      + "\"ratio\" IS NULL LIMIT 10", sql );
  }

  @Test
  void writesTimesAsUtcMillisAndNumbersAsPlainDigits() {
    assertEquals( "1797934530000", PinotSql.literal( LocalDateTime.of( 2026, 12, 22, 10, 15, 30 ) ) );
    assertEquals( "1797984000000", PinotSql.literal( LocalDate.of( 2026, 12, 23 ) ) );
    assertEquals( "0.00000123", PinotSql.literal( 1.23e-6 ) );
    assertEquals( "12300000000", PinotSql.literal( 1.23e10 ) );
    assertEquals( "12.50", PinotSql.literal( new BigDecimal( "12.50" ) ) );
    assertEquals( "'0aff'", PinotSql.literal( new byte[] { 10, (byte) 255 } ) );
  }

  @Test
  void refusesNamesItCantQuoteSafely() {
    for ( String bad : new String[] { "", "a\"b", "\"", "x\" OR 1=1 --", "a\nb", "a\rb", "a\u0000b", "a\u007fb",
      "a\u2028b", "a\u202eb", "a\u200bb", "\ud800", "x\udc00", "a".repeat( PinotSql.MAX_NAME + 1 ) } ) {
      assertThrows( ConnectorException.class, () -> PinotSql.identifier( bad ), bad );
    }
    assertEquals( "\"Zoë – 東京 \uD83D\uDE00\"", PinotSql.identifier( "Zoë – 東京 \uD83D\uDE00" ) );
  }

  @Test
  void refusesValuesThatArentRealNumbersOrKnownTypes() {
    for ( Object bad : new Object[] { Double.NaN, Double.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, "a\u0000b",
      new Object(), List.of( 1 ), null, new StringBuilder( "1" ) } ) {
      assertThrows( ConnectorException.class, () -> PinotSql.literal( bad ), String.valueOf( bad ) );
    }
    // the SPI's Filter itself refuses an IN without values and an EQ with null
    assertThrows( IllegalArgumentException.class, () -> new Filter( "x", Filter.Op.IN, List.of() ) );
    assertThrows( ConnectorException.class, () -> PinotSql.select( "t", List.of( "a" ), List.of(), 0 ) );
    assertThrows( ConnectorException.class, () -> PinotSql.select( "t", List.of(), List.of(), 1 ) );
  }

  /** Hostile strings: quotes, comments, separators, controls, escapes and Unicode lookalikes, mixed at random. */
  private static String hostile( Random r ) {
    String[] parts = { "\"", "'", "''", "\\", "--", "/*", "*/", ";", " OR 1=1", "\n", "\r", "\t", "\u0000", "\u2028",
      "\u202e", "\u200b", "\uff02", "\u02bc", "%", "_", "`", "$", "{", "}", "SELECT", "x", "東京", "\ud83d\ude00",
      "\ud800", " ", "LIMIT 1" };
    StringBuilder b = new StringBuilder();
    int n = 1 + r.nextInt( 8 );
    for ( int i = 0; i < n; i++ ) {
      b.append( parts[ r.nextInt( parts.length ) ] );
    }
    return b.toString();
  }

  /** Reads a single-quoted literal back, failing if a lone quote would end it early. */
  private static String unquote( String literal ) {
    assertTrue( literal.startsWith( "'" ) && literal.endsWith( "'" ) && literal.length() >= 2, literal );
    String inner = literal.substring( 1, literal.length() - 1 );
    StringBuilder out = new StringBuilder();
    for ( int i = 0; i < inner.length(); i++ ) {
      char c = inner.charAt( i );
      if ( c == '\'' ) {
        if ( i + 1 >= inner.length() || inner.charAt( i + 1 ) != '\'' ) {
          fail( "a lone quote inside " + literal );
        }
        i++;
      }
      out.append( c );
    }
    return out.toString();
  }

  @Test
  void fuzzNamesAreQuotedWholeOrRefused() {
    Random r = new Random( 20261225 );
    int quoted = 0;
    for ( int i = 0; i < 20_000; i++ ) {
      String s = hostile( r );
      String q;
      try {
        q = PinotSql.identifier( s );
      } catch ( ConnectorException refused ) {
        continue;
      }
      quoted++;
      assertEquals( "\"" + s + "\"", q );
      assertEquals( 2, q.chars().filter( c -> c == '"' ).count(), q );
      assertTrue( q.chars().noneMatch( c -> c < 0x20 || c == 0x2028 || c == 0x202e || c == 0x200b ), q );
    }
    assertTrue( quoted > 100, "the fuzz should also make names that are allowed" );
  }

  @Test
  void fuzzStringValuesStayOneLiteral() {
    Random r = new Random( 7 );
    for ( int i = 0; i < 20_000; i++ ) {
      String s = hostile( r );
      String lit;
      try {
        lit = PinotSql.literal( s );
      } catch ( ConnectorException refused ) {
        assertTrue( s.indexOf( '\0' ) >= 0, "only a NUL is refused: " + s );
        continue;
      }
      assertEquals( s, unquote( lit ) );
    }
  }

  @Test
  void fuzzNumbersArePlainDigits() {
    Random r = new Random( 42 );
    for ( int i = 0; i < 20_000; i++ ) {
      Object n = switch ( r.nextInt( 4 ) ) {
        case 0 -> r.nextLong();
        case 1 -> Double.longBitsToDouble( r.nextLong() );
        case 2 -> new BigDecimal( r.nextGaussian() * Math.pow( 10, r.nextInt( 40 ) - 20 ) );
        default -> r.nextFloat() * ( r.nextBoolean() ? -1e30f : 1e-30f );
      };
      String lit;
      try {
        lit = PinotSql.literal( n );
      } catch ( ConnectorException refused ) {
        assertTrue( n instanceof Double d && ( d.isNaN() || d.isInfinite() ), "refused " + n );
        continue;
      }
      assertTrue( lit.matches( "-?\\d+(\\.\\d+)?" ), lit );
    }
  }

  @Test
  void fuzzWholeQueriesKeepTheirShape() {
    Random r = new Random( 99 );
    for ( int i = 0; i < 5_000; i++ ) {
      String table = hostile( r );
      List<String> cols = List.of( hostile( r ), "id" );
      List<Filter> filters = new ArrayList<>();
      filters.add( Filter.eq( "id", hostile( r ) ) );
      String sql;
      try {
        sql = PinotSql.select( table, cols, filters, 1 + r.nextInt( 1000 ) );
      } catch ( ConnectorException refused ) {
        continue;
      }
      // the table and column names and the value come back whole: nothing ends a quote early
      assertTrue( sql.startsWith( "SELECT \"" + cols.get( 0 ) + "\", \"id\" FROM \"" + table + "\" WHERE \"id\" = '" ),
        sql );
      assertTrue( sql.matches( "(?s).* LIMIT \\d+" ), sql );
      String value = sql.substring( sql.indexOf( "WHERE \"id\" = " ) + 13, sql.lastIndexOf( " LIMIT " ) );
      assertEquals( filters.get( 0 ).values().get( 0 ), unquote( value ) );
    }
  }
}
