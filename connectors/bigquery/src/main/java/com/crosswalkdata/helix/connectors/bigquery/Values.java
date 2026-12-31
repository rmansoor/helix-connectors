package com.crosswalkdata.helix.connectors.bigquery;

import com.google.cloud.bigquery.Field;
import com.google.cloud.bigquery.FieldList;
import com.google.cloud.bigquery.FieldValue;
import com.google.cloud.bigquery.QueryParameterValue;
import com.google.cloud.bigquery.StandardSQLTypeName;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.pentaho.helix.connector.spi.Column;
import org.pentaho.helix.connector.spi.ConnectorException;
import org.pentaho.helix.connector.spi.ConnectorException.Reason;
import org.pentaho.helix.connector.spi.Filter;
import org.pentaho.helix.connector.spi.PortableType;

/** BigQuery types to the portable ones and back, and BigQuery's errors to connector reasons. */
final class Values {

  private static final DateTimeFormatter TIMESTAMP = DateTimeFormatter.ofPattern( "uuuu-MM-dd HH:mm:ss.SSSSSSxxx" );
  private static final DateTimeFormatter DATETIME = DateTimeFormatter.ofPattern( "uuuu-MM-dd HH:mm:ss.SSSSSS" );

  private Values() {
  }

  /**
   * The portable column for a BigQuery field. STRUCT and ARRAY values come as JSON; TIME, GEOGRAPHY (as WKT), INTERVAL
   * and RANGE as text. TIMESTAMP is an instant, so it is {@code timestamp-tz} in UTC; DATETIME has no zone.
   */
  static Column column( Field f ) {
    boolean nullable = f.getMode() == null || f.getMode() == Field.Mode.NULLABLE;
    if ( f.getMode() == Field.Mode.REPEATED ) {
      return new Column( f.getName(), PortableType.JSON, 0, 0, true );
    }
    StandardSQLTypeName t = f.getType().getStandardType();
    return switch ( t ) {
      case INT64 -> new Column( f.getName(), PortableType.INTEGER, 0, 0, nullable );
      case NUMERIC -> decimal( f, 38, 9, nullable );
      case BIGNUMERIC -> decimal( f, 76, 38, nullable );
      case FLOAT64 -> new Column( f.getName(), PortableType.DOUBLE, 0, 0, nullable );
      case BOOL -> new Column( f.getName(), PortableType.BOOLEAN, 0, 0, nullable );
      case DATE -> new Column( f.getName(), PortableType.DATE, 0, 0, nullable );
      case DATETIME -> new Column( f.getName(), PortableType.TIMESTAMP, 0, 0, nullable );
      case TIMESTAMP -> new Column( f.getName(), PortableType.TIMESTAMP_TZ, 0, 0, nullable );
      case BYTES -> new Column( f.getName(), PortableType.BINARY, 0, 0, nullable );
      case JSON, STRUCT -> new Column( f.getName(), PortableType.JSON, 0, 0, nullable );
      default -> new Column( f.getName(), PortableType.STRING, 0, 0, nullable );
    };
  }

  private static Column decimal( Field f, int precision, int scale, boolean nullable ) {
    int p = f.getPrecision() == null ? precision : f.getPrecision().intValue();
    int s = f.getScale() == null ? ( f.getPrecision() == null ? scale : 0 ) : f.getScale().intValue();
    return new Column( f.getName(), PortableType.DECIMAL, Math.max( p, s ), s, nullable );
  }

  /** One cell as the column's portable type. */
  static Object read( FieldValue v, Column c, Field f ) {
    if ( v == null || v.isNull() ) {
      return null;
    }
    if ( f.getMode() == Field.Mode.REPEATED || f.getType().getStandardType() == StandardSQLTypeName.STRUCT ) {
      StringBuilder out = new StringBuilder();
      json( v, f, f.getMode() == Field.Mode.REPEATED, out );
      return out.toString();
    }
    return switch ( c.type() ) {
      case INTEGER -> v.getLongValue();
      case DECIMAL -> v.getNumericValue();
      case DOUBLE -> v.getDoubleValue();
      case BOOLEAN -> v.getBooleanValue();
      case DATE -> LocalDate.parse( v.getStringValue() );
      case TIMESTAMP -> LocalDateTime.parse( v.getStringValue().replace( ' ', 'T' ) );
      case TIMESTAMP_TZ -> timestamp( v ).atOffset( ZoneOffset.UTC );
      case BINARY -> v.getBytesValue();
      default -> v.getStringValue();
    };
  }

