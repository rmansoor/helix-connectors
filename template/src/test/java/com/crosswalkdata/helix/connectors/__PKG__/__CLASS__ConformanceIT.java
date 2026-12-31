package com.crosswalkdata.helix.connectors.__PKG__;

import java.math.BigDecimal;
import java.sql.Driver;
import java.time.LocalDate;
import java.util.List;
import org.pentaho.helix.connector.spi.Column;
import org.pentaho.helix.connector.spi.Namespace;
import org.pentaho.helix.connector.spi.PortableType;
import org.pentaho.helix.connector.spi.TableRef;
import org.pentaho.helix.connector.testkit.Endpoint;
import org.pentaho.helix.connector.testkit.Fixture;
import com.crosswalkdata.helix.connectors.kit.JdbcKit;

/**
 * The conformance kit on the __NAME__ connector, against the database scripts/kit-db.sh starts. Give the fixture one
 * column per type the database has (strings with Unicode, decimals, dates, timestamps with and without a zone,
 * binary) and a row of nulls; see helix-plugin-core docs/connector-testkit.md.
 */
class __CLASS__ConformanceIT extends JdbcKit {

  private static final Namespace SCHEMA = Namespace.of( "__SCHEMA__" );
  private static final String COLUMNS = "(id BIGINT PRIMARY KEY, name VARCHAR(100), amount DECIMAL(10,2), on_day DATE)";

  @Override
  protected String connectorId() {
    return "__ID__";
  }

  @Override
  protected Driver setupDriver() {
    return new __DRIVER_CLASS__();
  }

  @Override
  protected String setupUrl( Endpoint e ) {
    return "__URL_PREFIX__//" + e.host() + ":" + e.port() + "/" + env( "KIT_DB_NAME" );
  }

  @Override
  protected Fixture fixture() {
    execute( "DROP TABLE IF EXISTS kit_types", "DROP TABLE IF EXISTS kit_write",
      "CREATE TABLE kit_types " + COLUMNS, "CREATE TABLE kit_write " + COLUMNS,
      "INSERT INTO kit_types VALUES (1, 'Zoë – 東京', 12.50, DATE '2026-12-22')",
      "INSERT INTO kit_types VALUES (2, NULL, NULL, NULL)" );
    List<Column> columns = List.of( Column.of( "id", PortableType.INTEGER ), Column.of( "name", PortableType.STRING ),
      Column.of( "amount", PortableType.DECIMAL ), Column.of( "on_day", PortableType.DATE ) );
    List<Object[]> rows = List.of(
      new Object[] { 1L, "Zoë – 東京", new BigDecimal( "12.5" ), LocalDate.of( 2026, 12, 22 ) },
      new Object[] { 2L, null, null, null } );
    return Fixture.of( new TableRef( SCHEMA, "kit_types" ), columns, rows )
      .withWriteTable( new TableRef( SCHEMA, "kit_write" ) );
  }
}
