package com.crosswalkdata.helix.connectors.rest;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.pentaho.helix.connector.spi.Column;
import org.pentaho.helix.connector.spi.PortableType;
import org.pentaho.helix.connector.spi.TableRef;
import org.pentaho.helix.connector.testkit.Endpoint;
import org.pentaho.helix.connector.testkit.Fixture;
import com.crosswalkdata.helix.connectors.kit.NativeKit;

/**
 * The conformance kit on the REST connector, against {@link KitApi} in this test (no Docker database: the module is
 * marked in-process-kit). kit_types is read one row a page (page paging), with an {@code id} filter the API takes;
 * kit_write is appended with POST, replaced with DELETE then POST, and upserted with PUT to {@code kit_write/{id}}.
 */
class RestConformanceIT extends NativeKit {

  private static final KitApi API;

  static {
    try {
      API = new KitApi();
    } catch ( IOException e ) {
      throw new UncheckedIOException( e );
    }
  }

  static final String COLUMNS = "[{\"name\":\"id\",\"type\":\"integer\"},{\"name\":\"name\",\"type\":\"string\"},"
    + "{\"name\":\"amount\",\"type\":\"decimal\"},{\"name\":\"ratio\",\"type\":\"double\"},"
    + "{\"name\":\"ok\",\"type\":\"boolean\"},{\"name\":\"on_day\",\"type\":\"date\"},"
    + "{\"name\":\"at_ts\",\"type\":\"timestamp\"},{\"name\":\"at_tz\",\"type\":\"timestamp-tz\"},"
    + "{\"name\":\"raw\",\"type\":\"binary\"},{\"name\":\"address.city\",\"type\":\"string\"},"
    + "{\"name\":\"tags\",\"type\":\"json\"}]";

  static final String RESOURCES = "[{\"name\":\"kit_types\",\"path\":\"kit_types\",\"rows\":\"$.items\","
    + "\"paging\":{\"type\":\"page\",\"param\":\"page\",\"sizeParam\":\"per_page\",\"size\":1},"
    + "\"filterParams\":{\"id\":\"id\"},\"columns\":" + COLUMNS + "},"
    + "{\"name\":\"kit_write\",\"path\":\"kit_write\",\"rows\":\"$.items\",\"columns\":" + COLUMNS + ","
    + "\"write\":{\"replace\":\"kit_write\",\"upsert\":\"kit_write/{key}\"}}]";

  @Override
  protected String connectorId() {
    return "rest";
  }

  @Override
  protected Endpoint endpoint() {
    return new Endpoint( "127.0.0.1", API.port() );
  }

  @Override
  protected Map<String, String> settings( Endpoint e ) {
    Map<String, String> s = new LinkedHashMap<>();
    s.put( "baseUrl", "http://" + e.host() + ":" + e.port() + "/api" );
    s.put( "resources", RESOURCES );
    s.put( "user", KitApi.USER );
    s.put( "password", KitApi.PASSWORD );
    return s;
  }

  @Override
  protected Fixture fixture() {
    List<ObjectNode> types = API.table( "kit_types" );
    API.table( "kit_write" ).clear();
    types.clear();
    try {
      types.add( (ObjectNode) API.json.readTree( "{\"id\":1,\"name\":\"Zoë – 東京\",\"amount\":12.50,\"ratio\":0.25,"
        + "\"ok\":true,\"on_day\":\"2026-12-22\",\"at_ts\":\"2026-12-22T10:15:30.123\","
        + "\"at_tz\":\"2026-12-22T10:15:30.123+01:00\",\"raw\":\"AQI=\",\"address\":{\"city\":\"Lisbon\"},"
        + "\"tags\":[\"a\",\"b\"]}" ) );
      types.add( (ObjectNode) API.json.readTree( "{\"id\":2,\"name\":null,\"address\":{}}" ) );
    } catch ( IOException e ) {
      throw new UncheckedIOException( e );
    }
    List<Column> columns = List.of( Column.of( "id", PortableType.INTEGER ), Column.of( "name", PortableType.STRING ),
      Column.of( "amount", PortableType.DECIMAL ), Column.of( "ratio", PortableType.DOUBLE ),
      Column.of( "ok", PortableType.BOOLEAN ), Column.of( "on_day", PortableType.DATE ),
      Column.of( "at_ts", PortableType.TIMESTAMP ), Column.of( "at_tz", PortableType.TIMESTAMP_TZ ),
      Column.of( "raw", PortableType.BINARY ), Column.of( "address.city", PortableType.STRING ),
      Column.of( "tags", PortableType.JSON ) );
    List<Object[]> rows = List.of(
      new Object[] { 1L, "Zoë – 東京", new BigDecimal( "12.50" ), 0.25, true, LocalDate.of( 2026, 12, 22 ),
        LocalDateTime.of( 2026, 12, 22, 10, 15, 30, 123_000_000 ),
        OffsetDateTime.of( 2026, 12, 22, 10, 15, 30, 123_000_000, ZoneOffset.ofHours( 1 ) ), new byte[] { 1, 2 },
        "Lisbon", "[\"a\",\"b\"]" },
      new Object[] { 2L, null, null, null, null, null, null, null, null, null, null } );
    return Fixture.of( TableRef.of( "kit_types" ), columns, rows ).withWriteTable( TableRef.of( "kit_write" ) );
  }
}
