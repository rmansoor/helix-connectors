package com.crosswalkdata.helix.connectors.opensearch;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLDataException;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoField;
import java.util.Set;

/**
 * An OpenSearch connection as Helix's JDBC code expects one: the driver won't return a date or time column as a
 * {@code java.time} value (it fails, and on a missing value it throws a NullPointerException). OpenSearch keeps dates
 * in UTC and sends them as {@code yyyy-MM-dd HH:mm:ss[.fraction]} text, so this reads that text: a missing value is
 * null, a {@link LocalDateTime} is the UTC time, an {@link OffsetDateTime} the same time at UTC. The driver also takes
 * {@code setMaxRows} but ignores it; Helix's previews and Kettle rely on it, so a result set here stops after the
 * statement's limit. It won't return a number as a {@link java.math.BigDecimal} either, which Helix's datasets read
 * whole and decimal numbers as, so this reads the number's text.
 *
 * <p>The driver refuses to turn autocommit off, which Helix's code and Kettle's do around their reads. OpenSearch's SQL
 * only reads, so this connection only remembers the setting, and {@code commit()} and {@code rollback()} have nothing
 * to do. Its metadata says there are no transactions.
 */
final class Adapted implements InvocationHandler {

  private static final Set<Class<?>> WRAPPED = Set.of( Connection.class, Statement.class, PreparedStatement.class,
    ResultSet.class, DatabaseMetaData.class );
  private static final Set<Class<?>> TIME = Set.of( LocalDateTime.class, LocalDate.class, LocalTime.class,
    OffsetDateTime.class );
  private static final DateTimeFormatter WHEN = new DateTimeFormatterBuilder().append( DateTimeFormatter.ISO_LOCAL_DATE )
    .optionalStart().appendLiteral( ' ' ).optionalEnd().optionalStart().appendLiteral( 'T' ).optionalEnd()
    .optionalStart().append( DateTimeFormatter.ISO_LOCAL_TIME ).optionalEnd().optionalStart().appendLiteral( 'Z' )
    .optionalEnd().parseDefaulting( ChronoField.HOUR_OF_DAY, 0 ).toFormatter();

  private final Object target;
  /** The connection's proxy, for statements and metadata to return (null in the connection's own handler). */
  private final Object connectionProxy;
  /** What getAutoCommit answers (the connection's handler only). */
  private boolean autoCommit = true;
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
    if ( ( target instanceof Statement || target instanceof DatabaseMetaData || target instanceof ResultSet )
      && ( name.equals( "getConnection" ) ) ) {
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
          throw new java.sql.SQLFeatureNotSupportedException( "OpenSearch: no savepoints" );
        }
        case "setSavepoint", "releaseSavepoint" -> throw new java.sql.SQLFeatureNotSupportedException(
          "OpenSearch: no savepoints" );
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
        default -> {
        }
      }
    }
    if ( target instanceof Statement ) {
      switch ( name ) {
        case "setMaxRows", "setLargeMaxRows" -> {
          long max = ( (Number) args[ 0 ] ).longValue();
          if ( max < 0 ) {
            throw new java.sql.SQLException( "maxRows is negative" );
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
      && TIME.contains( args[ 1 ] ) ) {
      String text = (String) call( m.getDeclaringClass().getMethod( "getString", m.getParameterTypes()[ 0 ] ),
        new Object[] { args[ 0 ] } );
      return time( text, (Class<?>) args[ 1 ] );
    }
    if ( target instanceof ResultSet && name.equals( "getBigDecimal" ) && args != null ) {
      String text = (String) call( m.getDeclaringClass().getMethod( "getString", m.getParameterTypes()[ 0 ] ),
        new Object[] { args[ 0 ] } );
      return decimal( text, args.length > 1 ? (Integer) args[ 1 ] : null );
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

  static java.math.BigDecimal decimal( String text, Integer scale ) throws SQLDataException {
    if ( text == null ) {
      return null;
    }
    try {
      java.math.BigDecimal d = new java.math.BigDecimal( text.trim() );
      return scale == null ? d : d.setScale( scale, java.math.RoundingMode.HALF_UP );
    } catch ( NumberFormatException e ) {
      throw new SQLDataException( "OpenSearch: '" + ( text.length() > 40 ? text.substring( 0, 40 ) + "…" : text )
        + "' isn't a number" );
    }
  }

  static Object time( String text, Class<?> type ) throws SQLDataException {
    if ( text == null ) {
      return null;
    }
    try {
      String t = text.trim();
      if ( type == LocalTime.class ) {
        return LocalTime.parse( t.length() > 10 && t.charAt( 10 ) == ' ' ? t.substring( 11 ) : t );
      }
      LocalDateTime at = LocalDateTime.parse( t, WHEN );
      if ( type == LocalDate.class ) {
        return at.toLocalDate();
      }
      return type == OffsetDateTime.class ? at.atOffset( ZoneOffset.UTC ) : at;
    } catch ( DateTimeParseException e ) {
      throw new SQLDataException( "OpenSearch: '" + ( text.length() > 40 ? text.substring( 0, 40 ) + "…" : text )
        + "' isn't a " + type.getSimpleName() );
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
