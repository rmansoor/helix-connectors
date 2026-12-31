package com.crosswalkdata.helix.connectors.bigqueryjdbc;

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
import java.util.Set;

/**
 * A BigQuery connection as Helix's JDBC code expects one.
 *
 * <p>Google's driver takes {@code setAutoCommit}, {@code commit} and {@code rollback} only in a BigQuery session
 * ({@code EnableSession}), where they run a multi-statement transaction; otherwise each call fails. Helix's code (and
 * Kettle's) sets autocommit around reads and loads, so without a session this connection only remembers the setting:
 * every statement takes effect when it runs, {@code commit()} has nothing left to do and {@code rollback()} can't
 * undo anything. Its metadata says so ({@code supportsTransactions()} is false), and the connector doesn't declare
 * the {@code transactions} capability, so Helix's dataset outputs don't offer REPLACE. With {@code EnableSession} the
 * driver's own transactions are used and this class isn't.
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
          throw new java.sql.SQLFeatureNotSupportedException( "BigQuery: no savepoints" );
        case "setSavepoint":
        case "releaseSavepoint":
          throw new java.sql.SQLFeatureNotSupportedException( "BigQuery: no savepoints" );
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
    Object out = call( m, args );
    Class<?> r = m.getReturnType();
    if ( out != null && WRAPPED.contains( r ) && !name.equals( "unwrap" ) ) {
      Object conn = target instanceof Connection ? proxy : connectionProxy;
      return Proxy.newProxyInstance( Autocommit.class.getClassLoader(), new Class<?>[] { r },
        new Autocommit( out, autoCommit, conn ) );
    }
    return out;
  }

  private Object call( Method m, Object[] args ) throws Throwable {
    try {
      return m.invoke( target, args );
    } catch ( InvocationTargetException e ) {
      throw e.getCause();
    }
  }
}
