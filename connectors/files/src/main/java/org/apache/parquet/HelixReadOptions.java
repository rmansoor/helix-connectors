package org.apache.parquet;

import java.util.Map;
import org.apache.parquet.bytes.HeapByteBufferAllocator;
import org.apache.parquet.compression.CompressionCodecFactory;
import org.apache.parquet.conf.PlainParquetConfiguration;
import org.apache.parquet.filter2.compat.FilterCompat;
import org.apache.parquet.format.converter.ParquetMetadataConverter;

/**
 * {@link ParquetReadOptions} for the Helix files connector (CWBA-652), made without
 * {@code ParquetReadOptions.Builder}: the builder's constructor makes a Hadoop codec factory first
 * ({@code HadoopCodecs.newFactory(0)}), which loads Hadoop classes. The constructor it calls is package-private, so this
 * class is in parquet's package (the parquet jars aren't sealed). {@code HelixReadOptionsTest} pins that constructor:
 * an upgrade of parquet-java that changes it fails the build. See docs/files.md, "Upgrading parquet-java".
 */
public final class HelixReadOptions {

  /** Largest buffer the reader allocates at once (the reader's own default is 8 MB). */
  static final int MAX_ALLOCATION = 8 * 1024 * 1024;

  private HelixReadOptions() {
  }

  public static ParquetReadOptions of( CompressionCodecFactory codecs ) {
    // the nine flags (statistics, dictionary, record, column-index and bloom filters, checksums, off-heap decryption,
    // vectored I/O) are all off: the connector reads whole files with no filter (FilterCompat.NOOP)
    return new ParquetReadOptions( false, false, false, false, false, false, false, false, false, FilterCompat.NOOP,
      ParquetMetadataConverter.NO_FILTER, codecs, new HeapByteBufferAllocator(), MAX_ALLOCATION, Map.of(), null, null,
      new PlainParquetConfiguration() );
  }
}