  static Instant timestamp( FieldValue v ) {
    String s = v.getStringValue();
    if ( s.matches( "^-?\\d+(\\.\\d+)?([eE][-+]?\\d+)?$" ) ) {
      // the REST answer: seconds since the epoch, with microseconds
      long m = new BigDecimal( s ).movePointRight( 6 ).setScale( 0, RoundingMode.HALF_UP ).longValueExact();
      return Instant.ofEpochSecond( Math.floorDiv( m, 1_000_000L ), Math.floorMod( m, 1_000_000L ) * 1000L );
    }
    return v.getTimestampInstant();
  }

  /** A STRUCT or ARRAY cell as JSON text. */
  private static void json( FieldValue v, Field f, boolean repeated, StringBuilder out ) {
    if ( v == null || v.isNull() ) {
      out.append( "null" );
      return;
    }
    if ( repeated ) {
      out.append( '[' );
      List<FieldValue> items = v.getRepeatedValue();
      for ( int i = 0; i < items.size(); i++ ) {
        out.append( i == 0 ? "" : "," );
        json( items.get( i ), f, false, out );
      }
      out.append( ']' );
      return;
    }
    StandardSQLTypeName t = f.getType().getStandardType();
    if ( t == StandardSQLTypeName.STRUCT ) {
      FieldList sub = f.getSubFields();
      List<FieldValue> parts = v.getRecordValue();
      out.append( '{' );
      for ( int i = 0; i < sub.size(); i++ ) {
        out.append( i == 0 ? "" : "," );
        string( sub.get( i ).getName(), out );
        out.append( ':' );
        json( parts.get( i ), sub.get( i ), sub.get( i ).getMode() == Field.Mode.REPEATED, out );
      }
      out.append( '}' );
      return;
    }
    switch ( t ) {
      case INT64, NUMERIC, BIGNUMERIC, FLOAT64, BOOL, JSON -> out.append( v.getStringValue() );
      case TIMESTAMP -> string( timestamp( v ).toString(), out );
      default -> string( v.getStringValue(), out );
    }
  }

  private static void string( String s, StringBuilder out ) {
    out.append( '"' );
    for ( char ch : s.toCharArray() ) {
      switch ( ch ) {
        case '"' -> out.append( "\\\"" );
        case '\\' -> out.append( "\\\\" );
        case '\n' -> out.append( "\\n" );
        case '\r' -> out.append( "\\r" );
        case '\t' -> out.append( "\\t" );
        default -> {
          if ( ch < 0x20 ) {
            out.append( String.format( Locale.ROOT, "\\u%04x", (int) ch ) );
          } else {
            out.append( ch );
          }
        }
      }
    }
    out.append( '"' );
  }

  /** The SQL type a portable type is written as. */
  static StandardSQLTypeName sqlType( Column c ) {
    return switch ( c.type() ) {
      case INTEGER -> StandardSQLTypeName.INT64;
      case DECIMAL -> c.precision() > 38 || c.scale() > 9 ? StandardSQLTypeName.BIGNUMERIC : StandardSQLTypeName.NUMERIC;
      case DOUBLE -> StandardSQLTypeName.FLOAT64;
      case BOOLEAN -> StandardSQLTypeName.BOOL;
      case DATE -> StandardSQLTypeName.DATE;
      case TIMESTAMP -> StandardSQLTypeName.DATETIME;
      case TIMESTAMP_TZ -> StandardSQLTypeName.TIMESTAMP;
      case BINARY -> StandardSQLTypeName.BYTES;
      case JSON -> StandardSQLTypeName.JSON;
      default -> StandardSQLTypeName.STRING;
    };
  }

