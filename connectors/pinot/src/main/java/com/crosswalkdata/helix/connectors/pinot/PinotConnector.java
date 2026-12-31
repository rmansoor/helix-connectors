package com.crosswalkdata.helix.connectors.pinot;

import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import org.pentaho.helix.connector.spi.ConnectionSettings;
import org.pentaho.helix.connector.spi.ConnectorContext;
import org.pentaho.helix.connector.spi.ConnectorException;
import org.pentaho.helix.connector.spi.ConnectorException.Reason;
import org.pentaho.helix.connector.spi.ConnectorSession;
import org.pentaho.helix.connector.spi.HttpHeaderLogs;
import org.pentaho.helix.connector.spi.SecretResolver;
import org.pentaho.helix.connector.spi.SourceConnector;

/**
 * Apache Pinot (CWBA-1014), read only, over Pinot's own HTTP API, with no JDBC driver: tables and schemas from the
 * controller, SQL to a broker. No Pinot JDBC driver passes the rule for customer-installed drivers (CWBA-772).
 *
 * <p>A connection names the controller (a plain host and a port) and, optionally, the broker to query. Sign-in is a user
 * and password (HTTP basic), sent only over TLS, except to this computer. Brokers come from the controller, which is
 * not trusted with the password: a broker is used only when it is on the controller's own host, or when it is the
 * connection's broker URL ({@link PinotSession#broker}).
 */
public final class PinotConnector implements SourceConnector {

  /** A DNS name, an IPv4 address or a bracketed IPv6 address: no user, path, port or settings. */
  static final Pattern HOST = Pattern.compile( "^(\\[[0-9A-Fa-f:.]+]|[A-Za-z0-9]([A-Za-z0-9.-]{0,252}))$" );
  static final Set<String> LOOPBACK = Set.of( "localhost", "127.0.0.1", "[::1]", "::1" );
  static final int DEFAULT_MAX_MB = 64;
  static final int MAX_MB = 1024;

  @Override
  public ConnectorSession open( ConnectionSettings settings, SecretResolver secrets, ConnectorContext context ) {
    HttpHeaderLogs.hold();
    String host = host( settings.required( "host" ) );
    int port = port( settings.get( "port" ), 9000 );
    boolean tls = flag( settings, "tls", true );
    URI controller = uri( tls ? "https" : "http", host, port );
    Optional<URI> broker = settings.get( "brokerUrl" ).map( String::trim ).filter( s -> !s.isEmpty() )
      .map( PinotConnector::brokerUrl );
    String user = settings.get( "user" ).map( String::trim ).orElse( "" );
    String password = secrets.secret( "password" );
    String authorization = null;
    if ( !user.isEmpty() ) {
      if ( password == null || password.isEmpty() ) {
        throw new ConnectorException( Reason.AUTH, "Pinot: give the password of " + user );
      }
      headersNotLogged( System.getProperty( "jdk.httpclient.HttpClient.log" ) );
      plainTextOnlyToThisComputer( controller );
      broker.ifPresent( PinotConnector::plainTextOnlyToThisComputer );
      authorization = "Basic " + Base64.getEncoder().encodeToString( ( user + ":" + password )
        .getBytes( StandardCharsets.UTF_8 ) );
    } else if ( password != null && !password.isEmpty() ) {
      throw new ConnectorException( Reason.CONFIG, "Pinot: a password needs a user" );
    }
    int mb = settings.get( "maxResponseMB" ).map( v -> {
      try {
        return Integer.parseInt( v.trim() );
      } catch ( NumberFormatException e ) {
        return -1;
      }
    } ).orElse( DEFAULT_MAX_MB );
    if ( mb < 1 || mb > MAX_MB ) {
      throw new ConnectorException( Reason.CONFIG, "Pinot: the answer limit must be from 1 to " + MAX_MB + " MB" );
    }
    Duration timeout = context.timeout();
    Duration connect = timeout.compareTo( Duration.ofSeconds( 15 ) ) < 0 ? timeout : Duration.ofSeconds( 15 );
    PinotHttp http = new PinotHttp( connect, timeout, mb * 1024L * 1024L, authorization );
    return new PinotSession( http, controller, broker, flag( settings, "multistage", false ), context );
  }

