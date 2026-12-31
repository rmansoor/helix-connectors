package com.crosswalkdata.helix.connectors.spanner;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Set;

/**
 * A Spanner connection as Helix's JDBC code expects one.
 *
 * <ul>
 *   <li>A Spanner {@code TIMESTAMP} is an instant, which the driver reports as {@code java.sql.Types.TIMESTAMP} but
 *   won't return as a {@link LocalDateTime}, the type Helix reads a {@code TIMESTAMP} column as. This returns it in UTC,
 *   the zone Spanner keeps, and binds a {@link LocalDateTime} as that UTC instant.</li>
 *   <li>The driver takes {@code setMaxRows} but ignores it; Helix's previews and Kettle rely on it, so a result set
 *   here stops after the statement's limit.</li>
 *   <li>{@code isValid(seconds)} runs {@code SELECT 1} with that timeout. The driver's own check asks for the
 *   database's dialect without a deadline, so a host that doesn't answer would keep the check waiting.</li>
 * </ul>
 */
final class Adapted implements InvocationHandler {

  private static final Set<Class<?>> WRAPPED = Set.of( Connection.class, Statement.class, PreparedStatement.class,
    CallableStatement.class, ResultSet.class, DatabaseMetaData.class );

  private final Object target;
  /** The connection's proxy, for statements and metadata to return (null in the connection's own handler). */
  private final Object connectionProxy;
  /** A statement's row limit (0: none), shared with the result sets it makes. */
  private final long[] maxRows;
  /** Rows a result set has given. */
  private long rows;

  private Adapted( Object target, Object connectionProxy, long[] maxRows ) {
    this.target = target;
    this.connectionProxy = connectionProxy;
    this.maxRows = maxRows;
  }

  static Connection wrap( Connection c ) {
    return c == null ? null : (Connection) Proxy.newProxyInstance( Adapted.class.getClassLoader(),
      new Class<?>[] { Connection.class }, new Adapted( c, null, new long[ 1 ] ) );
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
    if ( target instanceof Connection && name.equals( "isValid" ) ) {
      return valid( (Connection) proxy, (Integer) args[ 0 ] );
    }
    if ( ( target instanceof Statement || target instanceof DatabaseMetaData ) && name.equals( "getConnection" ) ) {
      return connectionProxy;
    }
    if ( target instanceof Statement ) {
      switch ( name ) {
        case "setMaxRows", "setLargeMaxRows" -> {
          long max = ( (Number) args[ 0 ] ).longValue();
          if ( max < 0 ) {
            throw new SQLException( "maxRows is negative" );
          }
          maxRows[ 0 ] = max;
          return null;
        }
        case "getMaxRows" -> {
          return (int) Math.min( Integer.MAX_VALUE, maxRows[ 0 ] );
        }
        case "getLargeMaxRows" -> {
          return maxRows[ 0 ];
        }
        default -> {
        }
      }
    }
    if ( target instanceof ResultSet && name.equals( "next" ) && maxRows[ 0 ] > 0 && rows >= maxRows[ 0 ] ) {
      return false;
    }
    if ( target instanceof ResultSet && name.equals( "getObject" ) && args != null && args.length == 2
      && args[ 1 ] == LocalDateTime.class ) {
      Object ts = call( m.getDeclaringClass().getMethod( "getTimestamp", m.getParameterTypes()[ 0 ] ),
        new Object[] { args[ 0 ] } );
      return ts == null ? null : LocalDateTime.ofInstant( ( (Timestamp) ts ).toInstant(), ZoneOffset.UTC );
    }
    if ( target instanceof PreparedStatement && name.equals( "setObject" ) && args != null && args.length >= 2
      && args[ 1 ] instanceof LocalDateTime t ) {
      args = args.clone();
      args[ 1 ] = Timestamp.from( t.toInstant( ZoneOffset.UTC ) );
    }
    Object out = call( m, args );
    if ( target instanceof ResultSet && name.equals( "next" ) && Boolean.TRUE.equals( out ) ) {
      rows++;
    }
    Class<?> r = m.getReturnType();
    if ( out != null && WRAPPED.contains( r ) && !name.equals( "unwrap" ) ) {
      Object conn = target instanceof Connection ? proxy : connectionProxy;
      // a statement gets its own row limit; a result set shares its statement's (metadata result sets have none)
      long[] limit = Statement.class.isAssignableFrom( r ) ? new long[ 1 ]
        : target instanceof Statement ? maxRows : new long[ 1 ];
      return Proxy.newProxyInstance( Adapted.class.getClassLoader(), new Class<?>[] { r },
        new Adapted( out, conn, limit ) );
    }
    return out;
  }

  private static boolean valid( Connection c, int seconds ) throws SQLException {
    if ( seconds < 0 ) {
      throw new SQLException( "Timeout is negative" );
    }
    if ( c.isClosed() ) {
      return false;
    }
    try ( Statement s = c.createStatement() ) {
      s.setQueryTimeout( seconds == 0 ? 30 : seconds );
      s.execute( "SELECT 1" );
      return true;
    } catch ( SQLException e ) {
      return false;
    }
  }

  private Object call( Method m, Object[] args ) throws Throwable {
    try {
      return m.invoke( target, args );
    } catch ( InvocationTargetException e ) {
      throw e.getCause();
    }
  }
}
