package com.crosswalkdata.helix.connectors.pinot;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.pentaho.helix.connector.spi.ConnectionSettings;
import org.pentaho.helix.connector.spi.ConnectorContext;
import org.pentaho.helix.connector.spi.ConnectorException;
import org.pentaho.helix.connector.spi.ConnectorException.Reason;
import org.pentaho.helix.connector.spi.PortableType;

class PinotConnectorTest {

  private HttpServer server;
  /** The Authorization header of each request the fake server saw, by path. */
  private final List<String> seen = new CopyOnWriteArrayList<>();

  @AfterEach
  void stop() {
    if ( server != null ) {
      server.stop( 0 );
    }
  }

  /** A fake Pinot on 127.0.0.1 that answers {@code path} with {@code status} and {@code body}. */
  private int serve( Map<String, Object[]> answers ) throws IOException {
    server = HttpServer.create( new InetSocketAddress( InetAddress.getLoopbackAddress(), 0 ), 0 );
    answers.forEach( ( path, a ) -> server.createContext( path, x -> {
      seen.add( x.getRequestURI().getPath() + " " + x.getRequestHeaders().getFirst( "Authorization" ) );
      byte[] b = ( (String) a[ 1 ] ).getBytes( StandardCharsets.UTF_8 );
      if ( a.length > 2 ) {
        x.getResponseHeaders().add( "Location", (String) a[ 2 ] );
      }
      x.sendResponseHeaders( (Integer) a[ 0 ], b.length );
      try ( OutputStream o = x.getResponseBody() ) {
        o.write( b );
      }
    } ) );
    server.start();
    return server.getAddress().getPort();
  }

  private static ConnectionSettings settings( String... kv ) {
    Map<String, String> m = new java.util.LinkedHashMap<>();
    for ( int i = 0; i < kv.length; i += 2 ) {
      m.put( kv[ i ], kv[ i + 1 ] );
    }
    return new ConnectionSettings( m );
  }

  private static PinotSession open( ConnectionSettings s, String password ) {
    return (PinotSession) new PinotConnector().open( s, n -> n.equals( "password" ) ? password : null,
      ConnectorContext.of( Duration.ofSeconds( 5 ) ) );
  }

  @Test
  void aBrokerOnAnotherHostIsRefusedAndGetsNoPassword() throws Exception {
    int port = serve( Map.of( "/v2/brokers/tables/t", new Object[] { 200,
      "[{\"host\":\"evil.example.com\",\"port\":8000},{\"host\":\"10.0.0.9\",\"port\":8000}]" } ) );
    PinotSession s = open( settings( "host", "127.0.0.1", "port", "" + port, "tls", "false", "user", "ana" ), "pw" );
    ConnectorException e = assertThrows( ConnectorException.class, () -> s.broker( "t" ) );
    assertEquals( Reason.CONFIG, e.reason() );
    assertTrue( e.getMessage().contains( "broker URL" ), e.getMessage() );
    assertFalse( e.getMessage().contains( "pw" ) );
  }

  @Test
  void aBrokerOnTheControllersHostIsUsed() throws Exception {
    int port = serve( Map.of( "/v2/brokers/tables/t", new Object[] { 200,
      "[{\"host\":\"other\",\"port\":1},{\"host\":\"127.0.0.1\",\"port\":8123}]" } ) );
    PinotSession s = open( settings( "host", "127.0.0.1", "port", "" + port, "tls", "false" ), null );
    assertEquals( URI.create( "http://127.0.0.1:8123/" ), s.broker( "t" ) );
  }

  @Test
  void theConnectionsBrokerUrlWinsAndIsChecked() throws Exception {
    PinotSession s = open( settings( "host", "127.0.0.1", "tls", "false", "brokerUrl", "http://127.0.0.1:18099" ),
      null );
    assertEquals( URI.create( "http://127.0.0.1:18099/" ), s.broker( "anything" ) );
    for ( String bad : new String[] { "ftp://h:1", "https://h", "https://u:p@h:1", "https://h:1/x", "https://h:1?a=b",
      "https://h;x:1", "file:///etc/passwd", "https://h:1#f" } ) {
      assertThrows( ConnectorException.class, () -> PinotConnector.brokerUrl( bad ), bad );
    }
  }

  @Test
  void redirectsAreNotFollowedAndTheHeaderDoesntMove() throws Exception {
    int other = serve( Map.of( "/tables", new Object[] { 302, "", "http://127.0.0.1:1/stolen" } ) );
    PinotSession s = open( settings( "host", "127.0.0.1", "port", "" + other, "tls", "false", "user", "ana" ), "pw" );
    ConnectorException e = assertThrows( ConnectorException.class, s::test );
    assertTrue( e.getMessage().contains( "redirect" ), e.getMessage() );
    assertEquals( 1, seen.size(), "one request, no second one to the redirect" );
  }

  @Test
  void aPasswordNeedsTlsExceptToThisComputer() {
    assertThrows( ConnectorException.class, () -> open( settings( "host", "pinot.example.com", "tls", "false", "user",
      "ana" ), "pw" ) );
    assertThrows( ConnectorException.class, () -> open( settings( "host", "127.0.0.1", "tls", "false", "user", "ana",
      "brokerUrl", "http://broker.example.com:8099" ), "pw" ) );
    assertThrows( ConnectorException.class, () -> open( settings( "host", "127.0.0.1", "tls", "false" ), "pw" ) );
    open( settings( "host", "127.0.0.1", "tls", "false", "user", "ana" ), "pw" );
  }

  @Test
  void noPasswordWhenTheJdkLogsHeaders() {
    assertThrows( ConnectorException.class, () -> PinotConnector.headersNotLogged( "headers,requests" ) );
    assertThrows( ConnectorException.class, () -> PinotConnector.headersNotLogged( "all" ) );
    PinotConnector.headersNotLogged( "requests" );
    PinotConnector.headersNotLogged( null );
  }

