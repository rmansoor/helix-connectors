package com.crosswalkdata.helix.connectors.rest;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.pentaho.helix.connector.spi.ConnectionSettings;
import org.pentaho.helix.connector.spi.ConnectorContext;
import org.pentaho.helix.connector.spi.ConnectorException;
import org.pentaho.helix.connector.spi.ConnectorException.Reason;
import org.pentaho.helix.connector.spi.ConnectorSession;
import org.pentaho.helix.connector.spi.HttpHeaderLogs;
import org.pentaho.helix.connector.spi.SecretResolver;
import org.pentaho.helix.connector.spi.SourceConnector;

/**
 * REST APIs as tables (CWBA-653): a base URL, the API's resources (given as JSON, or imported from an OpenAPI 3
 * document), sign-in with a user and password, a bearer token or an API key, and writes with POST (REPLACE and UPSERT
 * where a resource defines them). It generalises data-access's API connections (CWBA-77) and keeps their rules: only
 * paths under the base URL, no redirects, a byte cap and time limits ({@link RestUrls}, {@link RestHttp}).
 */
public final class RestConnector implements SourceConnector {

  static final int DEFAULT_MAX_MB = 64;
  static final int MAX_MB = 1024;
  /** The OpenAPI document is capped on its own: at most this much, and never more than the answer limit. */
  static final long MAX_OPENAPI_BYTES = 16L * 1024 * 1024;
  /** An HTTP header name (RFC 9110 token), not one the client sets itself. */
  private static final java.util.regex.Pattern HEADER = java.util.regex.Pattern.compile( "[!#$%&'*+.^_`|~0-9A-Za-z-]{1,64}" );
  private static final Set<String> RESERVED = Set.of( "host", "content-length", "content-type", "connection",
    "transfer-encoding", "expect", "upgrade", "accept", "cookie" );
  private static final java.util.regex.Pattern PARAM = java.util.regex.Pattern.compile( "[A-Za-z0-9_.-]{1,64}" );

  @Override
  public ConnectorSession open( ConnectionSettings settings, SecretResolver secrets, ConnectorContext context ) {
    HttpHeaderLogs.hold();
    RestUrls urls = RestUrls.of( settings.required( "baseUrl" ) );
    Map<String, String> headers = new LinkedHashMap<>();
    Map<String, String> keyQuery = new LinkedHashMap<>();
    signIn( settings, secrets, urls, headers, keyQuery );
    long maxBytes = number( settings, "maxResponseMB", DEFAULT_MAX_MB, 1, MAX_MB, "the answer limit (MB)" ) * 1024L * 1024L;
    long maxPages = number( settings, "maxPages", 1000, 1, 100_000, "pages per read" );
    long maxRows = number( settings, "maxRows", 1_000_000, 1, 100_000_000, "rows per read" );
    Duration timeout = context.timeout();
    Duration connect = timeout.compareTo( Duration.ofSeconds( 15 ) ) < 0 ? timeout : Duration.ofSeconds( 15 );
    RestHttp http = new RestHttp( connect, timeout, maxBytes, headers );
    try {
      java.util.List<Resource> given = Resource.parseAll( settings.get( "resources" ).orElse( null ), http.json() );
      return new RestSession( http, urls, keyQuery, given, settings.get( "openApi" ).map( String::trim ).orElse( null ),
        Math.min( maxBytes, MAX_OPENAPI_BYTES ), maxPages, maxRows, context );
    } catch ( RuntimeException e ) {
      http.close();
      throw e;
    }
  }

