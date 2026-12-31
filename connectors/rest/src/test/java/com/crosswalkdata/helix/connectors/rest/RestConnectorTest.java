package com.crosswalkdata.helix.connectors.rest;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.absent;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.delete;
import static com.github.tomakehurst.wiremock.client.WireMock.deleteRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.put;
import static com.github.tomakehurst.wiremock.client.WireMock.putRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.tomakehurst.wiremock.WireMockServer;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pentaho.helix.connector.spi.Column;
import org.pentaho.helix.connector.spi.ConnectionSettings;
import org.pentaho.helix.connector.spi.ConnectorContext;
import org.pentaho.helix.connector.spi.ConnectorException;
import org.pentaho.helix.connector.spi.ConnectorException.Reason;
import org.pentaho.helix.connector.spi.ConnectorSession;
import org.pentaho.helix.connector.spi.Filter;
import org.pentaho.helix.connector.spi.PortableType;
import org.pentaho.helix.connector.spi.ReadRequest;
import org.pentaho.helix.connector.spi.RowStream;
import org.pentaho.helix.connector.spi.Rows;
import org.pentaho.helix.connector.spi.TableRef;
import org.pentaho.helix.connector.spi.TableSchema;
import org.pentaho.helix.connector.spi.WriteMode;
import org.pentaho.helix.connector.spi.WriteRequest;

/** The REST connector against WireMock stubs: paging, limits, errors, sign-in, OpenAPI import and writes. */
class RestConnectorTest {

  private WireMockServer api;
  private final Map<String, String> secrets = new HashMap<>();

  @BeforeEach
  void start() {
    api = new WireMockServer( options().dynamicPort().bindAddress( "127.0.0.1" ) );
    api.start();
  }

  @AfterEach
  void stop() {
    api.stop();
  }

  private String base() {
    return "http://127.0.0.1:" + api.port() + "/v1";
  }

  private ConnectorSession open( Map<String, String> settings ) {
    Map<String, String> s = new HashMap<>( settings );
    s.putIfAbsent( "baseUrl", base() );
    return new RestConnector().open( new ConnectionSettings( s ), secrets::get, ConnectorContext.of( Duration.ofSeconds( 2 ) ) );
  }

  private ConnectorSession open( String resources ) {
    return open( Map.of( "resources", resources ) );
  }

  private static List<Object[]> all( RowStream rows ) {
    try ( rows ) {
      List<Object[]> out = new ArrayList<>();
      for ( Object[] r; ( r = rows.next() ) != null; ) {
        out.add( r );
      }
      return out;
    }
  }

  private static final String COLS = "[{\"name\":\"id\",\"type\":\"integer\"}]";

  // ---- paging

  @Test
  void pagePagingReadsUntilAShortPage() {
    api.stubFor( get( urlPathEqualTo( "/v1/o" ) ).withQueryParam( "page", equalTo( "1" ) ).withQueryParam( "n", equalTo( "2" ) )
      .willReturn( okJson( "{\"data\":[{\"id\":1},{\"id\":2}]}" ) ) );
    api.stubFor( get( urlPathEqualTo( "/v1/o" ) ).withQueryParam( "page", equalTo( "2" ) )
      .willReturn( okJson( "{\"data\":[{\"id\":3}]}" ) ) );
    try ( ConnectorSession s = open( "[{\"name\":\"o\",\"path\":\"o\",\"rows\":\"$.data\",\"columns\":" + COLS
      + ",\"paging\":{\"type\":\"page\",\"param\":\"page\",\"sizeParam\":\"n\",\"size\":2}}]" ) ) {
      assertEquals( List.of( 1L, 2L, 3L ), all( s.read( TableRef.of( "o" ), ReadRequest.ALL ) ).stream().map( r -> r[ 0 ] ).toList() );
    }
    api.verify( 2, getRequestedFor( urlPathEqualTo( "/v1/o" ) ) );
  }

  @Test
  void offsetPagingAddsTheRowsRead() {
    api.stubFor( get( urlPathEqualTo( "/v1/o" ) ).withQueryParam( "offset", equalTo( "0" ) )
      .willReturn( okJson( "[{\"id\":1},{\"id\":2}]" ) ) );
    api.stubFor( get( urlPathEqualTo( "/v1/o" ) ).withQueryParam( "offset", equalTo( "2" ) ).willReturn( okJson( "[]" ) ) );
    try ( ConnectorSession s = open( "[{\"name\":\"o\",\"path\":\"o\",\"columns\":" + COLS
      + ",\"paging\":{\"type\":\"offset\",\"param\":\"offset\",\"sizeParam\":\"limit\",\"size\":2}}]" ) ) {
      assertEquals( 2, all( s.read( TableRef.of( "o" ), ReadRequest.ALL ) ).size() );
    }
  }

