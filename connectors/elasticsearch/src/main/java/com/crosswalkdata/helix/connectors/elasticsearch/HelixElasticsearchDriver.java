package com.crosswalkdata.helix.connectors.elasticsearch;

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
 * Elastic's SQL JDBC driver, which the customer installs (CWBA-772), with the settings that would reach the Helix
 * server's own files or other network targets refused. The driver is loaded by name from the connector's own class
 * loader, which holds this wrapper and the customer's jar; this package carries no Elastic code.
 *
 * <p>The URL is {@code jdbc:es://host:port[/path]}: the wrapper adds {@code https://} (or {@code http://} with TLS off)
 * and passes only the settings it knows. Sign-in is a user and password (HTTP basic), an API key (the driver's
 * {@code apiKey}, from driver 9.4), or none; never a user and a key together. Certificates are always checked; a
 * private CA is given as PEM text ({@code caCertificate}), put in an
 * owner-only temporary trust store while the driver connects, and deleted. Refused: key store and trust store files,
 * the driver's debug log (a file path), proxies, and turning off its check of setting names. Plain HTTP sends no
 * password or API key except to a loopback address.
 *
 * <p>The driver must be the cluster's version or older (Elastic's rule); a refusal that names a version says so.
 *
 * <p>This driver doesn't register itself: the connector registry hands it out.
 */
public final class HelixElasticsearchDriver implements Driver {

  public static final String PREFIX = "jdbc:es://";
  static final String ES_DRIVER = "org.elasticsearch.xpack.sql.jdbc.EsDriver";
  /** The first driver release with the {@code apiKey} setting (elastic/elasticsearch, ConnectionConfiguration, 9.4). */
  static final int[] API_KEY_SINCE = { 9, 4 };

  /** Settings passed on to Elastic's driver, by their lower-case name (the driver's names are case-sensitive). */
  static final Map<String, String> PASSED = Map.of( "user", "user", "password", "password", "timezone", "timezone",
    "page.size", "page.size", "page.timeout", "page.timeout", "query.timeout", "query.timeout", "network.timeout",
    "network.timeout", "catalog", "catalog", "field.multi.value.leniency", "field.multi.value.leniency",
    "index.include.frozen", "index.include.frozen" );
  /** Connector settings this wrapper reads and doesn't pass on as they are. */
  static final Set<String> OURS = Set.of( "tls", "cacertificate", "path", "timeout", "host", "port", "apikey" );
  /** Driver settings refused when set at all, lower case. */
  static final Set<String> REFUSED = Set.of( "ssl", "ssl.keystore.location", "ssl.keystore.pass",
    "ssl.keystore.type", "ssl.truststore.location", "ssl.truststore.pass", "ssl.truststore.type", "ssl.protocol",
    "proxy.http", "proxy.socks", "debug", "debug.output", "debug.flushalways", "validate.properties",
    "connect.timeout" );

  /** The JDK's HTTP client logger, which would write request headers (the Authorization header among them). */
  static final List<Logger> HEADER_LOGS = List.of( Logger.getLogger( "sun.net.www.protocol.http.HttpURLConnection" ) );

  private static final Pattern URL = Pattern.compile( "^([A-Za-z0-9][A-Za-z0-9.-]{0,252}|\\[[0-9A-Fa-f:.]+]):(\\d{1,5})"
    + "(/[A-Za-z0-9._~/-]{0,200})?$" );
  private static final Pattern PATH = Pattern.compile( "^/?[A-Za-z0-9._~-]+(/[A-Za-z0-9._~-]+)*/?$" );
  private static final Set<String> LOOPBACK = Set.of( "127.0.0.1", "localhost", "[::1]" );

  private final Driver es;
  private final boolean probe;

  public HelixElasticsearchDriver() {
    this( newDriver(), true );
  }

  HelixElasticsearchDriver( Driver es, boolean probe ) {
    this.es = es;
    this.probe = probe;
  }

  private static Driver newDriver() {
    try {
      return (Driver) Class.forName( ES_DRIVER, true, HelixElasticsearchDriver.class.getClassLoader() )
        .getConstructor().newInstance();
    } catch ( ReflectiveOperationException | LinkageError e ) {
      throw new IllegalStateException( "Elastic's JDBC driver isn't installed (Plugins > Connector drivers)", e );
    }
  }

  @Override
  public boolean acceptsURL( String url ) {
    return url != null && url.regionMatches( true, 0, "jdbc:es:", 0, 8 );
  }

  /** What reaches Elastic's driver: its URL, its properties and a trust store file to delete afterwards. */
  record Prepared( String url, Properties props, Path trustStore, String host, int port, int seconds, boolean tls ) {
  }

