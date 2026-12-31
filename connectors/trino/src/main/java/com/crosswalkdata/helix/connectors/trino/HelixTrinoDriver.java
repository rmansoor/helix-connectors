package com.crosswalkdata.helix.connectors.trino;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverPropertyInfo;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/**
 * Trino's driver, with the settings that would reach the server's own files, load classes or open a browser refused.
 *
 * <p>Trino's driver can read key stores and Kerberos files from local paths, load a DNS resolver class by name, cache
 * tokens on disk and open a browser for sign-in. On a Helix server or worker those would act on that machine, so a
 * connection here:
 * <ul>
 *   <li>signs in with a password or an access token, over TLS that checks the certificate ({@code SSLVerification}
 *   {@code FULL} or {@code CA}, never {@code NONE});</li>
 *   <li>trusts a private certificate authority through {@code caCertificate}, the PEM text itself, which this driver
 *   writes to an owner-only temporary file for the moment the connection opens; a local path is refused;</li>
 *   <li>refuses the settings that name a local file, load a class, start a browser sign-in or log the HTTP traffic
 *   (which would log the password);</li>
 *   <li>doesn't follow redirects to local addresses ({@code disallowLocalRedirect=true}, always).</li>
 * </ul>
 * The URL's own parameters are checked the same way as the connection's properties. Its host must be a host name.
 *
 * <p>This driver doesn't register itself: the connector registry hands it out. Trino's driver keeps an HTTP client
 * (OkHttp) with threads of its own; {@link #close()}, which the registry calls when the connector unloads, stops them so
 * the connector's class loader can go.
 */
public final class HelixTrinoDriver implements Driver, AutoCloseable {

  public static final String PREFIX = "jdbc:trino://";
  /** The PEM text of the certificate authority to trust: Helix's own property, not passed to Trino's driver. */
  public static final String CA_CERTIFICATE = "caCertificate";

  /** Refused when set at all; compared without case. */
  static final Set<String> REFUSED = Set.of( "sslkeystorepath", "sslkeystorepassword", "sslkeystoretype",
    "sslusesystemkeystore", "ssltruststorepath", "ssltruststorepassword", "ssltruststoretype",
    "sslusesystemtruststore", "kerberosremoteservicename", "kerberosprincipal", "kerberosusecanonicalhostname",
    "kerberosservicepricipalpattern", "kerberosserviceprincipalpattern", "kerberosconfigpath", "kerberoskeytabpath",
    "kerberoscredentialcachepath", "kerberosdelegation", "kerberosconstrainedelegation", "externalauthentication",
    "externalauthenticationtimeout", "externalauthenticationredirecthandlers", "externalauthenticationtokencache",
    "dnsresolver", "dnsresolvercontext", "httplogginglevel" );
  /** Set whatever the connection says. */
  static final java.util.Map<String, String> FIXED = java.util.Map.of( "disallowLocalRedirect", "true" );
  private static final Pattern HOST = Pattern.compile( "^[A-Za-z0-9][A-Za-z0-9._-]{0,252}(:\\d{1,5})?$" );
  private static final Pattern PATH = Pattern.compile( "^(/[^/?#]+){0,2}/?$" );

  private final Driver trino;

  public HelixTrinoDriver() {
    this( newTrinoDriver() );
  }

  HelixTrinoDriver( Driver trino ) {
    this.trino = trino;
  }