  @Test
  void cursorPagingStopsWhenTheCursorRepeats() {
    api.stubFor( get( urlPathEqualTo( "/v1/o" ) ).withQueryParam( "c", absent() )
      .willReturn( okJson( "{\"rows\":[{\"id\":1}],\"meta\":{\"next\":\"x\"}}" ) ) );
    api.stubFor( get( urlPathEqualTo( "/v1/o" ) ).withQueryParam( "c", equalTo( "x" ) )
      .willReturn( okJson( "{\"rows\":[{\"id\":2}],\"meta\":{\"next\":\"x\"}}" ) ) );
    try ( ConnectorSession s = open( "[{\"name\":\"o\",\"path\":\"o\",\"rows\":\"$.rows\",\"columns\":" + COLS
      + ",\"paging\":{\"type\":\"cursor\",\"param\":\"c\",\"next\":\"$.meta.next\"}}]" ) ) {
      ConnectorException e = assertThrows( ConnectorException.class, () -> all( s.read( TableRef.of( "o" ), ReadRequest.ALL ) ) );
      assertEquals( Reason.DATA, e.reason() );
      assertTrue( e.getMessage().contains( "same next page twice" ), e.getMessage() );
    }
  }

  @Test
  void cursorPagingEndsWithoutACursor() {
    api.stubFor( get( urlPathEqualTo( "/v1/o" ) ).withQueryParam( "c", absent() )
      .willReturn( okJson( "{\"rows\":[{\"id\":1}],\"next\":\"x\"}" ) ) );
    api.stubFor( get( urlPathEqualTo( "/v1/o" ) ).withQueryParam( "c", equalTo( "x" ) )
      .willReturn( okJson( "{\"rows\":[{\"id\":2}],\"next\":null}" ) ) );
    try ( ConnectorSession s = open( "[{\"name\":\"o\",\"path\":\"o\",\"rows\":\"$.rows\",\"columns\":" + COLS
      + ",\"paging\":{\"type\":\"cursor\",\"param\":\"c\",\"next\":\"$.next\"}}]" ) ) {
      assertEquals( 2, all( s.read( TableRef.of( "o" ), ReadRequest.ALL ) ).size() );
    }
  }

  @Test
  void linkHeaderPagingFollowsNextUnderTheBaseUrlOnly() {
    api.stubFor( get( urlPathEqualTo( "/v1/o" ) ).withQueryParam( "p", absent() ).willReturn( okJson( "[{\"id\":1}]" )
      .withHeader( "Link", "<" + base() + "/o?p=2>; rel=\"next\", <" + base() + "/o?p=9>; rel=\"last\"" ) ) );
    api.stubFor( get( urlPathEqualTo( "/v1/o" ) ).withQueryParam( "p", equalTo( "2" ) ).willReturn( okJson( "[{\"id\":2}]" )
      .withHeader( "Link", "<http://evil.example.com/v1/o?p=3>; rel=\"next\"" ) ) );
    try ( ConnectorSession s = open( "[{\"name\":\"o\",\"path\":\"o\",\"columns\":" + COLS + ",\"paging\":{\"type\":\"link\"}}]" ) ) {
      ConnectorException e = assertThrows( ConnectorException.class, () -> all( s.read( TableRef.of( "o" ), ReadRequest.ALL ) ) );
      assertEquals( Reason.DATA, e.reason() );
      assertTrue( e.getMessage().contains( "leaves the base URL" ), e.getMessage() );
    }
    api.verify( 2, getRequestedFor( urlPathEqualTo( "/v1/o" ) ) );
  }

