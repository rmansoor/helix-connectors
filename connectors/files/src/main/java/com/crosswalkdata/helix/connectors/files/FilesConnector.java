package com.crosswalkdata.helix.connectors.files;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.pentaho.helix.connector.spi.ConnectionSettings;
import org.pentaho.helix.connector.spi.ConnectorContext;
import org.pentaho.helix.connector.spi.ConnectorException;
import org.pentaho.helix.connector.spi.ConnectorException.Reason;
import org.pentaho.helix.connector.spi.ConnectorFiles;
import org.pentaho.helix.connector.spi.ConnectorSession;
import org.pentaho.helix.connector.spi.SecretResolver;
import org.pentaho.helix.connector.spi.SourceConnector;

/**
 * Folders of CSV, JSON lines, Parquet and Avro files as tables (CWBA-652), in the one VFS connection the connection
 * names (its {@code storage} setting). The files come from the host ({@link ConnectorContext#files()}), bound to that
 * connection and the acting user; this connector holds no cloud client and no credential. Parquet is read and written
 * with no Hadoop and no native code ({@link ParquetCodecs}, {@code org.apache.parquet.HelixReadOptions}).
 */
public final class FilesConnector implements SourceConnector {

  @Override
  public ConnectorSession open( ConnectionSettings settings, SecretResolver secrets, ConnectorContext context ) {
    ConnectorFiles files = context.files().orElseThrow( () -> new ConnectorException( Reason.CONFIG, "Files: this "
      + "connection's files aren't available here. Choose its VFS connection; files connections run on the Helix "
      + "server only (not on Tray or Carte workers)" ) );
    ObjectMapper json = mapper();
    Limits limits = new Limits(
      number( settings, "maxFiles", 1000, 1, 100_000, "files per table" ),
      number( settings, "maxFileMB", 1024, 1, 65_536, "the file size limit (MB)" ) * MB,
      number( settings, "maxReadMB", 4096, 1, 1_048_576, "the temporary copy limit per read (MB)" ) * MB,
      number( settings, "maxUncompressedMB", 8192, 1, 1_048_576, "the uncompressed size limit per file (MB)" ) * MB,
      number( settings, "maxPageMB", 256, 1, 2047, "the page size limit (MB)" ) * MB );
    return new FilesSession( files, FileTable.parseAll( settings.get( "tables" ).orElse( null ), json ), limits, json,
      context );
  }

  static final long MB = 1024L * 1024L;

  /** The connection's limits, in files and bytes. */
  record Limits( long maxFiles, long maxFile, long maxRead, long maxUncompressed, long maxPage ) { }

  static ObjectMapper mapper() {
    return new ObjectMapper( JsonFactory.builder().streamReadConstraints( StreamReadConstraints.builder()
      .maxNestingDepth( 64 ).maxStringLength( 64 * 1024 * 1024 ).maxNumberLength( 1000 ).build() ).build() )
      .enable( DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS )
      .setNodeFactory( JsonNodeFactory.withExactBigDecimals( true ) );
  }

  static long number( ConnectionSettings settings, String name, long otherwise, long min, long max, String what ) {
    long v;
    try {
      v = settings.get( name ).map( s -> Long.parseLong( s.trim() ) ).orElse( otherwise );
    } catch ( NumberFormatException e ) {
      v = -1;
    }
    if ( v < min || v > max ) {
      throw new ConnectorException( Reason.CONFIG, "Files: " + what + " must be from " + min + " to " + max );
    }
    return v;
  }
}