  static String host( String value ) {
    String h = value.trim();
    if ( !HOST.matcher( h ).matches() ) {
      throw new ConnectorException( Reason.CONFIG, "Pinot: the host must be a plain name or address (no port, user or "
        + "path)" );
    }
    return h.toLowerCase( Locale.ROOT );
  }

  static int port( Optional<String> value, int otherwise ) {
    int port;
    try {
      port = value.map( v -> Integer.parseInt( v.trim() ) ).orElse( otherwise );
    } catch ( NumberFormatException e ) {
      throw new ConnectorException( Reason.CONFIG, "Pinot: the port must be a number" );
    }
    if ( port < 1 || port > 65535 ) {
      throw new ConnectorException( Reason.CONFIG, "Pinot: the port must be from 1 to 65535" );
    }
    return port;
  }

  static boolean flag( ConnectionSettings settings, String name, boolean otherwise ) {
    return settings.get( name ).map( v -> {
      String t = v.trim().toLowerCase( Locale.ROOT );
      if ( t.equals( "true" ) || t.equals( "false" ) ) {
        return t.equals( "true" );
      }
      throw new ConnectorException( Reason.CONFIG, "Pinot: the setting " + name + " must be true or false" );
    } ).orElse( otherwise );
  }

  static URI uri( String scheme, String host, int port ) {
    try {
      return new URI( scheme, null, host.startsWith( "[" ) ? host.substring( 1, host.length() - 1 ) : host, port, "/",
        null, null );
    } catch ( URISyntaxException e ) {
      throw new ConnectorException( Reason.CONFIG, "Pinot: " + host + " isn't a valid host" );
    }
  }

  /** The connection's broker URL: http or https, a plain host, a port, and no user, path, query or fragment. */
  static URI brokerUrl( String value ) {
    URI u;
    try {
      u = new URI( value );
    } catch ( URISyntaxException e ) {
      throw new ConnectorException( Reason.CONFIG, "Pinot: the broker URL must be like https://broker.example.com:8099" );
    }
    String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase( Locale.ROOT );
    boolean bare = ( u.getRawPath() == null || u.getRawPath().isEmpty() || u.getRawPath().equals( "/" ) )
      && u.getRawQuery() == null && u.getRawFragment() == null && u.getRawUserInfo() == null;
    if ( !( scheme.equals( "https" ) || scheme.equals( "http" ) ) || u.getHost() == null || u.getPort() < 1 || !bare ) {
      throw new ConnectorException( Reason.CONFIG, "Pinot: the broker URL must be like https://broker.example.com:8099 "
        + "(http or https, a host and a port, nothing else)" );
    }
    return uri( scheme, host( u.getHost() ), port( Optional.of( Integer.toString( u.getPort() ) ), 0 ) );
  }

  /**
   * The JDK's HTTP client writes request headers, the Authorization header among them, to its log when the system
   * property {@code jdk.httpclient.HttpClient.log} has {@code headers} or {@code all}. Then no password is sent.
   */
  static void headersNotLogged( String setting ) {
    String s = setting == null ? "" : setting.toLowerCase( Locale.ROOT );
    if ( s.contains( "headers" ) || s.contains( "all" ) ) {
      throw new ConnectorException( Reason.CONFIG, "Pinot: this server logs HTTP headers (jdk.httpclient.HttpClient.log="
        + setting + "), which would write the password; no password is sent" );
    }
  }

  /** A password over plain HTTP goes only to this computer. */
  static void plainTextOnlyToThisComputer( URI u ) {
    if ( "http".equals( u.getScheme() ) && !LOOPBACK.contains( u.getHost().toLowerCase( Locale.ROOT ) ) ) {
      throw new ConnectorException( Reason.CONFIG, "Pinot: with TLS off the password would travel in plain text to "
        + u.getHost() + "; turn TLS on" );
    }
  }
}
