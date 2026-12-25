package org.pentaho.helix.connectors.pinot;

import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverPropertyInfo;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Apache Pinot's JDBC driver, which the customer installs (CWBA-772), with the URL and settings built here. The driver
 * is loaded by name from the connector's own class loader, which holds this wrapper and the customer's jar; this package
 * carries no Pinot code.
 *
 * <p>The connection URL is {@code jdbc:pinot://controller-host:port}. Pinot's driver also reads settings from the URL's
 * query string and from properties, and some of them name other servers ({@code brokers}), add HTTP headers
 * ({@code headers.*}) or read TLS key stores from the server's files ({@code pinot.jdbc.tls.*}). So the host must be a
 * plain name or address, and only these settings reach the driver: the user and password (HTTP basic, sent only over
 * TLS, except to a loopback address), the scheme (from {@code tls}), the tenant and the multi-stage engine switch. The
 * wrapper sets the driver's time limits: 15 s to connect and to the controller's answers, an hour for a query. It also
 * turns on Pinot's null handling for every query ({@code enableNullHandling=true}): without it a missing value reads as
 * the column's default, such as the text "null" or 0.
 *
 * <p>This driver doesn't register itself: the connector registry hands it out.
 */
public final class HelixPinotDriver implements Driver {

  public static final String PREFIX = "jdbc:pinot://";
  static final String PINOT_DRIVER = "org.apache.pinot.client.PinotDriver";

  /** Connector settings this wrapper reads, lower case. */
  static final Set<String> OURS = Set.of( "user", "password", "tls", "tenant", "multistage" );
  /** The connector's connect limit (limits.connectTimeoutSeconds). */
  static final int CONNECT_MILLIS = 15_000;
  /** The longest a query may take (limits.queryTimeoutSeconds). */
  static final int QUERY_MILLIS = 3_600_000;

  private static final Pattern URL = Pattern.compile(
    "^([A-Za-z0-9][A-Za-z0-9.-]{0,252}|\\[[0-9A-Fa-f:.]+]):(\\d{1,5})$" );
  private static final Pattern TENANT = Pattern.compile( "^[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}$" );
  private static final Set<String> LOOPBACK = Set.of( "127.0.0.1", "localhost", "[::1]" );

  private final Driver pinot;

  public HelixPinotDriver() {
    this( newDriver() );
  }

  HelixPinotDriver( Driver pinot ) {
    this.pinot = pinot;
  }

  private static Driver newDriver() {
    try {
      return (Driver) Class.forName( PINOT_DRIVER, true, HelixPinotDriver.class.getClassLoader() ).getConstructor()
        .newInstance();
    } catch ( ReflectiveOperationException | LinkageError e ) {
      throw new IllegalStateException( "Pinot's JDBC driver isn't installed (Plugins > Connector drivers)", e );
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
    Prepared p = prepare( url, info );
    return Adapted.wrap( pinot.connect( p.url(), p.props() ), java.time.ZoneOffset.UTC );
  }

  /** What reaches Pinot's driver: its URL and properties. */
  record Prepared( String url, Properties props ) {
  }

  static Prepared prepare( String url, Properties info ) throws SQLException {
    Matcher m = URL.matcher( url.substring( PREFIX.length() ) );
    if ( !m.matches() ) {
      throw new SQLException( "Pinot: the URL must be jdbc:pinot://host:port (the controller)", "08001" );
    }
    String host = m.group( 1 ).toLowerCase( Locale.ROOT );
    int port = Integer.parseInt( m.group( 2 ) );
    if ( port < 1 || port > 65535 ) {
      throw new SQLException( "Pinot: the port must be from 1 to 65535", "08001" );
    }
    Map<String, String> in = new TreeMap<>( String.CASE_INSENSITIVE_ORDER );
    if ( info != null ) {
      for ( String k : info.stringPropertyNames() ) {
        if ( !OURS.contains( k.toLowerCase( Locale.ROOT ) ) ) {
          throw new SQLException( "Pinot: the setting " + k + " can't be used from Helix", "42000" );
        }
        in.put( k, info.getProperty( k ) );
      }
    }
    boolean tls = !"false".equalsIgnoreCase( in.getOrDefault( "tls", "true" ).trim() );
    String user = in.getOrDefault( "user", "" ).trim();
    String password = in.getOrDefault( "password", "" );
    if ( !tls && !password.isEmpty() && !LOOPBACK.contains( host ) ) {
      throw new SQLException( "Pinot: with TLS off the password would travel in plain text; turn TLS on", "28000" );
    }
    if ( !password.isEmpty() && user.isEmpty() ) {
      throw new SQLException( "Pinot: a password needs a user", "28000" );
    }
    String tenant = in.getOrDefault( "tenant", "" ).trim();
    if ( !tenant.isEmpty() && !TENANT.matcher( tenant ).matches() ) {
      throw new SQLException( "Pinot: the tenant may only have letters, digits and _ . -", "42000" );
    }
    Properties out = new Properties();
    if ( !user.isEmpty() ) {
      out.setProperty( "user", user );
      out.setProperty( "password", password );
    }
    out.setProperty( "scheme", tls ? "https" : "http" );
    if ( !tenant.isEmpty() ) {
      out.setProperty( "tenant", tenant );
    }
    out.setProperty( "queryOptions", "enableNullHandling=true" );
    out.setProperty( "useMultistageEngine",
      String.valueOf( "true".equalsIgnoreCase( in.getOrDefault( "multistage", "false" ).trim() ) ) );
    for ( String side : new String[] { "controller", "broker" } ) {
      out.setProperty( side + "ConnectTimeoutMs", String.valueOf( CONNECT_MILLIS ) );
      out.setProperty( side + "HandshakeTimeoutMs", String.valueOf( CONNECT_MILLIS ) );
    }
    out.setProperty( "controllerReadTimeoutMs", String.valueOf( CONNECT_MILLIS ) );
    out.setProperty( "brokerReadTimeoutMs", String.valueOf( QUERY_MILLIS ) );
    return new Prepared( PREFIX + host + ":" + port, out );
  }

  @Override
  public DriverPropertyInfo[] getPropertyInfo( String url, Properties info ) {
    return new DriverPropertyInfo[ 0 ];
  }

  @Override
  public int getMajorVersion() {
    return pinot.getMajorVersion();
  }

  @Override
  public int getMinorVersion() {
    return pinot.getMinorVersion();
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
