package com.crosswalkdata.helix.connectors.files;

import org.pentaho.helix.connector.spi.ConnectorException;
import org.pentaho.helix.connector.spi.ConnectorException.Reason;

/**
 * Decompression-bomb and copy limits for one read (CWBA-652, the reviewer's rule of 2026-12-26): the uncompressed size
 * of one page (Parquet) or block (Avro), the uncompressed bytes of one file, and the bytes copied to the session's temp
 * folder for one read. A limit that is reached stops the read with {@code DATA}.
 */
final class Budget {

  final long maxPage;
  final long maxFileUncompressed;
  final long maxTemp;
  private long fileUncompressed;
  private long temp;

  Budget( long maxPage, long maxFileUncompressed, long maxTemp ) {
    this.maxPage = maxPage;
    this.maxFileUncompressed = maxFileUncompressed;
    this.maxTemp = maxTemp;
  }

  /** A new file starts: its uncompressed count starts again. */
  void startFile() {
    fileUncompressed = 0;
  }

  /** {@code size} bytes are about to be decompressed (a page or a block): checked against both limits, and counted. */
  void decompress( long size ) {
    checkPage( size );
    fileOnly( size );
  }

  /** A page or block has reached {@code size} bytes so far (not counted against the file yet). */
  void checkPage( long size ) {
    if ( size < 0 || size > maxPage ) {
      throw new ConnectorException( Reason.DATA, "Files: a page or block would uncompress to " + size + " bytes, more "
        + "than the limit of " + maxPage );
    }
  }

  /** {@code size} uncompressed bytes of the current file, already checked as a page. */
  void fileOnly( long size ) {
    fileUncompressed += size;
    if ( fileUncompressed > maxFileUncompressed ) {
      throw new ConnectorException( Reason.DATA, "Files: a file uncompresses to more than " + maxFileUncompressed
        + " bytes, the connection's limit" );
    }
  }

  /** {@code bytes} more are copied to the temp folder for this read. */
  void copy( long bytes ) {
    temp += bytes;
    if ( temp > maxTemp ) {
      throw new ConnectorException( Reason.DATA, "Files: the read needs more than " + maxTemp / ( 1024 * 1024 )
        + " MB of temporary copies, the connection's limit; read fewer files" );
    }
  }
}
