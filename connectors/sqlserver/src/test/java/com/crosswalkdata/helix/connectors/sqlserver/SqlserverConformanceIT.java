package com.crosswalkdata.helix.connectors.sqlserver;

import java.math.BigDecimal;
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

/** The conformance kit on the SQL Server connector, against the database scripts/kit-db.sh sqlserver starts. */
class SqlserverConformanceIT extends JdbcKit {

  private static final Namespace DBO = Namespace.of( "dbo" );
  private static final String COLUMNS = "(id BIGINT PRIMARY KEY, name NVARCHAR(100), amount DECIMAL(10,2), "
    + "ratio FLOAT, ok BIT, on_day DATE, at_ts DATETIME2(0), at_tz DATETIMEOFFSET(0), data VARBINARY(16))";

  @Override
  protected String connectorId() {
    return "sqlserver";
  }

  @Override
  protected Driver setupDriver() {
    return new com.microsoft.sqlserver.jdbc.SQLServerDriver();
  }

  @Override
  protected String setupUrl( Endpoint e ) {
    return "jdbc:sqlserver://" + e.host() + ":" + e.port() + ";databaseName=" + env( "KIT_DB_NAME" )
      + ";encrypt=true;trustServerCertificate=true";
  }

  /** The test container has a self-signed certificate. */
  @Override
  protected Map<String, String> extraSettings() {
    return Map.of( "trustServerCertificate", "true" );
  }

  @Override
  protected Fixture fixture() {
    execute( "DROP TABLE IF EXISTS kit_types", "DROP TABLE IF EXISTS kit_write",
      "CREATE TABLE kit_types " + COLUMNS, "CREATE TABLE kit_write " + COLUMNS,
      "INSERT INTO kit_types VALUES (1, N'Zoë – 東京', 12.50, 0.25, 1, '2026-12-22', '2026-12-22T10:15:30', "
        + "'2026-12-22T10:15:30+05:30', 0x00FF10)",
      "INSERT INTO kit_types VALUES (2, N'plain', -3.00, 1.5, 0, '1999-01-01', '1999-01-01T00:00:00', "
        + "'1999-01-01T00:00:00+00:00', 0x)",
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
    return Fixture.of( new TableRef( DBO, "kit_types" ), columns, rows )
      .withWriteTable( new TableRef( DBO, "kit_write" ) );
  }
}