  /** A value for a column like {@code to}, as a query parameter. */
  static QueryParameterValue parameter( Object value, Column to ) {
    StandardSQLTypeName t = sqlType( to );
    if ( value == null ) {
      return QueryParameterValue.newBuilder().setType( t ).build();
    }
    try {
      return switch ( to.type() ) {
        case INTEGER -> QueryParameterValue.int64( value instanceof Long || value instanceof Integer
          || value instanceof Short || value instanceof Byte ? ( (Number) value ).longValue()
          : new BigDecimal( value.toString() ).longValueExact() );
        case DECIMAL -> {
          BigDecimal d = value instanceof BigDecimal b ? b : new BigDecimal( value.toString() );
          yield t == StandardSQLTypeName.BIGNUMERIC ? QueryParameterValue.bigNumeric( d )
            : QueryParameterValue.numeric( d );
        }
        case DOUBLE -> QueryParameterValue.float64( value instanceof Number n ? n.doubleValue()
          : Double.parseDouble( value.toString() ) );
        case BOOLEAN -> QueryParameterValue.bool( value instanceof Boolean b ? b
          : Boolean.parseBoolean( value.toString() ) );
        case DATE -> QueryParameterValue.date( LocalDate.parse( value.toString() ).toString() );
        case TIMESTAMP -> QueryParameterValue.dateTime( DATETIME.format( value instanceof LocalDateTime l ? l
          : LocalDateTime.parse( value.toString() ) ) );
        case TIMESTAMP_TZ -> QueryParameterValue.timestamp( TIMESTAMP.format( value instanceof OffsetDateTime o ? o
          : value instanceof Instant i ? i.atOffset( ZoneOffset.UTC ) : OffsetDateTime.parse( value.toString() ) ) );
        case BINARY -> QueryParameterValue.bytes( value instanceof byte[] b ? b
          : value.toString().getBytes( StandardCharsets.UTF_8 ) );
        case JSON -> QueryParameterValue.json( value.toString() );
        default -> QueryParameterValue.string( value.toString() );
      };
    } catch ( RuntimeException e ) {
      throw new ConnectorException( Reason.DATA, "The value for " + to.name() + " isn't a " + to.type().json() );
    }
  }

  /**
   * The WHERE condition for a filter, its values as positional parameters, added to {@code params} in the order of
   * their {@code ?}. JSON and binary columns aren't comparable in BigQuery,
   * so those filters stay with the connector's own filtering (the condition is TRUE); so do values of the wrong type,
   * which that filtering refuses.
   */
  static String condition( String quoted, Column c, Filter f, List<QueryParameterValue> params ) {
    if ( f.op() == Filter.Op.IS_NULL ) {
      return quoted + " IS NULL";
    }
    if ( f.op() == Filter.Op.IS_NOT_NULL ) {
      return quoted + " IS NOT NULL";
    }
    if ( c.type() == PortableType.JSON || c.type() == PortableType.BINARY
      || f.values().stream().anyMatch( v -> !c.type().accepts( v ) ) ) {
      return "TRUE";
    }
    List<String> names = new ArrayList<>();
    for ( Object v : f.values() ) {
      params.add( parameter( v, c ) );
      names.add( "?" );
    }
    return switch ( f.op() ) {
      case EQ -> quoted + " = " + names.get( 0 );
      case NE -> quoted + " != " + names.get( 0 );
      case LT -> quoted + " < " + names.get( 0 );
      case LE -> quoted + " <= " + names.get( 0 );
      case GT -> quoted + " > " + names.get( 0 );
      case GE -> quoted + " >= " + names.get( 0 );
      case IN -> quoted + " IN (" + String.join( ", ", names ) + ")";
      default -> "TRUE";
    };
  }

  /** A BigQuery error reason (https://cloud.google.com/bigquery/docs/error-messages) as a connector reason. */
  static Reason reason( String r ) {
    if ( r == null ) {
      return Reason.AUTH;
    }
    return switch ( r ) {
      case "accessDenied", "forbidden", "unauthorized", "authError" -> Reason.AUTH;
      case "notFound" -> Reason.NOT_FOUND;
      case "invalidQuery", "invalid", "bytesBilledLimitExceeded" -> Reason.CONFIG;
      case "stopped" -> Reason.CANCELLED;
      case "timeout" -> Reason.TIMEOUT;
      case "backendError", "internalError" -> Reason.UNREACHABLE;
      default -> Reason.OTHER;
    };
  }

  /** A message from BigQuery, short and on one line. */
  static String safe( String m ) {
    if ( m == null ) {
      return "no details";
    }
    String one = m.replaceAll( "\\s+", " " ).trim();
    return one.length() > 500 ? one.substring( 0, 500 ) + "…" : one;
  }
}
