package com.crosswalkdata.helix.connectors.rest;

import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.pentaho.helix.connector.spi.ConnectorException;
import org.pentaho.helix.connector.spi.ConnectorException.Reason;

/**
 * Where a call may go (the rules of data-access's API connections, CWBA-77, and stricter): only to the base URL's
 * scheme, host and port, and only to a path under the base URL's path. That holds for resource paths, the OpenAPI
 * document's path, next-page links and the URLs an API's answers name. Values never become part of a host: path and
 * query values are percent-encoded, and dot segments and encoded slashes are refused.
 */
final class RestUrls {

  static final Set<String> LOOPBACK = Set.of( "localhost", "127.0.0.1", "::1", "[::1]" );

  private final URI base;

  private RestUrls( URI base ) {
    this.base = base;
  }

  /** The connection's base URL: http or https, a host, an optional port and path; no user, query or fragment. */
  static RestUrls of( String baseUrl ) {
    URI u;
    try {
      u = new URI( baseUrl.trim() );
    } catch ( URISyntaxException e ) {
      throw new ConnectorException( Reason.CONFIG, "REST: the base URL must be like https://api.example.com/v1" );
    }
    String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase( Locale.ROOT );
    if ( !( scheme.equals( "http" ) || scheme.equals( "https" ) ) || u.getHost() == null || u.getRawUserInfo() != null
      || u.getRawQuery() != null || u.getRawFragment() != null ) {
      throw new ConnectorException( Reason.CONFIG, "REST: the base URL must be http or https with a host, and no user, "
        + "query or fragment (like https://api.example.com/v1)" );
    }
    String path = u.getRawPath() == null ? "" : u.getRawPath();
    checkSegments( path, "the base URL" );
    if ( !path.endsWith( "/" ) ) {
      path = path + "/";
    }
    try {
      return new RestUrls( new URI( scheme, null, u.getHost().toLowerCase( Locale.ROOT ), u.getPort(), null, null, null )
        .resolve( path ) );
    } catch ( URISyntaxException e ) {
      throw new ConnectorException( Reason.CONFIG, "REST: the base URL isn't valid" );
    }
  }

  URI base() {
    return base;
  }

  boolean plainTextToAnotherComputer() {
    return "http".equals( base.getScheme() ) && !LOOPBACK.contains( base.getHost() );
  }

  /**
   * The URL of {@code path} (relative to the base URL; a leading slash is taken as relative too) with the query
   * parameters, percent-encoded. A path that leaves the base URL is refused.
   */
  URI resolve( String path, Map<String, String> query ) {
    return resolve( path, query, null );
  }

  /**
   * As {@link #resolve(String, Map)}, where the whole segment {@code {key}} of {@code path} is {@code key}, encoded as
   * one segment (a slash or dot in it stays inside it).
   */
  URI resolve( String path, Map<String, String> query, String key ) {
    if ( path == null ) {
      path = "";
    }
    String p = path.trim().replaceAll( "^/+", "" );
    if ( p.contains( "?" ) || p.contains( "#" ) || p.contains( "\\" ) || p.matches( "(?s).*\\p{Cntrl}.*" )
      || p.contains( "//" ) ) {
      throw new ConnectorException( Reason.CONFIG, "REST: \"" + safe( path ) + "\" isn't a plain path (put query "
        + "parameters in \"query\")" );
    }
    checkSegments( p, "\"" + safe( path ) + "\"" );
    StringBuilder raw = new StringBuilder( base.getRawPath() );
    for ( String seg : p.split( "/", -1 ) ) {
      if ( !seg.isEmpty() ) {
        if ( seg.equals( "{key}" ) ) {
          if ( key == null ) {
            throw new ConnectorException( Reason.CONFIG, "REST: \"" + safe( path ) + "\" needs a key" );
          }
          if ( key.isEmpty() || key.equals( "." ) || key.equals( ".." ) ) {
            throw new ConnectorException( Reason.DATA, "REST: a key can't be empty, . or .." );
          }
          raw.append( segment( key ).replace( ".", "%2E" ) ).append( '/' );
        } else {
          raw.append( segment( seg ) ).append( '/' );
        }
      }
    }
    if ( !p.isEmpty() && !p.endsWith( "/" ) && raw.charAt( raw.length() - 1 ) == '/' ) {
      raw.setLength( raw.length() - 1 );
    }
    return build( raw.toString(), query( query ) );
  }

  /** A path segment holding a value (a key in an upsert path): every reserved character is encoded. */
  static String segment( String value ) {
    return URLEncoder.encode( value, StandardCharsets.UTF_8 ).replace( "+", "%20" );
  }

