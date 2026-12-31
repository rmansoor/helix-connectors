package com.crosswalkdata.helix.connectors.exasol;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Time;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Locale;

/**
 * An Exasol connection as Helix's JDBC code expects one.
 *
 * <ul>
 * <li>Exasol's driver won't return a {@code java.time} value from {@code getObject(i, LocalDate.class)} and friends, nor
 * take one in {@code setObject}. These go through {@code java.sql.Date}, {@code Time} and {@code Timestamp} here.
 * Exasol's TIMESTAMP has no time zone: an {@link OffsetDateTime} or {@link Instant} is written as its UTC time, and an
 * {@link OffsetDateTime} is read as the stored time at UTC.</li>
 * <li>Exasol has no integer type: BIGINT and INTEGER are {@code DECIMAL(18,0)} and {@code DECIMAL(9,0)}. A
 * {@code DECIMAL} column with no decimals and up to 18 digits is reported as {@link Types#BIGINT}, in
 * {@code getColumns} and in result set metadata, so it reads as a whole number. Wider ones stay DECIMAL.</li>
 * <li>The driver refuses a null of no type ({@code setNull(i, Types.NULL)}), and its {@code getParameterMetaData}
 * fails with an ArrayIndexOutOfBoundsException on some statements. A typeless null takes the type bound to that
 * parameter before, or VARCHAR; the metadata failure becomes a {@link java.sql.SQLFeatureNotSupportedException}.</li>
 * </ul>
 */
final class Adapted implements InvocationHandler {

  /** Whole numbers that fit a long: DECIMAL(p,0) with p up to 18. */
  static final int MAX_LONG_DIGITS = 18;

  private enum Kind { CONNECTION, STATEMENT, METADATA, RESULT, COLUMNS, RESULT_METADATA }

  private final Object target;
  private final Kind kind;
  /** The connection's proxy, for getConnection (null in the connection's own handler). */
  private final Connection connection;
  /** The statement's proxy, for a result set's getStatement (or null). */
  private final Object statement;
  /** A prepared statement's parameter types, from the values bound so far (for a null without a type). */
  private final java.util.Map<Integer, Integer> bound = new java.util.HashMap<>();

  private Adapted( Object target, Kind kind, Connection connection, Object statement ) {
    this.target = target;
    this.kind = kind;
    this.connection = connection;
    this.statement = statement;
  }

  static Connection wrap( Connection c ) {
    if ( c == null ) {
      return null;
    }
    return (Connection) Proxy.newProxyInstance( Adapted.class.getClassLoader(), new Class<?>[] { Connection.class },
      new Adapted( c, Kind.CONNECTION, null, null ) );
  }

