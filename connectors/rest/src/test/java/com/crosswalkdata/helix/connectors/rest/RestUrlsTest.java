package com.crosswalkdata.helix.connectors.rest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.pentaho.helix.connector.spi.ConnectorException;

/** Where a call may go: only under the base URL, for every path, key and next-page link (with fuzzed inputs). */
class RestUrlsTest {

  private final RestUrls urls = RestUrls.of( "https://api.example.com/v1" );

  @Test
  void theBaseUrlMustBePlainHttpOrHttps() {
    for ( String bad : List.of( "ftp://x/y", "file:///etc/passwd", "https://user:pw@api.example.com/", "https://api"
      + ".example.com/?a=1", "https://api.example.com/#f", "https:///nohost", "not a url", "https://api.example.com/a/../b" ) ) {
      assertThrows( ConnectorException.class, () -> RestUrls.of( bad ), bad );
    }
    assertEquals( "https://api.example.com/v1/", urls.base().toString() );
    assertEquals( "http://localhost:8080/", RestUrls.of( "http://LOCALHOST:8080" ).base().toString() );
  }

  @Test
  void pathsStayUnderTheBaseUrl() {
    assertEquals( "https://api.example.com/v1/orders", urls.resolve( "orders", null ).toString() );
    assertEquals( "https://api.example.com/v1/orders", urls.resolve( "/orders", null ).toString() );
    assertEquals( "https://api.example.com/v1/a/b/", urls.resolve( "a/b/", null ).toString() );
    assertEquals( "https://api.example.com/v1/orders?status=open+now&x=%26y",
      urls.resolve( "orders", new LinkedHashMap<>( Map.of( "status", "open now" ) ) {
        {
          put( "x", "&y" );
        }
      } ).toString() );
    for ( String bad : List.of( "../admin", "a/../../admin", "%2e%2e/admin", "a/%2E%2E/b", "a%2fb", "a%5cb", "a\\b",
      "orders?x=1", "orders#f", "a//b", "a/./b", "a\nb", "a%00b" ) ) {
      assertThrows( ConnectorException.class, () -> urls.resolve( bad, null ), bad );
    }
    // a path is always relative to the base URL, even one that looks like a host
    assertEquals( "https://api.example.com/v1/evil.example.com/x", urls.resolve( "//evil.example.com/x", null ).toString() );
  }

  @Test
  void aKeyIsOneEncodedSegment() {
    assertEquals( "https://api.example.com/v1/items/a%2Fb%3Fc", urls.resolve( "items/{key}", null, "a/b?c" ).toString() );
    assertEquals( "https://api.example.com/v1/items/%2E%2E%2Fx", urls.resolve( "items/{key}", null, "../x" ).toString() );
    assertThrows( ConnectorException.class, () -> urls.resolve( "items/{key}", null, ".." ) );
    assertThrows( ConnectorException.class, () -> urls.resolve( "items/{key}", null, "" ) );
  }

  @Test
  void nextLinksStayUnderTheBaseUrl() {
    assertEquals( "https://api.example.com/v1/orders?page=2", urls.follow( "/v1/orders?page=2", null ).toString() );
    assertEquals( "https://api.example.com/v1/orders?page=2",
      urls.follow( "https://api.example.com/v1/orders?page=2", null ).toString() );
    assertEquals( "https://api.example.com/v1/orders?page=2&api_key=k",
      urls.follow( "orders?page=2", Map.of( "api_key", "k" ) ).toString() );
    // a link that already has the key doesn't get it twice
    assertEquals( "https://api.example.com/v1/orders?api_key=k&page=2",
      urls.follow( "orders?api_key=k&page=2", Map.of( "api_key", "k" ) ).toString() );
    for ( String bad : List.of( "https://evil.example.com/v1/orders", "http://api.example.com/v1/orders",
      "https://api.example.com:8443/v1/orders", "https://api.example.com/v2/orders", "/v10/orders", "/admin",
      "https://user@api.example.com/v1/x", "//evil.example.com/v1/x", "/v1/%2e%2e/admin", "/v1/a%2fb" ) ) {
      ConnectorException e = assertThrows( ConnectorException.class, () -> urls.follow( bad, null ), bad );
      assertFalse( e.getMessage().contains( "?" ), e.getMessage() );
    }
  }