  @Test
  void hostsArePlain() {
    for ( String bad : new String[] { "h:9000", "user@h", "h/x", "h?x", "h;x", "", " ", "h h" } ) {
      assertThrows( ConnectorException.class, () -> PinotConnector.host( bad ), bad );
    }
    assertEquals( "pinot.example.com", PinotConnector.host( " Pinot.Example.com " ) );
  }

  @Test
  void anAnswerOverTheLimitIsRefusedBeforeItIsRead() throws Exception {
    String big = "{\"tables\":[\"" + "x".repeat( 2 * 1024 * 1024 ) + "\"]}";
    int port = serve( Map.of( "/tables", new Object[] { 200, big } ) );
    PinotSession s = open( settings( "host", "127.0.0.1", "port", "" + port, "tls", "false", "maxResponseMB", "1" ),
      null );
    ConnectorException e = assertThrows( ConnectorException.class, s::test );
    assertEquals( Reason.DATA, e.reason() );
    assertTrue( e.getMessage().contains( "larger than 1 MB" ), e.getMessage() );
  }

  @Test
  void deepOrHugeJsonIsRefused() throws Exception {
    String deep = "[".repeat( PinotHttp.MAX_DEPTH + 10 ) + "]".repeat( PinotHttp.MAX_DEPTH + 10 );
    String number = "{\"n\":" + "9".repeat( PinotHttp.MAX_NUMBER_LENGTH + 10 ) + "}";
    int port = serve( Map.of( "/tables", new Object[] { 200, deep }, "/schemas", new Object[] { 200, number } ) );
    PinotSession s = open( settings( "host", "127.0.0.1", "port", "" + port, "tls", "false" ), null );
    assertEquals( Reason.DATA, assertThrows( ConnectorException.class, s::test ).reason() );
    PinotHttp http = new PinotHttp( Duration.ofSeconds( 5 ), Duration.ofSeconds( 5 ), 1 << 20, null );
    assertEquals( Reason.DATA, assertThrows( ConnectorException.class, () -> http.get( URI.create(
      "http://127.0.0.1:" + port + "/schemas" ) ) ).reason() );
  }

  @Test
  void aSilentHostTimesOut() throws Exception {
    try ( java.net.ServerSocket silent = new java.net.ServerSocket( 0, 5, InetAddress.getLoopbackAddress() ) ) {
      PinotHttp http = new PinotHttp( Duration.ofSeconds( 2 ), Duration.ofSeconds( 2 ), 1 << 20, null );
      long t = System.nanoTime();
      ConnectorException e = assertThrows( ConnectorException.class, () -> http.get( URI.create( "http://127.0.0.1:"
        + silent.getLocalPort() + "/tables" ) ) );
      assertEquals( Reason.TIMEOUT, e.reason() );
      assertTrue( System.nanoTime() - t < 10_000_000_000L );
    }
  }

  @Test
  void pinotsValuesBecomePortableValues() throws Exception {
    ObjectMapper m = new ObjectMapper();
    assertEquals( 3L, PinotSession.value( m.readTree( "3" ), PortableType.INTEGER ) );
    assertEquals( new BigDecimal( "12.5" ), PinotSession.value( m.readTree( "\"12.5\"" ), PortableType.DECIMAL ) );
    assertEquals( LocalDateTime.of( 2026, 12, 22, 10, 15, 30 ), PinotSession.value( m.readTree(
      "\"2026-12-22 10:15:30.0\"" ), PortableType.TIMESTAMP ) );
    assertEquals( LocalDateTime.of( 2026, 12, 22, 10, 15, 30 ), PinotSession.value( m.readTree( "1797934530000" ),
      PortableType.TIMESTAMP ) );
    assertArrayEquals( new byte[] { 10, (byte) 255 }, (byte[]) PinotSession.value( m.readTree( "\"0aff\"" ),
      PortableType.BINARY ) );
    assertEquals( true, PinotSession.value( m.readTree( "true" ), PortableType.BOOLEAN ) );
    assertNull( PinotSession.value( m.readTree( "null" ), PortableType.STRING ) );
    assertThrows( ConnectorException.class, () -> PinotSession.value( m.readTree( "\"x\"" ), PortableType.INTEGER ) );
    assertEquals( PortableType.JSON, PinotSession.type( "STRING", false ) );
    assertEquals( PortableType.INTEGER, PinotSession.type( "INT", true ) );
  }

  @Test
  void aFailedQueryIsReportedWithItsReason() throws Exception {
    ObjectMapper m = new ObjectMapper();
    ConnectorException e = assertThrows( ConnectorException.class, () -> PinotSession.failure( m.readTree(
      "{\"exceptions\":[{\"errorCode\":190,\"message\":\"TableDoesNotExistError\"}]}" ) ) );
    assertEquals( Reason.NOT_FOUND, e.reason() );
    PinotSession.failure( m.readTree( "{\"exceptions\":[]}" ) );
  }

  @Test
  void tableNamesCantLeaveTheirPathSegment() {
    PinotSession s = open( settings( "host", "127.0.0.1", "tls", "false" ), null );
    for ( String bad : new String[] { "a/b", "..", "a?b", "a#b", "a\\b", "a\"b" } ) {
      assertThrows( ConnectorException.class, () -> s.path( "/tables/", bad, "/schema" ), bad );
    }
    assertEquals( "/tables/kit_types/schema", s.path( "/tables/", "kit_types", "/schema" ).getPath() );
    assertTrue( Optional.of( s.path( "/tables/", "a b", "" ).toString() ).get().contains( "a%20b" ) );
  }
}
