package com.crosswalkdata.helix.connectors.spanner;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverPropertyInfo;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Google's open-source Cloud Spanner JDBC driver, with the settings that would reach the server's own files, its own
 * Google identity or other code refused.
 *
 * <p>The URL is {@code jdbc:cloudspanner://host:port/projects/P/instances/I/databases/D}; its own {@code ;key=value}
 * parameters are checked like the connection's properties. Sign-in is a service account key given as JSON text
 * ({@code serviceAccountKey}) or an access token ({@code oauthToken}); without one, the driver would use the
 * server's own Google identity (application default credentials), so a connection without either is refused, except
 * a plain-text one to a local emulator, which takes none. The key is checked to be a {@code service_account} key (other
 * Google credential files can make the client run a program or fetch a URL), written to an owner-only temporary file
 * for the driver to read while connecting, and deleted.
 *
 * <p>Refused: credential files, providers and channel or interceptor classes named in the connection, encoded
 * credentials, client certificates, Spanner Omni sign-in, the emulator auto-configuration (it reads the server's
 * environment) and plain text to anything but a loopback address. Tracing exports are off. (Google's built-in client metrics go to Cloud Monitoring in the connection's
 * own project, with its own credentials; no connection setting turns them off.) The loggers that write gRPC and HTTP headers, the token among them, stay at INFO ({@link #HEADER_LOGS}).
 *
 * <p>Timestamps and the connection check are adapted to what Helix expects (see {@link Adapted}).
 *
 * <p>This driver doesn't register itself: the connector registry hands it out. {@link #close()} closes the driver's
 * pool of Spanner clients and their threads, so the connector can be unloaded.
 */
public final class HelixSpannerDriver implements Driver, AutoCloseable {

  public static final String PREFIX = "jdbc:cloudspanner://";

  /** Refused when set at all (lower case; the driver compares without case). */
  static final Set<String> REFUSED = Set.of( "credentials", "encodedcredentials", "credentialsprovider",
    "channelprovider", "grpc_interceptor_provider", "endpoint", "autoconfigemulator", "clientcertificate", "clientkey",
    "cacertificate", "isexperimentalhost", "type", "username", "openTelemetry".toLowerCase( Locale.ROOT ) );
  /** Set whatever the connection says. */
  static final Map<String, String> FIXED = Map.of( "enableApiTracing", "false", "enableExtendedTracing", "false",
    "enableEndToEndTracing", "false" );
  /** Connector settings this wrapper reads and doesn't pass on. */
  static final Set<String> OURS = Set.of( "user", "password", "serviceaccountkey", "tls", "timeout" );

  /**
   * Loggers that would write request headers, the Authorization header (the access token) among them: gRPC's Netty
   * frame logger and HTTP/2 handlers, Google's HTTP client and the JDK's HttpURLConnection. A log level set for
   * troubleshooting must never write a token, so these stay at INFO. Held so the setting stays (loggers are kept
   * weakly). They are JVM-wide loggers: INFO only hides their request-by-request detail.
   */
  static final List<Logger> HEADER_LOGS = List.of(
    Logger.getLogger( "io.grpc.netty.shaded.io.grpc.netty.NettyClientHandler" ),
    Logger.getLogger( "io.grpc.netty.shaded.io.netty.handler.codec.http2" ),
    Logger.getLogger( "com.google.api.client.http.HttpTransport" ),
    Logger.getLogger( "sun.net.www.protocol.http.HttpURLConnection" ) );

  private static final Pattern URL = Pattern.compile( "^([A-Za-z0-9][A-Za-z0-9.-]{0,252}|\\[::1\\]):(\\d{1,5})"
    + "/projects/([a-z0-9.:-]{1,128})/instances/([a-z0-9-]{1,64})/databases/([A-Za-z0-9_-]{1,128})$" );
  private static final Set<String> LOOPBACK = Set.of( "127.0.0.1", "localhost", "[::1]" );
  private static final Pattern TYPE = Pattern.compile( "\"type\"\\s*:\\s*\"([^\"]*)\"" );

  private final Driver spanner;
  /** Whether connect checks the endpoint answers first (off only in unit tests with a stand-in driver). */
  private final boolean probe;

  public HelixSpannerDriver() {
    this( newSpannerDriver(), true );
  }

  HelixSpannerDriver( Driver spanner, boolean probe ) {
    this.spanner = spanner;
    this.probe = probe;
  }

  private static Driver newSpannerDriver() {
    try {
      return (Driver) Class.forName( "com.google.cloud.spanner.jdbc.JdbcDriver" ).getConstructor().newInstance();
    } catch ( ReflectiveOperationException e ) {
      throw new IllegalStateException( "Google's Spanner driver isn't in the package", e );
    }
  }

  @Override
  public boolean acceptsURL( String url ) {
    return url != null && url.regionMatches( true, 0, "jdbc:cloudspanner:", 0, 18 );
  }

  @Override
  public Connection connect( String url, Properties info ) throws SQLException {
    if ( !acceptsURL( url ) ) {
      return null;
    }
    if ( !url.regionMatches( true, 0, PREFIX, 0, PREFIX.length() ) ) {
      throw new SQLException( "Spanner: the URL must name the endpoint: jdbc:cloudspanner://host:port/projects/...",
        "08001" );
    }
    String rest = url.substring( PREFIX.length() );
    int semi = rest.indexOf( ';' );
    Properties props = new Properties();
    if ( semi >= 0 ) {
      for ( String pair : rest.substring( semi + 1 ).split( ";" ) ) {
        if ( !pair.isBlank() ) {
          int eq = pair.indexOf( '=' );
          props.setProperty( ( eq < 0 ? pair : pair.substring( 0, eq ) ).trim(), eq < 0 ? "" : pair.substring( eq + 1 ) );
        }
      }
      rest = rest.substring( 0, semi );
    }
    if ( info != null ) {
      for ( String k : info.stringPropertyNames() ) {
        props.setProperty( k, info.getProperty( k ) );
      }
    }
    Matcher m = URL.matcher( rest );
    if ( !m.matches() ) {
      throw new SQLException( "Spanner: the URL must be jdbc:cloudspanner://host:port/projects/P/instances/I/databases/D",
        "08001" );
    }
    Prepared p = prepare( m.group( 1 ).toLowerCase( Locale.ROOT ), props );
    try {
      int seconds = seconds( props );
      if ( probe ) {
        reachable( m.group( 1 ), Integer.parseInt( m.group( 2 ) ), seconds );
      }
    } catch ( SQLException e ) {
      deleteKey( p );
      throw e;
    }
    HEADER_LOGS.forEach( l -> l.setLevel( Level.INFO ) );
    String clean = PREFIX + m.group( 1 ) + ":" + m.group( 2 ) + "/projects/" + m.group( 3 ) + "/instances/" + m.group( 4 )
      + "/databases/" + m.group( 5 );
    try {
      return Adapted.wrap( spanner.connect( clean, p.props ) );
    } catch ( SQLException e ) {
      // gRPC's UNAUTHENTICATED or PERMISSION_DENIED inside a connection error: CWBA-1041
      throw SignIn.refused( e, "Spanner refused the service account key or access token, or it has no access to this "
        + "database", java.util.Set.of() );
    } finally {
      deleteKey( p );
    }
  }

  private static void deleteKey( Prepared p ) {
    if ( p.keyFile != null ) {
      try {
        Files.deleteIfExists( p.keyFile );
      } catch ( IOException e ) {
        p.keyFile.toFile().deleteOnExit();
      }
    }
  }

  static int seconds( Properties props ) throws SQLException {
    for ( String k : props.stringPropertyNames() ) {
      if ( k.equalsIgnoreCase( "timeout" ) && !props.getProperty( k ).isBlank() ) {
        try {
          int s = Integer.parseInt( props.getProperty( k ).trim() );
          if ( s >= 1 && s <= 600 ) {
            return s;
          }
        } catch ( NumberFormatException e ) {
          // below
        }
        throw new SQLException( "Spanner: timeout must be 1 to 600 seconds", "42000" );
      }
    }
    return 15;
  }

  /**
   * Opens and closes a TCP connection to the endpoint first, within {@code seconds}. Google's client retries an
   * endpoint that refuses connections until a statement's deadline, so a wrong host or port would keep a connection
   * check waiting; this makes it fail at once. Skipped when a proxy is configured for the endpoint (the client then
   * goes through it).
   */
  static void reachable( String host, int port, int seconds ) throws SQLException {
    String h = host.equals( "[::1]" ) ? "::1" : host;
    try {
      List<java.net.Proxy> proxies = java.net.ProxySelector.getDefault() == null ? List.of()
        : java.net.ProxySelector.getDefault().select( new java.net.URI( "https", null, h, port, null, null, null ) );
      if ( proxies.stream().anyMatch( x -> x.type() != java.net.Proxy.Type.DIRECT ) ) {
        return;
      }
    } catch ( java.net.URISyntaxException | IllegalArgumentException e ) {
      // no proxy decision: try directly
    }
    try ( java.net.Socket s = new java.net.Socket() ) {
      s.connect( new java.net.InetSocketAddress( h, port ), seconds * 1000 );
    } catch ( java.net.SocketTimeoutException e ) {
      throw new java.sql.SQLTimeoutException( "Spanner: " + host + ":" + port + " didn't answer within " + seconds
        + " s", "08001" );
    } catch ( IOException e ) {
      throw new SQLException( "Spanner: can't reach " + host + ":" + port + " (" + e.getClass().getSimpleName() + ")",
        "08001" );
    }
  }

  record Prepared( Properties props, Path keyFile ) {
  }

  /** The properties as they reach Google's driver: refused ones fail, fixed ones are set, sign-in is checked. */
  static Prepared prepare( String host, Properties in ) throws SQLException {
    Map<String, String> byKey = new TreeMap<>( String.CASE_INSENSITIVE_ORDER );
    for ( String k : in.stringPropertyNames() ) {
      if ( REFUSED.contains( k.toLowerCase( Locale.ROOT ) ) ) {
        throw new SQLException( "Spanner: the setting " + k + " can't be used from Helix", "42000" );
      }
      byKey.put( k, in.getProperty( k ) );
    }
    Properties out = new Properties();
    byKey.forEach( ( k, v ) -> {
      String key = k.toLowerCase( Locale.ROOT );
      boolean fixed = FIXED.keySet().stream().anyMatch( f -> f.equalsIgnoreCase( k ) );
      if ( !fixed && !OURS.contains( key ) && !key.equals( "useplaintext" ) && v != null && !v.isEmpty() ) {
        out.setProperty( k, v );
      }
    } );
    boolean plain = "false".equalsIgnoreCase( byKey.getOrDefault( "tls", "true" ).trim() )
      || "true".equalsIgnoreCase( byKey.getOrDefault( "usePlainText", "false" ).trim() );
    if ( plain ) {
      if ( !LOOPBACK.contains( host ) ) {
        throw new SQLException( "Spanner: TLS can be turned off only for a local emulator (127.0.0.1 or localhost)",
          "42000" );
      }
      out.setProperty( "usePlainText", "true" );
    }
    FIXED.forEach( out::setProperty );
    String key = byKey.getOrDefault( "serviceAccountKey", "" ).trim();
    String token = byKey.getOrDefault( "oauthToken", "" ).trim();
    if ( !key.isEmpty() ) {
      Matcher t = TYPE.matcher( key );
      if ( !key.startsWith( "{" ) || !t.find() || !t.group( 1 ).equals( "service_account" ) ) {
        throw new SQLException( "Spanner: give a service account key (its JSON text, type service_account)", "28000" );
      }
      out.remove( "oauthToken" );
      Path file = writeKey( key );
      out.setProperty( "credentials", file.toString() );
      return new Prepared( out, file );
    }
    if ( token.isEmpty() && !plain ) {
      throw new SQLException( "Spanner: sign in with a service account key or an access token", "28000" );
    }
    return new Prepared( out, null );
  }

  private static Path writeKey( String key ) {
    try {
      Path f;
      try {
        f = Files.createTempFile( "helix-spanner-", ".json",
          PosixFilePermissions.asFileAttribute( PosixFilePermissions.fromString( "rw-------" ) ) );
      } catch ( UnsupportedOperationException notPosix ) {
        f = Files.createTempFile( "helix-spanner-", ".json" );
      }
      Files.writeString( f, key, StandardCharsets.UTF_8 );
      return f;
    } catch ( IOException e ) {
      throw new UncheckedIOException( "Spanner: couldn't hand the key to the driver", e );
    }
  }

  /** Closes the driver's pool of Spanner clients (and their gRPC channels and threads). */
  @Override
  public void close() {
    try {
      Class.forName( "com.google.cloud.spanner.connection.SpannerPool", true, spanner.getClass().getClassLoader() )
        .getMethod( "closeSpannerPool" ).invoke( null );
    } catch ( ReflectiveOperationException | RuntimeException e ) {
      Logger.getLogger( HelixSpannerDriver.class.getName() ).fine( "closing the Spanner pool: " + e );
    }
  }

  @Override
  public DriverPropertyInfo[] getPropertyInfo( String url, Properties info ) {
    return new DriverPropertyInfo[ 0 ];
  }

  @Override
  public int getMajorVersion() {
    return spanner.getMajorVersion();
  }

  @Override
  public int getMinorVersion() {
    return spanner.getMinorVersion();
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
