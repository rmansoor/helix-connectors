package org.pentaho.helix.connectors.pinot;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Driver;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.pentaho.helix.connector.spi.Column;
import org.pentaho.helix.connector.spi.Namespace;
import org.pentaho.helix.connector.spi.PortableType;
import org.pentaho.helix.connector.spi.TableRef;
import org.pentaho.helix.connector.testkit.Endpoint;
import org.pentaho.helix.connector.testkit.Fixture;
import org.pentaho.helix.connectors.kit.JdbcKit;

/**
 * The conformance kit on the Apache Pinot connector, against the Pinot that scripts/kit-db.sh pinot starts (an empty
 * quickstart cluster, no sign-in, HTTP on this computer only). The package has no driver (CWBA-772): the build fetches
 * Pinot's shaded JDBC client for the test run only (checksum pinned, never packaged) into target/customer-drivers/,
 * and the kit installs it the way an administrator does.
 *
 * <p>Pinot is read only through SQL, so the fixture's rows are loaded through the controller's REST API (a schema, an
 * offline table and a JSON file), and the kit's write checks are skipped. Pinot has no date or binary type.
 */
class PinotConformanceIT extends JdbcKit {

  private static final String TABLE = "kit_types";
  private static final String SCHEMA = "{\"schemaName\":\"kit_types\",\"enableColumnBasedNullHandling\":true,"
    + "\"dimensionFieldSpecs\":[{\"name\":\"id\",\"dataType\":\"LONG\"},{\"name\":\"name\",\"dataType\":\"STRING\"},"
    + "{\"name\":\"ok\",\"dataType\":\"BOOLEAN\"}],\"metricFieldSpecs\":[{\"name\":\"ratio\",\"dataType\":\"DOUBLE\"},"
    + "{\"name\":\"price\",\"dataType\":\"BIG_DECIMAL\"}],\"dateTimeFieldSpecs\":[{\"name\":\"at_ts\",\"dataType\":"
    + "\"TIMESTAMP\",\"format\":\"1:MILLISECONDS:TIMESTAMP\",\"granularity\":\"1:MILLISECONDS\"}]}";
  private static final String TABLE_CONFIG = "{\"tableName\":\"kit_types\",\"tableType\":\"OFFLINE\","
    + "\"segmentsConfig\":{\"replication\":\"1\",\"timeColumnName\":\"at_ts\"},\"tenants\":{},\"tableIndexConfig\":{},"
    + "\"metadata\":{}}";
  private static final String ROWS = "{\"id\":1,\"name\":\"Zoë – 東京\",\"ok\":true,\"ratio\":0.25,\"price\":\"12.50\","
    + "\"at_ts\":\"2026-12-22 10:15:30\"}\n{\"id\":2,\"name\":\"plain\",\"ok\":false,\"ratio\":1.5,\"price\":\"-3\","
    + "\"at_ts\":\"1999-01-01 00:00:00\"}\n{\"id\":3,\"at_ts\":\"2000-06-15 12:00:00\"}\n";

  private Driver driver;

  @Override
  protected String connectorId() {
    return "pinot";
  }

  static List<Path> downloaded() {
    try ( Stream<Path> s = Files.list( Path.of( "target", "customer-drivers" ) ) ) {
      return s.filter( p -> p.getFileName().toString().endsWith( ".jar" ) ).sorted().toList();
    } catch ( IOException e ) {
      throw new IllegalStateException( "no driver in target/customer-drivers: the build fetches it before the kit", e );
    }
  }

  @Override
  protected List<Path> customerDrivers() {
    return downloaded();
  }

  @Override
  protected Driver setupDriver() {
    if ( driver == null ) {
      try {
        URL[] urls = { downloaded().get( 0 ).toUri().toURL() };
        driver = (Driver) new URLClassLoader( urls, ClassLoader.getPlatformClassLoader() )
          .loadClass( HelixPinotDriver.PINOT_DRIVER ).getDeclaredConstructor().newInstance();
      } catch ( ReflectiveOperationException | IOException e ) {
        throw new IllegalStateException( "can't load the test driver: " + e.getMessage(), e );
      }
    }
    return driver;
  }

  @Override
  protected String setupUrl( Endpoint e ) {
    return HelixPinotDriver.PREFIX + e.host() + ":" + e.port();
  }

  @Override
  protected Map<String, String> settings( Endpoint e ) {
    // no database and no sign-in: the quickstart has none; TLS off, which is allowed to this computer only
    Map<String, String> s = new LinkedHashMap<>();
    s.put( "host", e.host() );
    s.put( "port", "" + e.port() );
    defaults().forEach( s::putIfAbsent );
    s.put( "tls", "false" );
    return s;
  }

