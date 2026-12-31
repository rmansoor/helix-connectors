package com.crosswalkdata.helix.connectors.pinot;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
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
import org.pentaho.helix.connector.spi.ConnectorException;
import org.pentaho.helix.connector.spi.ConnectorException.Reason;

/**
 * Pinot's REST API over HTTP/1.1, with the safety limits of this connector:
 * <ul>
 *   <li>HTTP/1.1 only: Pinot's REST server times out on the JDK client's HTTP/2 upgrade (h2c) on {@code http://};</li>
 *   <li>no redirects are followed, so a server can't send the request, and its Authorization header, elsewhere;</li>
 *   <li>a connect limit and a time limit for each request;</li>
 *   <li>an answer is read up to {@code maxBytes}, and refused when it is longer, before any of it is parsed;</li>
 *   <li>the JSON is read with {@link StreamReadConstraints}: nesting depth, string length and number length are capped.</li>
 * </ul>
 * The Authorization header is only added by the caller, to the controller and to a trusted broker
 * ({@link PinotSession}).
 */
final class PinotHttp {

  static final int MAX_DEPTH = 64;
  static final int MAX_NUMBER_LENGTH = 1_000;

  private final HttpClient client;
  private final Duration timeout;
  private final long maxBytes;
  private final String authorization;
  private final ObjectMapper json;

  PinotHttp( Duration connect, Duration timeout, long maxBytes, String authorization ) {
    // the client's selector and worker threads take the context class loader of the thread that makes them; with the
    // connector's, they would keep it in memory after an unload, so they get the platform's
    Thread t = Thread.currentThread();
    ClassLoader before = t.getContextClassLoader();
    t.setContextClassLoader( ClassLoader.getPlatformClassLoader() );
    try {
      this.client = HttpClient.newBuilder().version( HttpClient.Version.HTTP_1_1 )
        .followRedirects( HttpClient.Redirect.NEVER ).connectTimeout( connect )
        .executor( java.util.concurrent.Executors.newCachedThreadPool( r -> {
          Thread w = new Thread( r, "helix-pinot-http" );
          w.setDaemon( true );
          w.setContextClassLoader( ClassLoader.getPlatformClassLoader() );
          return w;
        } ) ).build();
    } finally {
      t.setContextClassLoader( before );
    }
    this.timeout = timeout;
    this.maxBytes = maxBytes;
    this.authorization = authorization;
    int maxString = (int) Math.min( Integer.MAX_VALUE, maxBytes );
    this.json = new ObjectMapper( JsonFactory.builder().streamReadConstraints( StreamReadConstraints.builder()
      .maxNestingDepth( MAX_DEPTH ).maxStringLength( maxString ).maxNumberLength( MAX_NUMBER_LENGTH ).build() )
      .build() );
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
    if ( client.executor().orElse( null ) instanceof java.util.concurrent.ExecutorService e ) {
      e.shutdownNow();
    }
  }

  ObjectMapper json() {
    return json;
  }

  /** GET {@code url}, as JSON. */
  JsonNode get( URI url ) {
    return send( HttpRequest.newBuilder( url ).GET(), url );
  }

  /** POST {@code body} (JSON) to {@code url}, as JSON. */
  JsonNode post( URI url, String body ) {
    return send( HttpRequest.newBuilder( url ).header( "Content-Type", "application/json" )
      .POST( HttpRequest.BodyPublishers.ofString( body, StandardCharsets.UTF_8 ) ), url );
  }

  private JsonNode send( HttpRequest.Builder b, URI url ) {
    b.timeout( timeout ).header( "Accept", "application/json" );
    if ( authorization != null ) {
      b.header( "Authorization", authorization );
    }
    HttpResponse<InputStream> r;
    try {
      r = client.send( b.build(), HttpResponse.BodyHandlers.ofInputStream() );
    } catch ( HttpConnectTimeoutException e ) {
      throw new ConnectorException( Reason.TIMEOUT, "Pinot: " + where( url ) + " didn't answer within "
        + timeout.toSeconds() + " s" );
    } catch ( HttpTimeoutException e ) {
      throw new ConnectorException( Reason.TIMEOUT, "Pinot: " + where( url ) + " didn't answer within "
        + timeout.toSeconds() + " s" );
    } catch ( ConnectException | UnknownHostException e ) {
      throw new ConnectorException( Reason.UNREACHABLE, "Pinot: can't reach " + where( url ) );
    } catch ( IOException e ) {
      throw new ConnectorException( Reason.UNREACHABLE, "Pinot: can't reach " + where( url ) + " ("
        + e.getClass().getSimpleName() + ")" );
    } catch ( InterruptedException e ) {
      Thread.currentThread().interrupt();
      throw new ConnectorException( Reason.CANCELLED, "Pinot: the request was stopped" );
    }
    byte[] body;
    try ( InputStream in = r.body() ) {
      body = readAtMost( in, maxBytes );
    } catch ( IOException e ) {
      throw new ConnectorException( Reason.UNREACHABLE, "Pinot: the answer of " + where( url ) + " broke off" );
    }
    int status = r.statusCode();
    if ( status / 100 == 3 ) {
      throw new ConnectorException( Reason.CONFIG, "Pinot: " + where( url ) + " redirects (" + status
        + "); a redirect isn't followed. Give the address it should be" );
    }
    if ( status == 401 || status == 403 ) {
      throw new ConnectorException( Reason.AUTH, "Pinot: " + where( url ) + " refused the sign-in (" + status + ")" );
    }
    if ( status == 404 ) {
      throw new ConnectorException( Reason.NOT_FOUND, "Pinot: " + where( url ) + " has no " + url.getPath() );
    }
    if ( status / 100 != 2 ) {
      throw new ConnectorException( Reason.OTHER, "Pinot: " + where( url ) + " answered " + status );
    }
    try {
      return json.readTree( body );
    } catch ( IOException e ) {
      throw new ConnectorException( Reason.DATA, "Pinot: " + where( url ) + " gave an answer that isn't JSON this "
        + "connector reads (" + e.getClass().getSimpleName() + ")" );
    }
  }

  /** The stream's bytes, refused when there are more than {@code max}. */
  static byte[] readAtMost( InputStream in, long max ) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    byte[] buf = new byte[ 65536 ];
    long total = 0;
    for ( int n; ( n = in.read( buf ) ) > 0; ) {
      total += n;
      if ( total > max ) {
        throw new ConnectorException( Reason.DATA, "Pinot: the answer is larger than " + max / ( 1024 * 1024 )
          + " MB; ask for fewer rows or columns, or raise the connection's answer limit" );
      }
      out.write( buf, 0, n );
    }
    return out.toByteArray();
  }

  /** host:port of a URL, for messages (never its path or query). */
  static String where( URI url ) {
    return url.getHost() + ":" + url.getPort();
  }
}
