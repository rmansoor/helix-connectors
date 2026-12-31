package com.crosswalkdata.helix.connectors.rest;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.pentaho.helix.connector.spi.ConnectorException;
import org.pentaho.helix.connector.spi.ConnectorException.Reason;

/**
 * Calls to the API over HTTP/1.1, with this connector's limits:
 * <ul>
 *   <li>no redirects are followed, so a server can't send a request and its credentials elsewhere;</li>
 *   <li>a connect limit and a time limit for each request;</li>
 *   <li>an answer is read up to {@code maxBytes}, and refused when it is longer, before any of it is parsed;</li>
 *   <li>JSON is read with {@link StreamReadConstraints} (nesting depth, string and number length capped), numbers with
 *   a fraction as {@code BigDecimal} so decimals keep every digit;</li>
 *   <li>messages name the host, port and path, never the query (an API key may be in it) or the answer's body.</li>
 * </ul>
 */
final class RestHttp {

  static final int MAX_DEPTH = 64;
  static final int MAX_NUMBER_LENGTH = 1_000;

  /** What a call answered: its status, its Link header's next URL if any, and its JSON (null when empty). */
  record Answer( int status, Optional<String> nextLink, JsonNode json ) { }

  private final HttpClient client;
  private final ExecutorService executor;
  private final Duration timeout;
  private final long maxBytes;
  private final Map<String, String> authHeaders;
  private final ObjectMapper json;

  RestHttp( Duration connect, Duration timeout, long maxBytes, Map<String, String> authHeaders ) {
    // the client's threads take the context class loader of the thread that makes them; with the connector's, they
    // would keep it in memory after an unload, so they get the platform's
    Thread t = Thread.currentThread();
    ClassLoader before = t.getContextClassLoader();
    t.setContextClassLoader( ClassLoader.getPlatformClassLoader() );
    try {
      this.executor = Executors.newCachedThreadPool( r -> {
        Thread w = new Thread( r, "helix-rest-http" );
        w.setDaemon( true );
        w.setContextClassLoader( ClassLoader.getPlatformClassLoader() );
        return w;
      } );
      this.client = HttpClient.newBuilder().version( HttpClient.Version.HTTP_1_1 )
        .followRedirects( HttpClient.Redirect.NEVER ).connectTimeout( connect ).executor( executor ).build();
    } finally {
      t.setContextClassLoader( before );
    }
    this.timeout = timeout;
    this.maxBytes = maxBytes;
    this.authHeaders = Map.copyOf( authHeaders );
    this.json = mapper( maxBytes );
  }

  static ObjectMapper mapper( long maxBytes ) {
    int maxString = (int) Math.min( Integer.MAX_VALUE, maxBytes );
    return new ObjectMapper( JsonFactory.builder().streamReadConstraints( StreamReadConstraints.builder()
      .maxNestingDepth( MAX_DEPTH ).maxStringLength( maxString ).maxNumberLength( MAX_NUMBER_LENGTH ).build() ).build() )
      .enable( DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS )
      .setNodeFactory( com.fasterxml.jackson.databind.node.JsonNodeFactory.withExactBigDecimals( true ) );
  }

  /** Stops the client's threads where the JDK can (21 and later); else they end once the client is unreferenced. */
  void close() {
    if ( client instanceof AutoCloseable c ) {
      try {
        c.close();
      } catch ( Exception e ) {
        // nothing left to do
      }
    }
    executor.shutdownNow();
  }

  ObjectMapper json() {
    return json;
  }

  Duration timeout() {
    return timeout;
  }

  Answer get( URI url ) {
    return send( "GET", url, null, maxBytes );
  }

  /** GET with a smaller answer limit (the OpenAPI document). */
  Answer get( URI url, long cap ) {
    return send( "GET", url, null, Math.min( cap, maxBytes ) );
  }

  /** {@code method} (POST, PUT or DELETE) with an optional JSON body. */
  Answer send( String method, URI url, JsonNode body ) {
    return send( method, url, body, maxBytes );
  }