  /**
   * A URL an API gave (a next-page link, relative or absolute): allowed only on the base URL's scheme, host and port and
   * under its path. Extra query parameters the caller adds (the API key) are appended.
   */
  URI follow( String link, Map<String, String> extraQuery ) {
    URI u;
    try {
      u = base.resolve( new URI( link.trim() ) );
    } catch ( URISyntaxException | IllegalArgumentException e ) {
      throw new ConnectorException( Reason.DATA, "REST: the API gave a next-page link that isn't a URL" );
    }
    if ( !inside( u ) ) {
      throw new ConnectorException( Reason.DATA, "REST: the API's next-page link leaves the base URL ("
        + where( u ) + "); it isn't followed" );
    }
    checkSegments( u.getRawPath(), "the API's next-page link" );
    String q = u.getRawQuery();
    Map<String, String> missing = new java.util.LinkedHashMap<>();
    if ( extraQuery != null ) {
      extraQuery.forEach( ( k, v ) -> {
        String name = URLEncoder.encode( k, StandardCharsets.UTF_8 ) + "=";
        if ( q == null || !( "&" + q ).contains( "&" + name ) ) {
          missing.put( k, v );
        }
      } );
    }
    String extra = query( missing );
    String all = q == null ? extra : extra == null ? q : q + "&" + extra;
    return build( u.getRawPath(), all );
  }

  /**
   * Whether {@code u} is on the base URL's scheme, host and port and under its path, compared by whole segments: the
   * base path is taken with a trailing slash, so a base of {@code /api} allows {@code /api} and {@code /api/x} but not
   * {@code /apix} or {@code /api-admin}.
   */
  boolean inside( URI u ) {
    String basePath = base.getRawPath().endsWith( "/" ) ? base.getRawPath() : base.getRawPath() + "/";
    String path = u.getRawPath();
    return u.getScheme() != null && u.getScheme().equalsIgnoreCase( base.getScheme() ) && u.getHost() != null
      && u.getHost().equalsIgnoreCase( base.getHost() ) && port( u ) == port( base ) && u.getRawUserInfo() == null
      && path != null && ( path.endsWith( "/" ) ? path : path + "/" ).startsWith( basePath );
  }

  private static int port( URI u ) {
    return u.getPort() != -1 ? u.getPort() : "https".equalsIgnoreCase( u.getScheme() ) ? 443 : 80;
  }

  private URI build( String rawPath, String rawQuery ) {
    String s = base.getScheme() + "://" + base.getRawAuthority() + rawPath + ( rawQuery == null ? "" : "?" + rawQuery );
    URI u = URI.create( s );
    if ( !inside( u ) ) {
      throw new ConnectorException( Reason.CONFIG, "REST: that path leaves the base URL" );
    }
    return u;
  }

  static String query( Map<String, String> query ) {
    if ( query == null || query.isEmpty() ) {
      return null;
    }
    StringBuilder q = new StringBuilder();
    query.forEach( ( k, v ) -> {
      if ( q.length() > 0 ) {
        q.append( '&' );
      }
      q.append( URLEncoder.encode( k, StandardCharsets.UTF_8 ) ).append( '=' )
        .append( URLEncoder.encode( v == null ? "" : v, StandardCharsets.UTF_8 ) );
    } );
    return q.toString();
  }

  /** No {@code .} or {@code ..} segments, plain or encoded, and no encoded slash or backslash. */
  static void checkSegments( String path, String what ) {
    if ( path == null ) {
      return;
    }
    String lower = path.toLowerCase( Locale.ROOT );
    if ( lower.contains( "%2f" ) || lower.contains( "%5c" ) || lower.contains( "%00" ) ) {
      throw new ConnectorException( Reason.CONFIG, "REST: " + what + " has an encoded slash or NUL" );
    }
    for ( String seg : lower.split( "/", -1 ) ) {
      String d = seg.replace( "%2e", "." );
      if ( d.equals( "." ) || d.equals( ".." ) ) {
        throw new ConnectorException( Reason.CONFIG, "REST: " + what + " has a . or .. segment" );
      }
    }
  }

  /** host:port and path of a URL, for messages: never its query, which may hold an API key. */
  static String where( URI u ) {
    return u.getHost() + ( u.getPort() == -1 ? "" : ":" + u.getPort() ) + ( u.getRawPath() == null ? "" : u.getRawPath() );
  }

  /** A path a user gave, for a message: printable characters only, at most 200 of them. */
  static String safe( String s ) {
    String t = s.replaceAll( "\\p{Cntrl}", "?" );
    return t.length() > 200 ? t.substring( 0, 200 ) + "…" : t;
  }
}
