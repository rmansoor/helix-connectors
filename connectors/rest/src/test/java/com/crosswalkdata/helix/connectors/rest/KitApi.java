package com.crosswalkdata.helix.connectors.rest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

/**
 * A small REST API for the tests, on 127.0.0.1, under {@code /api}: HTTP basic sign-in; {@code GET /api/<table>}
 * answers {@code {"items": [...]}} with {@code page}/{@code per_page} paging and an optional {@code id} filter;
 * {@code POST} adds a row object or a list of them, {@code DELETE} empties a table, {@code PUT /api/<table>/<id>}
 * replaces or adds the row with that id. Rows are kept as they were posted (decimals with every digit).
 */
final class KitApi implements AutoCloseable {

  static final String USER = "kit";
  static final String PASSWORD = "kit-Secret-7f3a";

  final ObjectMapper json = RestHttp.mapper( 1 << 20 );
  final Map<String, List<ObjectNode>> tables = new LinkedHashMap<>();
  private final HttpServer server;
  final List<String> requests = new ArrayList<>();

  KitApi() throws IOException {
    server = HttpServer.create( new InetSocketAddress( InetAddress.getLoopbackAddress(), 0 ), 0 );
    server.setExecutor( Executors.newCachedThreadPool( r -> {
      Thread t = new Thread( r, "kit-api" );
      t.setDaemon( true );
      return t;
    } ) );
    server.createContext( "/api/", this::handle );
    server.start();
  }

  int port() {
    return server.getAddress().getPort();
  }

  String baseUrl() {
    return "http://127.0.0.1:" + port() + "/api";
  }

  synchronized List<ObjectNode> table( String name ) {
    return tables.computeIfAbsent( name, n -> new ArrayList<>() );
  }

  private void handle( HttpExchange x ) throws IOException {
    try ( x ) {
      synchronized ( this ) {
        requests.add( x.getRequestMethod() + " " + x.getRequestURI() );
      }
      String auth = x.getRequestHeaders().getFirst( "Authorization" );
      String want = "Basic " + Base64.getEncoder().encodeToString( ( USER + ":" + PASSWORD ).getBytes( StandardCharsets.UTF_8 ) );
      if ( !want.equals( auth ) ) {
        answer( x, 401, "{\"error\":\"sign in\"}" );
        return;
      }
      String[] parts = x.getRequestURI().getRawPath().substring( "/api/".length() ).split( "/" );
      String name = URLDecoder.decode( parts[ 0 ], StandardCharsets.UTF_8 );
      Map<String, String> q = query( x.getRequestURI().getRawQuery() );
      synchronized ( this ) {
        List<ObjectNode> rows = table( name );
        switch ( x.getRequestMethod() ) {
          case "GET" -> {
            List<ObjectNode> pick = new ArrayList<>();
            for ( ObjectNode r : rows ) {
              if ( q.get( "id" ) == null || r.path( "id" ).asText().equals( q.get( "id" ) ) ) {
                pick.add( r );
              }
            }
            int size = Integer.parseInt( q.getOrDefault( "per_page", "1000" ) );
            int page = Integer.parseInt( q.getOrDefault( "page", "1" ) );
            ArrayNode items = json.createArrayNode();
            for ( int i = ( page - 1 ) * size; i < Math.min( pick.size(), page * size ); i++ ) {
              items.add( pick.get( i ) );
            }
            ObjectNode out = json.createObjectNode();
            out.set( "items", items );
            answer( x, 200, json.writeValueAsString( out ) );
          }
          case "POST" -> {
            JsonNode body = json.readTree( x.getRequestBody() );
            if ( body.isArray() ) {
              body.forEach( b -> rows.add( (ObjectNode) b ) );
            } else {
              rows.add( (ObjectNode) body );
            }
            answer( x, 201, "" );
          }
          case "DELETE" -> {
            rows.clear();
            answer( x, 204, "" );
          }
          case "PUT" -> {
            String id = URLDecoder.decode( parts[ 1 ], StandardCharsets.UTF_8 );
            ObjectNode body = (ObjectNode) json.readTree( x.getRequestBody() );
            rows.removeIf( r -> r.path( "id" ).asText().equals( id ) );
            rows.add( body );
            answer( x, 200, "" );
          }
          default -> answer( x, 405, "" );
        }
      }
    }
  }

  private static Map<String, String> query( String raw ) {
    Map<String, String> q = new LinkedHashMap<>();
    if ( raw != null ) {
      for ( String kv : raw.split( "&" ) ) {
        int eq = kv.indexOf( '=' );
        q.put( URLDecoder.decode( eq < 0 ? kv : kv.substring( 0, eq ), StandardCharsets.UTF_8 ),
          eq < 0 ? "" : URLDecoder.decode( kv.substring( eq + 1 ), StandardCharsets.UTF_8 ) );
      }
    }
    return q;
  }

  private static void answer( HttpExchange x, int status, String body ) throws IOException {
    byte[] b = body.getBytes( StandardCharsets.UTF_8 );
    x.getResponseHeaders().set( "Content-Type", "application/json" );
    x.sendResponseHeaders( status, b.length == 0 ? -1 : b.length );
    if ( b.length > 0 ) {
      try ( OutputStream out = x.getResponseBody() ) {
        out.write( b );
      }
    }
  }

  @Override
  public void close() {
    server.stop( 0 );
  }
}