  private Answer send( String method, URI url, JsonNode body, long cap ) {
    HttpRequest.Builder b = HttpRequest.newBuilder( url ).timeout( timeout ).header( "Accept", "application/json" );
    if ( body != null ) {
      byte[] bytes;
      try {
        bytes = json.writeValueAsBytes( body );
      } catch ( IOException e ) {
        throw new ConnectorException( Reason.DATA, "REST: a row couldn't be written as JSON" );
      }
      b.header( "Content-Type", "application/json" ).method( method, HttpRequest.BodyPublishers.ofByteArray( bytes ) );
    } else {
      b.method( method, HttpRequest.BodyPublishers.noBody() );
    }
    authHeaders.forEach( b::header );
    HttpResponse<InputStream> r;
    try {
      r = client.send( b.build(), HttpResponse.BodyHandlers.ofInputStream() );
    } catch ( HttpConnectTimeoutException e ) {
      throw new ConnectorException( Reason.TIMEOUT, "REST: " + host( url ) + " didn't answer within "
        + timeout.toSeconds() + " s" );
    } catch ( HttpTimeoutException e ) {
      throw new ConnectorException( Reason.TIMEOUT, "REST: " + RestUrls.where( url ) + " didn't answer within "
        + timeout.toSeconds() + " s" );
    } catch ( ConnectException | UnknownHostException e ) {
      throw new ConnectorException( Reason.UNREACHABLE, "REST: can't reach " + host( url ) );
    } catch ( IOException e ) {
      throw new ConnectorException( Reason.UNREACHABLE, "REST: can't reach " + host( url ) + " ("
        + e.getClass().getSimpleName() + ")" );
    } catch ( InterruptedException e ) {
      Thread.currentThread().interrupt();
      throw new ConnectorException( Reason.CANCELLED, "REST: the request was stopped" );
    }
    byte[] bytes;
    try ( InputStream in = r.body() ) {
      bytes = readAtMost( in, cap );
    } catch ( IOException e ) {
      throw new ConnectorException( Reason.UNREACHABLE, "REST: the answer of " + RestUrls.where( url ) + " broke off" );
    }
    int status = r.statusCode();
    String what = method + " " + RestUrls.where( url );
    if ( status / 100 == 3 ) {
      throw new ConnectorException( Reason.CONFIG, "REST: " + what + " redirects (" + status + "); a redirect isn't "
        + "followed. Give the path it should be" );
    }
    if ( status == 401 || status == 403 ) {
      throw new ConnectorException( Reason.AUTH, "REST: " + what + " refused the sign-in (" + status + ")" );
    }
    if ( status == 404 ) {
      throw new ConnectorException( Reason.NOT_FOUND, "REST: " + what + " isn't there (404)" );
    }
    if ( status == 429 ) {
      throw new ConnectorException( Reason.OTHER, "REST: " + what + " asks to slow down (429); try again later" );
    }
    if ( status / 100 != 2 ) {
      throw new ConnectorException( Reason.OTHER, "REST: " + what + " answered " + status );
    }
    JsonNode node = null;
    if ( bytes.length > 0 && !new String( bytes, 0, Math.min( bytes.length, 64 ), StandardCharsets.UTF_8 ).isBlank() ) {
      try {
        node = json.readTree( bytes );
      } catch ( IOException e ) {
        if ( "GET".equals( method ) ) {
          throw new ConnectorException( Reason.DATA, "REST: " + what + " gave an answer that isn't JSON this connector "
            + "reads (" + e.getClass().getSimpleName() + ")" );
        }
        // a write's answer is only checked for its status
      }
    }
    return new Answer( status, next( r.headers().allValues( "Link" ) ), node );
  }

  /** The URL of {@code rel="next"} in Link headers (RFC 8288), if there is one. */
  static Optional<String> next( java.util.List<String> links ) {
    for ( String header : links ) {
      for ( String part : header.split( ",(?=\\s*<)" ) ) {
        String p = part.trim();
        int close = p.indexOf( '>' );
        if ( !p.startsWith( "<" ) || close < 0 ) {
          continue;
        }
        String params = p.substring( close + 1 ).toLowerCase( java.util.Locale.ROOT );
        if ( params.matches( "(?s).*;\\s*rel\\s*=\\s*\"?([^\";]*\\s)?next(\\s[^\";]*)?\"?\\s*(;.*)?" ) ) {
          return Optional.of( p.substring( 1, close ) );
        }
      }
    }
    return Optional.empty();
  }

  /** The stream's bytes, refused when there are more than {@code max}. */
  static byte[] readAtMost( InputStream in, long max ) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    byte[] buf = new byte[ 65536 ];
    long total = 0;
    for ( int n; ( n = in.read( buf ) ) > 0; ) {
      total += n;
      if ( total > max ) {
        throw new ConnectorException( Reason.DATA, "REST: the answer is larger than " + max / ( 1024 * 1024 )
          + " MB; ask for smaller pages, or raise the connection's answer limit" );
      }
      out.write( buf, 0, n );
    }
    return out.toByteArray();
  }

  private static String host( URI u ) {
    return u.getHost() + ( u.getPort() == -1 ? "" : ":" + u.getPort() );
  }
}
