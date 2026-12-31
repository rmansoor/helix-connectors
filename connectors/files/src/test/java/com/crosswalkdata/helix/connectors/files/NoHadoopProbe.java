package com.crosswalkdata.helix.connectors.files;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.pentaho.helix.connector.spi.Column;
import org.pentaho.helix.connector.spi.ConnectionSettings;
import org.pentaho.helix.connector.spi.ConnectorContext;
import org.pentaho.helix.connector.spi.ConnectorSession;
import org.pentaho.helix.connector.spi.PortableType;
import org.pentaho.helix.connector.spi.ReadRequest;
import org.pentaho.helix.connector.spi.RowStream;
import org.pentaho.helix.connector.spi.Rows;
import org.pentaho.helix.connector.spi.SecretResolver;
import org.pentaho.helix.connector.spi.TableRef;
import org.pentaho.helix.connector.spi.TableSchema;
import org.pentaho.helix.connector.spi.WriteMode;
import org.pentaho.helix.connector.testkit.LocalFiles;

/** Run by NoHadoopTest in a class loader without Hadoop: writes and reads Parquet and Avro, two codecs each. */
public final class NoHadoopProbe {

  private NoHadoopProbe() {
  }

  public static long run( Path dir ) {
    List<Column> c = List.of( Column.of( "id", PortableType.INTEGER ), Column.of( "at", PortableType.TIMESTAMP_TZ ),
      Column.of( "v", PortableType.DECIMAL ) );
    String cols = "\"columns\":[{\"name\":\"id\",\"type\":\"integer\"},{\"name\":\"at\",\"type\":\"timestamp-tz\"},"
      + "{\"name\":\"v\",\"type\":\"decimal\"}]";
    String tables = "[{\"name\":\"p1\",\"folder\":\"p1\",\"format\":\"parquet\",\"compression\":\"SNAPPY\"," + cols + "},"
      + "{\"name\":\"p2\",\"folder\":\"p2\",\"format\":\"parquet\",\"compression\":\"ZSTD\"," + cols + "},"
      + "{\"name\":\"a1\",\"folder\":\"a1\",\"format\":\"avro\",\"compression\":\"SNAPPY\"," + cols + "},"
      + "{\"name\":\"a2\",\"folder\":\"a2\",\"format\":\"avro\",\"compression\":\"ZSTANDARD\"," + cols + "}]";
    long n = 0;
    try ( ConnectorSession s = new FilesConnector().open( new ConnectionSettings( Map.of( "storage", "x", "tables", tables ) ),
      SecretResolver.NONE, ConnectorContext.of( Duration.ofSeconds( 5 ), new LocalFiles( dir ) ) ) ) {
      for ( String t : List.of( "p1", "p2", "a1", "a2" ) ) {
        RowStream in = Rows.of( new TableSchema( TableRef.of( t ), c ), List.of(
          new Object[] { 1L, java.time.OffsetDateTime.parse( "2026-12-26T01:02:03Z" ), new java.math.BigDecimal( "1.5" ) },
          new Object[] { 2L, null, null } ) );
        s.write( TableRef.of( t ), WriteMode.APPEND, in );
        s.describe( TableRef.of( t ) );
        try ( RowStream r = s.read( TableRef.of( t ), ReadRequest.ALL ) ) {
          while ( r.next() != null ) {
            n++;
          }
        }
      }
    }
    return n;
  }
}
