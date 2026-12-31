package com.crosswalkdata.helix.connectors.bigqueryjdbc;

import java.math.BigDecimal;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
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
 * The conformance kit on the BigQuery JDBC connector, against real BigQuery: it runs only when
 * {@code KIT_DB_BIGQUERY_JDBC=1}, with {@code KIT_DB_USER} the project, {@code KIT_DB_NAME} a dataset the kit may fill
 * and {@code KIT_DB_PASSWORD} an access token. CI has no Google Cloud account and skips it.
 *
 * <p>The BigQuery emulator can't stand in here: Google's driver counts a prepared statement's parameters from a dry
 * run and reads an update's row count from BigQuery's answer, and the emulator leaves both out (and runs a dry run
 * for real), so the kit's filter and write checks would test the emulator. {@code BigQueryJdbcEmulatorIT} runs what
 * the emulator can answer.
 */
@EnabledIfEnvironmentVariable( named = "KIT_DB_BIGQUERY_JDBC", matches = "1" )
class BigQueryJdbcConformanceIT extends JdbcKit {

  private static final String COLUMNS = "(id INT64, name STRING, amount NUMERIC, ratio FLOAT64, ok BOOL, on_day DATE, "
    + "at_ts DATETIME)";

  @Override
  protected String connectorId() {
    return "bigquery-jdbc";
  }

  @Override
  protected Duration timeout() {
    return Duration.ofSeconds( 30 );
  }

  @Override
  protected Endpoint endpoint() {
    return new Endpoint( "bigquery.googleapis.com", 443 );
  }

  @Override
  protected String passwordProperty() {
    return "OAuthAccessToken";
  }

  @Override
  protected Driver setupDriver() {
    return new HelixBigQueryJdbcDriver();
  }

  @Override
  protected String setupUrl( Endpoint e ) {
    return HelixBigQueryJdbcDriver.PREFIX + e.host() + ":" + e.port() + ";ProjectId=" + env( "KIT_DB_USER" );
  }

  @Override
  protected Map<String, String> settings( Endpoint e ) {
    Map<String, String> s = new LinkedHashMap<>( defaults() );
    s.put( "host", e.host() );
    s.put( "port", "" + e.port() );
    s.put( "database", env( "KIT_DB_USER" ) );
    s.put( "DefaultDataset", env( "KIT_DB_NAME" ) );
    s.put( "OAuthAccessToken", env( "KIT_DB_PASSWORD" ) );
    return s;
  }

  private void setUp( String... sql ) {
    Properties p = new Properties();
    p.setProperty( "OAuthAccessToken", env( "KIT_DB_PASSWORD" ) );
    try ( Connection c = setupDriver().connect( setupUrl( endpoint() ), p ); Statement st = c.createStatement() ) {
      for ( String s : sql ) {
        st.execute( s );
      }
    } catch ( SQLException e ) {
      throw new IllegalStateException( "fixture set-up failed: " + e.getMessage(), e );
    }
  }

  @Override
  protected Fixture fixture() {
    String ds = env( "KIT_DB_NAME" );
    setUp( "DROP TABLE IF EXISTS " + ds + ".kit_types", "DROP TABLE IF EXISTS " + ds + ".kit_write",
      "CREATE TABLE " + ds + ".kit_types " + COLUMNS, "CREATE TABLE " + ds + ".kit_write " + COLUMNS,
      "INSERT INTO " + ds + ".kit_types VALUES (1, 'Zoë – 東京', NUMERIC '12.50', 0.25, true, DATE '2026-12-22', "
        + "DATETIME '2026-12-22 10:15:30'), (2, NULL, NULL, NULL, NULL, NULL, NULL)" );
    List<Column> columns = List.of( Column.of( "id", PortableType.INTEGER ), Column.of( "name", PortableType.STRING ),
      Column.of( "amount", PortableType.DECIMAL ), Column.of( "ratio", PortableType.DOUBLE ),
      Column.of( "ok", PortableType.BOOLEAN ), Column.of( "on_day", PortableType.DATE ),
      Column.of( "at_ts", PortableType.TIMESTAMP ) );
    List<Object[]> rows = List.of(
      new Object[] { 1L, "Zoë – 東京", new BigDecimal( "12.5" ), 0.25, true, LocalDate.of( 2026, 12, 22 ),
        LocalDateTime.of( 2026, 12, 22, 10, 15, 30 ) },
      new Object[] { 2L, null, null, null, null, null, null } );
    Namespace ns = Namespace.of( ds );
    return Fixture.of( new TableRef( ns, "kit_types" ), columns, rows ).withWriteTable( new TableRef( ns, "kit_write" ) );
  }
}
