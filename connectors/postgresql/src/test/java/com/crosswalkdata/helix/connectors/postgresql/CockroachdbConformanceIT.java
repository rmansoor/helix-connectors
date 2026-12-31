package com.crosswalkdata.helix.connectors.postgresql;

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
 * The conformance kit on the CockroachDB connector (CWBA-1244), against the database scripts/kit-db.sh cockroachdb starts:
 * CockroachDB 26.2.12 by default, whose parser rejects pgjdbc's OPERATOR(pg_catalog.~~), or KIT_CRDB_VERSION.
 */
@EnabledIfEnvironmentVariable( named = "KIT_DB_KIND", matches = "cockroachdb" )
class CockroachdbConformanceIT extends JdbcKit {

  private static final Namespace PUBLIC = Namespace.of( "public" );
  private static final String COLUMNS = "(id BIGINT PRIMARY KEY, name VARCHAR(100), amount NUMERIC(10,2), "
    + "ratio DOUBLE PRECISION, ok BOOLEAN, on_day DATE, at_ts TIMESTAMP, at_tz TIMESTAMPTZ, data BYTEA)";

  @Override
  protected String connectorId() {
    return "cockroachdb";
  }

  @Override
  protected Driver setupDriver() {
    return new org.postgresql.Driver();
  }

  @Override
  protected String setupUrl( Endpoint e ) {
    return "jdbc:postgresql://" + e.host() + ":" + e.port() + "/" + env( "KIT_DB_NAME" ) + "?sslmode=disable";
  }

  @Override
  protected Map<String, String> extraSettings() {
    return Map.of( "sslmode", "disable" );
  }

  @Override
  protected Fixture fixture() {
    execute( "DROP TABLE IF EXISTS kit_types", "DROP TABLE IF EXISTS kit_write",
      "CREATE TABLE kit_types " + COLUMNS, "CREATE TABLE kit_write " + COLUMNS,
      "INSERT INTO kit_types VALUES (1, 'Zoë – 東京', 12.50, 0.25, TRUE, DATE '2026-12-22', "
        + "TIMESTAMP '2026-12-22 10:15:30', TIMESTAMPTZ '2026-12-22 10:15:30+05:30', '\\x00ff10'::bytea)",
      "INSERT INTO kit_types VALUES (2, 'plain', -3.00, 1.5, FALSE, DATE '1999-01-01', "
        + "TIMESTAMP '1999-01-01 00:00:00', TIMESTAMPTZ '1999-01-01 00:00:00+00:00', ''::bytea)",
      "INSERT INTO kit_types VALUES (3, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL)" );
    List<Column> columns = List.of( Column.of( "id", PortableType.INTEGER ), Column.of( "name", PortableType.STRING ),
      Column.of( "amount", PortableType.DECIMAL ), Column.of( "ratio", PortableType.DOUBLE ),
      Column.of( "ok", PortableType.BOOLEAN ), Column.of( "on_day", PortableType.DATE ),
      Column.of( "at_ts", PortableType.TIMESTAMP ), Column.of( "at_tz", PortableType.TIMESTAMP_TZ ),
      Column.of( "data", PortableType.BINARY ) );
    List<Object[]> rows = List.of(
      new Object[] { 1L, "Zoë – 東京", new BigDecimal( "12.5" ), 0.25, true, LocalDate.of( 2026, 12, 22 ),
        LocalDateTime.of( 2026, 12, 22, 10, 15, 30 ), OffsetDateTime.of( 2026, 12, 22, 10, 15, 30, 0,
        ZoneOffset.ofHoursMinutes( 5, 30 ) ), new byte[] { 0, (byte) 0xFF, 0x10 } },
      new Object[] { 2L, "plain", new BigDecimal( "-3" ), 1.5, false, LocalDate.of( 1999, 1, 1 ),
        LocalDateTime.of( 1999, 1, 1, 0, 0 ), OffsetDateTime.of( 1999, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC ),
        new byte[ 0 ] },
      new Object[] { 3L, null, null, null, null, null, null, null, null } );
    return Fixture.of( new TableRef( PUBLIC, "kit_types" ), columns, rows )
      .withWriteTable( new TableRef( PUBLIC, "kit_write" ) );
  }
}
