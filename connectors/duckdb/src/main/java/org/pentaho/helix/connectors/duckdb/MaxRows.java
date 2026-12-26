package org.pentaho.helix.connectors.duckdb;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * Makes {@link Statement#setMaxRows(int)} work. DuckDB's driver accepts the call and ignores it, but Helix limits
 * previews, samples and reads with it (Datasets, the data source wizard, the connector read with a limit), so
 * without this a sample of a large table would fetch all of it.
 *
 * <p>The connection, its statements and their result sets are wrapped. A statement remembers its maximum, and its
 * result sets stop after that many rows. Everything else goes straight to DuckDB.
 */
final class MaxRows {

  private MaxRows() {
  }

  static Connection wrap( Connection c ) {
    return wrap( c, false );
  }

  /** {@code noAttach}: every ATTACH is refused (a connection with the iceberg extension, CWBA-790). */
  static Connection wrap( Connection c, boolean noAttach ) {
    return proxy( Connection.class, c, new ConnectionHandler( c, noAttach ) );
  }

  private static <T> T proxy( Class<T> type, Object target, InvocationHandler h ) {
    return type.cast( Proxy.newProxyInstance( MaxRows.class.getClassLoader(), new Class<?>[] { type }, h ) );
  }

  private static Object call( Object target, Method m, Object[] args ) throws Throwable {
    try {
      return m.invoke( target, args );
    } catch ( InvocationTargetException e ) {
      throw e.getCause();
    }
  }

  /** unwrap/isWrapperFor on the proxy: DuckDB's own object, or the proxy itself. */
  private static Object wrapper( Object self, Object target, Method m, Object[] args ) throws Throwable {
    Class<?> want = (Class<?>) args[ 0 ];
    if ( m.getName().equals( "isWrapperFor" ) ) {
      return want.isInstance( self ) || want.isInstance( target ) || (Boolean) call( target, m, args );
    }
    if ( want.isInstance( self ) ) {
      return self;
    }
    return want.isInstance( target ) ? target : call( target, m, args );
  }

  private static final class ConnectionHandler implements InvocationHandler {
    private final Connection target;
    private final boolean noAttach;

    ConnectionHandler( Connection target, boolean noAttach ) {
      this.target = target;
      this.noAttach = noAttach;
    }

    @Override
    public Object invoke( Object self, Method m, Object[] args ) throws Throwable {
      switch ( m.getName() ) {
        case "unwrap", "isWrapperFor" -> {
          return wrapper( self, target, m, args );
        }
        case "equals" -> {
          return self == args[ 0 ];
        }
        case "hashCode" -> {
          return System.identityHashCode( self );
        }
        default -> {
        }
      }
      guard( m, args, noAttach );
      Object r = call( target, m, args );
      if ( r instanceof CallableStatement s ) {
        return proxy( CallableStatement.class, s, new StatementHandler( s, (Connection) self, noAttach ) );
      }
      if ( r instanceof PreparedStatement s ) {
        return proxy( PreparedStatement.class, s, new StatementHandler( s, (Connection) self, noAttach ) );
      }
      if ( r instanceof Statement s ) {
        return proxy( Statement.class, s, new StatementHandler( s, (Connection) self, noAttach ) );
      }
      return r;
    }
  }

  /** CWBA-790: SQL that makes, changes or drops a secret is refused before DuckDB sees it ({@link SecretGuard}). */
  static void guard( Method m, Object[] args, boolean noAttach ) throws SQLException {
    if ( args != null && args.length > 0 && args[ 0 ] instanceof String sql ) {
      switch ( m.getName() ) {
        case "prepareStatement", "prepareCall", "nativeSQL", "execute", "executeQuery", "executeUpdate",
          "executeLargeUpdate", "addBatch" -> SecretGuard.check( sql, noAttach );
        default -> {
        }
      }
    }
  }

  private static final class StatementHandler implements InvocationHandler {
    private final Statement target;
    private final Connection connection;
    private final boolean noAttach;
    private int max;

    StatementHandler( Statement target, Connection connection, boolean noAttach ) {
      this.target = target;
      this.connection = connection;
      this.noAttach = noAttach;
    }

    @Override
    public Object invoke( Object self, Method m, Object[] args ) throws Throwable {
      switch ( m.getName() ) {
        case "setMaxRows" -> {
          int n = (Integer) args[ 0 ];
          if ( n < 0 ) {
            throw new SQLException( "the maximum number of rows can't be negative", "22023" );
          }
          max = n;
          return null;
        }
        case "setLargeMaxRows" -> {
          long n = (Long) args[ 0 ];
          if ( n < 0 ) {
            throw new SQLException( "the maximum number of rows can't be negative", "22023" );
          }
          max = (int) Math.min( Integer.MAX_VALUE, n );
          return null;
        }
        case "getMaxRows" -> {
          return max;
        }
        case "getLargeMaxRows" -> {
          return (long) max;
        }
        case "getConnection" -> {
          return connection;
        }
        case "unwrap", "isWrapperFor" -> {
          return wrapper( self, target, m, args );
        }
        case "equals" -> {
          return self == args[ 0 ];
        }
        case "hashCode" -> {
          return System.identityHashCode( self );
        }
        default -> {
        }
      }
      guard( m, args, noAttach );
      Object r = call( target, m, args );
      if ( r instanceof ResultSet rs ) {
        return proxy( ResultSet.class, rs, new ResultSetHandler( rs, max, (Statement) self ) );
      }
      return r;
    }
  }

  private static final class ResultSetHandler implements InvocationHandler {
    private final ResultSet target;
    private final int max;
    private final Statement statement;
    private int read;

    ResultSetHandler( ResultSet target, int max, Statement statement ) {
      this.target = target;
      this.max = max;
      this.statement = statement;
    }

    @Override
    public Object invoke( Object self, Method m, Object[] args ) throws Throwable {
      switch ( m.getName() ) {
        case "next" -> {
          if ( max > 0 && read >= max ) {
            return false;
          }
          boolean more = (Boolean) call( target, m, args );
          if ( more ) {
            read++;
          }
          return more;
        }
        case "getStatement" -> {
          return statement;
        }
        case "unwrap", "isWrapperFor" -> {
          return wrapper( self, target, m, args );
        }
        case "equals" -> {
          return self == args[ 0 ];
        }
        case "hashCode" -> {
          return System.identityHashCode( self );
        }
        default -> {
          return call( target, m, args );
        }
      }
    }
  }
}
