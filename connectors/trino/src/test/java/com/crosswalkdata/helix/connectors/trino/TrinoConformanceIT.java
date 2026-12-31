package com.crosswalkdata.helix.connectors.trino;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Driver;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.pentaho.helix.connector.spi.Column;
import org.pentaho.helix.connector.spi.Namespace;
import org.pentaho.helix.connector.spi.PortableType;
import org.pentaho.helix.connector.spi.TableRef;
import org.pentaho.helix.connector.testkit.Endpoint;
import org.pentaho.helix.connector.testkit.Fixture;
import com.crosswalkdata.helix.connectors.kit.JdbcKit;

/**
 * The conformance kit on the Trino connector, against the Trino scripts/kit-db.sh starts: Trino 484 over HTTPS with
 * password sign-in, a self-signed certificate ({@code KIT_DB_CA}) passed as the connection's {@code caCertificate},
 * and its catalog {@code kit} on PostgreSQL. Trino can't declare a primary key, so the kit's UPSERT isn't offered.
 */
class TrinoConformanceIT extends JdbcKit {

  private static final Namespace SCHEMA = Namespace.of( "public" );
  private static final String COLUMNS = "(id BIGINT, name VARCHAR(100), amount DECIMAL(10,2), ratio DOUBLE,"
    + " ok BOOLEAN, on_day DATE, at_ts TIMESTAMP(3), at_tz TIMESTAMP(3) WITH TIME ZONE, raw VARBINARY)";

  @Override
  protected String connectorId() {
    return "trino";
  }

  @Override
  protected Driver setupDriver() {
    return new HelixTrinoDriver();
  }

  @Override
  protected String setupUrl( Endpoint e ) {
    return HelixTrinoDriver.PREFIX + e.host() + ":" + e.port() + "/" + env( "KIT_DB_NAME" ) + "/public?SSL=true"
      + "&caCertificate=" + java.net.URLEncoder.encode( ca(), java.nio.charset.StandardCharsets.UTF_8 );
  }

  private static String ca() {
    try {
      return Files.readString( Path.of( env( "KIT_DB_CA" ) ) );
    } catch ( java.io.IOException e ) {
      throw new IllegalStateException( "can't read KIT_DB_CA", e );
    }
  }

  @Override
  protected Map<String, String> extraSettings() {
    return Map.of( "caCertificate", ca(), "schema", "public" );
  }

  @Override
  protected Fixture fixture() {
    execute( "DROP TABLE IF EXISTS kit_types", "DROP TABLE IF EXISTS kit_write",
      "CREATE TABLE kit_types " + COLUMNS, "CREATE TABLE kit_write " + COLUMNS,
      "INSERT INTO kit_types VALUES (1, 'Zoë – 東京', DECIMAL '12.50', DOUBLE '0.25', TRUE, DATE '2026-12-22', "
        + "TIMESTAMP '2026-12-22 10:15:30.000', TIMESTAMP '2026-12-22 10:15:30.000 UTC', X'0102'), "
        + "(2, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL)" );
    List<Column> columns = List.of( Column.of( "id", PortableType.INTEGER ), Column.of( "name", PortableType.STRING ),
      Column.of( "amount", PortableType.DECIMAL ), Column.of( "ratio", PortableType.DOUBLE ),
      Column.of( "ok", PortableType.BOOLEAN ), Column.of( "on_day", PortableType.DATE ),
      Column.of( "at_ts", PortableType.TIMESTAMP ), Column.of( "at_tz", PortableType.TIMESTAMP_TZ ),
      Column.of( "raw", PortableType.BINARY ) );
    List<Object[]> rows = List.of(
      new Object[] { 1L, "Zoë – 東京", new BigDecimal( "12.5" ), 0.25, true, LocalDate.of( 2026, 12, 22 ),
        LocalDateTime.of( 2026, 12, 22, 10, 15, 30 ), OffsetDateTime.of( 2026, 12, 22, 10, 15, 30, 0, ZoneOffset.UTC ),
        new byte[] { 1, 2 } },
      new Object[] { 2L, null, null, null, null, null, null, null, null } );
    return Fixture.of( new TableRef( SCHEMA, "kit_types" ), columns, rows )
      .withWriteTable( new TableRef( SCHEMA, "kit_write" ) );
  }
}
