package com.crosswalkdata.helix.connectors.pinot;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.StringJoiner;
import org.pentaho.helix.connector.spi.ConnectorException;
import org.pentaho.helix.connector.spi.ConnectorException.Reason;
import org.pentaho.helix.connector.spi.Filter;

/**
 * Builds the SQL a read sends to a Pinot broker, from a table, its columns, filters and a row limit. Nothing a caller
 * gives is pasted into the SQL as it is:
 * <ul>
 *   <li>a table or column name is quoted with double quotes, and refused (never escaped) when it holds a double quote, a
 *   control character (including line and paragraph separators and invisible format characters, such as a
 *   right-to-left override), an unassigned or broken character, or nothing, or is longer than {@value #MAX_NAME}
 *   characters;</li>
 *   <li>a number must be a finite number of a Java number type, and is written as plain digits;</li>
 *   <li>a string is single-quoted with its quotes doubled, and refused when it holds a NUL;</li>
 *   <li>a timestamp or date is written as milliseconds since 1970 in UTC (how Pinot keeps a TIMESTAMP), bytes as a hex
 *   string literal, and a boolean as {@code true} or {@code false};</li>
 *   <li>any other value is refused.</li>
 * </ul>
 * Every query has a LIMIT: Pinot gives only 10 rows without one.
 */
final class PinotSql {

  static final int MAX_NAME = 256;

  private PinotSql() {
  }

  /** {@code name} as a quoted identifier; refused when it can't be one safely. */
  static String identifier( String name ) {
    if ( name == null || name.isEmpty() || name.length() > MAX_NAME ) {
      throw new ConnectorException( Reason.CONFIG, "Pinot: a table or column name must be 1 to " + MAX_NAME
        + " characters" );
    }
    for ( int i = 0; i < name.length(); i++ ) {
      char c = name.charAt( i );
      int type = Character.getType( c );
      if ( c == '"' || type == Character.CONTROL || type == Character.FORMAT || type == Character.LINE_SEPARATOR
        || type == Character.PARAGRAPH_SEPARATOR || type == Character.UNASSIGNED && !Character.isSurrogate( c )
        || Character.isSurrogate( c ) && !validSurrogate( name, i ) ) {
        throw new ConnectorException( Reason.CONFIG, "Pinot: a table or column name can't contain a double quote or "
          + "a control character" );
      }
    }
    return "\"" + name + "\"";
  }

  private static boolean validSurrogate( String s, int i ) {
    char c = s.charAt( i );
    if ( Character.isHighSurrogate( c ) ) {
      return i + 1 < s.length() && Character.isLowSurrogate( s.charAt( i + 1 ) );
    }
    return i > 0 && Character.isHighSurrogate( s.charAt( i - 1 ) );
  }

  /** {@code value} as a SQL literal; refused for anything but the types listed on this class. */
  static String literal( Object value ) {
    if ( value instanceof Long || value instanceof Integer || value instanceof Short || value instanceof Byte ) {
      return value.toString();
    }
    if ( value instanceof Double || value instanceof Float ) {
      double d = ( (Number) value ).doubleValue();
      if ( Double.isNaN( d ) || Double.isInfinite( d ) ) {
        throw new ConnectorException( Reason.DATA, "Pinot: a number must be finite" );
      }
      return new BigDecimal( Double.toString( d ) ).toPlainString();
    }
    if ( value instanceof BigDecimal b ) {
      return b.toPlainString();
    }
    if ( value instanceof Boolean b ) {
      return b ? "true" : "false";
    }
    if ( value instanceof String s ) {
      if ( s.indexOf( '\0' ) >= 0 ) {
        throw new ConnectorException( Reason.DATA, "Pinot: a text value can't contain a NUL character" );
      }
      return "'" + s.replace( "'", "''" ) + "'";
    }
    if ( value instanceof LocalDateTime t ) {
      return Long.toString( t.toInstant( ZoneOffset.UTC ).toEpochMilli() );
    }
    if ( value instanceof OffsetDateTime t ) {
      return Long.toString( t.toInstant().toEpochMilli() );
    }
    if ( value instanceof Instant t ) {
      return Long.toString( t.toEpochMilli() );
    }
    if ( value instanceof LocalDate d ) {
      return Long.toString( d.atStartOfDay( ZoneOffset.UTC ).toInstant().toEpochMilli() );
    }
    if ( value instanceof byte[] b ) {
      return "'" + HexFormat.of().formatHex( b ) + "'";
    }
    throw new ConnectorException( Reason.DATA, "Pinot: a filter value of type "
      + ( value == null ? "null" : value.getClass().getSimpleName() ) + " can't be used" );
  }

  /** A filter as a SQL condition. */
  static String condition( Filter f ) {
    String column = identifier( f.column() );
    return switch ( f.op() ) {
      case IS_NULL -> column + " IS NULL";
      case IS_NOT_NULL -> column + " IS NOT NULL";
      case IN -> {
        if ( f.values().isEmpty() ) {
          yield "1 = 0";
        }
        StringJoiner in = new StringJoiner( ", ", column + " IN (", ")" );
        for ( Object v : f.values() ) {
          in.add( literal( v ) );
        }
        yield in.toString();
      }
      default -> {
        if ( f.values().size() != 1 || f.values().get( 0 ) == null ) {
          throw new ConnectorException( Reason.DATA, "Pinot: " + f.op() + " needs one value" );
        }
        String op = switch ( f.op() ) {
          case EQ -> " = ";
          case NE -> " <> ";
          case LT -> " < ";
          case LE -> " <= ";
          case GT -> " > ";
          default -> " >= ";
        };
        yield column + op + literal( f.values().get( 0 ) );
      }
    };
  }

  /** {@code SELECT columns FROM table [WHERE filters] LIMIT limit}; {@code limit} must be from 1 to Integer.MAX_VALUE. */
  static String select( String table, List<String> columns, List<Filter> filters, long limit ) {
    if ( columns.isEmpty() ) {
      throw new ConnectorException( Reason.CONFIG, "Pinot: a read needs at least one column" );
    }
    if ( limit < 1 || limit > Integer.MAX_VALUE ) {
      throw new ConnectorException( Reason.CONFIG, "Pinot: the row limit must be from 1 to " + Integer.MAX_VALUE );
    }
    StringJoiner cols = new StringJoiner( ", " );
    for ( String c : columns ) {
      cols.add( identifier( c ) );
    }
    StringBuilder sql = new StringBuilder( "SELECT " ).append( cols ).append( " FROM " ).append( identifier( table ) );
    if ( !filters.isEmpty() ) {
      StringJoiner where = new StringJoiner( " AND " );
      for ( Filter f : filters ) {
        where.add( condition( f ) );
      }
      sql.append( " WHERE " ).append( where );
    }
    return sql.append( " LIMIT " ).append( limit ).toString();
  }
}
