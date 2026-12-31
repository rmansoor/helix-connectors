package com.crosswalkdata.helix.connectors.opensearch;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverPropertyInfo;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.Collection;
import java.util.HexFormat;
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
 * OpenSearch's open-source SQL JDBC driver, with the settings that would reach the server's own files, its own AWS
 * identity or other code refused.
 *
 * <p>The URL is {@code jdbc:opensearch://host:port[/path]}: the wrapper adds {@code https://} (or {@code http://} with
 * TLS off) and passes only the settings it knows. Sign-in is a user and password (HTTP basic) or none; AWS SigV4 is
 * refused, as it signs with the server's own AWS identity (and the AWS SDK isn't in the package). Certificates are
 * always checked, host names included; a private CA is given as PEM text ({@code caCertificate}), put in an
 * owner-only temporary trust store while the driver connects, and deleted. Refused: trust store and key store files,
 * trusting self-signed certificates, turning host name checks off, the driver's own log file, SSH tunnels and
 * credential provider classes. Plain HTTP sends no password except to a loopback address.
 *
 * <p>No request goes out without the credentials (CWBA-1265): the driver's own transport would send each one without
 * them first and wait for the 401 challenge, and the security plugin counts each 401 as a failed sign-in (Amazon
 * OpenSearch Service blocks the user after about ten). The driver connects through {@link PreemptiveAuthDriver}, and
 * the reachability check signs in too.
 *
 * <p>Apache HttpClient's header and wire loggers would write the Authorization header; they stay at INFO
 * ({@link #HEADER_LOGS}).
 *
 * <p>This driver doesn't register itself: the connector registry hands it out.
 */
public final class HelixOpenSearchDriver implements Driver {

  public static final String PREFIX = "jdbc:opensearch://";

  /** Settings passed on to OpenSearch's driver, lower case (it compares without case). */
  static final Map<String, String> PASSED = Map.of( "user", "user", "password", "password", "fetchsize", "fetchSize",
    "requestcompression", "requestCompression" );
  /** Connector settings this wrapper reads and doesn't pass on as they are (the URL names the host and port). */
  static final Set<String> OURS = Set.of( "tls", "cacertificate", "path", "timeout", "host", "port" );
  /** Driver settings refused when set at all, lower case. */
  static final Set<String> REFUSED = Set.of( "auth", "awscredentialsprovider", "region", "truststorelocation",
    "truststorepassword", "truststoretype", "keystorelocation", "keystorepassword", "keystoretype", "trustselfsigned",
    "hostnameverification", "logoutput", "loglevel", "tunnelhost", "usessl", "logintimeout" );

  /**
   * Apache HttpClient's loggers that write request headers (the Authorization header among them) and bodies, through
   * commons-logging to java.util.logging. Held so the setting stays (loggers are kept weakly).
   */
  static final List<Logger> HEADER_LOGS = List.of( Logger.getLogger( "org.apache.http.headers" ),
    Logger.getLogger( "org.apache.http.wire" ), Logger.getLogger( "sun.net.www.protocol.http.HttpURLConnection" ) );

  private static final Pattern URL = Pattern.compile( "^([A-Za-z0-9][A-Za-z0-9.-]{0,252}|\\[[0-9A-Fa-f:.]+]):(\\d{1,5})"
    + "(/[A-Za-z0-9._~/-]{0,200})?$" );
  private static final Pattern PATH = Pattern.compile( "^/?[A-Za-z0-9._~-]+(/[A-Za-z0-9._~-]+)*/?$" );
  private static final Set<String> LOOPBACK = Set.of( "127.0.0.1", "localhost", "[::1]" );

  private final Driver opensearch;
  private final boolean probe;

  public HelixOpenSearchDriver() {
    this( newDriver(), true );
  }

  HelixOpenSearchDriver( Driver opensearch, boolean probe ) {
    this.opensearch = opensearch;
    this.probe = probe;
  }

  private static Driver newDriver() {
    try {
      Class.forName( "org.opensearch.jdbc.Driver" );
      Driver d = new PreemptiveAuthDriver();
      noThreadLocalBuffers();
      return d;
    } catch ( ReflectiveOperationException | LinkageError e ) {
      throw new IllegalStateException( "OpenSearch's JDBC driver isn't in the package", e );
    }
  }

  /**
   * The driver reads every answer with one shared Jackson mapper, whose buffers Jackson by default keeps per thread
   * (a ThreadLocal of a SoftReference). Each server thread that ran a query would then hold this connector's class
   * loader after an unload, until memory runs short. A bounded shared pool instead keeps no thread-locals.
   */
  static void noThreadLocalBuffers() {
    try {
      java.lang.reflect.Field f = Class.forName( "org.opensearch.jdbc.protocol.http.JsonHttpProtocol" )
        .getDeclaredField( "mapper" );
      f.setAccessible( true );
      ( (com.fasterxml.jackson.databind.ObjectMapper) f.get( null ) ).getFactory()
        .setRecyclerPool( com.fasterxml.jackson.core.util.JsonRecyclerPools.newBoundedPool( 16 ) );
    } catch ( ReflectiveOperationException | RuntimeException | LinkageError e ) {
      // another driver version: it works as before, and an unload may wait for the next memory shortage
    }
  }

  @Override
  public boolean acceptsURL( String url ) {
    return url != null && url.regionMatches( true, 0, "jdbc:opensearch:", 0, 16 );
  }

  /** What reaches OpenSearch's driver: its URL, its properties and a trust store file to delete afterwards. */
  record Prepared( String url, Properties props, Path trustStore, String host, int port, int seconds, boolean tls ) {
  }

  @Override
  public Connection connect( String url, Properties info ) throws SQLException {
    if ( !acceptsURL( url ) ) {
      return null;
    }
    Prepared p = prepare( url, info );
    try {
      if ( probe ) {
        String user = p.props().getProperty( "user" );
        reachable( p.host(), p.port(), p.seconds(), p.tls(), user == null ? null
          : PreemptiveBasicAuthTransport.basic( user, p.props().getProperty( "password" ) ) );
      }
      HEADER_LOGS.forEach( l -> l.setLevel( Level.INFO ) );
      return Adapted.wrap( opensearch.connect( p.url(), p.props() ) );
    } finally {
      if ( p.trustStore() != null ) {
        try {
          Files.deleteIfExists( p.trustStore() );
        } catch ( IOException e ) {
          p.trustStore().toFile().deleteOnExit();
        }
      }
    }
  }

  static Prepared prepare( String url, Properties info ) throws SQLException {
    if ( !url.regionMatches( true, 0, PREFIX, 0, PREFIX.length() ) ) {
      throw new SQLException( "OpenSearch: the URL must be jdbc:opensearch://host:port", "08001" );
    }
    Matcher m = URL.matcher( url.substring( PREFIX.length() ) );
    if ( !m.matches() ) {
      // no scheme, user info or ?settings in the URL: the wrapper sets those
      throw new SQLException( "OpenSearch: the URL must be jdbc:opensearch://host:port", "08001" );
    }
    String host = m.group( 1 ).toLowerCase( Locale.ROOT );
    int port = Integer.parseInt( m.group( 2 ) );
    if ( port < 1 || port > 65535 ) {
      throw new SQLException( "OpenSearch: the port must be from 1 to 65535", "08001" );
    }
    Map<String, String> in = new TreeMap<>( String.CASE_INSENSITIVE_ORDER );
    if ( info != null ) {
      for ( String k : info.stringPropertyNames() ) {
        String key = k.toLowerCase( Locale.ROOT );
        if ( REFUSED.contains( key ) ) {
          throw new SQLException( "OpenSearch: the setting " + k + " can't be used from Helix", "42000" );
        }
        if ( !PASSED.containsKey( key ) && !OURS.contains( key ) ) {
          throw new SQLException( "OpenSearch: unknown setting " + k, "42000" );
        }
        in.put( k, info.getProperty( k ) );
      }
    }
    boolean tls = !"false".equalsIgnoreCase( in.getOrDefault( "tls", "true" ).trim() );
    String user = in.getOrDefault( "user", "" ).trim();
    String password = in.getOrDefault( "password", "" );
    if ( !tls && !password.isEmpty() && !LOOPBACK.contains( host ) ) {
      throw new SQLException( "OpenSearch: with TLS off the password would travel in plain text; turn TLS on",
        "28000" );
    }
    if ( !password.isEmpty() && user.isEmpty() ) {
      throw new SQLException( "OpenSearch: a password needs a user", "28000" );
    }
    String path = m.group( 3 ) == null ? "" : m.group( 3 );
    String given = in.getOrDefault( "path", "" ).trim();
    if ( !given.isEmpty() ) {
      if ( !PATH.matcher( given ).matches() ) {
        throw new SQLException( "OpenSearch: the path may only have letters, digits and - . _ ~ /", "42000" );
      }
      path = given.startsWith( "/" ) ? given : "/" + given;
    }
    if ( path.endsWith( "/" ) ) {
      path = path.substring( 0, path.length() - 1 );
    }
    Properties out = new Properties();
    in.forEach( ( k, v ) -> {
      String name = PASSED.get( k.toLowerCase( Locale.ROOT ) );
      if ( name != null && v != null && !v.isEmpty() ) {
        out.setProperty( name, name.equals( "user" ) ? v.trim() : v );
      }
    } );
    out.setProperty( "auth", user.isEmpty() ? "NONE" : "BASIC" );
    out.setProperty( "useSSL", String.valueOf( tls ) );
    out.setProperty( "hostnameVerification", "true" );
    out.setProperty( "trustSelfSigned", "false" );
    int seconds = seconds( in.get( "timeout" ) );
    out.setProperty( "loginTimeout", String.valueOf( seconds ) );
    Path store = null;
    String ca = in.getOrDefault( "caCertificate", "" ).trim();
    if ( !ca.isEmpty() ) {
      if ( !tls ) {
        throw new SQLException( "OpenSearch: a CA certificate is for TLS; turn TLS on", "42000" );
      }
      String pass = HexFormat.of().formatHex( new SecureRandom().generateSeed( 16 ) );
      store = trustStore( ca, pass.toCharArray() );
      out.setProperty( "trustStoreLocation", store.toString() );
      out.setProperty( "trustStorePassword", pass );
      out.setProperty( "trustStoreType", "PKCS12" );
    }
    String clean = PREFIX + ( tls ? "https://" : "http://" ) + m.group( 1 ) + ":" + port + path;
    return new Prepared( clean, out, store, m.group( 1 ), port, seconds, tls );
  }

  static int seconds( String value ) throws SQLException {
    if ( value == null || value.isBlank() ) {
      return 15;
    }
    try {
      int s = Integer.parseInt( value.trim() );
      if ( s >= 1 && s <= 600 ) {
        return s;
      }
    } catch ( NumberFormatException e ) {
      // below
    }
    throw new SQLException( "OpenSearch: timeout must be 1 to 600 seconds", "42000" );
  }

  /** The PEM certificates as an owner-only PKCS12 trust store file. */
  static Path trustStore( String pem, char[] password ) throws SQLException {
    Collection<? extends Certificate> certs;
    try {
      certs = CertificateFactory.getInstance( "X.509" ).generateCertificates( new ByteArrayInputStream(
        pem.getBytes( StandardCharsets.US_ASCII ) ) );
    } catch ( GeneralSecurityException e ) {
      throw new SQLException( "OpenSearch: the CA certificate isn't a PEM certificate", "42000" );
    }
    if ( certs.isEmpty() ) {
      throw new SQLException( "OpenSearch: the CA certificate isn't a PEM certificate", "42000" );
    }
    try {
      KeyStore ks = KeyStore.getInstance( "PKCS12" );
      ks.load( null, password );
      int i = 0;
      for ( Certificate c : certs ) {
        ks.setCertificateEntry( "ca" + i++, c );
      }
      Path f;
      try {
        f = Files.createTempFile( "helix-opensearch-", ".p12",
          PosixFilePermissions.asFileAttribute( PosixFilePermissions.fromString( "rw-------" ) ) );
      } catch ( UnsupportedOperationException notPosix ) {
        f = Files.createTempFile( "helix-opensearch-", ".p12" );
      }
      try ( OutputStream o = Files.newOutputStream( f ) ) {
        ks.store( o, password );
      }
      return f;
    } catch ( GeneralSecurityException | IOException e ) {
      throw new SQLException( "OpenSearch: couldn't hand the CA certificate to the driver", "58000", e );
    }
  }

  /**
   * Fails at once when nothing answers, or within the timeout when something takes the connection but never answers:
   * the driver's HTTP client has no time limit until its first answer (its TLS handshake waits for ever). The check
   * only asks for an answer: a TLS handshake whose certificate check fails, or any HTTP answer, passes, and the driver
   * then gives the real error.
   *
   * <p>With TLS off the check is an HTTP request, so it carries the connection's {@code authorization} (null for none):
   * one without it would count as a failed sign-in (CWBA-1265). The wrapper sends a password over plain HTTP only to a
   * loopback address, as the driver then does.
   */
  static void reachable( String host, int port, int seconds, boolean tls, String authorization ) throws SQLException {
    String h = host.startsWith( "[" ) ? host.substring( 1, host.length() - 1 ) : host;
    try {
      List<java.net.Proxy> proxies = java.net.ProxySelector.getDefault() == null ? List.of()
        : java.net.ProxySelector.getDefault().select( new java.net.URI( "https", null, h, port, null, null, null ) );
      if ( proxies.stream().anyMatch( x -> x.type() != java.net.Proxy.Type.DIRECT ) ) {
        return;
      }
    } catch ( java.net.URISyntaxException | IllegalArgumentException e ) {
      // no proxy decision: try directly
    }
    long until = System.nanoTime() + seconds * 1_000_000_000L;
    try ( java.net.Socket s = new java.net.Socket() ) {
      s.connect( new java.net.InetSocketAddress( h, port ), seconds * 1000 );
      s.setSoTimeout( (int) Math.max( 1, ( until - System.nanoTime() ) / 1_000_000 ) );
      if ( tls ) {
        try ( javax.net.ssl.SSLSocket ssl = (javax.net.ssl.SSLSocket) ( (javax.net.ssl.SSLSocketFactory)
          javax.net.ssl.SSLSocketFactory.getDefault() ).createSocket( s, h, port, false ) ) {
          ssl.startHandshake();
        } catch ( javax.net.ssl.SSLException answered ) {
          // the server answered (for example with a certificate this JVM doesn't trust): the driver checks it
        }
      } else {
        String head = "HEAD / HTTP/1.0\r\n" + ( authorization == null ? "" : "Authorization: " + authorization + "\r\n" )
          + "\r\n";
        s.getOutputStream().write( head.getBytes( StandardCharsets.US_ASCII ) );
        s.getOutputStream().flush();
        s.getInputStream().read();
      }
    } catch ( java.net.SocketTimeoutException e ) {
      throw new java.sql.SQLTimeoutException( "OpenSearch: " + host + ":" + port + " didn't answer within " + seconds
        + " s", "08001" );
    } catch ( IOException e ) {
      throw new SQLException( "OpenSearch: can't reach " + host + ":" + port + " (" + e.getClass().getSimpleName()
        + ")", "08001" );
    }
  }

  @Override
  public DriverPropertyInfo[] getPropertyInfo( String url, Properties info ) {
    return new DriverPropertyInfo[ 0 ];
  }

  @Override
  public int getMajorVersion() {
    return opensearch.getMajorVersion();
  }

  @Override
  public int getMinorVersion() {
    return opensearch.getMinorVersion();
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
