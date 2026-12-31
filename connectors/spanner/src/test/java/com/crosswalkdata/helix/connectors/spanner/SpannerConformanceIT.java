package com.crosswalkdata.helix.connectors.spanner;

import java.math.BigDecimal;
import java.sql.Driver;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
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
 * The conformance kit on the Spanner connector, against Google's Cloud Spanner emulator scripts/kit-db.sh spanner
 * starts (project {@code KIT_DB_USER}, instance kit-instance, database {@code KIT_DB_NAME}), over plain text to
 * 127.0.0.1. The emulator takes no sign-in, so the bad-sign-in check can't run here; {@code HelixSpannerDriverTest}
 * checks what the wrapper refuses. Spanner's TIMESTAMP is an instant; the driver reports it as a plain TIMESTAMP, and
 * Helix reads it in UTC (see {@code Adapted}).
 */
class SpannerConformanceIT extends JdbcKit {

  private static final String COLUMNS = "(id INT64 NOT NULL, name STRING(MAX), amount NUMERIC, ratio FLOAT64, ok BOOL, "
    + "on_day DATE, at_tz TIMESTAMP, raw BYTES(MAX)) PRIMARY KEY (id)";

  @Override
  protected String connectorId() {
    return "spanner";
  }

  @Override
  protected String passwordProperty() {
    return null;
  }

  @Override
  protected Driver setupDriver() {
    return new HelixSpannerDriver();
  }

  @Override
  protected String setupUrl( Endpoint e ) {
    return HelixSpannerDriver.PREFIX + e.host() + ":" + e.port() + "/projects/" + env( "KIT_DB_USER" )
      + "/instances/kit-instance/databases/" + env( "KIT_DB_NAME" ) + ";tls=false";
  }

  @Override
  protected Map<String, String> settings( Endpoint e ) {
    Map<String, String> s = new LinkedHashMap<>( defaults() );
    s.put( "host", e.host() );
    s.put( "port", "" + e.port() );
    s.put( "project", env( "KIT_DB_USER" ) );
    s.put( "instance", "kit-instance" );
    s.put( "database", env( "KIT_DB_NAME" ) );
    s.put( "tls", "false" );
    return s;
  }

  @Override
  protected Fixture fixture() {
    for ( String t : new String[] { "kit_types", "kit_write" } ) {
      try {
        execute( "DROP TABLE " + t );
      } catch ( IllegalStateException absent ) {
        // first run
      }
    }
    execute( "CREATE TABLE kit_types " + COLUMNS, "CREATE TABLE kit_write " + COLUMNS,
      "INSERT INTO kit_types (id, name, amount, ratio, ok, on_day, at_tz, raw) VALUES (1, 'Zoë – 東京', NUMERIC '12.50', "
        + "0.25, true, DATE '2026-12-22', TIMESTAMP '2026-12-22T10:15:30Z', b'\\x01\\x02'), "
        + "(2, NULL, NULL, NULL, NULL, NULL, NULL, NULL)" );
    List<Column> columns = List.of( Column.of( "id", PortableType.INTEGER ), Column.of( "name", PortableType.STRING ),
      Column.of( "amount", PortableType.DECIMAL ), Column.of( "ratio", PortableType.DOUBLE ),
      Column.of( "ok", PortableType.BOOLEAN ), Column.of( "on_day", PortableType.DATE ),
      Column.of( "at_tz", PortableType.TIMESTAMP ), Column.of( "raw", PortableType.BINARY ) );
    List<Object[]> rows = List.of(
      new Object[] { 1L, "Zoë – 東京", new BigDecimal( "12.5" ), 0.25, true, LocalDate.of( 2026, 12, 22 ),
        LocalDateTime.of( 2026, 12, 22, 10, 15, 30 ), new byte[] { 1, 2 } },
      new Object[] { 2L, null, null, null, null, null, null, null } );
    Namespace ns = Namespace.of();
    return Fixture.of( new TableRef( ns, "kit_types" ), columns, rows ).withWriteTable( new TableRef( ns, "kit_write" ) );
  }
}
