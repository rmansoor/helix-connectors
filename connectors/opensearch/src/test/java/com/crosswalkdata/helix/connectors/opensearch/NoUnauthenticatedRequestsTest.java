// SPDX-FileCopyrightText: 2026 CrossWalk Data
// SPDX-License-Identifier: Apache-2.0
package com.crosswalkdata.helix.connectors.opensearch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Base64;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * No request reaches the cluster without credentials (CWBA-1265). OpenSearch's security plugin counts each request
 * without them as a failed sign-in, and Amazon OpenSearch Service blocks the user after about ten: then the right
 * password fails too, for minutes. The stand-in server here answers like the security plugin (401 and a Basic
 * challenge) and records every request. The connector's own driver, OpenSearch's driver included, connects to it with
 * TLS off (a password is allowed to a loopback address), with its reachability check on.
 */
class NoUnauthenticatedRequestsTest {

  private static final String USER = "reader";

  /** The password the server takes; the security plugin decodes Basic credentials as UTF-8 (HTTPHelper). */
  private String password = "s3cret:with-colon";

  /** Each request's method and path, and whether it came with the right Authorization header. */
  private final List<String> requests = new CopyOnWriteArrayList<>();
  private final List<String> refused = new CopyOnWriteArrayList<>();
  private HttpServer server;

  @BeforeEach
  void start() throws IOException {
    server = HttpServer.create( new InetSocketAddress( InetAddress.getLoopbackAddress(), 0 ), 0 );
    server.createContext( "/", this::answer );
    server.start();
  }

  @AfterEach
  void stop() {
    server.stop( 0 );
  }

  private void answer( HttpExchange ex ) throws IOException {
    String what = ex.getRequestMethod() + " " + ex.getRequestURI().getPath();
    requests.add( what );
    ex.getRequestBody().readAllBytes();
    String good = "Basic " + Base64.getEncoder().encodeToString( ( USER + ":" + password )
      .getBytes( StandardCharsets.UTF_8 ) );
    if ( !good.equals( ex.getRequestHeaders().getFirst( "Authorization" ) ) ) {
      refused.add( what );
      ex.getResponseHeaders().add( "WWW-Authenticate", "Basic realm=\"OpenSearch Security\"" );
      ex.sendResponseHeaders( 401, -1 );
      ex.close();
      return;
    }
    String body = ex.getRequestURI().getPath().startsWith( "/_plugins/_sql" )
      ? "{\"schema\":[{\"name\":\"1\",\"type\":\"integer\"}],\"datarows\":[[1]],\"total\":1,\"size\":1,\"status\":200}"
      : "{\"cluster_name\":\"kit\",\"version\":{\"number\":\"2.19.4\",\"distribution\":\"opensearch\"}}";
    reply( ex, body );
  }

  /** A JSON answer; HEAD gets the status only. */
  private static void reply( HttpExchange ex, String body ) throws IOException {
    boolean head = "HEAD".equals( ex.getRequestMethod() );
    byte[] b = body.getBytes( StandardCharsets.UTF_8 );
    ex.getResponseHeaders().add( "Content-Type", "application/json" );
    ex.sendResponseHeaders( 200, head ? -1 : b.length );
    if ( !head ) {
      ex.getResponseBody().write( b );
    }
    ex.close();
  }

  private Properties signIn() {
    Properties p = new Properties();
    p.setProperty( "user", USER );
    p.setProperty( "password", password );
    p.setProperty( "tls", "false" );
    return p;
  }

  @Test
  void connectionsAndQueriesSendCredentialsEveryTime() throws Exception {
    String url = "jdbc:opensearch://127.0.0.1:" + server.getAddress().getPort();
    int rows = 0;
    for ( int c = 0; c < 3; c++ ) {
      try ( Connection con = new HelixOpenSearchDriver().connect( url, signIn() );
            Statement st = con.createStatement() ) {
        for ( int q = 0; q < 3; q++ ) {
          try ( ResultSet rs = st.executeQuery( "SELECT 1" ) ) {
            while ( rs.next() ) {
              rows += rs.getInt( 1 );
            }
          }
        }
      }
    }
    assertEquals( 9, rows );
    assertEquals( List.of(), refused, "requests without credentials, of " + requests );
    assertTrue( requests.contains( "HEAD /" ), "the reachability check ran: " + requests );
    assertTrue( requests.stream().filter( r -> r.startsWith( "POST /_plugins/_sql" ) ).count() >= 9, requests
      .toString() );
  }

  @Test
  void aNonAsciiPasswordIsSentAsUtf8() throws Exception {
    password = "pä:ss wörd€";
    try ( Connection con = new HelixOpenSearchDriver().connect( "jdbc:opensearch://127.0.0.1:" + server.getAddress()
      .getPort(), signIn() ); Statement st = con.createStatement(); ResultSet rs = st.executeQuery( "SELECT 1" ) ) {
      assertTrue( rs.next() );
    }
    assertEquals( List.of(), refused, "requests refused, of " + requests );
  }

  @Test
  void withoutAUserNothingIsSent() throws Exception {
    server.removeContext( "/" );
    List<String> headers = new CopyOnWriteArrayList<>();
    server.createContext( "/", ex -> {
      String a = ex.getRequestHeaders().getFirst( "Authorization" );
      headers.add( a == null ? "none" : a );
      ex.getRequestBody().readAllBytes();
      reply( ex, "{\"cluster_name\":\"kit\",\"version\":{\"number\":\"2.19.4\"}}" );
    } );
    Properties p = new Properties();
    p.setProperty( "tls", "false" );
    try ( Connection con = new HelixOpenSearchDriver().connect( "jdbc:opensearch://127.0.0.1:" + server.getAddress()
      .getPort(), p ) ) {
      assertTrue( !con.isClosed() );
    }
    assertTrue( !headers.isEmpty() && headers.stream().allMatch( "none"::equals ), headers.toString() );
  }
}