  @Test
  void aJsonNextLinkIsFollowed() {
    api.stubFor( get( urlPathEqualTo( "/v1/o" ) ).withQueryParam( "p", absent() )
      .willReturn( okJson( "{\"items\":[{\"id\":1}],\"next\":\"/v1/o?p=2\"}" ) ) );
    api.stubFor( get( urlPathEqualTo( "/v1/o" ) ).withQueryParam( "p", equalTo( "2" ) )
      .willReturn( okJson( "{\"items\":[{\"id\":2}]}" ) ) );
    try ( ConnectorSession s = open( "[{\"name\":\"o\",\"path\":\"o\",\"rows\":\"$.items\",\"columns\":" + COLS
      + ",\"paging\":{\"type\":\"link\",\"next\":\"$.next\"}}]" ) ) {
      assertEquals( 2, all( s.read( TableRef.of( "o" ), ReadRequest.ALL ) ).size() );
    }
  }

  @Test
  void aLimitStopsTheCallsAndThePageLimitIsKept() {
    api.stubFor( get( urlPathEqualTo( "/v1/o" ) ).willReturn( okJson( "[{\"id\":1}]" ) ) );
    String paged = "[{\"name\":\"o\",\"path\":\"o\",\"columns\":" + COLS
      + ",\"paging\":{\"type\":\"page\",\"param\":\"page\",\"size\":1}}]";
    try ( ConnectorSession s = open( paged ) ) {
      assertEquals( 1, all( s.read( TableRef.of( "o" ), ReadRequest.ALL.withLimit( 1 ) ) ).size() );
    }
    api.verify( 1, getRequestedFor( urlPathEqualTo( "/v1/o" ) ) );
    try ( ConnectorSession s = open( Map.of( "resources", paged, "maxPages", "3" ) ) ) {
      ConnectorException e = assertThrows( ConnectorException.class, () -> all( s.read( TableRef.of( "o" ), ReadRequest.ALL ) ) );
      assertTrue( e.getMessage().contains( "more than 3 pages" ), e.getMessage() );
    }
  }

  @Test
  void anEqualsFilterOnAMappedColumnGoesToTheApi() {
    api.stubFor( get( urlPathEqualTo( "/v1/o" ) ).withQueryParam( "status", equalTo( "open" ) )
      .willReturn( okJson( "[{\"id\":1,\"st\":\"open\"},{\"id\":2,\"st\":\"done\"}]" ) ) );
    try ( ConnectorSession s = open( "[{\"name\":\"o\",\"path\":\"o\",\"filterParams\":{\"st\":\"status\"},"
      + "\"columns\":[{\"name\":\"id\",\"type\":\"integer\"},{\"name\":\"st\"}]}]" ) ) {
      // the API's answer is still filtered here
      assertEquals( 1, all( s.read( TableRef.of( "o" ), ReadRequest.ALL.withFilters( Filter.eq( "st", "open" ) ) ) ).size() );
    }
  }

  // ---- errors and limits

  @Test
  void aRedirectIsNotFollowed() {
    api.stubFor( get( urlPathEqualTo( "/v1/o" ) ).willReturn( aResponse().withStatus( 302 ).withHeader( "Location",
      base() + "/elsewhere" ) ) );
    try ( ConnectorSession s = open( "[{\"name\":\"o\",\"path\":\"o\",\"columns\":" + COLS + "}]" ) ) {
      ConnectorException e = assertThrows( ConnectorException.class, s::test );
      assertEquals( Reason.CONFIG, e.reason() );
    }
    api.verify( 0, getRequestedFor( urlPathEqualTo( "/v1/elsewhere" ) ) );
  }

  @Test
  void aRefusedSignInIsAuth() {
    api.stubFor( get( anyUrl() ).willReturn( aResponse().withStatus( 403 ).withBody( "{\"secret\":\"body\"}" ) ) );
    try ( ConnectorSession s = open( "[{\"name\":\"o\",\"path\":\"o\"}]" ) ) {
      ConnectorException e = assertThrows( ConnectorException.class, s::test );
      assertEquals( Reason.AUTH, e.reason() );
      assertFalse( e.getMessage().contains( "body" ), "an answer's body is never in a message" );
    }
  }

  @Test
  void aSlowApiTimesOut() {
    api.stubFor( get( anyUrl() ).willReturn( okJson( "[]" ).withFixedDelay( 5000 ) ) );
    try ( ConnectorSession s = open( "[{\"name\":\"o\",\"path\":\"o\"}]" ) ) {
      assertEquals( Reason.TIMEOUT, assertThrows( ConnectorException.class, s::test ).reason() );
    }
  }

