package com.crosswalkdata.helix.connectors.bigquery;

import com.google.cloud.NoCredentials;
import com.google.cloud.bigquery.BigQuery;
import com.google.cloud.bigquery.BigQueryOptions;
import com.google.cloud.bigquery.Job;
import com.google.cloud.bigquery.JobInfo;
import com.google.cloud.bigquery.QueryJobConfiguration;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.pentaho.helix.connector.spi.Column;
import org.pentaho.helix.connector.spi.Namespace;
import org.pentaho.helix.connector.spi.PortableType;
import org.pentaho.helix.connector.spi.TableRef;
import org.pentaho.helix.connector.testkit.Endpoint;
import org.pentaho.helix.connector.testkit.Fixture;
import com.crosswalkdata.helix.connectors.kit.NativeKit;

/**
 * The conformance kit on the BigQuery connector, against the BigQuery emulator scripts/kit-db.sh bigquery starts
 * (project {@code KIT_DB_USER}, dataset {@code KIT_DB_NAME}). The emulator takes no sign-in, so the kit can't check a
 * bad key here; {@code BigQueryConnectorTest} checks that a key that isn't a service account key is refused.
 *
 * <p>No BYTES column: the emulator encodes BYTES twice in query results (it answers "QVFJPQ==" for b'\x01\x02', where
 * BigQuery answers "AQI="), so BYTES can't round-trip here. {@code BigQueryConnectorTest} checks the decoding.
 */
class BigQueryConformanceIT extends NativeKit {

  private static final String COLUMNS = "(id INT64, name STRING, amount NUMERIC, ratio FLOAT64, ok BOOL, on_day DATE, "
    + "at_ts DATETIME, at_tz TIMESTAMP)";

  @Override
  protected String connectorId() {
    return "bigquery";
  }

  /** The emulator takes several seconds to drop a table (UPSERT drops its staging table), so a longer timeout. */
  @Override
  protected Duration timeout() {
    return Duration.ofSeconds( 30 );
  }

  @Override
  protected String passwordProperty() {
    return null;
  }

  @Override
  protected Map<String, String> settings( Endpoint e ) {
    Map<String, String> s = new LinkedHashMap<>();
    s.put( "project", env( "KIT_DB_USER" ) );
    s.put( "dataset", env( "KIT_DB_NAME" ) );
    s.put( "emulatorHost", "http://" + e.host() + ":" + e.port() );
    return s;
  }

  private void execute( String... sql ) throws InterruptedException {
    Endpoint e = endpoint();
    BigQuery bq = BigQueryOptions.newBuilder().setProjectId( env( "KIT_DB_USER" ) )
      .setHost( "http://" + e.host() + ":" + e.port() ).setCredentials( NoCredentials.getInstance() ).build()
      .getService();
    for ( String s : sql ) {
      // a job, not bq.query(): that may take the Storage Read API, which the package leaves out
      Job job = bq.create( JobInfo.of( QueryJobConfiguration.newBuilder( s ).setUseLegacySql( false ).build() ) )
        .waitFor();
      if ( job == null || job.getStatus().getError() != null ) {
        throw new IllegalStateException( "fixture set-up failed: " + s + ": " + ( job == null ? "no job"
          : job.getStatus().getError() ) );
      }
    }
  }

  @Override
  protected Fixture fixture() {
    String ds = env( "KIT_DB_NAME" );
    try {
      execute( "DROP TABLE IF EXISTS " + ds + ".kit_types", "DROP TABLE IF EXISTS " + ds + ".kit_write",
        "CREATE TABLE " + ds + ".kit_types " + COLUMNS, "CREATE TABLE " + ds + ".kit_write " + COLUMNS,
        "INSERT INTO " + ds + ".kit_types VALUES (1, 'Zoë – 東京', NUMERIC '12.50', 0.25, true, DATE '2026-12-22', "
          + "DATETIME '2026-12-22 10:15:30', TIMESTAMP '2026-12-22 10:15:30+00'), "
          + "(2, NULL, NULL, NULL, NULL, NULL, NULL, NULL)" );
    } catch ( InterruptedException e ) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException( e );
    }
    List<Column> columns = List.of( Column.of( "id", PortableType.INTEGER ), Column.of( "name", PortableType.STRING ),
      Column.of( "amount", PortableType.DECIMAL ), Column.of( "ratio", PortableType.DOUBLE ),
      Column.of( "ok", PortableType.BOOLEAN ), Column.of( "on_day", PortableType.DATE ),
      Column.of( "at_ts", PortableType.TIMESTAMP ), Column.of( "at_tz", PortableType.TIMESTAMP_TZ ) );
    List<Object[]> rows = List.of(
      new Object[] { 1L, "Zoë – 東京", new BigDecimal( "12.5" ), 0.25, true, LocalDate.of( 2026, 12, 22 ),
        LocalDateTime.of( 2026, 12, 22, 10, 15, 30 ), OffsetDateTime.of( 2026, 12, 22, 10, 15, 30, 0, ZoneOffset.UTC ) },
      new Object[] { 2L, null, null, null, null, null, null, null } );
    Namespace ns = Namespace.of( ds );
    return Fixture.of( new TableRef( ns, "kit_types" ), columns, rows ).withWriteTable( new TableRef( ns, "kit_write" ) );
  }
}