  /** {@code self}: this handler's own proxy (the connection's, for what the connection hands out). */
  private Object proxy( Object self, Object t, Kind k, Class<?> type, Object proxyOfStatement ) {
    if ( t == null ) {
      return null;
    }
    Connection c = kind == Kind.CONNECTION ? (Connection) self : connection;
    return Proxy.newProxyInstance( Adapted.class.getClassLoader(), new Class<?>[] { type },
      new Adapted( t, k, c, proxyOfStatement ) );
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
      case RESULT, COLUMNS -> {
        if ( name.equals( "getObject" ) && args != null && args.length == 2 && args[ 1 ] instanceof Class<?> c ) {
          Object v = read( (ResultSet) target, args[ 0 ], c );
          if ( v != NOT_MINE ) {
            return v;
          }
        }
        if ( kind == Kind.COLUMNS && isDataType( name, args ) ) {
          return dataType( (ResultSet) target, m, args );
        }
      }
      case STATEMENT -> {
        if ( target instanceof PreparedStatement ps && args != null && args.length >= 2
          && args[ 0 ] instanceof Integer i ) {
          if ( name.equals( "setNull" ) && args[ 1 ] instanceof Integer t && !NULL_TYPES.contains( t ) ) {
            bound.put( i, t );
          } else if ( name.equals( "setNull" ) ) {
            // Exasol's driver refuses a null of no type: use the type bound before, or VARCHAR
            ps.setNull( i, bound.getOrDefault( i, Types.VARCHAR ) );
            return null;
          } else if ( name.startsWith( "set" ) && args[ 1 ] != null ) {
            Integer t = sqlType( args[ 1 ] );
            if ( t != null ) {
              bound.put( i, t );
            }
          }
          if ( name.equals( "setObject" ) && bind( ps, i, args[ 1 ] ) ) {
            return null;
          }
        }
        if ( name.equals( "getParameterMetaData" ) ) {
          try {
            return m.invoke( target, args );
          } catch ( InvocationTargetException e ) {
            // the driver fails with ArrayIndexOutOfBoundsException on some statements: say it can't tell
            throw e.getCause() instanceof SQLException x ? x : new java.sql.SQLFeatureNotSupportedException(
              "Exasol: no parameter metadata for this statement", "0A000", e.getCause() );
          }
        }
      }
      case RESULT_METADATA -> {
        if ( args != null && args.length == 1 && args[ 0 ] instanceof Integer i
          && ( name.equals( "getColumnType" ) || name.equals( "getColumnClassName" ) ) ) {
          ResultSetMetaData md = (ResultSetMetaData) target;
          if ( wholeNumber( md.getColumnType( i ), md.getPrecision( i ), md.getScale( i ) ) ) {
            return name.equals( "getColumnType" ) ? (Object) Types.BIGINT : Long.class.getName();
          }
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
    if ( out instanceof ResultSet rs ) {
      Kind k = kind == Kind.METADATA && name.equals( "getColumns" ) ? Kind.COLUMNS : Kind.RESULT;
      return proxy( proxy, rs, k, ResultSet.class, kind == Kind.STATEMENT ? proxy : null );
    }
    if ( out instanceof CallableStatement s ) {
      return proxy( proxy, s, Kind.STATEMENT, CallableStatement.class, null );
    }
    if ( out instanceof PreparedStatement s ) {
      return proxy( proxy, s, Kind.STATEMENT, PreparedStatement.class, null );
    }
    if ( out instanceof Statement s ) {
      return proxy( proxy, s, Kind.STATEMENT, Statement.class, null );
    }
    if ( out instanceof DatabaseMetaData d ) {
      return proxy( proxy, d, Kind.METADATA, DatabaseMetaData.class, null );
    }
    if ( out instanceof ResultSetMetaData d ) {
      return proxy( proxy, d, Kind.RESULT_METADATA, ResultSetMetaData.class, null );
    }
    return out;
  }

  /** Types that say nothing about the column: a null bound with one of them takes the type bound before. */
  static final java.util.Set<Integer> NULL_TYPES = java.util.Set.of( Types.NULL, Types.OTHER, Types.JAVA_OBJECT );

  /** The SQL type of a bound value, or null when it doesn't tell. */
  static Integer sqlType( Object v ) {
    if ( v instanceof Long || v instanceof Integer || v instanceof Short || v instanceof Byte ) {
      return Types.BIGINT;
    } else if ( v instanceof java.math.BigDecimal ) {
      return Types.DECIMAL;
    } else if ( v instanceof Double || v instanceof Float ) {
      return Types.DOUBLE;
    } else if ( v instanceof Boolean ) {
      return Types.BOOLEAN;
    } else if ( v instanceof String ) {
      return Types.VARCHAR;
    } else if ( v instanceof LocalDate || v instanceof Date ) {
      return Types.DATE;
    } else if ( v instanceof LocalDateTime || v instanceof OffsetDateTime || v instanceof Instant
      || v instanceof Timestamp ) {
      return Types.TIMESTAMP;
    }
    return null;
  }

  /** Marks a getObject the driver answers itself. */
  private static final Object NOT_MINE = new Object();

  static boolean wholeNumber( int sqlType, int precision, int scale ) {
    return ( sqlType == Types.DECIMAL || sqlType == Types.NUMERIC ) && scale == 0 && precision > 0
      && precision <= MAX_LONG_DIGITS;
  }

  /** getObject(column, type) for the java.time types and the whole numbers; NOT_MINE for any other type. */
  static Object read( ResultSet rs, Object column, Class<?> type ) throws SQLException {
    Object v;
    if ( type == LocalDate.class ) {
      Date d = column instanceof Integer i ? rs.getDate( i ) : rs.getDate( (String) column );
      v = d == null ? null : d.toLocalDate();
    } else if ( type == LocalDateTime.class || type == OffsetDateTime.class || type == Instant.class ) {
      Timestamp t = column instanceof Integer i ? rs.getTimestamp( i ) : rs.getTimestamp( (String) column );
      LocalDateTime l = t == null ? null : t.toLocalDateTime();
      v = l == null ? null : type == LocalDateTime.class ? l : type == OffsetDateTime.class ? l.atOffset( ZoneOffset.UTC )
        : l.toInstant( ZoneOffset.UTC );
    } else if ( type == LocalTime.class ) {
      Time t = column instanceof Integer i ? rs.getTime( i ) : rs.getTime( (String) column );
      v = t == null ? null : t.toLocalTime();
    } else if ( type == Long.class ) {
      long l = column instanceof Integer i ? rs.getLong( i ) : rs.getLong( (String) column );
      v = rs.wasNull() ? null : l;
    } else {
      return NOT_MINE;
    }
    return v;
  }

  /** setObject for the java.time types; false for any other value, which goes to the driver. */
  static boolean bind( PreparedStatement ps, int i, Object value ) throws SQLException {
    if ( value instanceof LocalDate d ) {
      ps.setDate( i, Date.valueOf( d ) );
    } else if ( value instanceof LocalDateTime t ) {
      ps.setTimestamp( i, Timestamp.valueOf( t ) );
    } else if ( value instanceof OffsetDateTime t ) {
      ps.setTimestamp( i, Timestamp.valueOf( t.withOffsetSameInstant( ZoneOffset.UTC ).toLocalDateTime() ) );
    } else if ( value instanceof Instant t ) {
      ps.setTimestamp( i, Timestamp.valueOf( LocalDateTime.ofInstant( t, ZoneOffset.UTC ) ) );
    } else if ( value instanceof LocalTime t ) {
      ps.setTime( i, Time.valueOf( t ) );
    } else {
      return false;
    }
    return true;
  }

  /** A read of getColumns' DATA_TYPE (column 5). */
  private static boolean isDataType( String name, Object[] args ) {
    if ( args == null || args.length != 1 || !( name.equals( "getInt" ) || name.equals( "getShort" )
      || name.equals( "getLong" ) || name.equals( "getObject" ) ) ) {
      return false;
    }
    return Integer.valueOf( 5 ).equals( args[ 0 ] )
      || args[ 0 ] instanceof String s && s.toUpperCase( Locale.ROOT ).equals( "DATA_TYPE" );
  }

  private static Object dataType( ResultSet rs, Method m, Object[] args ) throws Throwable {
    Object out;
    try {
      out = m.invoke( rs, args );
    } catch ( InvocationTargetException e ) {
      throw e.getCause();
    }
    if ( !( out instanceof Number n ) || !wholeNumber( n.intValue(), rs.getInt( "COLUMN_SIZE" ),
      rs.getInt( "DECIMAL_DIGITS" ) ) ) {
      return out;
    }
    return switch ( m.getName() ) {
      case "getShort" -> (short) Types.BIGINT;
      case "getLong" -> (long) Types.BIGINT;
      default -> Types.BIGINT;
    };
  }
}