  /**
   * One sign-in at most: a user and password (basic), a bearer token, or an API key in a header or a query parameter.
   * Any of them is sent only over TLS, except to this computer, and never while the JDK's HTTP client logs headers or
   * requests (which would write them).
   */
  static void signIn( ConnectionSettings settings, SecretResolver secrets, RestUrls urls, Map<String, String> headers,
                      Map<String, String> keyQuery ) {
    String user = settings.get( "user" ).map( String::trim ).orElse( "" );
    String password = blankToNull( secrets.secret( "password" ) );
    String token = blankToNull( secrets.secret( "token" ) );
    String key = blankToNull( secrets.secret( "apiKey" ) );
    String keyHeader = settings.get( "apiKeyHeader" ).map( String::trim ).orElse( "" );
    String keyParam = settings.get( "apiKeyParam" ).map( String::trim ).orElse( "" );
    int methods = ( user.isEmpty() ? 0 : 1 ) + ( token == null ? 0 : 1 ) + ( key == null ? 0 : 1 );
    if ( methods > 1 ) {
      throw new ConnectorException( Reason.CONFIG, "REST: choose one sign-in: a user and password, a bearer token, or "
        + "an API key" );
    }
    if ( password != null && user.isEmpty() ) {
      throw new ConnectorException( Reason.CONFIG, "REST: a password needs a user" );
    }
    if ( !user.isEmpty() ) {
      if ( password == null ) {
        throw new ConnectorException( Reason.AUTH, "REST: give the password of " + user );
      }
      if ( user.contains( ":" ) || user.matches( "(?s).*\\p{Cntrl}.*" ) ) {
        throw new ConnectorException( Reason.CONFIG, "REST: a user name can't have a colon or a control character" );
      }
      headers.put( "Authorization", "Basic " + Base64.getEncoder().encodeToString( ( user + ":" + password )
        .getBytes( StandardCharsets.UTF_8 ) ) );
    } else if ( token != null ) {
      noControl( token, "the token" );
      headers.put( "Authorization", "Bearer " + token );
    } else if ( key != null ) {
      noControl( key, "the API key" );
      if ( !keyHeader.isEmpty() == !keyParam.isEmpty() ) {
        throw new ConnectorException( Reason.CONFIG, "REST: an API key goes either in a header or in a query parameter: "
          + "set one of them" );
      }
      if ( !keyHeader.isEmpty() ) {
        if ( !HEADER.matcher( keyHeader ).matches() || RESERVED.contains( keyHeader.toLowerCase( Locale.ROOT ) ) ) {
          throw new ConnectorException( Reason.CONFIG, "REST: \"" + RestUrls.safe( keyHeader ) + "\" can't be the API "
            + "key header" );
        }
        headers.put( keyHeader, key );
      } else {
        if ( !PARAM.matcher( keyParam ).matches() ) {
          throw new ConnectorException( Reason.CONFIG, "REST: \"" + RestUrls.safe( keyParam ) + "\" can't be the API "
            + "key parameter (letters, digits, _ . -)" );
        }
        keyQuery.put( keyParam, key );
      }
    } else if ( !keyHeader.isEmpty() || !keyParam.isEmpty() ) {
      throw new ConnectorException( Reason.AUTH, "REST: give the API key" );
    }
    if ( !headers.isEmpty() || !keyQuery.isEmpty() ) {
      notLogged( System.getProperty( "jdk.httpclient.HttpClient.log" ) );
      if ( urls.plainTextToAnotherComputer() ) {
        throw new ConnectorException( Reason.CONFIG, "REST: the sign-in would travel in plain text to "
          + urls.base().getHost() + "; use an https base URL" );
      }
    }
  }

  /**
   * The JDK's HTTP client writes request headers to its log with {@code headers} or {@code all}, and request URLs (an
   * API key in the query among them) with {@code requests}. Then no credential is sent.
   */
  static void notLogged( String setting ) {
    String s = setting == null ? "" : setting.toLowerCase( Locale.ROOT );
    if ( s.contains( "headers" ) || s.contains( "requests" ) || s.contains( "all" ) ) {
      throw new ConnectorException( Reason.CONFIG, "REST: this server logs HTTP requests (jdk.httpclient.HttpClient.log="
        + setting + "), which would write the sign-in; nothing is sent" );
    }
  }

  private static void noControl( String secret, String what ) {
    if ( secret.matches( "(?s).*\\p{Cntrl}.*" ) ) {
      throw new ConnectorException( Reason.CONFIG, "REST: " + what + " has a control character" );
    }
  }

  private static String blankToNull( String s ) {
    return s == null || s.isEmpty() ? null : s;
  }

  static long number( ConnectionSettings settings, String name, long otherwise, long min, long max, String what ) {
    long v;
    try {
      v = settings.get( name ).map( s -> Long.parseLong( s.trim() ) ).orElse( otherwise );
    } catch ( NumberFormatException e ) {
      v = -1;
    }
    if ( v < min || v > max ) {
      throw new ConnectorException( Reason.CONFIG, "REST: " + what + " must be from " + min + " to " + max );
    }
    return v;
  }
}
