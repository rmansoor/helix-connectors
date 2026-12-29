package com.crosswalkdata.helix.connectors.postgresql;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLFeatureNotSupportedException;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * A connection whose {@link DatabaseMetaData} applies name patterns itself (CWBA-1244), for a server that rejects
 * pgjdbc's {@code OPERATOR(pg_catalog.~~)}: see {@link HelixPostgresDriver}.
 *
 * <p>pgjdbc adds {@code OPERATOR(pg_catalog.~~)} to a metadata query only for a pattern that isn't null. So each
 * pattern call here asks pgjdbc with those patterns null, and its result set skips the rows the patterns don't match,
 * with {@code LIKE}'s rules as pgjdbc gives them to the server ({@code %}, {@code _}, {@code \} escapes, case
 * sensitive). Every value, type and getter is pgjdbc's own. The result set only moves forward
 * ({@link ResultSet#TYPE_FORWARD_ONLY}).
 *
 * <p>The cost is that the server sends every row the call can return: {@code getColumns} sends every column of the
 * database, about 3,300 rows (0.2 s) on a small CockroachDB Cloud database.
 *
 * <p>Statements and result sets are pgjdbc's own; their {@code getConnection} gives pgjdbc's connection.
 */
final class PatternMetadata implements InvocationHandler {

  /** The pattern arguments of a call, and the result column each filters. */
  private record Filter( int[] args, String[] columns ) {
    static Filter of( int a, String column ) {
      return new Filter( new int[] { a }, new String[] { column } );
    }

    static Filter of( int a, String ca, int b, String cb ) {
      return new Filter( new int[] { a, b }, new String[] { ca, cb } );
    }

    static Filter of( int a, String ca, int b, String cb, int c, String cc ) {
      return new Filter( new int[] { a, b, c }, new String[] { ca, cb, cc } );
    }
  }

  /**
   * Every pgjdbc 42.7.15 call that writes {@code OPERATOR(pg_catalog.~~)}, by name and number of arguments. The
   * column patterns of getProcedureColumns and getFunctionColumns are pgjdbc's to apply (in Java), so they stay.
   */
  private static final Map<String, Filter> FILTERS = Map.of(
    "getTables/4", Filter.of( 1, "TABLE_SCHEM", 2, "TABLE_NAME" ),
    "getColumns/4", Filter.of( 1, "TABLE_SCHEM", 2, "TABLE_NAME", 3, "COLUMN_NAME" ),
    "getSchemas/2", Filter.of( 1, "TABLE_SCHEM" ),
    "getProcedures/3", Filter.of( 1, "PROCEDURE_SCHEM", 2, "PROCEDURE_NAME" ),
    "getProcedureColumns/4", Filter.of( 1, "PROCEDURE_SCHEM", 2, "PROCEDURE_NAME" ),
    "getFunctions/3", Filter.of( 1, "FUNCTION_SCHEM", 2, "FUNCTION_NAME" ),
    "getFunctionColumns/4", Filter.of( 1, "FUNCTION_SCHEM", 2, "FUNCTION_NAME" ),
    "getTablePrivileges/3", Filter.of( 1, "TABLE_SCHEM", 2, "TABLE_NAME" ),
    "getColumnPrivileges/4", Filter.of( 3, "COLUMN_NAME" ),
    "getUDTs/4", Filter.of( 1, "TYPE_SCHEM", 2, "TYPE_NAME" ) );

  private final Object target;
  /** The connection's proxy, for the metadata to return (null in the connection's own handler). */
  private final Connection connection;

  private PatternMetadata( Object target, Connection connection ) {
    this.target = target;
    this.connection = connection;
  }

  static Connection wrap( Connection c ) {
    return (Connection) Proxy.newProxyInstance( PatternMetadata.class.getClassLoader(),
      new Class<?>[] { Connection.class }, new PatternMetadata( c, null ) );
  }

  @Override
  public Object invoke( Object proxy, Method m, Object[] args ) throws Throwable {
    if ( m.getDeclaringClass() == Object.class ) {
      return switch ( m.getName() ) {
        case "equals" -> proxy == args[ 0 ];
        case "hashCode" -> System.identityHashCode( proxy );
        default -> "Helix(" + target + ")";
      };
    }
    if ( target instanceof Connection && m.getName().equals( "getMetaData" ) ) {
      DatabaseMetaData md = (DatabaseMetaData) call( m, args );
      return md == null ? null : Proxy.newProxyInstance( PatternMetadata.class.getClassLoader(),
        new Class<?>[] { DatabaseMetaData.class }, new PatternMetadata( md, (Connection) proxy ) );
    }
    if ( target instanceof DatabaseMetaData ) {
      if ( m.getName().equals( "getConnection" ) ) {
        return connection;
      }
      Filter f = FILTERS.get( m.getName() + "/" + ( args == null ? 0 : args.length ) );
      if ( f != null ) {
        return filtered( m, args, f );
      }
    }
    return call( m, args );
  }

  private Object filtered( Method m, Object[] args, Filter f ) throws Throwable {
    Object[] asked = args.clone();
    if ( m.getName().equals( "getUDTs" ) && asked[ 2 ] instanceof String name && name.indexOf( '.' ) >= 0 ) {
      // as pgjdbc does: a qualified type name gives the schema, and the schema argument is ignored
      int first = name.indexOf( '.' );
      int last = name.lastIndexOf( '.' );
      asked[ 1 ] = first == last ? name.substring( 0, first ) : name.substring( first + 1, last );
      asked[ 2 ] = name.substring( last + 1 );
    }
    Pattern[] patterns = new Pattern[ f.args().length ];
    boolean any = false;
    for ( int i = 0; i < patterns.length; i++ ) {
      Object p = asked[ f.args()[ i ] ];
      if ( p != null ) {
        patterns[ i ] = like( (String) p );
        asked[ f.args()[ i ] ] = null;
        any = true;
      }
    }
    ResultSet all = (ResultSet) call( m, any ? asked : args );
    if ( !any || all == null ) {
      return all;
    }
    return Proxy.newProxyInstance( PatternMetadata.class.getClassLoader(), new Class<?>[] { ResultSet.class },
      new Skipping( all, f.columns(), patterns ) );
  }

  /** A SQL {@code LIKE} pattern as a regular expression: {@code %}, {@code _} and {@code \} escapes. */
  static Pattern like( String pattern ) {
    StringBuilder re = new StringBuilder();
    StringBuilder literal = new StringBuilder();
    for ( int i = 0; i < pattern.length(); i++ ) {
      char ch = pattern.charAt( i );
      if ( ch == '\\' && i + 1 < pattern.length() ) {
        literal.append( pattern.charAt( ++i ) );
        continue;
      }
      if ( ch == '%' || ch == '_' ) {
        if ( literal.length() > 0 ) {
          re.append( Pattern.quote( literal.toString() ) );
          literal.setLength( 0 );
        }
        re.append( ch == '%' ? ".*" : "." );
      } else {
        literal.append( ch );
      }
    }
    if ( literal.length() > 0 ) {
      re.append( Pattern.quote( literal.toString() ) );
    }
    return Pattern.compile( re.toString(), Pattern.DOTALL );
  }

  private Object call( Method m, Object[] args ) throws Throwable {
    try {
      return m.invoke( target, args );
    } catch ( InvocationTargetException e ) {
      throw e.getCause();
    }
  }

  /** pgjdbc's result set, without the rows the patterns don't match. */
  private static final class Skipping implements InvocationHandler {

    private final ResultSet rs;
    private final String[] columns;
    private final Pattern[] patterns;

    Skipping( ResultSet rs, String[] columns, Pattern[] patterns ) {
      this.rs = rs;
      this.columns = columns;
      this.patterns = patterns;
    }

    @Override
    public Object invoke( Object proxy, Method m, Object[] args ) throws Throwable {
      switch ( m.getName() ) {
        case "equals":
          if ( m.getDeclaringClass() == Object.class ) {
            return proxy == args[ 0 ];
          }
          break;
        case "hashCode":
          return System.identityHashCode( proxy );
        case "toString":
          return "Helix(" + rs + ")";
        case "next":
          while ( rs.next() ) {
            if ( matches() ) {
              return true;
            }
          }
          return false;
        case "first":
          rs.beforeFirst();
          return invoke( proxy, ResultSet.class.getMethod( "next" ), null );
        case "getType":
          return ResultSet.TYPE_FORWARD_ONLY;
        case "previous":
        case "last":
        case "absolute":
        case "relative":
        case "getRow":
        case "isFirst":
        case "isLast":
          throw new SQLFeatureNotSupportedException( "this metadata result set only moves forward" );
        default:
          break;
      }
      try {
        return m.invoke( rs, args );
      } catch ( InvocationTargetException e ) {
        throw e.getCause();
      }
    }

    private boolean matches() throws java.sql.SQLException {
      for ( int i = 0; i < patterns.length; i++ ) {
        if ( patterns[ i ] == null ) {
          continue;
        }
        String v = rs.getString( columns[ i ] );
        if ( v == null || !patterns[ i ].matcher( v ).matches() ) {
          return false;
        }
      }
      return true;
    }
  }
}
