package com.crosswalkdata.helix.connectors.bigqueryjdbc;

import java.lang.reflect.Method;
import java.sql.SQLException;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Tells a refused sign-in apart from a network failure (CWBA-1041). HTTP and gRPC drivers report a wrong token,
 * password or key as a connection error (SQLState 08xxx), with the HTTP 401 or 403 (or gRPC's UNAUTHENTICATED or
 * PERMISSION_DENIED) only in a cause. Helix reads 08xxx as "no database answers", so this finds the refusal in the
 * cause chain and reports it as SQLState 28000 (invalid authorization), with the original kept as the cause.
 */
final class SignIn {

  /** HTTP 401 or 403, an invalid token, or gRPC's refusal, in a message. */
  static final Pattern REFUSED = Pattern.compile( "(?i)(\\bHTTP\\b[^\\n]{0,40}?\\b40[13]\\b|\\b40[13]\\s*[-:]?\\s*"
    + "(Unauthori[sz]ed|Forbidden)\\b|\\binvalid access token\\b|\\bUNAUTHENTICATED\\b|\\bPERMISSION_DENIED\\b)" );
  private static final String[] STATUS_METHODS = { "getStatusCode", "getHttpStatusCode", "statusCode", "getCode" };
  private static final int MAX_DEPTH = 32;

  private SignIn() {
  }

  /**
   * {@code e} as a refused sign-in (SQLState 28000, {@code message}, {@code e} as its cause) when its chain shows one;
   * else {@code e} itself. A chain that already says 28xxx is left as it is.
   */
  static SQLException refused( SQLException e, String message, Set<Integer> vendorCodes ) {
    if ( e.getSQLState() != null && e.getSQLState().startsWith( "28" ) ) {
      return e;
    }
    return found( e, vendorCodes, Collections.newSetFromMap( new IdentityHashMap<>() ), 0 )
      ? new SQLException( message, "28000", e ) : e;
  }

  private static boolean found( Throwable t, Set<Integer> vendorCodes, Set<Throwable> seen, int depth ) {
    if ( t == null || depth > MAX_DEPTH || !seen.add( t ) ) {
      return false;
    }
    if ( t instanceof SQLException s ) {
      if ( s.getSQLState() != null && s.getSQLState().startsWith( "28" ) || vendorCodes.contains( s.getErrorCode() ) ) {
        return true;
      }
      if ( found( s.getNextException(), vendorCodes, seen, depth + 1 ) ) {
        return true;
      }
    }
    if ( status( t ) || t.getMessage() != null && REFUSED.matcher( t.getMessage() ).find() ) {
      return true;
    }
    return found( t.getCause(), vendorCodes, seen, depth + 1 );
  }

  /** Whether {@code t} has an HTTP status of 401 or 403, or a gRPC code of UNAUTHENTICATED or PERMISSION_DENIED. */
  static boolean status( Throwable t ) {
    for ( String name : STATUS_METHODS ) {
      try {
        Method m = t.getClass().getMethod( name );
        if ( m.getParameterCount() != 0 ) {
          continue;
        }
        Object v = m.invoke( t );
        if ( v instanceof Integer i && ( i == 401 || i == 403 ) ) {
          return true;
        }
        if ( v instanceof Enum<?> c && ( c.name().equals( "UNAUTHENTICATED" ) || c.name().equals( "PERMISSION_DENIED" ) ) ) {
          return true;
        }
      } catch ( ReflectiveOperationException | RuntimeException | LinkageError ignored ) {
        // not this kind of exception
      }
    }
    return false;
  }
}