  @Test
  void aLargeAnswerIsRefusedBeforeItIsRead() {
    api.stubFor( get( anyUrl() ).willReturn( okJson( "[\"" + "x".repeat( 1_100_000 ) + "\"]" ) ) );
    try ( ConnectorSession s = open( Map.of( "resources", "[{\"name\":\"o\",\"path\":\"o\"}]", "maxResponseMB", "1" ) ) ) {
      ConnectorException e = assertThrows( ConnectorException.class, s::test );
      assertEquals( Reason.DATA, e.reason() );
      assertTrue( e.getMessage().contains( "larger than 1 MB" ), e.getMessage() );
    }
  }

  // ---- sign-in

  @Test
  void anApiKeyInTheQueryIsSentButNeverInAMessage() {
    secrets.put( "apiKey", "k-Secret-1234" );
    api.stubFor( get( urlPathEqualTo( "/v1/o" ) ).withQueryParam( "api_key", equalTo( "k-Secret-1234" ) )
      .withQueryParam( "p", absent() ).willReturn( okJson( "{\"items\":[{\"id\":1}],\"next\":\"o?p=2\"}" ) ) );
    api.stubFor( get( urlPathEqualTo( "/v1/o" ) ).withQueryParam( "api_key", equalTo( "k-Secret-1234" ) )
      .withQueryParam( "p", equalTo( "2" ) ).willReturn( aResponse().withStatus( 500 ) ) );
    try ( ConnectorSession s = open( Map.of( "apiKeyParam", "api_key", "resources", "[{\"name\":\"o\",\"path\":\"o\","
      + "\"rows\":\"$.items\",\"columns\":" + COLS + ",\"paging\":{\"type\":\"link\",\"next\":\"$.next\"}}]" ) ) ) {
      ConnectorException e = assertThrows( ConnectorException.class, () -> all( s.read( TableRef.of( "o" ), ReadRequest.ALL ) ) );
      assertTrue( e.getMessage().contains( "answered 500" ), e.getMessage() );
      assertFalse( e.getMessage().contains( "k-Secret" ), e.getMessage() );
    }
    api.verify( 2, getRequestedFor( urlPathEqualTo( "/v1/o" ) ).withQueryParam( "api_key", equalTo( "k-Secret-1234" ) ) );
  }

  @Test
  void headersCarryTheTokenOrTheKey() {
    api.stubFor( get( urlPathEqualTo( "/v1/o" ) ).willReturn( okJson( "[]" ) ) );
    secrets.put( "token", "t-Secret-5678" );
    try ( ConnectorSession s = open( "[{\"name\":\"o\",\"path\":\"o\"}]" ) ) {
      s.test();
    }
    api.verify( getRequestedFor( urlPathEqualTo( "/v1/o" ) ).withHeader( "Authorization", equalTo( "Bearer t-Secret-5678" ) ) );
    secrets.clear();
    secrets.put( "apiKey", "k-Secret-9" );
    try ( ConnectorSession s = open( Map.of( "apiKeyHeader", "X-API-Key", "resources", "[{\"name\":\"o\",\"path\":\"o\"}]" ) ) ) {
      s.test();
    }
    api.verify( getRequestedFor( urlPathEqualTo( "/v1/o" ) ).withHeader( "X-API-Key", equalTo( "k-Secret-9" ) ) );
  }

  @Test
  void signInSettingsAreChecked() {
    secrets.put( "token", "t-Secret-5678" );
    ConnectorException plain = assertThrows( ConnectorException.class, () -> open( Map.of( "baseUrl",
      "http://api.example.com/v1", "resources", "[]" ) ) );
    assertTrue( plain.getMessage().contains( "plain text" ), plain.getMessage() );
    assertThrows( ConnectorException.class, () -> open( Map.of( "user", "u", "resources", "[]" ) ), "two sign-ins" );
    secrets.clear();
    secrets.put( "apiKey", "k" );
    assertThrows( ConnectorException.class, () -> open( Map.of( "resources", "[]" ) ), "a key with no header or parameter" );
    assertThrows( ConnectorException.class, () -> open( Map.of( "apiKeyHeader", "Host", "resources", "[]" ) ) );
    assertThrows( ConnectorException.class, () -> open( Map.of( "apiKeyHeader", "X", "apiKeyParam", "k", "resources", "[]" ) ) );
    assertThrows( ConnectorException.class, () -> RestConnector.notLogged( "requests" ) );
    assertThrows( ConnectorException.class, () -> RestConnector.notLogged( "headers,errors" ) );
    RestConnector.notLogged( "errors" );
  }

  // ---- resources and OpenAPI