  @Override
  public Connection connect( String url, Properties info ) throws SQLException {
    if ( !acceptsURL( url ) ) {
      return null;
    }
    Prepared p = prepare( url, info );
    try {
      if ( p.props().getProperty( "apiKey" ) != null && !apiKeys( es.getMajorVersion(), es.getMinorVersion() ) ) {
        throw new SQLException( "Elasticsearch: API-key sign-in needs Elastic's JDBC driver " + API_KEY_SINCE[ 0 ] + "."
          + API_KEY_SINCE[ 1 ] + " or later (installed: " + es.getMajorVersion() + "." + es.getMinorVersion()
          + "); the driver must still be the cluster's version or older", "28000" );
      }
      if ( probe ) {
        reachable( p.host(), p.port(), p.seconds(), p.tls(), authorization( p.props() ) );
      }
      HEADER_LOGS.forEach( l -> l.setLevel( Level.INFO ) );
      try {
        return Adapted.wrap( es.connect( p.url(), p.props() ) );
      } catch ( SQLException e ) {
        throw versionHint( e, es.getMajorVersion() + "." + es.getMinorVersion() );
      }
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

  /**
   * The Authorization header Elastic's driver sends for these settings ({@code JreHttpUrlConnection}): an API key, or a
   * user and password as Basic in UTF-8; null for none.
   */
  static String authorization( Properties props ) {
    String key = props.getProperty( "apiKey" );
    if ( key != null && !key.isEmpty() ) {
      return "ApiKey " + key;
    }
    String user = props.getProperty( "user" );
    if ( user == null || user.isEmpty() ) {
      return null;
    }
    String password = props.getProperty( "password", "" );
    return "Basic " + java.util.Base64.getEncoder().encodeToString( ( user + ":" + password )
      .getBytes( StandardCharsets.UTF_8 ) );
  }

  /** The installed driver has the {@code apiKey} setting. */
  static boolean apiKeys( int major, int minor ) {
    return major > API_KEY_SINCE[ 0 ] || major == API_KEY_SINCE[ 0 ] && minor >= API_KEY_SINCE[ 1 ];
  }

  /** A refusal that names a version gets Elastic's rule added: the driver must be the cluster's version or older. */
  static SQLException versionHint( SQLException e, String driverVersion ) {
    String m = e.getMessage();
    if ( m == null || !m.toLowerCase( Locale.ROOT ).contains( "version" ) ) {
      return e;
    }
    SQLException out = new SQLException( "Elasticsearch: the driver (" + driverVersion + ") must be the cluster's "
      + "version or older. " + m, e.getSQLState(), e.getErrorCode(), e );
    return out;
  }

  static Prepared prepare( String url, Properties info ) throws SQLException {
    if ( !url.regionMatches( true, 0, PREFIX, 0, PREFIX.length() ) ) {
      throw new SQLException( "Elasticsearch: the URL must be jdbc:es://host:port", "08001" );
    }
    Matcher m = URL.matcher( url.substring( PREFIX.length() ) );
    if ( !m.matches() ) {
      // no scheme, user info or ?settings in the URL: the wrapper sets those
      throw new SQLException( "Elasticsearch: the URL must be jdbc:es://host:port", "08001" );
    }
    String host = m.group( 1 ).toLowerCase( Locale.ROOT );
    int port = Integer.parseInt( m.group( 2 ) );
    if ( port < 1 || port > 65535 ) {
      throw new SQLException( "Elasticsearch: the port must be from 1 to 65535", "08001" );
    }
    Map<String, String> in = new TreeMap<>( String.CASE_INSENSITIVE_ORDER );
    if ( info != null ) {
      for ( String k : info.stringPropertyNames() ) {
        String key = k.toLowerCase( Locale.ROOT );
        if ( REFUSED.contains( key ) ) {
          throw new SQLException( "Elasticsearch: the setting " + k + " can't be used from Helix", "42000" );
        }
        if ( !PASSED.containsKey( key ) && !OURS.contains( key ) ) {
          throw new SQLException( "Elasticsearch: unknown setting " + k, "42000" );
        }
        in.put( k, info.getProperty( k ) );
      }
    }
    boolean tls = !"false".equalsIgnoreCase( in.getOrDefault( "tls", "true" ).trim() );
    String user = in.getOrDefault( "user", "" ).trim();
    String password = in.getOrDefault( "password", "" );
    String apiKey = in.getOrDefault( "apiKey", "" ).trim();
    if ( !apiKey.isEmpty() && ( !user.isEmpty() || !password.isEmpty() ) ) {
      throw new SQLException( "Elasticsearch: sign in with a user and password or with an API key, not both",
        "28000" );
    }
    if ( !tls && ( !password.isEmpty() || !apiKey.isEmpty() ) && !LOOPBACK.contains( host ) ) {
      throw new SQLException( "Elasticsearch: with TLS off the " + ( apiKey.isEmpty() ? "password" : "API key" )
        + " would travel in plain text; turn TLS on", "28000" );
    }
    if ( !password.isEmpty() && user.isEmpty() ) {
      throw new SQLException( "Elasticsearch: a password needs a user", "28000" );
    }
    String path = m.group( 3 ) == null ? "" : m.group( 3 );
    String given = in.getOrDefault( "path", "" ).trim();
    if ( !given.isEmpty() ) {
      if ( !PATH.matcher( given ).matches() ) {
        throw new SQLException( "Elasticsearch: the path may only have letters, digits and - . _ ~ /", "42000" );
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
    if ( !apiKey.isEmpty() ) {
      out.setProperty( "apiKey", apiKey ); // a property only: never in the URL
    }
    // Elasticsearch keeps dates in UTC; the JVM's own zone would shift them
    out.putIfAbsent( "timezone", "UTC" );
    out.setProperty( "ssl", String.valueOf( tls ) );
    int seconds = seconds( in.get( "timeout" ) );
    out.setProperty( "connect.timeout", String.valueOf( seconds * 1000L ) );
    Path store = null;
    String ca = in.getOrDefault( "caCertificate", "" ).trim();
    if ( !ca.isEmpty() ) {
      if ( !tls ) {
        throw new SQLException( "Elasticsearch: a CA certificate is for TLS; turn TLS on", "42000" );
      }
      String pass = HexFormat.of().formatHex( new SecureRandom().generateSeed( 16 ) );
      store = trustStore( ca, pass.toCharArray() );
      out.setProperty( "ssl.truststore.location", store.toString() );
      out.setProperty( "ssl.truststore.pass", pass );
      out.setProperty( "ssl.truststore.type", "PKCS12" );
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
    throw new SQLException( "Elasticsearch: timeout must be 1 to 600 seconds", "42000" );
  }

  /** The PEM certificates as an owner-only PKCS12 trust store file. */
  static Path trustStore( String pem, char[] password ) throws SQLException {
    Collection<? extends Certificate> certs;
    try {
      certs = CertificateFactory.getInstance( "X.509" ).generateCertificates( new ByteArrayInputStream(
        pem.getBytes( StandardCharsets.US_ASCII ) ) );
    } catch ( GeneralSecurityException e ) {
      throw new SQLException( "Elasticsearch: the CA certificate isn't a PEM certificate", "42000" );
    }
    if ( certs.isEmpty() ) {
      throw new SQLException( "Elasticsearch: the CA certificate isn't a PEM certificate", "42000" );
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
        f = Files.createTempFile( "helix-elasticsearch-", ".p12",
          PosixFilePermissions.asFileAttribute( PosixFilePermissions.fromString( "rw-------" ) ) );
      } catch ( UnsupportedOperationException notPosix ) {
        f = Files.createTempFile( "helix-elasticsearch-", ".p12" );
      }
      try ( OutputStream o = Files.newOutputStream( f ) ) {
        ks.store( o, password );
      }
      return f;
    } catch ( GeneralSecurityException | IOException e ) {
      throw new SQLException( "Elasticsearch: couldn't hand the CA certificate to the driver", "58000", e );
    }
  }

  /**
   * Fails at once when nothing answers, or within the timeout when something takes the connection but never answers.
   * The check only asks for an answer: a TLS handshake whose certificate check fails, or any HTTP answer, passes, and
   * the driver then gives the real error. Behind a proxy it is left to the driver.
   *
   * <p>With TLS off the check is an HTTP request, so it carries the connection's {@code authorization} (null for none):
   * one without it would count as a failed sign-in where the cluster limits those (CWBA-1265). The wrapper sends a
   * password or key over plain HTTP only to a loopback address, as the driver then does.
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
          if ( answered.getCause() instanceof java.net.SocketTimeoutException t ) {
            throw t;
          }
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
      throw new java.sql.SQLTimeoutException( "Elasticsearch: " + host + ":" + port + " didn't answer within "
        + seconds + " s", "08001" );
    } catch ( IOException e ) {
      throw new SQLException( "Elasticsearch: can't reach " + host + ":" + port + " (" + e.getClass().getSimpleName()
        + ")", "08001" );
    }
  }

  @Override
  public DriverPropertyInfo[] getPropertyInfo( String url, Properties info ) {
    return new DriverPropertyInfo[ 0 ];
  }

  @Override
  public int getMajorVersion() {
    return es.getMajorVersion();
  }

  @Override
  public int getMinorVersion() {
    return es.getMinorVersion();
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
