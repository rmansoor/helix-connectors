package com.crosswalkdata.helix.connectors.files;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.pentaho.helix.connector.spi.Column;
import org.pentaho.helix.connector.spi.ConnectorFiles;
import org.pentaho.helix.connector.spi.PortableType;
import org.pentaho.helix.connector.spi.Rows;
import org.pentaho.helix.connector.spi.TableRef;
import org.pentaho.helix.connector.spi.TableSchema;
import org.pentaho.helix.connector.testkit.Endpoint;
import org.pentaho.helix.connector.testkit.Fixture;
import org.pentaho.helix.connector.testkit.LocalFiles;
import com.crosswalkdata.helix.connectors.kit.NativeKit;

/**
 * The conformance kit on the files connector (no Docker: the module is marked in-process-kit). Its files are a test
 * folder, through the kit's LocalFiles, as the server gives a VFS connection's files. kit_types is a Parquet file
 * whose columns come from its schema; kit_write is a Parquet table with its columns given, appended and replaced.
 * S3, ADLS and GCS themselves are covered by the server's VFS connections (helix-cloud-storage's CI) and data-access's
 * host tests.
 */
class FilesConformanceIT extends NativeKit {

  private static final Path DIR;

  static {
    try {
      DIR = Files.createTempDirectory( "files-kit-" );
    } catch ( IOException e ) {
      throw new UncheckedIOException( e );
    }
  }

  static final String WRITE_COLUMNS = "[{\"name\":\"id\",\"type\":\"integer\"},{\"name\":\"name\"},"
    + "{\"name\":\"amount\",\"type\":\"decimal\"},{\"name\":\"ratio\",\"type\":\"double\"},"
    + "{\"name\":\"ok\",\"type\":\"boolean\"},{\"name\":\"on_day\",\"type\":\"date\"},"
    + "{\"name\":\"at_ts\",\"type\":\"timestamp\"},{\"name\":\"at_tz\",\"type\":\"timestamp-tz\"},"
    + "{\"name\":\"raw\",\"type\":\"binary\"}]";

  @Override
  protected String connectorId() {
    return "files";
  }

  @Override
  protected Endpoint endpoint() {
    return null;
  }

  @Override
  protected ConnectorFiles files() {
    return new LocalFiles( DIR );
  }

  @Override
  protected Map<String, String> settings( Endpoint e ) {
    Map<String, String> s = new LinkedHashMap<>();
    s.put( "storage", "vfs-kit" );
    s.put( "tables", "[{\"name\":\"kit_types\",\"folder\":\"kit/types\",\"format\":\"parquet\"},"
      + "{\"name\":\"kit_write\",\"folder\":\"kit/write\",\"format\":\"parquet\",\"columns\":" + WRITE_COLUMNS + "}]" );
    return s;
  }

  @Override
  protected Fixture fixture() {
    List<Column> columns = List.of( Column.of( "id", PortableType.INTEGER ), Column.of( "name", PortableType.STRING ),
      Column.of( "amount", PortableType.DECIMAL ), Column.of( "ratio", PortableType.DOUBLE ),
      Column.of( "ok", PortableType.BOOLEAN ), Column.of( "on_day", PortableType.DATE ),
      Column.of( "at_ts", PortableType.TIMESTAMP ), Column.of( "at_tz", PortableType.TIMESTAMP_TZ ),
      Column.of( "raw", PortableType.BINARY ) );
    List<Object[]> rows = List.of(
      new Object[] { 1L, "Zoë – 東京", new BigDecimal( "12.50" ), 0.25, true, LocalDate.of( 2026, 12, 22 ),
        LocalDateTime.of( 2026, 12, 22, 10, 15, 30, 123_000_000 ),
        OffsetDateTime.of( 2026, 12, 22, 10, 15, 30, 123_000_000, ZoneOffset.UTC ), new byte[] { 1, 2 } },
      new Object[] { 2L, null, null, null, null, null, null, null, null } );
    try {
      Path types = Files.createDirectories( DIR.resolve( "kit/types" ) );
      Files.createDirectories( DIR.resolve( "kit/write" ) );
      try ( var old = Files.list( types ) ) {
        for ( Path p : old.toList() ) {
          Files.delete( p );
        }
      }
      ParquetFormat.write( types.resolve( "part-0.parquet" ), columns, Rows.of( new TableSchema( TableRef.of( "kit_types" ),
        columns ), rows ), "SNAPPY", new Budget( Long.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE ) );
    } catch ( IOException e ) {
      throw new UncheckedIOException( e );
    }
    return Fixture.of( TableRef.of( "kit_types" ), columns, rows ).withWriteTable( TableRef.of( "kit_write" ) );
  }
}
