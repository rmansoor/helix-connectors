package com.crosswalkdata.helix.connectors.vertica;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Driver;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.pentaho.helix.connector.spi.Column;
import org.pentaho.helix.connector.spi.Namespace;
import org.pentaho.helix.connector.spi.PortableType;
import org.pentaho.helix.connector.spi.TableRef;
import org.pentaho.helix.connector.testkit.Endpoint;
import org.pentaho.helix.connector.testkit.Fixture;
import com.crosswalkdata.helix.connectors.kit.JdbcKit;

/**
 * The conformance kit on the Vertica connector, against the database scripts/kit-db.sh vertica starts. The package has
 * no driver (CWBA-772): the build fetches the Vertica JDBC driver for the test run only (checksum pinned, never
 * packaged) into target/customer-drivers/, and the kit installs it the way an administrator does.
 */
class VerticaConformanceIT extends JdbcKit {

  private static final Namespace KIT = Namespace.of( "public" );
  private static final String COLUMNS = "(id INTEGER PRIMARY KEY, name VARCHAR(100), amount NUMERIC(10,2), "
    + "ratio FLOAT, ok BOOLEAN, on_day DATE, at_ts TIMESTAMP, data VARBINARY(16))";

  private Driver driver;

  @Override
  protected String connectorId() {
    return "vertica";
  }

  static List<Path> downloaded() {
    try ( Stream<Path> s = Files.list( Path.of( "target", "customer-drivers" ) ) ) {
      return s.filter( p -> p.getFileName().toString().endsWith( ".jar" ) ).sorted().toList();
    } catch ( IOException e ) {
      throw new IllegalStateException( "no driver in target/customer-drivers: the build fetches it before the kit", e );
    }
  }

  @Override
  protected List<Path> customerDrivers() {
    return downloaded();
  }

  @Override
  protected Driver setupDriver() {
    if ( driver == null ) {
      try {
        URL[] urls = { downloaded().get( 0 ).toUri().toURL() };
        driver = (Driver) new URLClassLoader( urls, ClassLoader.getPlatformClassLoader() ).loadClass( "com.vertica.jdbc.Driver" )
          .getDeclaredConstructor().newInstance();
      } catch ( ReflectiveOperationException | IOException e ) {
        throw new IllegalStateException( "can't load the test driver: " + e.getMessage(), e );
      }
    }
    return driver;
  }

  @Override
  protected String setupUrl( Endpoint e ) {
    return "jdbc:vertica://" + e.host() + ":" + e.port() + "/" + env( "KIT_DB_NAME" ) + "?TLSmode=disable";
  }

  @Override
  protected Map<String, String> extraSettings() {
    return Map.of( "TLSmode", "disable" );
  }

  @Override
  protected Fixture fixture() {
    execute( "DROP TABLE IF EXISTS kit_types", "DROP TABLE IF EXISTS kit_write",
      "CREATE TABLE kit_types " + COLUMNS, "CREATE TABLE kit_write " + COLUMNS,
      "INSERT INTO kit_types VALUES (1, 'Zoë – 東京', 12.50, 0.25, TRUE, DATE '2026-12-22', "
        + "TIMESTAMP '2026-12-22 10:15:30', X'00FF10')",
      "INSERT INTO kit_types VALUES (2, 'plain', -3.00, 1.5, FALSE, DATE '1999-01-01', "
        + "TIMESTAMP '1999-01-01 00:00:00', X'')",
      "INSERT INTO kit_types VALUES (3, NULL, NULL, NULL, NULL, NULL, NULL, NULL)", "COMMIT" );
    List<Column> columns = List.of( Column.of( "id", PortableType.INTEGER ), Column.of( "name", PortableType.STRING ),
      Column.of( "amount", PortableType.DECIMAL ), Column.of( "ratio", PortableType.DOUBLE ),
      Column.of( "ok", PortableType.BOOLEAN ), Column.of( "on_day", PortableType.DATE ),
      Column.of( "at_ts", PortableType.TIMESTAMP ), Column.of( "data", PortableType.BINARY ) );
    List<Object[]> rows = List.of(
      new Object[] { 1L, "Zoë – 東京", new BigDecimal( "12.5" ), 0.25, true, LocalDate.of( 2026, 12, 22 ),
        LocalDateTime.of( 2026, 12, 22, 10, 15, 30 ), new byte[] { 0, (byte) 0xFF, 0x10 } },
      new Object[] { 2L, "plain", new BigDecimal( "-3" ), 1.5, false, LocalDate.of( 1999, 1, 1 ),
        LocalDateTime.of( 1999, 1, 1, 0, 0 ), new byte[ 0 ] },
      new Object[] { 3L, null, null, null, null, null, null, null } );
    return Fixture.of( new TableRef( KIT, "kit_types" ), columns, rows )
      .withWriteTable( new TableRef( KIT, "kit_write" ) );
  }
}
