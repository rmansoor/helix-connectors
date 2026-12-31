package com.crosswalkdata.helix.connectors.redshift;

import java.math.BigDecimal;
import java.sql.Driver;
import java.time.LocalDate;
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
 * The conformance kit on the Amazon Redshift connector, against a real Redshift cluster or Serverless workgroup. There
 * is no local Redshift: PostgreSQL can't stand in for it (the driver's catalog SQL and its session start are
 * Redshift's own), so this runs only when {@code KIT_DB_REDSHIFT=1} and {@code KIT_DB_*} name a Redshift database.
 * CI has no Redshift and skips it.
 */
@EnabledIfEnvironmentVariable( named = "KIT_DB_REDSHIFT", matches = "1" )
class RedshiftConformanceIT extends JdbcKit {

  private static final Namespace SCHEMA = Namespace.of( "public" );
  private static final String COLUMNS = "(id BIGINT PRIMARY KEY, name VARCHAR(100), amount DECIMAL(10,2),"
    + " ratio DOUBLE PRECISION, flag BOOLEAN, on_day DATE, at_time TIMESTAMP, at_zone TIMESTAMPTZ)";

  @Override
  protected String connectorId() {
    return "redshift";
  }

  @Override
  protected Driver setupDriver() {
    return new com.amazon.redshift.Driver();
  }

  @Override
  protected String setupUrl( Endpoint e ) {
    return "jdbc:redshift://" + e.host() + ":" + e.port() + "/" + env( "KIT_DB_NAME" ) + "?sslmode=verify-full";
  }

  @Override
  protected Map<String, String> extraSettings() {
    return Map.of( "sslmode", "verify-full" );
  }

  @Override
  protected Fixture fixture() {
    execute( "DROP TABLE IF EXISTS kit_types", "DROP TABLE IF EXISTS kit_write",
      "CREATE TABLE kit_types " + COLUMNS, "CREATE TABLE kit_write " + COLUMNS,
      "INSERT INTO kit_types VALUES (1, 'Zoë – 東京', 12.50, 0.25, true, DATE '2026-12-22',"
        + " TIMESTAMP '2026-12-22 10:15:30', TIMESTAMPTZ '2026-12-22 10:15:30+00')",
      "INSERT INTO kit_types VALUES (2, NULL, NULL, NULL, NULL, NULL, NULL, NULL)" );
    List<Column> columns = List.of( Column.of( "id", PortableType.INTEGER ), Column.of( "name", PortableType.STRING ),
      Column.of( "amount", PortableType.DECIMAL ), Column.of( "ratio", PortableType.DOUBLE ),
      Column.of( "flag", PortableType.BOOLEAN ), Column.of( "on_day", PortableType.DATE ),
      Column.of( "at_time", PortableType.TIMESTAMP ), Column.of( "at_zone", PortableType.TIMESTAMP_TZ ) );
    List<Object[]> rows = List.of(
      new Object[] { 1L, "Zoë – 東京", new BigDecimal( "12.5" ), 0.25, true, LocalDate.of( 2026, 12, 22 ),
        java.time.LocalDateTime.of( 2026, 12, 22, 10, 15, 30 ),
        java.time.OffsetDateTime.parse( "2026-12-22T10:15:30Z" ) },
      new Object[] { 2L, null, null, null, null, null, null, null } );
    return Fixture.of( new TableRef( SCHEMA, "kit_types" ), columns, rows )
      .withWriteTable( new TableRef( SCHEMA, "kit_write" ) );
  }
}
