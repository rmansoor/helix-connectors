package com.crosswalkdata.helix.connectors.elasticsearch;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.Set;

/**
 * An Elasticsearch connection as Helix's JDBC code expects one, read-only.
 *
 * <ul>
 * <li>Elasticsearch SQL only reads. Helix's code and Kettle's turn autocommit off around their reads, which the driver
 * may refuse, so this connection only remembers the setting, and {@code commit()} and {@code rollback()} have nothing
 * to do. Its metadata says there are no transactions.</li>
 * <li>Writes are refused here, before they reach the cluster: {@code executeUpdate}, {@code executeLargeUpdate} and
 * batches.</li>
 * </ul>
 */
final class Adapted implements InvocationHandler {

  private static final Set<Class<?>> WRAPPED = Set.of( Connection.class, Statement.class, PreparedStatement.class,
    ResultSet.class, DatabaseMetaData.class );
  private static final Set<String> WRITES = Set.of( "executeUpdate", "executeLargeUpdate", "addBatch",
    "executeBatch", "executeLargeBatch" );

  private final Object target;
  /** The connection's proxy, for statements and metadata to return (null in the connection's own handler). */
  private final Object connectionProxy;
  /** What getAutoCommit answers (the connection's handler only). */
  private boolean autoCommit = true;

  private Adapted( Object target, Object connectionProxy ) {
    this.target = target;
    this.connectionProxy = connectionProxy;
  }

  static Connection wrap( Connection c ) {
    return c == null ? null : (Connection) Proxy.newProxyInstance( Adapted.class.getClassLoader(),
      new Class<?>[] { Connection.class }, new Adapted( c, null ) );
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
    if ( ( target instanceof Statement || target instanceof DatabaseMetaData || target instanceof ResultSet )
      && name.equals( "getConnection" ) ) {
      return connectionProxy;
    }
    if ( target instanceof Connection ) {
      switch ( name ) {
        case "setAutoCommit" -> {
          autoCommit = (Boolean) args[ 0 ];
          return null;
        }
        case "getAutoCommit" -> {
          return autoCommit;
        }
        case "commit", "rollback" -> {
          if ( args == null || args.length == 0 ) {
            return null; // nothing was written (see the class comment)
          }
          throw new SQLFeatureNotSupportedException( "Elasticsearch: no savepoints" );
        }
        case "setSavepoint", "releaseSavepoint" -> throw new SQLFeatureNotSupportedException(
          "Elasticsearch: no savepoints" );
        case "isReadOnly" -> {
          return true;
        }
        case "setReadOnly" -> {
          return null; // always read-only
        }
        default -> {
        }
      }
    }
    if ( target instanceof DatabaseMetaData ) {
      switch ( name ) {
        case "supportsTransactions", "supportsMultipleTransactions",
          "supportsDataDefinitionAndDataManipulationTransactions", "supportsDataManipulationTransactionsOnly" -> {
          return false;
        }
        case "getDefaultTransactionIsolation" -> {
          return Connection.TRANSACTION_NONE;
        }
        case "isReadOnly" -> {
          return true;
        }
        default -> {
        }
      }
    }
    if ( target instanceof Statement && WRITES.contains( name ) ) {
      throw new SQLFeatureNotSupportedException( "Elasticsearch: the connection is read-only", "25006" );
    }
    Object out = call( m, args );
    Class<?> r = m.getReturnType();
    if ( out != null && WRAPPED.contains( r ) && !name.equals( "unwrap" ) ) {
      Object conn = target instanceof Connection ? proxy : connectionProxy;
      return Proxy.newProxyInstance( Adapted.class.getClassLoader(), new Class<?>[] { r }, new Adapted( out, conn ) );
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
