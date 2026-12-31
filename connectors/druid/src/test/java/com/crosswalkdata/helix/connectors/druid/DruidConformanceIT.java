package com.crosswalkdata.helix.connectors.druid;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Driver;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.pentaho.helix.connector.spi.Column;
import org.pentaho.helix.connector.spi.Namespace;
import org.pentaho.helix.connector.spi.PortableType;
import org.pentaho.helix.connector.spi.TableRef;
import org.pentaho.helix.connector.testkit.Endpoint;
import org.pentaho.helix.connector.testkit.Fixture;
import com.crosswalkdata.helix.connectors.kit.JdbcKit;

/**
 * The conformance kit on the Apache Druid connector, against the Druid that scripts/kit-db.sh druid starts (no sign-in,
 * HTTP on this computer only). Druid is read only through SQL, so the fixture's rows are loaded with SQL-based
 * ingestion (the task API), and the kit's write checks are skipped (the connector doesn't declare write).
 *
 * <p>Druid's types: every table has {@code __time} (a timestamp in UTC); then strings, longs and doubles. It has no
 * decimal, date, boolean or binary type.
 */
class DruidConformanceIT extends JdbcKit {

  /** Druid's tables are in the schema druid. */
  private static final Namespace DRUID = Namespace.of( "druid" );
  private static final String TABLE = "kit_types";

  @Override
  protected String connectorId() {
    return "druid";
  }

  @Override
  protected Driver setupDriver() {
    return new org.apache.calcite.avatica.remote.Driver();
  }

  @Override
  protected String setupUrl( Endpoint e ) {
    return "jdbc:avatica:remote:url=http://" + e.host() + ":" + e.port() + "/druid/v2/sql/avatica/;serialization=json";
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

  private static HttpResponse<String> post( HttpClient http, Endpoint e, String path, String json ) throws Exception {
    return http.send( HttpRequest.newBuilder( URI.create( "http://" + e.host() + ":" + e.port() + path ) )
      .header( "Content-Type", "application/json" ).timeout( Duration.ofSeconds( 60 ) )
      .POST( HttpRequest.BodyPublishers.ofString( json, StandardCharsets.UTF_8 ) ).build(),
      HttpResponse.BodyHandlers.ofString( StandardCharsets.UTF_8 ) );
  }

  private static HttpResponse<String> get( HttpClient http, Endpoint e, String path ) throws Exception {
    return http.send( HttpRequest.newBuilder( URI.create( "http://" + e.host() + ":" + e.port() + path ) )
      .timeout( Duration.ofSeconds( 60 ) ).GET().build(), HttpResponse.BodyHandlers.ofString() );
  }

  private static String quote( String s ) {
    return "\"" + s.replace( "\\", "\\\\" ).replace( "\"", "\\\"" ).replace( "\n", "\\n" ) + "\"";
  }

  @Override
  protected Fixture fixture() {
    Endpoint e = endpoint();
    HttpClient http = HttpClient.newBuilder().connectTimeout( Duration.ofSeconds( 15 ) ).build();
    // the rows as inline JSON lines; Druid's EXTERN reads them
    String data = "{\"ts\":\"2026-12-22T10:15:30.000Z\",\"id\":1,\"name\":\"Zoë – 東京\",\"ratio\":0.25}\n"
      + "{\"ts\":\"1999-01-01T00:00:00.000Z\",\"id\":2,\"name\":\"plain\",\"ratio\":1.5}\n"
      + "{\"ts\":\"2000-06-15T12:00:00.000Z\",\"id\":3}\n";
    String sql = "REPLACE INTO " + TABLE + " OVERWRITE ALL SELECT TIME_PARSE(ts) AS __time, id, name, ratio FROM TABLE("
      + "EXTERN('{\"type\":\"inline\",\"data\":" + quote( data ).replace( "'", "''" ) + "}', '{\"type\":\"json\"}', "
      + "'[{\"name\":\"ts\",\"type\":\"string\"},{\"name\":\"id\",\"type\":\"long\"},{\"name\":\"name\",\"type\":"
      + "\"string\"},{\"name\":\"ratio\",\"type\":\"double\"}]')) PARTITIONED BY ALL";
    try {
      HttpResponse<String> task = post( http, e, "/druid/v2/sql/task", "{\"query\":" + quote( sql ) + "}" );
      Matcher id = Pattern.compile( "\"taskId\"\\s*:\\s*\"([^\"]+)\"" ).matcher( task.body() );
      if ( task.statusCode() / 100 != 2 || !id.find() ) {
        throw new IllegalStateException( "ingestion refused (" + task.statusCode() + "): " + task.body() );
      }
      long until = System.nanoTime() + Duration.ofMinutes( 10 ).toNanos();
      String status = "";
      while ( System.nanoTime() < until ) {
        status = get( http, e, "/druid/indexer/v1/task/" + id.group( 1 ) + "/status" ).body();
        if ( status.contains( "\"statusCode\":\"SUCCESS\"" ) ) {
          break;
        }
        if ( status.contains( "\"statusCode\":\"FAILED\"" ) ) {
          throw new IllegalStateException( "ingestion failed: " + status );
        }
        Thread.sleep( 2000 );
      }
      // the segment is served once a query sees the three rows
      while ( System.nanoTime() < until ) {
        String n = post( http, e, "/druid/v2/sql", "{\"query\":\"SELECT COUNT(*) AS n FROM " + TABLE + "\"}" ).body();
        if ( n.contains( "\"n\":3" ) ) {
          break;
        }
        Thread.sleep( 2000 );
      }
    } catch ( InterruptedException x ) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException( x );
    } catch ( RuntimeException x ) {
      throw x;
    } catch ( Exception x ) {
      throw new IllegalStateException( "fixture set-up failed: " + x.getMessage(), x );
    }
    List<Column> columns = List.of( Column.of( "__time", PortableType.TIMESTAMP ), Column.of( "id",
      PortableType.INTEGER ), Column.of( "name", PortableType.STRING ), Column.of( "ratio", PortableType.DOUBLE ) );
    // Druid keeps segments in time order, so the rows come back by __time
    List<Object[]> rows = List.of(
      new Object[] { LocalDateTime.of( 1999, 1, 1, 0, 0 ), 2L, "plain", 1.5 },
      new Object[] { LocalDateTime.of( 2000, 6, 15, 12, 0 ), 3L, null, null },
      new Object[] { LocalDateTime.of( 2026, 12, 22, 10, 15, 30 ), 1L, "Zoë – 東京", 0.25 } );
    return Fixture.of( new TableRef( DRUID, TABLE ), columns, rows );
  }
}
