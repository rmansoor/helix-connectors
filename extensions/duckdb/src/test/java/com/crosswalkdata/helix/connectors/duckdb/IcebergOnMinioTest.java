package com.crosswalkdata.helix.connectors.duckdb;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * CWBA-790: the duckdb connector reads an Iceberg table on MinIO with the extensions of this platform's package. CI
 * starts MinIO and writes the table with PyIceberg (build.yml, job duckdb-extensions), and gives ICEBERG_S3_ENDPOINT
 * (http://localhost:port), ICEBERG_KEY_ID, ICEBERG_SECRET and ICEBERG_TABLE (the metadata file of s3://lake/iceberg/sales;
 * PyIceberg writes no version-hint.text) and ICEBERG_OTHER_TABLE
 * (the same rows at s3://lake/other/sales), from scripts/iceberg-minio.sh. Skipped without them.
 */
class IcebergOnMinioTest {

  @TempDir
  Path tmp;

  @Test
  void anIcebergTableInThePrefixIsReadAndNothingElse() throws Exception {
    String endpoint = System.getenv( "ICEBERG_S3_ENDPOINT" );
    assumeTrue( endpoint != null && !endpoint.isBlank(), "no MinIO (CI only)" );
    String platform = Extensions.platform( System.getProperty( "os.name" ), System.getProperty( "os.arch" ) );
    Path extensions = Path.of( System.getProperty( "packages.dir" ), platform, "server", "extensions" );
    Path root = Files.createDirectories( tmp.resolve( "duck" ) ).toRealPath();
    Map<String, String> config = Map.of( "HELIX_DUCKDB_ROOT", root.toString(), "helix.duckdb.extensions.dir",
      extensions.toString(), "helix.duckdb.s3Endpoints", "minio=" + endpoint );
    HelixDuckDBDriver driver = new HelixDuckDBDriver(
      new org.duckdb.DuckDBDriver(), config::get );
    Properties p = new Properties();
    p.setProperty( "extensions", "iceberg" );
    p.setProperty( "s3_prefixes", "s3://lake/iceberg/" );
    p.setProperty( "s3_endpoint", "minio" );
    p.setProperty( "s3_key_id", System.getenv( "ICEBERG_KEY_ID" ) );
    p.setProperty( "s3_secret", System.getenv( "ICEBERG_SECRET" ) );
    try ( Connection c = driver.connect( "jdbc:duckdb:lake.duckdb", p ); Statement st = c.createStatement();
          ResultSet r = st.executeQuery( "SELECT count(*), sum(amount) FROM iceberg_scan('" + System.getenv( "ICEBERG_TABLE" )
            + "')" ) ) {
      r.next();
      assertEquals( 3, r.getLong( 1 ) );
      assertEquals( "60.00", r.getBigDecimal( 2 ).setScale( 2 ).toPlainString() );
      try ( Statement other = c.createStatement() ) {
        // the same rows, readable with the same key, but outside the connection's prefix
        SQLException e = assertThrows( SQLException.class, () -> other.execute( "SELECT count(*) FROM iceberg_scan('"
          + System.getenv( "ICEBERG_OTHER_TABLE" ) + "')" ) );
        assertTrue( e.getMessage().contains( "Permission Error" ), e.getMessage() );
      }
    }
  }

}
