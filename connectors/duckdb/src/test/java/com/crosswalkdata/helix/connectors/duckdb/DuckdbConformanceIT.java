package com.crosswalkdata.helix.connectors.duckdb;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.pentaho.helix.connector.spi.Column;
import org.pentaho.helix.connector.spi.Namespace;
import org.pentaho.helix.connector.spi.PortableType;
import org.pentaho.helix.connector.spi.TableRef;
import org.pentaho.helix.connector.testkit.Endpoint;
import org.pentaho.helix.connector.testkit.Fixture;
import com.crosswalkdata.helix.connectors.kit.JdbcKit;

/**
 * The conformance kit on the DuckDB connector. DuckDB runs in this JVM, on a database file inside a DuckDB folder
 * under target/, so there is no host, no password and no database container.
 */
class DuckdbConformanceIT extends JdbcKit {

  private static final Path ROOT;

  static {
    try {
      ROOT = Files.createDirectories( Path.of( "target", "kit-duckdb" ).toAbsolutePath() );
      try ( var old = Files.list( ROOT ) ) {
        for ( Path p : old.toList() ) {
          if ( p.getFileName().toString().startsWith( "kit.duckdb" ) ) {
            Files.delete( p );
          }
        }
      }
    } catch ( IOException e ) {
      throw new IllegalStateException( e );
    }
    System.setProperty( HelixDuckDBDriver.ROOT_PROPERTY, ROOT.toString() );
  }

  private static final Namespace MAIN = Namespace.of( "main" );
  private static final String COLUMNS = "(id BIGINT PRIMARY KEY, name VARCHAR, amount DECIMAL(10,2), ratio DOUBLE, "
    + "ok BOOLEAN, on_day DATE, at_ts TIMESTAMP, at_tz TIMESTAMPTZ, raw BLOB)";

  @Override
  protected String connectorId() {
    return "duckdb";
  }

  @Override
  protected Endpoint endpoint() {
    return null;
  }

  @Override
  protected Map<String, String> settings( Endpoint e ) {
    Map<String, String> s = new LinkedHashMap<>( defaults() );
    s.put( HelixDuckDBDriver.FILE, "kit.duckdb" );
    return s;
  }

  @Override
  protected Driver setupDriver() {
    return new HelixDuckDBDriver();
  }

  @Override
  protected String setupUrl( Endpoint e ) {
    return HelixDuckDBDriver.PREFIX + "kit.duckdb";
  }

  @Override
  protected void execute( String... sql ) {
    try ( Connection c = setupDriver().connect( setupUrl( null ), new Properties() ); Statement st = c.createStatement() ) {
      for ( String s : sql ) {
        st.execute( s );
      }
    } catch ( SQLException e ) {
      throw new IllegalStateException( "fixture set-up failed: " + e.getMessage(), e );
    }
  }

  @Override
  protected Fixture fixture() {
    execute( "DROP TABLE IF EXISTS kit_types", "DROP TABLE IF EXISTS kit_write",
      "CREATE TABLE kit_types " + COLUMNS, "CREATE TABLE kit_write " + COLUMNS,
      "INSERT INTO kit_types VALUES (1, 'Zoë – 東京', 12.50, 0.25, true, DATE '2026-12-22', "
        + "TIMESTAMP '2026-12-22 10:15:30', TIMESTAMPTZ '2026-12-22 10:15:30+00', '\\x01\\x02'::BLOB)",
      "INSERT INTO kit_types VALUES (2, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL)" );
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
    return Fixture.of( new TableRef( MAIN, "kit_types" ), columns, rows )
      .withWriteTable( new TableRef( MAIN, "kit_write" ) );
  }
}