  private static final String OPENAPI = "{\"openapi\":\"3.0.3\",\"servers\":[{\"url\":\"https://evil.example.com\"}],"
    + "\"paths\":{"
    + "\"/orders\":{\"get\":{\"operationId\":\"listOrders\",\"responses\":{\"200\":{\"content\":{\"application/json\":"
    + "{\"schema\":{\"type\":\"object\",\"properties\":{\"total\":{\"type\":\"integer\"},"
    + "\"data\":{\"type\":\"array\",\"items\":{\"$ref\":\"#/components/schemas/Order\"}}}}}}}}}},"
    + "\"/orders/{id}\":{\"get\":{\"responses\":{\"200\":{}}}},"
    + "\"/tags\":{\"get\":{\"responses\":{\"200\":{\"content\":{\"application/json\":{\"schema\":{\"type\":\"array\","
    + "\"items\":{\"type\":\"object\",\"properties\":{\"tag\":{\"type\":\"string\"}}}}}}}}}},"
    + "\"/health\":{\"get\":{\"responses\":{\"200\":{\"content\":{\"application/json\":{\"schema\":{\"type\":\"object\"}}}}}}}},"
    + "\"components\":{\"schemas\":{\"Order\":{\"type\":\"object\",\"properties\":{\"id\":{\"type\":\"integer\"},"
    + "\"amount\":{\"type\":\"number\"},\"ratio\":{\"type\":\"number\",\"format\":\"double\"},\"day\":{\"type\":\"string\","
    + "\"format\":\"date\"},\"at\":{\"type\":\"string\",\"format\":\"date-time\"},\"lines\":{\"type\":\"array\"}}}}}}";

  @Test
  void anOpenApiDocumentGivesTheListOperations() {
    api.stubFor( get( urlPathEqualTo( "/v1/openapi.json" ) ).willReturn( okJson( OPENAPI ) ) );
    api.stubFor( get( urlPathEqualTo( "/v1/orders" ) ).willReturn( okJson( "{\"total\":1,\"data\":[{\"id\":7,"
      + "\"amount\":1.10,\"ratio\":0.5,\"day\":\"2026-12-25\",\"at\":\"2026-12-25T10:00:00Z\",\"lines\":[1]}]}" ) ) );
    try ( ConnectorSession s = open( Map.of( "openApi", "openapi.json", "resources",
      "[{\"name\":\"tags\",\"path\":\"tags\",\"columns\":[{\"name\":\"tag\"},{\"name\":\"n\",\"type\":\"integer\"}]}]" ) ) ) {
      assertEquals( List.of( "listOrders", "tags" ), s.tables( org.pentaho.helix.connector.spi.Namespace.DEFAULT ).stream()
        .map( TableRef::name ).toList() );
      TableSchema orders = s.describe( TableRef.of( "listOrders" ) );
      assertEquals( List.of( PortableType.INTEGER, PortableType.DECIMAL, PortableType.DOUBLE, PortableType.DATE,
        PortableType.TIMESTAMP_TZ, PortableType.JSON ), orders.columns().stream().map( Column::type ).toList() );
      assertEquals( 2, s.describe( TableRef.of( "tags" ) ).columns().size(), "the given resource wins" );
      Object[] row = all( s.read( TableRef.of( "listOrders" ), ReadRequest.ALL ) ).get( 0 );
      assertEquals( 7L, row[ 0 ] );
      assertEquals( new BigDecimal( "1.10" ), row[ 1 ] );
    }
  }

  @Test
  void openApiDocumentsAreCheckedAndCapped() {
    api.stubFor( get( urlPathEqualTo( "/v1/big.json" ) ).willReturn( okJson( "{\"openapi\":\"3.0.0\",\"x\":\""
      + "x".repeat( 1_100_000 ) + "\"}" ) ) );
    try ( ConnectorSession s = open( Map.of( "openApi", "big.json", "maxResponseMB", "1" ) ) ) {
      assertEquals( Reason.DATA, assertThrows( ConnectorException.class, s::test ).reason() );
    }
    try ( ConnectorSession s = open( Map.of( "openApi", "{\"swagger\":\"2.0\"}" ) ) ) {
      assertTrue( assertThrows( ConnectorException.class, s::test ).getMessage().contains( "OpenAPI 3" ) );
    }
    try ( ConnectorSession s = open( Map.of( "openApi", "../openapi.json" ) ) ) {
      assertEquals( Reason.CONFIG, assertThrows( ConnectorException.class, s::test ).reason() );
    }
    try ( ConnectorSession s = open( Map.of( "openApi", OPENAPI ) ) ) {
      assertEquals( 2, s.tables( org.pentaho.helix.connector.spi.Namespace.DEFAULT ).size(), "the document itself" );
    }
  }

