package com.crosswalkdata.helix.connectors.exasol;

import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverPropertyInfo;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;
import java.util.logging.Logger;

/**
 * Exasol's JDBC driver, which the customer installs (CWBA-772), as Helix's JDBC code expects it. The driver is loaded
 * by name from the connector's own class loader, which holds this wrapper and the customer's jar; this package carries
 * no Exasol code.
 *
 * <p>Settings that make the driver write or read files on the Helix server (its debug log, a Kerberos configuration)
 * are refused. A host that never answers fails within the sign-in limit ({@link #reachable}). The connections are
 * {@link Adapted}: dates and timestamps as {@code java.time} values, and Exasol's
 * whole numbers ({@code DECIMAL(p,0)}, p up to 18, which is what Exasol's BIGINT and INTEGER are) as BIGINT.
 *
 * <p>This driver doesn't register itself: the connector registry hands it out.
 */
public final class HelixExasolDriver implements Driver {

  public static final String PREFIX = "jdbc:exa:";
  static final String EXASOL_DRIVER = "com.exasol.jdbc.EXADriver";

  /** Driver settings refused when set at all, lower case: they reach the Helix server's own files. */
  static final Set<String> REFUSED = Set.of( "debug", "logdir", "kerberosconfig", "kerberosrealm", "kerberoshostname",
    "kerberosservicename", "kerberosusername" );

  private final Driver exasol;

  public HelixExasolDriver() {
    this( newDriver() );
  }

  HelixExasolDriver( Driver exasol ) {
    this.exasol = exasol;
  }

  private static Driver newDriver() {
    try {
      return (Driver) Class.forName( EXASOL_DRIVER, true, HelixExasolDriver.class.getClassLoader() ).getConstructor()
        .newInstance();
    } catch ( ReflectiveOperationException | LinkageError e ) {
      throw new IllegalStateException( "Exasol's JDBC driver isn't installed (Plugins > Connector drivers)", e );
    }
  }

  @Override
  public boolean acceptsURL( String url ) {
    return url != null && url.regionMatches( true, 0, PREFIX, 0, PREFIX.length() );
  }

  @Override
  public Connection connect( String url, Properties info ) throws SQLException {
    if ( !acceptsURL( url ) ) {
      return null;
    }
    check( url, info );
    reachable( url, info );
    return Adapted.wrap( exasol.connect( url, info ) );
  }

  /** The sign-in limit when the connection sets none: the connector's connect limit. */
  static final int DEFAULT_CONNECT_MILLIS = 15_000;
  /** One host and a port, as {@code jdbc:exa:host:port[;settings]} gives them (not a range, list or fingerprint). */
  private static final java.util.regex.Pattern ONE_HOST = java.util.regex.Pattern.compile(
    "^jdbc:exa:([A-Za-z0-9][A-Za-z0-9.-]{0,252}|\\[[0-9A-Fa-f:.]+]):(\\d{1,5})(;.*)?$" );

  /**
   * Fails within the sign-in limit when a host takes the connection but never answers. Exasol's driver bounds its TLS
   * handshake by {@code connecttimeout}, except with {@code validateservercertificate=0}, where it waits for ever. The
   * check only asks for an answer: a TLS handshake that fails because the certificate isn't trusted here passes, and the
   * driver then checks the certificate itself. A range or list of hosts, or a host with a fingerprint, is left to the
   * driver.
   */
  static void reachable( String url, Properties info ) throws SQLException {
    java.util.regex.Matcher m = ONE_HOST.matcher( url );
    if ( !m.matches() || m.group( 1 ).contains( ".." ) ) {
      return;
    }
    String host = m.group( 1 ).startsWith( "[" ) ? m.group( 1 ).substring( 1, m.group( 1 ).length() - 1 ) : m.group( 1 );
    int port = Integer.parseInt( m.group( 2 ) );
    int millis = DEFAULT_CONNECT_MILLIS;
    String given = info == null ? null : info.getProperty( "connecttimeout" );
    try {
      if ( given != null && !given.isBlank() && Integer.parseInt( given.trim() ) > 0 ) {
        millis = Integer.parseInt( given.trim() );
      }
    } catch ( NumberFormatException e ) {
      // the driver reports it
    }
    boolean tls = info == null || !"0".equals( String.valueOf( info.getProperty( "encryption", "1" ) ).trim() );
    long until = System.nanoTime() + millis * 1_000_000L;
    try ( java.net.Socket s = new java.net.Socket() ) {
      s.connect( new java.net.InetSocketAddress( host, port ), millis );
      if ( !tls ) {
        return; // the client speaks first: nothing to wait for
      }
      s.setSoTimeout( (int) Math.max( 1, ( until - System.nanoTime() ) / 1_000_000 ) );
      try ( javax.net.ssl.SSLSocket ssl = (javax.net.ssl.SSLSocket) ( (javax.net.ssl.SSLSocketFactory)
        javax.net.ssl.SSLSocketFactory.getDefault() ).createSocket( s, host, port, false ) ) {
        ssl.startHandshake();
      } catch ( javax.net.ssl.SSLException answered ) {
        if ( answered.getCause() instanceof java.net.SocketTimeoutException t ) {
          throw t;
        }
        // the server answered (for example with a certificate this JVM doesn't trust): the driver checks it
      }
    } catch ( java.net.SocketTimeoutException e ) {
      throw new java.sql.SQLTimeoutException( "Exasol: " + host + ":" + port + " didn't answer within " + millis / 1000
        + " s", "08001" );
    } catch ( java.io.IOException e ) {
      throw new SQLException( "Exasol: can't reach " + host + ":" + port + " (" + e.getClass().getSimpleName() + ")",
        "08001" );
    }
  }

  /** Refuses the settings in {@link #REFUSED}, given as properties or in the URL ({@code ;name=value}). */
  static void check( String url, Properties info ) throws SQLException {
    if ( info != null ) {
      for ( String k : info.stringPropertyNames() ) {
        if ( REFUSED.contains( k.toLowerCase( Locale.ROOT ) ) ) {
          throw new SQLException( "Exasol: the setting " + k + " can't be used from Helix", "42000" );
        }
      }
    }
    int semi = url.indexOf( ';' );
    if ( semi >= 0 ) {
      for ( String part : url.substring( semi + 1 ).split( ";" ) ) {
        int eq = part.indexOf( '=' );
        String k = ( eq < 0 ? part : part.substring( 0, eq ) ).trim().toLowerCase( Locale.ROOT );
        if ( REFUSED.contains( k ) ) {
          throw new SQLException( "Exasol: the setting " + k + " can't be used from Helix", "42000" );
        }
      }
    }
  }

  @Override
  public DriverPropertyInfo[] getPropertyInfo( String url, Properties info ) {
    return new DriverPropertyInfo[ 0 ];
  }

  @Override
  public int getMajorVersion() {
    return exasol.getMajorVersion();
  }

  @Override
  public int getMinorVersion() {
    return exasol.getMinorVersion();
  }

  @Override
  public boolean jdbcCompliant() {
    return false;
  }

  @Override
  public Logger getParentLogger() throws SQLFeatureNotSupportedException {
    throw new SQLFeatureNotSupportedException();
  }
}