  /** The reviewer's cases (2026-12-26): a base of /api is compared by whole segments. */
  @Test
  void aBasePathIsComparedByWholeSegments() {
    RestUrls api = RestUrls.of( "https://h.example.com/api" );
    assertEquals( "https://h.example.com/api/", api.base().toString(), "the base path always ends with /" );
    assertTrue( api.inside( URI.create( "https://h.example.com/api" ) ) );
    assertTrue( api.inside( URI.create( "https://h.example.com/api/" ) ) );
    assertTrue( api.inside( URI.create( "https://h.example.com/api/x/y?p=2" ) ) );
    for ( String out : List.of( "https://h.example.com/apix/orders", "https://h.example.com/api-admin/users",
      "https://h.example.com/apix", "https://h.example.com/ap", "https://h.example.com/", "https://h.example.com",
      "https://h.example.com:8443/api/x", "http://h.example.com/api/x", "http://h.example.com:443/api/x",
      "https://h.example.com:80/api/x", "https://other.example.com/api/x" ) ) {
      assertFalse( api.inside( URI.create( out ) ), out );
    }
    // the same as next-page links: refused, relative or absolute
    for ( String link : List.of( "/apix/orders", "/api-admin/users", "https://h.example.com/apix/orders",
      "https://h.example.com/api-admin/users", "../apix/orders", "/api/%2e%2e/admin", "/api/%2E%2E/admin",
      "/api/x/%2e%2e/%2e%2e/admin", "/api/a%2Fb", "/api/a%2fb/c", "/api/%2e%2e%2Fadmin",
      "https://h.example.com:8443/api/orders", "http://h.example.com/api/orders", "http://h.example.com:443/api/orders",
      "https://h.example.com:80/api/orders" ) ) {
      assertThrows( ConnectorException.class, () -> api.follow( link, null ), link );
    }
    assertEquals( "https://h.example.com/api/orders?page=2", api.follow( "https://h.example.com:443/api/orders?page=2",
      null ).toString().replace( ":443", "" ) );
    // and as resource paths
    for ( String path : List.of( "../apix/orders", "%2e%2e/admin", "a%2Fb" ) ) {
      assertThrows( ConnectorException.class, () -> api.resolve( path, null ), path );
    }
  }

  @Test
  void messagesNeverHoldTheQuery() {
    assertEquals( "api.example.com/v1/orders", RestUrls.where( URI.create( "https://api.example.com/v1/orders?api_key=s3cret" ) ) );
  }

  /** Random hostile paths, keys and links: every URL made is under the base URL, or the input is refused. */
  @Test
  void fuzzedInputsNeverLeaveTheBaseUrl() {
    Random random = new Random( 653 );
    String[] parts = { "..", ".", "/", "\\", "%2e", "%2E", "%2f", "%5c", "%00", "?", "#", "@", ":", "//", "evil.com",
      "https:", "http://evil.com", "a", "b", "{key}", " ", "\n", "\u202e", "%", "&", "=", "~" };
    for ( int i = 0; i < 20_000; i++ ) {
      StringBuilder s = new StringBuilder();
      for ( int n = random.nextInt( 8 ); n >= 0; n-- ) {
        s.append( parts[ random.nextInt( parts.length ) ] );
      }
      String in = s.toString();
      for ( int mode = 0; mode < 3; mode++ ) {
        URI made;
        try {
          made = switch ( mode ) {
            case 0 -> urls.resolve( in, Map.of( "q", in ) );
            case 1 -> urls.resolve( "items/{key}", null, in );
            default -> urls.follow( in, Map.of( "k", "v" ) );
          };
        } catch ( ConnectorException | IllegalArgumentException refused ) {
          continue;
        }
        assertTrue( urls.inside( made ), in + " -> " + made );
        assertEquals( "api.example.com", made.getHost(), in );
        assertEquals( "https", made.getScheme(), in );
        assertNull( made.getRawUserInfo(), in );
        assertTrue( made.getRawPath().startsWith( "/v1/" ), in + " -> " + made );
        for ( String seg : made.getPath().split( "/" ) ) {
          if ( mode != 1 ) {
            assertFalse( seg.equals( ".." ), in + " -> " + made );
          }
        }
      }
    }
  }

  @Test
  void jsonPathsAreTheSmallSubset() throws Exception {
    ObjectMapper m = new ObjectMapper();
    var doc = m.readTree( "{\"data\":{\"items\":[{\"a\":1},{\"a\":2}]},\"next\":\"c2\",\"r\":[{\"rows\":[3]}]}" );
    assertEquals( 2, JsonPaths.parse( "$.data.items" ).at( doc ).size() );
    assertEquals( "c2", JsonPaths.parse( "$.next" ).at( doc ).asText() );
    assertEquals( 3, JsonPaths.parse( "$.r[0].rows[0]" ).at( doc ).asInt() );
    assertNull( JsonPaths.parse( "$.missing.x" ).at( doc ) );
    assertTrue( JsonPaths.parse( "$" ).isRoot() );
    assertTrue( JsonPaths.parse( "" ).isRoot() );
    for ( String bad : List.of( "data", "$..a", "$.*", "$[?(@.a)]", "$.a[-1]", "$.a[0:2]", "$.a b", "$['a']", "$.a.",
      "$." + "x.".repeat( 40 ) + "x" ) ) {
      assertThrows( ConnectorException.class, () -> JsonPaths.parse( bad ), bad );
    }
  }
}
