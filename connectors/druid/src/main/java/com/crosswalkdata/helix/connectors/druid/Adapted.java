package com.crosswalkdata.helix.connectors.druid;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Time;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.Calendar;
import java.util.TimeZone;

/**
 * A Druid connection (through Avatica) as Helix's JDBC code expects one. Avatica won't return a {@code java.time} value
 * from {@code getObject(i, LocalDateTime.class)} and friends ("cannot convert to Object (with type)"), and its JSON
 * protocol can't send one as a parameter. These go through {@code java.sql.Date}, {@code Time} and {@code Timestamp}
 * here, read and written with a calendar in the connection's time zone (the {@code timeZone} setting, UTC by default:
 * Druid keeps times in UTC), never the JVM's. A timestamp with a zone is read and written as the same instant.
 *
 * <p>Avatica takes {@code setMaxRows} but Druid ignores it; Helix's previews and Kettle rely on it, so a result set
 * here stops after its statement's limit.
 */
final class Adapted implements InvocationHandler {

  private enum Kind { CONNECTION, STATEMENT, METADATA, RESULT }

  private final Object target;
  private final Kind kind;
  /** The connection's proxy, for getConnection (null in the connection's own handler). */
  private final Connection connection;
  /** The statement's proxy, for a result set's getStatement (or null). */
  private final Object statement;
  /** The connection's time zone. */
  private final ZoneId zone;
  /** A statement's row limit (0: none), shared with the result sets it makes. */
  private final long[] maxRows;
  /** Rows a result set has given. */
  private long rows;

  private Adapted( Object target, Kind kind, Connection connection, Object statement, ZoneId zone, long[] maxRows ) {
    this.target = target;
    this.kind = kind;
    this.connection = connection;
    this.statement = statement;
    this.zone = zone;
    this.maxRows = maxRows;
  }

  static Connection wrap( Connection c, ZoneId zone ) {
    return c == null ? null : (Connection) Proxy.newProxyInstance( Adapted.class.getClassLoader(),
      new Class<?>[] { Connection.class }, new Adapted( c, Kind.CONNECTION, null, null, zone, null ) );
  }

  private Object proxy( Object self, Object t, Kind k, Class<?> type, Object proxyOfStatement ) {
    Connection c = kind == Kind.CONNECTION ? (Connection) self : connection;
    // a statement gets a limit of its own; its result sets share it
    long[] limit = k == Kind.STATEMENT ? new long[ 1 ] : k == Kind.RESULT && kind == Kind.STATEMENT ? maxRows : null;
    return Proxy.newProxyInstance( Adapted.class.getClassLoader(), new Class<?>[] { type },
      new Adapted( t, k, c, proxyOfStatement, zone, limit ) );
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
    if ( name.equals( "getStatement" ) && kind == Kind.RESULT ) {
      return statement;
    }
    if ( kind == Kind.RESULT && name.equals( "getObject" ) && args != null && args.length == 2
      && args[ 1 ] instanceof Class<?> c ) {
      Object v = read( (ResultSet) target, args[ 0 ], c, zone );
      if ( v != NOT_MINE ) {
        return v;
      }
    }
    if ( kind == Kind.RESULT && name.equals( "next" ) && maxRows != null && maxRows[ 0 ] > 0
      && rows >= maxRows[ 0 ] ) {
      return false;
    }
    if ( kind == Kind.STATEMENT && name.equals( "setObject" ) && args != null && args.length >= 2
      && target instanceof PreparedStatement ps && args[ 0 ] instanceof Integer i && bind( ps, i, args[ 1 ], zone ) ) {
      return null;
    }
    if ( kind == Kind.STATEMENT && ( name.equals( "setMaxRows" ) || name.equals( "setLargeMaxRows" ) )
      && args != null && args.length == 1 && args[ 0 ] instanceof Number n ) {
      maxRows[ 0 ] = Math.max( 0, n.longValue() );
    }
    Object out;
    try {
      out = m.invoke( target, args );
    } catch ( InvocationTargetException e ) {
      throw e.getCause();
    }
    if ( kind == Kind.RESULT && name.equals( "next" ) && Boolean.TRUE.equals( out ) ) {
      rows++;
    }
    if ( out instanceof ResultSet rs ) {
      return proxy( proxy, rs, Kind.RESULT, ResultSet.class, kind == Kind.STATEMENT ? proxy : null );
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
    return out;
  }

  /** Marks a getObject the driver answers itself. */
  static final Object NOT_MINE = new Object();

  /** getObject(column, type) for the java.time types; NOT_MINE for any other type. */
  static Object read( ResultSet rs, Object column, Class<?> type, ZoneId zone ) throws SQLException {
    Calendar cal = Calendar.getInstance( TimeZone.getTimeZone( zone ) );
    if ( type == LocalDate.class ) {
      Date d = column instanceof Integer i ? rs.getDate( i, cal ) : rs.getDate( (String) column, cal );
      return d == null ? null : Instant.ofEpochMilli( d.getTime() ).atZone( zone ).toLocalDate();
    }
    if ( type == LocalDateTime.class || type == OffsetDateTime.class || type == Instant.class ) {
      Timestamp t = column instanceof Integer i ? rs.getTimestamp( i, cal ) : rs.getTimestamp( (String) column, cal );
      if ( t == null ) {
        return null;
      }
      Instant at = t.toInstant();
      return type == Instant.class ? at : type == OffsetDateTime.class ? at.atZone( zone ).toOffsetDateTime()
        : LocalDateTime.ofInstant( at, zone );
    }
    if ( type == LocalTime.class ) {
      Time t = column instanceof Integer i ? rs.getTime( i, cal ) : rs.getTime( (String) column, cal );
      return t == null ? null : Instant.ofEpochMilli( t.getTime() ).atZone( zone ).toLocalTime();
    }
    return NOT_MINE;
  }

  /** setObject for the java.time types; false for any other value, which goes to the driver. */
  static boolean bind( PreparedStatement ps, int i, Object value, ZoneId zone ) throws SQLException {
    Calendar cal = Calendar.getInstance( TimeZone.getTimeZone( zone ) );
    if ( value instanceof LocalDate d ) {
      ps.setDate( i, new Date( d.atStartOfDay( zone ).toInstant().toEpochMilli() ), cal );
    } else if ( value instanceof LocalDateTime t ) {
      ps.setTimestamp( i, Timestamp.from( t.atZone( zone ).toInstant() ), cal );
    } else if ( value instanceof OffsetDateTime t ) {
      ps.setTimestamp( i, Timestamp.from( t.toInstant() ), cal );
    } else if ( value instanceof Instant t ) {
      ps.setTimestamp( i, Timestamp.from( t ), cal );
    } else if ( value instanceof LocalTime t ) {
      ps.setTime( i, new Time( t.atDate( LocalDate.EPOCH ).atZone( zone ).toInstant().toEpochMilli() ), cal );
    } else {
      return false;
    }
    return true;
  }
}
