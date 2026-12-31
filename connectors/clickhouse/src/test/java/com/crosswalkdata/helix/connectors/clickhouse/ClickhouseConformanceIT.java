package com.crosswalkdata.helix.connectors.clickhouse;

import java.math.BigDecimal;
import java.sql.Driver;
import java.time.LocalDate;
import java.time.LocalDateTime;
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
 * The conformance kit on the ClickHouse connector, against the database scripts/kit-db.sh clickhouse starts. ClickHouse
 * has no zoned timestamp type that JDBC reports as one, and its String is bytes, so the fixture has no TIMESTAMP_TZ or
 * BINARY column.
 */
class ClickhouseConformanceIT extends JdbcKit {

  private static final Namespace KIT = Namespace.of( "kit" );
  private static final String COLUMNS = "(id Int64, name Nullable(String), amount Nullable(Decimal(10,2)), "
    + "ratio Nullable(Float64), ok Nullable(Bool), on_day Nullable(Date32), at_ts Nullable(DateTime64(3))) "
    + "ENGINE = MergeTree ORDER BY id";

  @Override
  protected String connectorId() {
    return "clickhouse";
  }

  @Override
  protected Driver setupDriver() {
    return new HelixClickHouseDriver();
  }

  @Override
  protected String setupUrl( Endpoint e ) {
    return "jdbc:clickhouse://" + e.host() + ":" + e.port() + "/" + env( "KIT_DB_NAME" ) + "?jdbc_ignore_unsupported_values=true";
  }

  @Override
  protected Map<String, String> extraSettings() {
    return Map.of();
  }

  @Override
  protected Fixture fixture() {
    execute( "DROP TABLE IF EXISTS kit_types", "DROP TABLE IF EXISTS kit_write",
      "CREATE TABLE kit_types " + COLUMNS, "CREATE TABLE kit_write " + COLUMNS,
      "INSERT INTO kit_types VALUES (1, 'Zoë – 東京', 12.50, 0.25, true, '2026-12-22', '2026-12-22 10:15:30.000'), "
        + "(2, 'plain', -3.00, 1.5, false, '1999-01-01', '1999-01-01 00:00:00.000'), "
        + "(3, NULL, NULL, NULL, NULL, NULL, NULL)" );
    List<Column> columns = List.of( Column.of( "id", PortableType.INTEGER ), Column.of( "name", PortableType.STRING ),
      Column.of( "amount", PortableType.DECIMAL ), Column.of( "ratio", PortableType.DOUBLE ),
      Column.of( "ok", PortableType.BOOLEAN ), Column.of( "on_day", PortableType.DATE ),
      Column.of( "at_ts", PortableType.TIMESTAMP ) );
    List<Object[]> rows = List.of(
      new Object[] { 1L, "Zoë – 東京", new BigDecimal( "12.5" ), 0.25, true, LocalDate.of( 2026, 12, 22 ),
        LocalDateTime.of( 2026, 12, 22, 10, 15, 30 ) },
      new Object[] { 2L, "plain", new BigDecimal( "-3" ), 1.5, false, LocalDate.of( 1999, 1, 1 ),
        LocalDateTime.of( 1999, 1, 1, 0, 0 ) },
      new Object[] { 3L, null, null, null, null, null, null } );
    return Fixture.of( new TableRef( KIT, "kit_types" ), columns, rows )
      .withWriteTable( new TableRef( KIT, "kit_write" ) );
  }
}
