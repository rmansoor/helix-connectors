package com.crosswalkdata.helix.connectors.druid;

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
 * Apache Druid's SQL through Apache Calcite Avatica's JDBC driver, with the URL built here.
 *
 * <p>The connection URL is {@code jdbc:druid://host:port}. This wrapper builds Avatica's own URL from it,
 * {@code jdbc:avatica:remote:url=https://host:port/druid/v2/sql/avatica/;serialization=json}. Avatica reads settings
 * after a {@code ;}, and some of them name classes it loads ({@code httpclient_impl}, {@code httpclient_factory}),
 * files ({@code truststore}, {@code keystore}, {@code keytab}) or other servers. So the host must be a plain name or
 * address, and only the settings in {@link #PASSED} reach Avatica. Sign-in is a user and password (HTTP basic), sent
 * only over TLS, except to a loopback address.
 *
 * <p>This driver doesn't register itself: the connector registry hands it out.
 */
public final class HelixDruidDriver implements Driver {

  public static final String PREFIX = "jdbc:druid://";
  static final String AVATICA_DRIVER = "org.apache.calcite.avatica.remote.Driver";

  /** Connector settings this wrapper reads, lower case. */
  static final Set<String> OURS = Set.of( "user", "password", "tls", "path" );
  /** Druid settings passed on as they are, lower case to Avatica's name. */
  static final Map<String, String> PASSED = Map.of( "timezone", "timeZone" );
  private static final Pattern URL = Pattern.compile(
    "^([A-Za-z0-9][A-Za-z0-9.-]{0,252}|\\[[0-9A-Fa-f:.]+]):(\\d{1,5})$" );
  private static final Pattern PATH = Pattern.compile( "^/?[A-Za-z0-9._~-]+(/[A-Za-z0-9._~-]+)*/?$" );
  private static final Set<String> LOOPBACK = Set.of( "127.0.0.1", "localhost", "[::1]" );
  static final String DEFAULT_PATH = "/druid/v2/sql/avatica/";
  /** The connector's connect limit (limits.connectTimeoutSeconds). */
  static final int CONNECT_MILLIS = 15_000;
  /** The longest a query may take (limits.queryTimeoutSeconds); Avatica's own default is 3 minutes. */
  static final int RESPONSE_MILLIS = 3_600_000;

  private final Driver avatica;

  public HelixDruidDriver() {
    this( newDriver() );
  }

  HelixDruidDriver( Driver avatica ) {
    this.avatica = avatica;
  }

  private static Driver newDriver() {
    try {
      return (Driver) Class.forName( AVATICA_DRIVER, true, HelixDruidDriver.class.getClassLoader() ).getConstructor()
        .newInstance();
    } catch ( ReflectiveOperationException | LinkageError e ) {
      throw new IllegalStateException( "Avatica's JDBC driver isn't in the package", e );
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
    reachable( p.host(), p.port(), p.tls() );
    return Adapted.wrap( avatica.connect( p.url(), p.props() ), p.zone() );
  }

  /** What reaches Avatica: its URL and properties. */
  record Prepared( String url, Properties props, String host, int port, boolean tls, java.time.ZoneId zone ) {
  }

  static Prepared prepare( String url, Properties info ) throws SQLException {
    Matcher m = URL.matcher( url.substring( PREFIX.length() ) );
    if ( !m.matches() ) {
      throw new SQLException( "Druid: the URL must be jdbc:druid://host:port", "08001" );
    }
    String host = m.group( 1 ).toLowerCase( Locale.ROOT );
    int port = Integer.parseInt( m.group( 2 ) );
    if ( port < 1 || port > 65535 ) {
      throw new SQLException( "Druid: the port must be from 1 to 65535", "08001" );
    }
    Map<String, String> in = new TreeMap<>( String.CASE_INSENSITIVE_ORDER );
    if ( info != null ) {
      for ( String k : info.stringPropertyNames() ) {
        String key = k.toLowerCase( Locale.ROOT );
        if ( !OURS.contains( key ) && !PASSED.containsKey( key ) ) {
          throw new SQLException( "Druid: the setting " + k + " can't be used from Helix", "42000" );
        }
        in.put( key, info.getProperty( k ) );
      }
    }
    boolean tls = !"false".equalsIgnoreCase( in.getOrDefault( "tls", "true" ).trim() );
    String user = in.getOrDefault( "user", "" ).trim();
    String password = in.getOrDefault( "password", "" );
    if ( !tls && !password.isEmpty() && !LOOPBACK.contains( host ) ) {
      throw new SQLException( "Druid: with TLS off the password would travel in plain text; turn TLS on", "28000" );
    }
    if ( !password.isEmpty() && user.isEmpty() ) {
      throw new SQLException( "Druid: a password needs a user", "28000" );
    }
    String path = in.getOrDefault( "path", "" ).trim();
    if ( path.isEmpty() ) {
      path = DEFAULT_PATH;
    } else if ( !PATH.matcher( path ).matches() ) {
      throw new SQLException( "Druid: the path may only have letters, digits and - . _ ~ /", "42000" );
    }
    path = ( path.startsWith( "/" ) ? "" : "/" ) + path + ( path.endsWith( "/" ) ? "" : "/" );
    Properties out = new Properties();
    for ( Map.Entry<String, String> e : PASSED.entrySet() ) {
      String v = in.get( e.getKey() );
      if ( v != null && !v.isBlank() ) {
        if ( v.indexOf( ';' ) >= 0 ) {
          throw new SQLException( "Druid: " + e.getKey() + " can't contain ;", "42000" );
        }
        out.setProperty( e.getValue(), v.trim() );
      }
    }
    if ( !user.isEmpty() ) {
      out.setProperty( "authentication", "BASIC" );
      out.setProperty( "avatica_user", user );
      out.setProperty( "avatica_password", password );
    }
    out.setProperty( "serialization", "json" );
    out.setProperty( "http_connection_timeout", String.valueOf( CONNECT_MILLIS ) );
    out.setProperty( "http_response_timeout", String.valueOf( RESPONSE_MILLIS ) );
    String clean = "jdbc:avatica:remote:url=" + ( tls ? "https://" : "http://" ) + host + ":" + port + path;
    java.time.ZoneId zone;
    try {
      zone = java.time.ZoneId.of( out.getProperty( "timeZone", "UTC" ) );
    } catch ( java.time.DateTimeException e ) {
      throw new SQLException( "Druid: unknown time zone " + out.getProperty( "timeZone" ), "42000" );
    }
    out.setProperty( "timeZone", zone.getId() );
    return new Prepared( clean, out, host, port, tls, zone );
  }

  /**
   * Fails at once when nothing answers, or within the connect limit when something takes the connection but never
   * answers: Avatica's first request (opening the connection) would wait for the whole response timeout. The check
   * only asks for an answer: a TLS handshake whose certificate check fails, or any HTTP answer, passes, and Avatica
   * then gives the real error.
   */
  static void reachable( String host, int port, boolean tls ) throws SQLException {
    String h = host.startsWith( "[" ) ? host.substring( 1, host.length() - 1 ) : host;
    try {
      java.util.List<java.net.Proxy> proxies = java.net.ProxySelector.getDefault() == null ? java.util.List.of()
        : java.net.ProxySelector.getDefault().select( new java.net.URI( tls ? "https" : "http", null, h, port, null,
        null, null ) );
      if ( proxies.stream().anyMatch( x -> x.type() != java.net.Proxy.Type.DIRECT ) ) {
        return;
      }
    } catch ( java.net.URISyntaxException | IllegalArgumentException e ) {
      // no proxy decision: try directly
    }
    long until = System.nanoTime() + CONNECT_MILLIS * 1_000_000L;
    try ( java.net.Socket s = new java.net.Socket() ) {
      s.connect( new java.net.InetSocketAddress( h, port ), CONNECT_MILLIS );
      s.setSoTimeout( (int) Math.max( 1, ( until - System.nanoTime() ) / 1_000_000 ) );
      if ( tls ) {
        try ( javax.net.ssl.SSLSocket ssl = (javax.net.ssl.SSLSocket) ( (javax.net.ssl.SSLSocketFactory)
          javax.net.ssl.SSLSocketFactory.getDefault() ).createSocket( s, h, port, false ) ) {
          ssl.startHandshake();
        } catch ( javax.net.ssl.SSLException answered ) {
          if ( answered.getCause() instanceof java.net.SocketTimeoutException t ) {
            throw t;
          }
          // the server answered (for example with a certificate this JVM doesn't trust): Avatica checks it
        }
      } else {
        s.getOutputStream().write( "HEAD / HTTP/1.0\r\n\r\n".getBytes( java.nio.charset.StandardCharsets.US_ASCII ) );
        s.getOutputStream().flush();
        s.getInputStream().read();
      }
    } catch ( java.net.SocketTimeoutException e ) {
      throw new java.sql.SQLTimeoutException( "Druid: " + host + ":" + port + " didn't answer within "
        + CONNECT_MILLIS / 1000 + " s", "08001" );
    } catch ( java.io.IOException e ) {
      throw new SQLException( "Druid: can't reach " + host + ":" + port + " (" + e.getClass().getSimpleName() + ")",
        "08001" );
    }
  }

  @Override
  public DriverPropertyInfo[] getPropertyInfo( String url, Properties info ) {
    return new DriverPropertyInfo[ 0 ];
  }

  @Override
  public int getMajorVersion() {
    return avatica.getMajorVersion();
  }

  @Override
  public int getMinorVersion() {
    return avatica.getMinorVersion();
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
