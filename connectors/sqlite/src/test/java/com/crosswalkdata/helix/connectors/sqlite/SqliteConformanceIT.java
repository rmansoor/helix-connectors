package com.crosswalkdata.helix.connectors.sqlite;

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
 * The conformance kit on the SQLite connector. SQLite runs in this JVM, on a database file inside a SQLite folder under
 * target/, so there is no host, no password and no database container.
 */
class SqliteConformanceIT extends JdbcKit {

  private static final Path ROOT;

  static {
    try {
      ROOT = Files.createDirectories( Path.of( "target", "kit-sqlite" ).toAbsolutePath() );
      try ( var old = Files.list( ROOT ) ) {
        for ( Path p : old.toList() ) {
          if ( p.getFileName().toString().startsWith( "kit.db" ) ) {
            Files.delete( p );
          }
        }
      }
    } catch ( IOException e ) {
      throw new IllegalStateException( e );
    }
    System.setProperty( HelixSqliteDriver.ROOT_PROPERTY, ROOT.toString() );
  }

  private static final Namespace MAIN = Namespace.DEFAULT;
  private static final String COLUMNS = "(id INTEGER PRIMARY KEY, name TEXT, amount DECIMAL(10,2), ratio REAL, "
    + "ok BOOLEAN, on_day DATE, at_ts TIMESTAMP, raw BLOB)";

  @Override
  protected String connectorId() {
    return "sqlite";
  }

  @Override
  protected Endpoint endpoint() {
    return null;
  }

  @Override
  protected Map<String, String> settings( Endpoint e ) {
    Map<String, String> s = new LinkedHashMap<>( defaults() );
    s.put( HelixSqliteDriver.FILE, "kit.db" );
    return s;
  }

  @Override
  protected Driver setupDriver() {
    return new HelixSqliteDriver();
  }

  @Override
  protected String setupUrl( Endpoint e ) {
    return HelixSqliteDriver.PREFIX + "kit.db";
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
      "INSERT INTO kit_types VALUES (1, 'Zoë – 東京', 12.50, 0.25, 1, '2026-12-22', '2026-12-22 10:15:30.000', "
        + "X'0102')",
      "INSERT INTO kit_types VALUES (2, NULL, NULL, NULL, NULL, NULL, NULL, NULL)" );
    List<Column> columns = List.of( Column.of( "id", PortableType.INTEGER ), Column.of( "name", PortableType.STRING ),
      Column.of( "amount", PortableType.DECIMAL ), Column.of( "ratio", PortableType.DOUBLE ),
      Column.of( "ok", PortableType.BOOLEAN ), Column.of( "on_day", PortableType.DATE ),
      Column.of( "at_ts", PortableType.TIMESTAMP ), Column.of( "raw", PortableType.BINARY ) );
    List<Object[]> rows = List.of(
      new Object[] { 1L, "Zoë – 東京", new BigDecimal( "12.5" ), 0.25, true, LocalDate.of( 2026, 12, 22 ),
        LocalDateTime.of( 2026, 12, 22, 10, 15, 30 ), new byte[] { 1, 2 } },
      new Object[] { 2L, null, null, null, null, null, null, null } );
    return Fixture.of( new TableRef( MAIN, "kit_types" ), columns, rows )
      .withWriteTable( new TableRef( MAIN, "kit_write" ) );
  }
}
