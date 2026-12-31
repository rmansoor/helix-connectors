package com.crosswalkdata.helix.connectors.snowflake;

import java.math.BigDecimal;
import java.sql.Driver;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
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
 * The conformance kit on the Snowflake connector, against a real Snowflake account. Snowflake has no local edition or
 * emulator, so this runs only when {@code KIT_DB_SNOWFLAKE=1} and {@code KIT_DB_*} name a Snowflake database
 * ({@code KIT_DB_HOST} is the account host, {@code KIT_DB_NAME} the database; {@code KIT_DB_WAREHOUSE} optional). CI has
 * no account and skips it.
 */
@EnabledIfEnvironmentVariable( named = "KIT_DB_SNOWFLAKE", matches = "1" )
class SnowflakeConformanceIT extends JdbcKit {

  private static final Namespace SCHEMA = Namespace.of( "PUBLIC" );
  private static final String COLUMNS = "(id NUMBER(19,0) PRIMARY KEY, name VARCHAR(100), amount NUMBER(10,2), "
    + "ratio FLOAT, ok BOOLEAN, on_day DATE, at_ts TIMESTAMP_NTZ, at_tz TIMESTAMP_TZ, raw BINARY)";

  @Override
  protected String connectorId() {
    return "snowflake";
  }

  @Override
  protected Driver setupDriver() {
    return new HelixSnowflakeDriver();
  }

  @Override
  protected String setupUrl( Endpoint e ) {
    return HelixSnowflakeDriver.PREFIX + e.host() + ":" + e.port() + "/?db=" + env( "KIT_DB_NAME" ) + "&schema=PUBLIC"
      + warehouse();
  }

  private static String warehouse() {
    String w = System.getenv( "KIT_DB_WAREHOUSE" );
    return w == null || w.isBlank() ? "" : "&warehouse=" + w;
  }

  @Override
  protected Map<String, String> extraSettings() {
    String w = System.getenv( "KIT_DB_WAREHOUSE" );
    return w == null || w.isBlank() ? Map.of( "schema", "PUBLIC" ) : Map.of( "schema", "PUBLIC", "warehouse", w );
  }

  @Override
  protected Fixture fixture() {
    execute( "DROP TABLE IF EXISTS kit_types", "DROP TABLE IF EXISTS kit_write",
      "CREATE TABLE kit_types " + COLUMNS, "CREATE TABLE kit_write " + COLUMNS,
      "INSERT INTO kit_types SELECT 1, 'Zoë – 東京', 12.50, 0.25, TRUE, '2026-12-22'::DATE, "
        + "'2026-12-22 10:15:30'::TIMESTAMP_NTZ, '2026-12-22 10:15:30 +00:00'::TIMESTAMP_TZ, TO_BINARY('0102', 'HEX')",
      "INSERT INTO kit_types VALUES (2, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL)" );
    List<Column> columns = List.of( Column.of( "ID", PortableType.INTEGER ), Column.of( "NAME", PortableType.STRING ),
      Column.of( "AMOUNT", PortableType.DECIMAL ), Column.of( "RATIO", PortableType.DOUBLE ),
      Column.of( "OK", PortableType.BOOLEAN ), Column.of( "ON_DAY", PortableType.DATE ),
      Column.of( "AT_TS", PortableType.TIMESTAMP ), Column.of( "AT_TZ", PortableType.TIMESTAMP_TZ ),
      Column.of( "RAW", PortableType.BINARY ) );
    List<Object[]> rows = List.of(
      new Object[] { 1L, "Zoë – 東京", new BigDecimal( "12.5" ), 0.25, true, LocalDate.of( 2026, 12, 22 ),
        LocalDateTime.of( 2026, 12, 22, 10, 15, 30 ), OffsetDateTime.of( 2026, 12, 22, 10, 15, 30, 0, ZoneOffset.UTC ),
        new byte[] { 1, 2 } },
      new Object[] { 2L, null, null, null, null, null, null, null, null } );
    return Fixture.of( new TableRef( SCHEMA, "KIT_TYPES" ), columns, rows )
      .withWriteTable( new TableRef( SCHEMA, "KIT_WRITE" ) );
  }
}
