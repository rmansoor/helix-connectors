package com.crosswalkdata.helix.connectors.sqlite;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLDataException;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.temporal.ChronoField;
import java.util.Locale;

/**
 * A SQLite connection as Helix's JDBC code expects one.
 *
 * <ul>
 * <li><b>Types.</b> SQLite stores a value in one of five storage classes, whatever the column was declared as, and
 * sqlite-jdbc reports those (a DATE or TIMESTAMP column as text, DECIMAL as a double, BOOLEAN as an integer). Here a
 * column's type comes from its declared type name, the way SQLite's own type affinity reads it, in {@code getColumns}
 * and in result set metadata ({@link #declared}).</li>
 * <li><b>Dates and times</b> are kept as ISO text ({@code 2026-12-22}, {@code 2026-12-22 10:15:30.000}), which other
 * SQLite programs read too. They are read from that text (a {@code T} or a space, with or without fractions or a
 * zone), or from a number of milliseconds since 1970 when another program stored one, and written as that text.
 * A timestamp with a zone is written as its UTC time.</li>
 * </ul>
 */
final class Adapted implements InvocationHandler {

  private enum Kind { CONNECTION, STATEMENT, METADATA, RESULT, COLUMNS, RESULT_METADATA }

  static final DateTimeFormatter DATE = DateTimeFormatter.ISO_LOCAL_DATE;
  static final DateTimeFormatter TIMESTAMP = DateTimeFormatter.ofPattern( "yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT );
  private static final DateTimeFormatter READ = new DateTimeFormatterBuilder().append( DateTimeFormatter.ISO_LOCAL_DATE )
    .optionalStart().appendLiteral( ' ' ).optionalEnd().optionalStart().appendLiteral( 'T' ).optionalEnd()
    .optionalStart().append( DateTimeFormatter.ISO_LOCAL_TIME ).optionalEnd()
    .optionalStart().appendOffsetId().optionalEnd().optionalStart().appendLiteral( 'Z' ).optionalEnd()
    .parseDefaulting( ChronoField.HOUR_OF_DAY, 0 ).toFormatter( Locale.ROOT );

  private final Object target;
  private final Kind kind;
  private final Connection connection;
  private final Object statement;

  private Adapted( Object target, Kind kind, Connection connection, Object statement ) {
    this.target = target;
    this.kind = kind;
    this.connection = connection;
    this.statement = statement;
  }

  static Connection wrap( Connection c ) {
    return c == null ? null : (Connection) Proxy.newProxyInstance( Adapted.class.getClassLoader(),
      new Class<?>[] { Connection.class }, new Adapted( c, Kind.CONNECTION, null, null ) );
  }

  private Object proxy( Object self, Object t, Kind k, Class<?> type, Object proxyOfStatement ) {
    Connection c = kind == Kind.CONNECTION ? (Connection) self : connection;
    return Proxy.newProxyInstance( Adapted.class.getClassLoader(), new Class<?>[] { type },
      new Adapted( t, k, c, proxyOfStatement ) );
  }

  /**
   * The JDBC type of a declared column type, by SQLite's affinity rules with the common names first: BOOLEAN, DATE,
   * TIMESTAMP and DATETIME, TIME, DECIMAL and NUMERIC; then INT (BIGINT), CHAR, CLOB or TEXT (VARCHAR), BLOB or no
   * type (BLOB), REAL, FLOA or DOUB (DOUBLE); anything else NUMERIC.
   */
  static int declared( String typeName ) {
    String t = typeName == null ? "" : typeName.toUpperCase( Locale.ROOT ).trim();
    if ( t.startsWith( "BOOL" ) ) {
      return Types.BOOLEAN;
    }
    if ( t.equals( "DATE" ) ) {
      return Types.DATE;
    }
    if ( t.startsWith( "DATETIME" ) || t.startsWith( "TIMESTAMP" ) ) {
      return t.contains( "TIME ZONE" ) || t.contains( "TZ" ) ? Types.TIMESTAMP_WITH_TIMEZONE : Types.TIMESTAMP;
    }
    if ( t.equals( "TIME" ) ) {
      return Types.TIME;
    }
    if ( t.startsWith( "DECIMAL" ) || t.startsWith( "NUMERIC" ) ) {
      return Types.DECIMAL;
    }
    if ( t.contains( "INT" ) ) {
      return Types.BIGINT;
    }
    if ( t.contains( "CHAR" ) || t.contains( "CLOB" ) || t.contains( "TEXT" ) ) {
      return Types.VARCHAR;
    }
    if ( t.isEmpty() || t.contains( "BLOB" ) ) {
      return Types.BLOB;
    }
    if ( t.contains( "REAL" ) || t.contains( "FLOA" ) || t.contains( "DOUB" ) ) {
      return Types.DOUBLE;
    }
    return Types.NUMERIC;
  }

  @Override
  public Object invoke( Object proxy, Method m, Object[] args ) throws Throwable {
    String name = m.getName();
    if ( m.getDeclaringClass() == Object.class ) {
      return switch ( name ) {
        case "equals" -> proxy == args[ 0 ];
        case "hashCode" -> System.identityHashCode( proxy );
        default -> "Helix(" + target + ")";
      };
    }
    if ( name.equals( "getConnection" ) && kind != Kind.CONNECTION && ( args == null || args.length == 0 ) ) {
      return connection;
    }
    if ( name.equals( "getStatement" ) && ( kind == Kind.RESULT || kind == Kind.COLUMNS ) ) {
      return statement;
    }
    switch ( kind ) {
      case RESULT -> {
        if ( name.equals( "getObject" ) && args != null && args.length == 2 && args[ 1 ] instanceof Class<?> c ) {
          Object v = read( (ResultSet) target, args[ 0 ], c );
          if ( v != NOT_MINE ) {
            return v;
          }
        }
      }
      case COLUMNS -> {
        if ( args != null && args.length == 1 && ( Integer.valueOf( 5 ).equals( args[ 0 ] )
          || args[ 0 ] instanceof String s && s.equalsIgnoreCase( "DATA_TYPE" ) )
          && ( name.equals( "getInt" ) || name.equals( "getShort" ) || name.equals( "getLong" )
          || name.equals( "getObject" ) ) ) {
          int t = declared( ( (ResultSet) target ).getString( "TYPE_NAME" ) );
          return switch ( name ) {
            case "getShort" -> (short) t;
            case "getLong" -> (long) t;
            default -> t;
          };
        }
      }
      case RESULT_METADATA -> {
        if ( args != null && args.length == 1 && args[ 0 ] instanceof Integer i && name.equals( "getColumnType" ) ) {
          String declaredName = ( (ResultSetMetaData) target ).getColumnTypeName( i );
          return declaredName == null || declaredName.isBlank() ? m.invoke( target, args ) : declared( declaredName );
        }
      }
      case STATEMENT -> {
        if ( name.equals( "setObject" ) && args != null && args.length >= 2 && target instanceof PreparedStatement ps
          && args[ 0 ] instanceof Integer i && bind( ps, i, args[ 1 ] ) ) {
          return null;
        }
      }
      default -> {
        // the call goes to the driver as it is
      }
    }
    Object out;
    try {
      out = m.invoke( target, args );
    } catch ( InvocationTargetException e ) {
      throw e.getCause();
    }
    if ( out == null ) {
      return null;
    }
    // by the method's declared type: sqlite-jdbc's statement object is also its result set and parameter metadata
    Class<?> r = m.getReturnType();
    if ( r == ResultSet.class ) {
      Kind k = kind == Kind.METADATA && name.equals( "getColumns" ) ? Kind.COLUMNS : Kind.RESULT;
      return proxy( proxy, out, k, ResultSet.class, kind == Kind.STATEMENT ? proxy : null );
    }
    if ( r == PreparedStatement.class ) {
      return proxy( proxy, out, Kind.STATEMENT, PreparedStatement.class, null );
    }
    if ( r == Statement.class ) {
      return proxy( proxy, out, Kind.STATEMENT, Statement.class, null );
    }
    if ( r == DatabaseMetaData.class ) {
      return proxy( proxy, out, Kind.METADATA, DatabaseMetaData.class, null );
    }
    if ( r == ResultSetMetaData.class ) {
      return proxy( proxy, out, Kind.RESULT_METADATA, ResultSetMetaData.class, null );
    }
    return out;
  }

  /** Marks a getObject the driver answers itself. */
  static final Object NOT_MINE = new Object();

  /** getObject(column, type) for the java.time types and byte[]; NOT_MINE for any other type. */
  static Object read( ResultSet rs, Object column, Class<?> type ) throws SQLException {
    if ( type == byte[].class ) {
      return column instanceof Integer i ? rs.getBytes( i ) : rs.getBytes( (String) column );
    }
    if ( type != LocalDate.class && type != LocalDateTime.class && type != OffsetDateTime.class
      && type != Instant.class && type != LocalTime.class ) {
      return NOT_MINE;
    }
    String text = column instanceof Integer i ? rs.getString( i ) : rs.getString( (String) column );
    if ( text == null ) {
      return null;
    }
    return time( text.trim(), type );
  }

  /** A stored date or time (ISO text, or milliseconds since 1970) as {@code type}. */
  static Object time( String text, Class<?> type ) throws SQLException {
    try {
      if ( type == LocalTime.class ) {
        return LocalTime.parse( text );
      }
      OffsetDateTime at;
      if ( text.matches( "-?\\d{9,}" ) ) {
        at = Instant.ofEpochMilli( Long.parseLong( text ) ).atOffset( ZoneOffset.UTC );
      } else {
        var parsed = READ.parse( text );
        LocalDateTime local = LocalDateTime.of( LocalDate.from( parsed ), parsed.isSupported(
          ChronoField.NANO_OF_DAY ) ? LocalTime.from( parsed ) : LocalTime.MIDNIGHT );
        ZoneOffset offset = parsed.isSupported( ChronoField.OFFSET_SECONDS ) ? ZoneOffset.from( parsed )
          : ZoneOffset.UTC;
        at = local.atOffset( offset );
      }
      if ( type == LocalDate.class ) {
        return at.toLocalDate();
      }
      if ( type == LocalDateTime.class ) {
        return at.toLocalDateTime();
      }
      return type == Instant.class ? at.toInstant() : at;
    } catch ( java.time.DateTimeException | NumberFormatException e ) {
      throw new SQLDataException( "SQLite: '" + text + "' isn't a date or time", "22007" );
    }
  }

  /** setObject for the java.time types, as ISO text; false for any other value, which goes to the driver. */
  static boolean bind( PreparedStatement ps, int i, Object value ) throws SQLException {
    if ( value instanceof LocalDate d ) {
      ps.setString( i, DATE.format( d ) );
    } else if ( value instanceof LocalDateTime t ) {
      ps.setString( i, TIMESTAMP.format( t ) );
    } else if ( value instanceof OffsetDateTime t ) {
      ps.setString( i, TIMESTAMP.format( t.withOffsetSameInstant( ZoneOffset.UTC ).toLocalDateTime() ) );
    } else if ( value instanceof Instant t ) {
      ps.setString( i, TIMESTAMP.format( LocalDateTime.ofInstant( t, ZoneOffset.UTC ) ) );
    } else if ( value instanceof LocalTime t ) {
      ps.setString( i, t.toString() );
    } else {
      return false;
    }
    return true;
  }
}
