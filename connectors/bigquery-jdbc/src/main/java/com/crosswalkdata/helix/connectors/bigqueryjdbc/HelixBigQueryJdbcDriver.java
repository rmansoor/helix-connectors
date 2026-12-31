package com.crosswalkdata.helix.connectors.bigqueryjdbc;

import java.lang.reflect.Method;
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
 * Google's open-source BigQuery JDBC driver, with the settings that would reach the server's own files, its own Google
 * identity or a browser refused.
 *
 * <p>The connection URL is {@code jdbc:bigquery://host:port;key=value...}. Google's own endpoint
 * ({@code www.googleapis.com} or {@code bigquery.googleapis.com} on 443) is the driver's default; any other host
 * becomes the BigQuery endpoint ({@code EndpointOverrides=BIGQUERY=https://host:port}), over plain HTTP only for a
 * loopback address with {@code tls=false} (a local emulator). The project is {@code ProjectId}.
 *
 * <p>Sign-in is a service account key given as JSON text ({@code OAuthType=0}, {@code OAuthPvtKey}) or an access token
 * ({@code OAuthType=2}, {@code OAuthAccessToken}); the type is chosen from what is given. Refused: the driver's
 * browser sign-in, application default credentials (they would be the server's own identity), external accounts, key
 * files and trust stores by path, log files, and exporting telemetry to Google Cloud. A key that isn't JSON text is
 * refused too, as the driver would read a value naming an existing file from disk. Google's own diagnostic
 * telemetry is always off, and no log level writes HTTP headers (see {@link #HEADER_LOGS}). {@code timeout} (seconds) sets the HTTP connect and read timeouts and the retry window.
 *
 * <p>Without {@code EnableSession}, the connection keeps autocommit and only remembers {@code setAutoCommit} (see
 * {@link Autocommit}).
 *
 * <p>This driver doesn't register itself: the connector registry hands it out.
 */
public final class HelixBigQueryJdbcDriver implements Driver, AutoCloseable {

  public static final String PREFIX = "jdbc:bigquery://";
  static final String GOOGLE_URL = "jdbc:bigquery://https://www.googleapis.com/bigquery/v2:443";

  /** Set whatever the connection says; keys compared without case. */
  static final Map<String, String> FIXED = Map.of( "EnableDiagnosticTelemetry", "false", "enableGcpTraceExporter",
    "false", "enableGcpLogExporter", "false", "useGlobalOpenTelemetry", "false", "RequestGoogleDriveScope", "0" );
  /** Refused when set at all. */
  static final Set<String> REFUSED = Set.of( "oauthpvtkeypath", "oauthp12password", "oauthrefreshtoken",
    "oauthclientid", "oauthclientsecret", "logpath", "loglevel", "gcptelemetrycredentials", "gcptelemetryprojectid",
    "ssltruststore", "ssltruststorepwd", "ssltruststoretype", "ssltruststoreprovider", "byoid_audienceuri",
    "byoid_credentialsource", "byoid_pooluserproject", "byoid_sa_impersonation_uri", "byoid_subjecttokentype",
    "byoid_tokenuri", "endpointoverrides", "proxyhost", "proxyport", "proxyuid", "proxypwd" );
  /** Connector settings that this wrapper reads and doesn't pass on. */
  static final Set<String> OURS = Set.of( "timeout", "tls", "user", "password" );
  private static final Set<String> GOOGLE_HOSTS = Set.of( "www.googleapis.com", "bigquery.googleapis.com" );
  private static final Set<String> LOOPBACK = Set.of( "127.0.0.1", "localhost", "[::1]" );
  private static final Pattern HOST_PORT = Pattern.compile( "^([A-Za-z0-9][A-Za-z0-9.-]{0,252}|\\[::1\\]):(\\d{1,5})$" );
  private static final Pattern CLIENT_EMAIL = Pattern.compile( "\"client_email\"\\s*:\\s*\"([^\"]+)\"" );

  /**
   * Loggers that write HTTP request headers, the Authorization header (the access token) included: Google's HTTP client
   * (its headers at CONFIG, the token itself at ALL) and the JDK's HttpURLConnection, which Google's client sends
   * through (every header at FINE). A log level set for troubleshooting must never write a token or a key exchange to
   * the log, so these stay at INFO, which turns their header logging off. Held here so the setting stays (the logging
   * framework keeps loggers weakly). They are the JVM's loggers, shared with other code: INFO only hides their
   * request-by-request detail.
   */
  static final List<Logger> HEADER_LOGS = List.of( Logger.getLogger( "com.google.api.client.http.HttpTransport" ),
    Logger.getLogger( "sun.net.www.protocol.http.HttpURLConnection" ) );

  private final Driver bigquery;

  public HelixBigQueryJdbcDriver() {
    this( newBigQueryDriver() );
  }

  HelixBigQueryJdbcDriver( Driver bigquery ) {
    this.bigquery = bigquery;
  }

  private static Driver newBigQueryDriver() {
    try {
      return (Driver) Class.forName( "com.google.cloud.bigquery.jdbc.BigQueryDriver" ).getConstructor().newInstance();
    } catch ( ReflectiveOperationException e ) {
      throw new IllegalStateException( "Google's BigQuery driver isn't in the package", e );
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
    int semi = rest.indexOf( ';' );
    String hostPort = semi < 0 ? rest : rest.substring( 0, semi );
    Properties props = new Properties();
    if ( semi >= 0 ) {
      for ( String pair : rest.substring( semi + 1 ).split( ";" ) ) {
        if ( !pair.isBlank() ) {
          int eq = pair.indexOf( '=' );
          props.setProperty( ( eq < 0 ? pair : pair.substring( 0, eq ) ).trim(), eq < 0 ? "" : pair.substring( eq + 1 ) );
        }
      }
    }
    if ( info != null ) {
      for ( String k : info.stringPropertyNames() ) {
        props.setProperty( k, info.getProperty( k ) );
      }
    }
    Properties checked = checked( hostPort, props );
    HEADER_LOGS.forEach( l -> l.setLevel( Level.INFO ) );
    Connection c;
    try {
      c = bigquery.connect( GOOGLE_URL, checked );
    } catch ( SQLException e ) {
      // a refused key or token comes back as an HTTP 401 or 403 inside a connection error: CWBA-1041
      throw SignIn.refused( e, "BigQuery refused the service account key or access token, or it has no access to "
        + "this project", java.util.Set.of() );
    }
    return session( checked ) ? c : Autocommit.wrap( c );
  }

  /** The properties as they reach Google's driver: refused ones fail, fixed ones are set, sign-in is checked. */
  static Properties checked( String hostPort, Properties in ) throws SQLException {
    Map<String, String> byKey = new TreeMap<>( String.CASE_INSENSITIVE_ORDER );
    for ( String k : in.stringPropertyNames() ) {
      String key = k.toLowerCase( Locale.ROOT );
      if ( REFUSED.contains( key ) ) {
        throw new SQLException( "BigQuery: the setting " + k + " can't be used from Helix", "42000" );
      }
      byKey.put( k, in.getProperty( k ) );
    }
    Properties out = new Properties();
    byKey.forEach( ( k, v ) -> {
      boolean fixed = FIXED.keySet().stream().anyMatch( f -> f.equalsIgnoreCase( k ) );
      boolean ours = OURS.contains( k.toLowerCase( Locale.ROOT ) );
      if ( !fixed && !ours && v != null && !v.isEmpty() ) {
        out.setProperty( k, v );
      }
    } );
    endpoint( hostPort, !"false".equalsIgnoreCase( byKey.getOrDefault( "tls", "true" ).trim() ), out );
    signIn( byKey, out );
    String timeout = byKey.getOrDefault( "timeout", "" ).trim();
    if ( !timeout.isEmpty() ) {
      long seconds;
      try {
        seconds = Long.parseLong( timeout );
      } catch ( NumberFormatException e ) {
        throw new SQLException( "BigQuery: timeout must be a number of seconds", "42000" );
      }
      if ( seconds < 1 || seconds > 3600 ) {
        throw new SQLException( "BigQuery: timeout must be 1 to 3600 seconds", "42000" );
      }
      out.setProperty( "HttpConnectTimeout", "" + seconds * 1000 );
      out.setProperty( "HttpReadTimeout", "" + seconds * 1000 );
      out.setProperty( "Timeout", "" + seconds );
    }
    FIXED.forEach( out::setProperty );
    return out;
  }

  /** Whether the connection runs in a BigQuery session ({@code EnableSession} true or 1), with real transactions. */
  static boolean session( Properties p ) {
    for ( String k : p.stringPropertyNames() ) {
      if ( k.equalsIgnoreCase( "EnableSession" ) ) {
        String v = p.getProperty( k ).trim();
        return v.equalsIgnoreCase( "true" ) || v.equals( "1" );
      }
    }
    return false;
  }

  private static void endpoint( String hostPort, boolean tls, Properties out ) throws SQLException {
    Matcher m = HOST_PORT.matcher( hostPort );
    if ( !m.matches() ) {
      throw new SQLException( "BigQuery: the URL must be jdbc:bigquery://host:port;ProjectId=...", "08001" );
    }
    String host = m.group( 1 ).toLowerCase( Locale.ROOT );
    int port = Integer.parseInt( m.group( 2 ) );
    if ( GOOGLE_HOSTS.contains( host ) && port == 443 && tls ) {
      return;
    }
    if ( !tls && !LOOPBACK.contains( host ) ) {
      throw new SQLException( "BigQuery: TLS can be turned off only for a local emulator (127.0.0.1 or localhost)",
        "42000" );
    }
    out.setProperty( "EndpointOverrides", "BIGQUERY=" + ( tls ? "https" : "http" ) + "://" + host + ":" + port );
  }

  private static void signIn( Map<String, String> byKey, Properties out ) throws SQLException {
    String key = byKey.getOrDefault( "OAuthPvtKey", "" ).trim();
    String token = byKey.getOrDefault( "OAuthAccessToken", "" ).trim();
    String type = byKey.getOrDefault( "OAuthType", "" ).trim();
    if ( type.isEmpty() ) {
      type = !key.isEmpty() ? "0" : !token.isEmpty() ? "2" : "";
    }
    switch ( type ) {
      case "0" -> {
        if ( !key.startsWith( "{" ) || !key.endsWith( "}" ) ) {
          throw new SQLException( "BigQuery: give the service account key as its JSON text", "28000" );
        }
        Matcher email = CLIENT_EMAIL.matcher( key );
        if ( !byKey.containsKey( "OAuthServiceAcctEmail" ) && email.find() ) {
          out.setProperty( "OAuthServiceAcctEmail", email.group( 1 ) );
        }
        out.remove( "OAuthAccessToken" );
      }
      case "2" -> {
        if ( token.isEmpty() ) {
          throw new SQLException( "BigQuery: an access token is needed", "28000" );
        }
        out.remove( "OAuthPvtKey" );
      }
      default -> throw new SQLException( "BigQuery: sign in with a service account key (OAuthType 0) or an access "
        + "token (OAuthType 2)" + ( type.isEmpty() ? "" : "; OAuthType " + type + " isn't offered" ), "28000" );
    }
    out.setProperty( "OAuthType", type );
  }

  /**
   * Stops what Google's driver started for this class loader, so the connector can be unloaded: the driver's
   * {@code close()} if it has one.
   */
  @Override
  public void close() {
    try {
      Method m = bigquery.getClass().getMethod( "close" );
      m.invoke( bigquery );
    } catch ( NoSuchMethodException e ) {
      // nothing to close
    } catch ( ReflectiveOperationException | RuntimeException e ) {
      Logger.getLogger( HelixBigQueryJdbcDriver.class.getName() ).fine( "closing the BigQuery driver: " + e );
    }
  }

  @Override
  public DriverPropertyInfo[] getPropertyInfo( String url, Properties info ) {
    return new DriverPropertyInfo[ 0 ];
  }

  @Override
  public int getMajorVersion() {
    return bigquery.getMajorVersion();
  }

  @Override
  public int getMinorVersion() {
    return bigquery.getMinorVersion();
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