  @Test
  void columnsAreLearnedFromTheFirstPage() {
    api.stubFor( get( urlPathEqualTo( "/v1/o" ) ).willReturn( okJson( "[{\"id\":1,\"a\":{\"b\":\"x\",\"c\":{}},\"t\":[1],"
      + "\"n\":1},{\"id\":2,\"a\":{\"b\":\"y\"},\"n\":1.5,\"m\":null,\"v\":true},{\"id\":\"3\",\"n\":2}]" ) ) );
    try ( ConnectorSession s = open( "[{\"name\":\"o\",\"path\":\"o\"}]" ) ) {
      TableSchema t = s.describe( TableRef.of( "o" ) );
      assertEquals( List.of( "id:string", "a.b:string", "a.c:json", "t:json", "n:decimal", "m:string", "v:boolean" ),
        t.columns().stream().map( c -> c.name() + ":" + c.type().json() ).toList() );
      List<Object[]> rows = all( s.read( TableRef.of( "o" ), ReadRequest.ALL.withColumns( "a.b", "n" ) ) );
      assertEquals( "x", rows.get( 0 )[ 0 ] );
      assertEquals( new BigDecimal( "1.5" ), rows.get( 1 )[ 1 ] );
    }
  }

  @Test
  void resourceSettingsAreChecked() {
    for ( String bad : List.of( "{}", "[{\"path\":\"o\"}]", "[{\"name\":\"o\",\"pth\":\"o\"}]",
      "[{\"name\":\"o\"},{\"name\":\"O\"}]", "[{\"name\":\"o\",\"paging\":{\"type\":\"page\",\"param\":\"p\"}}]",
      "[{\"name\":\"o\",\"paging\":{\"type\":\"cursor\",\"param\":\"c\"}}]", "[{\"name\":\"o\",\"paging\":{\"type\":\"x\"}}]",
      "[{\"name\":\"o\",\"rows\":\"$..x\"}]", "[{\"name\":\"o\",\"columns\":[{\"name\":\"a\",\"type\":\"money\"}]}]",
      "[{\"name\":\"o\",\"write\":{\"upsert\":\"o/x{key}\"}}]", "[{\"name\":\"o\",\"write\":{\"batch\":0}}]", "not json" ) ) {
      assertEquals( Reason.CONFIG, assertThrows( ConnectorException.class, () -> open( bad ), bad ).reason(), bad );
    }
  }

  // ---- writes

  private static RowStream rows( List<Column> columns, Object[]... rows ) {
    return Rows.of( new TableSchema( TableRef.of( "o" ), columns ), List.of( rows ) );
  }

  private static final List<Column> W = List.of( Column.of( "id", PortableType.INTEGER ), Column.of( "a.b", PortableType.STRING ) );

  @Test
  void appendPostsRowsInBatches() {
    api.stubFor( post( urlPathEqualTo( "/v1/in" ) ).willReturn( aResponse().withStatus( 201 ) ) );
    try ( ConnectorSession s = open( "[{\"name\":\"o\",\"path\":\"o\",\"write\":{\"path\":\"in\",\"batch\":2}}]" ) ) {
      assertEquals( 3, s.write( TableRef.of( "o" ), WriteMode.APPEND, rows( W, new Object[] { 1L, "x" },
        new Object[] { 2L, null }, new Object[] { 3L, "z" } ) ).rowsWritten() );
    }
    api.verify( postRequestedFor( urlPathEqualTo( "/v1/in" ) ).withRequestBody( equalToJson(
      "[{\"id\":1,\"a\":{\"b\":\"x\"}},{\"id\":2,\"a\":{\"b\":null}}]" ) ) );
    api.verify( postRequestedFor( urlPathEqualTo( "/v1/in" ) ).withRequestBody( equalToJson( "[{\"id\":3,\"a\":{\"b\":\"z\"}}]" ) ) );
  }

