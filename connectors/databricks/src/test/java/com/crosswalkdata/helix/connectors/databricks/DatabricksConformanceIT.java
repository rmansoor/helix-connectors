package com.crosswalkdata.helix.connectors.databricks;

import java.math.BigDecimal;
import java.sql.Driver;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.pentaho.helix.connector.spi.Column;
import org.pentaho.helix.connector.spi.Namespace;
import org.pentaho.helix.connector.spi.PortableType;
import org.pentaho.helix.connector.spi.TableRef;
import org.pentaho.helix.connector.testkit.Endpoint;
import org.pentaho.helix.connector.testkit.Fixture;
import com.crosswalkdata.helix.connectors.kit.JdbcKit;

/**
 * The conformance kit on the Databricks connector, against a real Databricks SQL warehouse. Databricks has no local
 * edition or emulator, so this runs only when {@code KIT_DB_DATABRICKS=1} and {@code KIT_DB_*} name a workspace
 * ({@code KIT_DB_HOST}, {@code KIT_DB_NAME} the schema, {@code KIT_DB_USER} {@code token}, {@code KIT_DB_PASSWORD} a
 * personal access token, {@code KIT_DB_HTTP_PATH} the warehouse's HTTP path). CI has no workspace and skips it.
 */
@EnabledIfEnvironmentVariable( named = "KIT_DB_DATABRICKS", matches = "1" )
class DatabricksConformanceIT extends JdbcKit {

  private static final String COLUMNS = "(id BIGINT, name STRING, amount DECIMAL(10,2), ratio DOUBLE, ok BOOLEAN,"
    + " on_day DATE, at_ts TIMESTAMP_NTZ, raw BINARY)";

  @Override
  protected String connectorId() {
    return "databricks";
  }

  @Override
  protected Driver setupDriver() {
    return new HelixDatabricksDriver();
  }

  @Override
  protected String setupUrl( Endpoint e ) {
    return HelixDatabricksDriver.PREFIX + e.host() + ":" + e.port() + "/" + env( "KIT_DB_NAME" ) + ";httpPath="
      + env( "KIT_DB_HTTP_PATH" );
  }

  @Override
  protected Map<String, String> extraSettings() {
    return Map.of( "httpPath", env( "KIT_DB_HTTP_PATH" ) );
  }

  @Override
  protected Fixture fixture() {
    execute( "DROP TABLE IF EXISTS kit_types", "DROP TABLE IF EXISTS kit_write",
      "CREATE TABLE kit_types " + COLUMNS, "CREATE TABLE kit_write " + COLUMNS,
      "INSERT INTO kit_types VALUES (1, 'Zoë – 東京', 12.50, 0.25, TRUE, DATE '2026-12-22', "
        + "TIMESTAMP_NTZ '2026-12-22 10:15:30', X'0102'), (2, NULL, NULL, NULL, NULL, NULL, NULL, NULL)" );
    List<Column> columns = List.of( Column.of( "id", PortableType.INTEGER ), Column.of( "name", PortableType.STRING ),
      Column.of( "amount", PortableType.DECIMAL ), Column.of( "ratio", PortableType.DOUBLE ),
      Column.of( "ok", PortableType.BOOLEAN ), Column.of( "on_day", PortableType.DATE ),
      Column.of( "at_ts", PortableType.TIMESTAMP ), Column.of( "raw", PortableType.BINARY ) );
    List<Object[]> rows = List.of(
      new Object[] { 1L, "Zoë – 東京", new BigDecimal( "12.5" ), 0.25, true, LocalDate.of( 2026, 12, 22 ),
        LocalDateTime.of( 2026, 12, 22, 10, 15, 30 ), new byte[] { 1, 2 } },
      new Object[] { 2L, null, null, null, null, null, null, null } );
    Namespace schema = Namespace.of( env( "KIT_DB_NAME" ) );
    return Fixture.of( new TableRef( schema, "kit_types" ), columns, rows )
      .withWriteTable( new TableRef( schema, "kit_write" ) );
  }
}