  private static HttpResponse<String> send( HttpClient http, String method, String url, String contentType,
                                            String body ) throws Exception {
    HttpRequest.Builder b = HttpRequest.newBuilder( URI.create( url ) ).timeout( Duration.ofSeconds( 60 ) );
    if ( contentType != null ) {
      b.header( "Content-Type", contentType );
    }
    b.method( method, body == null ? HttpRequest.BodyPublishers.noBody()
      : HttpRequest.BodyPublishers.ofString( body, StandardCharsets.UTF_8 ) );
    return http.send( b.build(), HttpResponse.BodyHandlers.ofString( StandardCharsets.UTF_8 ) );
  }

  /** POSTs {@code json} until the controller takes it (2xx), or 409 (it is already there), for up to 3 minutes. */
  private static void created( HttpClient http, String url, String json ) throws Exception {
    long until = System.nanoTime() + Duration.ofMinutes( 3 ).toNanos();
    HttpResponse<String> r;
    do {
      r = send( http, "POST", url, "application/json", json );
      if ( r.statusCode() / 100 == 2 || r.statusCode() == 409 ) {
        return;
      }
      Thread.sleep( 5000 );
    } while ( System.nanoTime() < until );
    throw new IllegalStateException( "fixture set-up failed: " + url + " answered " + r.statusCode() + " " + r.body() );
  }

  @Override
  protected Fixture fixture() {
    Endpoint e = endpoint();
    String controller = "http://" + e.host() + ":" + e.port();
    String broker = "http://" + e.host() + ":" + env( "KIT_DB_BROKER_PORT" );
    // HTTP/1.1: the default HTTP/2 upgrade on http:// (h2c) loses the POST body on Pinot's REST server
    HttpClient http = HttpClient.newBuilder().version( HttpClient.Version.HTTP_1_1 )
      .connectTimeout( Duration.ofSeconds( 15 ) ).build();
    try {
      send( http, "DELETE", controller + "/tables/" + TABLE + "?type=offline", null, null );
      send( http, "DELETE", controller + "/schemas/" + TABLE, null, null );
      // a controller that has just started can answer 500 (TimeoutException) while its cluster settles: try again
      created( http, controller + "/schemas", SCHEMA );
      created( http, controller + "/tables", TABLE_CONFIG );
      String boundary = "helix-kit-" + System.nanoTime();
      String multipart = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"rows.json\""
        + "\r\nContent-Type: application/json\r\n\r\n" + ROWS + "\r\n--" + boundary + "--\r\n";
      HttpResponse<String> ingest = send( http, "POST", controller + "/ingestFromFile?tableNameWithType=" + TABLE
        + "_OFFLINE&batchConfigMapStr=%7B%22inputFormat%22%3A%22json%22%7D", "multipart/form-data; boundary="
        + boundary, multipart );
      if ( ingest.statusCode() / 100 != 2 ) {
        throw new IllegalStateException( "ingestion failed: " + ingest.body() );
      }
      // the segment is served once the broker sees the three rows
      long until = System.nanoTime() + Duration.ofMinutes( 5 ).toNanos();
      String seen = "";
      while ( System.nanoTime() < until && !seen.contains( "\"numRowsResultSet\":3" ) ) {
        Thread.sleep( 2000 );
        seen = send( http, "POST", broker + "/query/sql", "application/json",
          "{\"sql\":\"SELECT id FROM " + TABLE + "\"}" ).body();
      }
      if ( !seen.contains( "\"numRowsResultSet\":3" ) ) {
        throw new IllegalStateException( "the fixture's rows never became queryable: " + seen );
      }
    } catch ( InterruptedException x ) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException( x );
    } catch ( RuntimeException x ) {
      throw x;
    } catch ( Exception x ) {
      throw new IllegalStateException( "fixture set-up failed: " + x.getMessage(), x );
    }
    // Pinot lists a table's columns by name; the kit takes the first (at_ts: unique, never null) as the key
    List<Column> columns = List.of( Column.of( "at_ts", PortableType.TIMESTAMP ), Column.of( "id",
      PortableType.INTEGER ), Column.of( "name", PortableType.STRING ), Column.of( "ok", PortableType.BOOLEAN ),
      Column.of( "price", PortableType.DECIMAL ), Column.of( "ratio", PortableType.DOUBLE ) );
    List<Object[]> rows = List.of(
      new Object[] { LocalDateTime.of( 2026, 12, 22, 10, 15, 30 ), 1L, "Zoë – 東京", true, new BigDecimal( "12.5" ),
        0.25 },
      new Object[] { LocalDateTime.of( 1999, 1, 1, 0, 0 ), 2L, "plain", false, new BigDecimal( "-3" ), 1.5 },
      new Object[] { LocalDateTime.of( 2000, 6, 15, 12, 0 ), 3L, null, null, null, null } );
    return Fixture.of( new TableRef( Namespace.DEFAULT, TABLE ), columns, rows );
  }
}