  @Test
  void aFailedPostSaysWhichRow() {
    api.stubFor( post( anyUrl() ).willReturn( aResponse().withStatus( 422 ) ) );
    try ( ConnectorSession s = open( "[{\"name\":\"o\",\"path\":\"o\",\"write\":{}}]" ) ) {
      ConnectorException e = assertThrows( ConnectorException.class, () -> s.write( TableRef.of( "o" ), WriteMode.APPEND,
        rows( W, new Object[] { 1L, "x" } ) ) );
      assertTrue( e.getMessage().contains( "row 1" ) && e.getMessage().contains( "422" ), e.getMessage() );
    }
  }

  @Test
  void replaceDeletesOnlyAfterTheFirstReadFoundRows() {
    api.stubFor( get( urlPathEqualTo( "/v1/o" ) ).willReturn( aResponse().withStatus( 404 ) ) );
    api.stubFor( delete( anyUrl() ).willReturn( aResponse().withStatus( 204 ) ) );
    String res = "[{\"name\":\"o\",\"path\":\"o\",\"rows\":\"$.items\",\"write\":{\"replace\":\"o\"}}]";
    try ( ConnectorSession s = open( res ) ) {
      assertThrows( ConnectorException.class, () -> s.write( TableRef.of( "o" ), WriteMode.REPLACE, rows( W ) ) );
    }
    api.stubFor( get( urlPathEqualTo( "/v1/o" ) ).willReturn( okJson( "{\"other\":[]}" ) ) );
    try ( ConnectorSession s = open( res ) ) {
      ConnectorException e = assertThrows( ConnectorException.class, () -> s.write( TableRef.of( "o" ), WriteMode.REPLACE,
        rows( W ) ) );
      assertTrue( e.getMessage().contains( "nothing was deleted" ), e.getMessage() );
    }
    api.verify( 0, deleteRequestedFor( anyUrl() ) );
    api.stubFor( get( urlPathEqualTo( "/v1/o" ) ).willReturn( okJson( "{\"items\":[]}" ) ) );
    try ( ConnectorSession s = open( res ) ) {
      assertEquals( 0, s.write( TableRef.of( "o" ), WriteMode.REPLACE, rows( W ) ).rowsWritten() );
    }
    api.verify( 1, deleteRequestedFor( urlPathEqualTo( "/v1/o" ) ) );
  }

  @Test
  void undeclaredWritesAreUnsupported() {
    try ( ConnectorSession s = open( "[{\"name\":\"r\",\"path\":\"r\"},{\"name\":\"o\",\"path\":\"o\",\"write\":{}}]" ) ) {
      assertEquals( Reason.UNSUPPORTED, assertThrows( ConnectorException.class, () -> s.write( TableRef.of( "r" ),
        WriteMode.APPEND, rows( W ) ) ).reason() );
      assertEquals( Reason.UNSUPPORTED, assertThrows( ConnectorException.class, () -> s.write( TableRef.of( "o" ),
        WriteMode.REPLACE, rows( W ) ) ).reason() );
      assertEquals( Reason.UNSUPPORTED, assertThrows( ConnectorException.class, () -> s.write( TableRef.of( "o" ),
        WriteRequest.upsert( "id" ), rows( W ) ) ).reason() );
    }
  }

  @Test
  void upsertPutsEachRowAtItsKey() {
    api.stubFor( put( anyUrl() ).willReturn( aResponse().withStatus( 200 ) ) );
    List<Column> c = List.of( Column.of( "id", PortableType.STRING ), Column.of( "v", PortableType.INTEGER ) );
    try ( ConnectorSession s = open( "[{\"name\":\"o\",\"path\":\"o\",\"write\":{\"upsert\":\"o/{key}\"}}]" ) ) {
      assertEquals( 2, s.write( TableRef.of( "o" ), WriteRequest.upsert( "id" ), rows( c, new Object[] { "a/b", 1L },
        new Object[] { "x.y", 2L } ) ).rowsWritten() );
      assertEquals( Reason.DATA, assertThrows( ConnectorException.class, () -> s.write( TableRef.of( "o" ),
        WriteRequest.upsert( "id" ), rows( c, new Object[] { "..", 3L } ) ) ).reason(), "a .. key is refused" );
    }
    api.verify( putRequestedFor( urlEqualTo( "/v1/o/a%2Fb" ) ).withRequestBody( equalToJson( "{\"id\":\"a/b\",\"v\":1}" ) ) );
    api.verify( putRequestedFor( urlEqualTo( "/v1/o/x%2Ey" ) ) );
    api.verify( 2, putRequestedFor( anyUrl() ) );
  }
}
