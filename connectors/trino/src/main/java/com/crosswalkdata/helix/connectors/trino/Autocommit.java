package com.crosswalkdata.helix.connectors.trino;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.util.Set;

/**
 * A Trino connection as Helix's JDBC code expects one.
 *
 * <p>Most Trino catalogs write only in autocommit mode ("Catalog only supports writes using autocommit"): Trino has no
 * multi-statement transactions over PostgreSQL, MySQL, Iceberg or Hive tables. Helix's code (and Kettle's) turns
 * autocommit off around a load, so this connection keeps Trino in autocommit and only remembers the setting: every
 * statement takes effect when it runs, {@code commit()} has nothing left to do and {@code rollback()} can't undo
 * anything. Its metadata says so ({@code supportsTransactions()} is false), and the connector doesn't declare the
 * {@code transactions} capability, so Helix's dataset outputs don't offer REPLACE.
 *
 * <p>{@code isValid} runs {@code SELECT 1}: Trino's own check doesn't sign in.
 *
 * <p>Trino's driver also can't return a {@code TIMESTAMP WITH TIME ZONE} as an {@link OffsetDateTime}, the type Helix
 * reads it as, nor bind one; this reads it as a {@link ZonedDateTime} and converts, and binds the same instant as an
 * {@link java.time.Instant} (Trino then gives it the zone UTC).
 */
final class Autocommit implements InvocationHandler {

  private static final Set<Class<?>> WRAPPED = Set.of( Connection.class, Statement.class, PreparedStatement.class,
    CallableStatement.class, ResultSet.class, DatabaseMetaData.class );

  private final Object target;
  /** What getAutoCommit answers, shared by a connection and everything made from it. */
  private final boolean[] autoCommit;
  /** The connection's proxy, for statements and metadata to return (null in the connection's own handler). */
  private final Object connectionProxy;

  private Autocommit( Object target, boolean[] autoCommit, Object connectionProxy ) {
    this.target = target;
    this.autoCommit = autoCommit;
    this.connectionProxy = connectionProxy;
  }

  static Connection wrap( Connection c ) {
    if ( c == null ) {
      return null;
    }
    return (Connection) Proxy.newProxyInstance( Autocommit.class.getClassLoader(), new Class<?>[] { Connection.class },
      new Autocommit( c, new boolean[] { true }, null ) );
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
    if ( target instanceof Connection ) {
      switch ( name ) {
        case "setAutoCommit":
          autoCommit[ 0 ] = (Boolean) args[ 0 ];
          return null;
        case "getAutoCommit":
          return autoCommit[ 0 ];
        case "commit":
        case "rollback":
          if ( args == null || args.length == 0 ) {
            return null; // every statement already took effect (see the class comment)
          }
          throw new java.sql.SQLFeatureNotSupportedException( "Trino: no savepoints" );
        case "isValid":
          return valid( (Connection) proxy, (Integer) args[ 0 ] );
        case "setSavepoint":
        case "releaseSavepoint":
          throw new java.sql.SQLFeatureNotSupportedException( "Trino: no savepoints" );
        default:
          break;
      }
    }
    if ( target instanceof DatabaseMetaData ) {
      switch ( name ) {
        case "supportsTransactions":
        case "supportsMultipleTransactions":
        case "supportsDataDefinitionAndDataManipulationTransactions":
        case "supportsDataManipulationTransactionsOnly":
          return false;
        case "getDefaultTransactionIsolation":
          return Connection.TRANSACTION_NONE;
        case "getConnection":
          return connectionProxy;
        default:
          break;
      }
    }
    if ( target instanceof Statement && name.equals( "getConnection" ) ) {
      return connectionProxy;
    }
    if ( target instanceof ResultSet && name.equals( "getObject" ) && args != null && args.length == 2
      && args[ 1 ] == OffsetDateTime.class ) {
      Object z = call( m.getDeclaringClass().getMethod( "getObject", m.getParameterTypes()[ 0 ], Class.class ),
        new Object[] { args[ 0 ], ZonedDateTime.class } );
      return z == null ? null : ( (ZonedDateTime) z ).toOffsetDateTime();
    }
    if ( target instanceof PreparedStatement && name.equals( "setObject" ) && args != null && args.length >= 2
      && args[ 1 ] instanceof OffsetDateTime t ) {
      args = args.clone();
      args[ 1 ] = t.toInstant(); // Trino binds a TIMESTAMP WITH TIME ZONE from an Instant (it keeps UTC as the zone)
    }
    Object out = call( m, args );
    Class<?> r = m.getReturnType();
    if ( out != null && WRAPPED.contains( r ) && !name.equals( "unwrap" ) ) {
      Object conn = target instanceof Connection ? proxy : connectionProxy;
      return Proxy.newProxyInstance( Autocommit.class.getClassLoader(), new Class<?>[] { r },
        new Autocommit( out, autoCommit, conn ) );
    }
    return out;
  }

  /**
   * Trino's own check asks the coordinator's {@code /v1/info}, which needs no sign-in, so a wrong password would look
   * valid: this runs {@code SELECT 1} instead.
   */
  private static boolean valid( Connection c, int seconds ) throws java.sql.SQLException {
    if ( seconds < 0 ) {
      throw new java.sql.SQLException( "Timeout is negative" );
    }
    if ( c.isClosed() ) {
      return false;
    }
    try ( Statement s = c.createStatement() ) {
      s.setQueryTimeout( seconds );
      s.execute( "SELECT 1" );
      return true;
    } catch ( java.sql.SQLException e ) {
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