  private static Driver newTrinoDriver() {
    try {
      // Trino's non-registering driver (its TrinoDriver adds itself to DriverManager, which would hold this
      // connector's class loader); its constructor isn't public.
      java.lang.reflect.Constructor<?> c =
        Class.forName( "io.trino.jdbc.NonRegisteringTrinoDriver" ).getDeclaredConstructor();
      c.setAccessible( true );
      return (Driver) c.newInstance();
    } catch ( ReflectiveOperationException e ) {
      throw new IllegalStateException( "Trino's driver isn't in the package", e );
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
    String rest = url.substring( PREFIX.length() );
    int q = rest.indexOf( '?' );
    String query = q < 0 ? "" : rest.substring( q + 1 );
    String hostAndPath = q < 0 ? rest : rest.substring( 0, q );
    int slash = hostAndPath.indexOf( '/' );
    String host = slash < 0 ? hostAndPath : hostAndPath.substring( 0, slash );
    String path = slash < 0 ? "" : hostAndPath.substring( slash );
    if ( !HOST.matcher( host ).matches() || !PATH.matcher( path ).matches() ) {
      throw new SQLException( "Trino: the URL must be jdbc:trino://host:port/catalog/schema", "08001" );
    }
    Properties props = new Properties();
    for ( String pair : query.split( "&" ) ) {
      if ( pair.isEmpty() ) {
        continue;
      }
      int eq = pair.indexOf( '=' );
      props.setProperty( decode( eq < 0 ? pair : pair.substring( 0, eq ) ),
        eq < 0 ? "" : decode( pair.substring( eq + 1 ) ) );
    }
    if ( info != null ) {
      for ( String k : info.stringPropertyNames() ) {
        props.setProperty( k, info.getProperty( k ) );
      }
    }
    Properties checked = checked( props );
    String pem = checked.getProperty( CA_CERTIFICATE );
    checked.remove( CA_CERTIFICATE );
    String target = PREFIX + host + path;
    if ( pem == null || pem.isBlank() ) {
      return bounded( Autocommit.wrap( trino.connect( target, checked ) ), checked );
    }
    if ( !pem.contains( "-----BEGIN CERTIFICATE-----" ) ) {
      throw new SQLException( "Trino: the CA certificate must be PEM text (-----BEGIN CERTIFICATE-----)", "08001" );
    }
    Path file = null;
    try {
      file = Files.createTempFile( "helix-trino-ca", ".pem",
        PosixFilePermissions.asFileAttribute( PosixFilePermissions.fromString( "rw-------" ) ) );
      Files.writeString( file, pem );
      checked.setProperty( "SSLTrustStorePath", file.toString() );
      if ( !checked.containsKey( "SSLVerification" ) ) {
        checked.setProperty( "SSLVerification", "FULL" );
      }
      return bounded( Autocommit.wrap( trino.connect( target, checked ) ), checked );
    } catch ( UnsupportedOperationException | IOException e ) {
      throw new SQLException( "Trino: couldn't hold the CA certificate for the connection", "08001", e );
    } finally {
      if ( file != null ) {
        try {
          Files.deleteIfExists( file );
        } catch ( IOException ignored ) {
          // a temp file with a public certificate in it: harmless if it stays
        }
      }
    }
  }

  /**
   * Trino's driver retries a request that gets no answer for as long as the connection's network timeout, two minutes
   * by default, whatever {@code timeout} says (that one bounds each attempt). This sets the network timeout to
   * {@code timeout} too, so a coordinator that takes the connection and never answers fails within about twice it.
   * Code that wants longer can still call {@link Connection#setNetworkTimeout}.
   */
  private static Connection bounded( Connection c, Properties p ) throws SQLException {
    long millis = millis( p.getProperty( "timeout" ) );
    if ( c != null && millis > 0 ) {
      c.setNetworkTimeout( null, (int) Math.min( Integer.MAX_VALUE, millis ) );
    }
    return c;
  }

  /** An airlift duration such as {@code 15s}, {@code 500ms} or {@code 2m} in milliseconds; 30 s when not given. */
  static long millis( String duration ) {
    if ( duration == null || duration.isBlank() ) {
      return 30_000;
    }
    java.util.regex.Matcher m = Pattern.compile( "^\\s*(\\d+(?:\\.\\d+)?)\\s*(ns|us|ms|s|m|h|d)\\s*$" )
      .matcher( duration );
    if ( !m.matches() ) {
      return -1; // Trino's driver refuses it itself
    }
    double v = Double.parseDouble( m.group( 1 ) );
    double unit = switch ( m.group( 2 ) ) {
      case "ns" -> 1e-6;
      case "us" -> 1e-3;
      case "ms" -> 1;
      case "s" -> 1_000;
      case "m" -> 60_000;
      case "h" -> 3_600_000;
      default -> 86_400_000;
    };
    return (long) Math.ceil( v * unit );
  }

  /** The properties as they reach Trino's driver: refused ones fail. */
  static Properties checked( Properties in ) throws SQLException {
    Properties out = new Properties();
    for ( String k : in.stringPropertyNames() ) {
      String key = k.toLowerCase( Locale.ROOT );
      String v = in.getProperty( k );
      if ( REFUSED.contains( key ) ) {
        throw new SQLException( "Trino: the setting " + k + " can't be used from Helix", "42000" );
      }
      if ( key.equals( "sslverification" ) && v != null && !v.isBlank()
        && !Set.of( "FULL", "CA" ).contains( v.trim().toUpperCase( Locale.ROOT ) ) ) {
        throw new SQLException( "Trino: certificate checks can't be turned off (SSLVerification FULL or CA)",
          "42000" );
      }
      if ( key.equals( "disallowlocalredirect" ) ) {
        continue;
      }
      out.setProperty( key.equals( "cacertificate" ) ? CA_CERTIFICATE : k, v );
    }
    FIXED.forEach( out::setProperty );
    return out;
  }

  private static String decode( String s ) throws SQLException {
    try {
      return URLDecoder.decode( s, StandardCharsets.UTF_8 );
    } catch ( IllegalArgumentException e ) {
      throw new SQLException( "Trino: the URL has a bad parameter", "08001" );
    }
  }

  /**
   * Stops Trino's HTTP client: its dispatcher and connection pool, then OkHttp's task runner (a static of the shaded
   * OkHttp inside Trino's jar, so this connector's own) and the pool that reads results ahead, and waits up to two
   * seconds for their threads to end. Okio's watchdog thread can't be stopped: it ends by itself after a minute idle.
   */
  @Override
  public void close() {
    if ( trino instanceof AutoCloseable c ) {
      try {
        c.close();
      } catch ( Exception ignored ) {
        // best effort: the threads end on their own after a minute idle
      }
    }
    ClassLoader mine = HelixTrinoDriver.class.getClassLoader();
    try {
      Class<?> runner = Class.forName( "io.trino.jdbc.$internal.okhttp3.internal.concurrent.TaskRunner", false, mine );
      Object instance = runner.getField( "INSTANCE" ).get( null );
      Object backend = runner.getMethod( "getBackend" ).invoke( instance );
      backend.getClass().getMethod( "shutdown" ).invoke( backend );
    } catch ( ReflectiveOperationException | LinkageError | RuntimeException ignored ) {
      // another OkHttp layout: its idle threads end on their own after a minute
    }
    try {
      // the result readers' shared pool ("Trino JDBC worker"), a static of Trino's AsyncResultIterator
      java.lang.reflect.Field f = Class.forName( "io.trino.jdbc.AsyncResultIterator", false, mine )
        .getDeclaredField( "executorService" );
      f.setAccessible( true );
      ( (java.util.concurrent.ExecutorService) f.get( null ) ).shutdown();
    } catch ( ReflectiveOperationException | LinkageError | RuntimeException ignored ) {
      // another layout: its idle threads end on their own after a minute
    }
    long until = System.nanoTime() + 2_000_000_000L;
    for ( Thread t : Thread.getAllStackTraces().keySet() ) {
      String name = t.getName();
      if ( t != Thread.currentThread() && ( name.startsWith( "OkHttp" ) || name.startsWith( "Trino JDBC worker" ) ) ) {
        try {
          t.join( Math.max( 1, ( until - System.nanoTime() ) / 1_000_000 ) );
        } catch ( InterruptedException e ) {
          Thread.currentThread().interrupt();
          return;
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
    return trino.getMajorVersion();
  }

  @Override
  public int getMinorVersion() {
    return trino.getMinorVersion();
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
