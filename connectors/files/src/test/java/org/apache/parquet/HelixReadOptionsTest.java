package org.apache.parquet;

import static org.junit.jupiter.api.Assertions.assertSame;

import org.apache.parquet.compression.CompressionCodecFactory;
import org.junit.jupiter.api.Test;

/**
 * Pins the package-private constructor HelixReadOptions calls (CWBA-652): if an upgrade of parquet-java changes it,
 * this fails to compile or to run. See docs/files.md, "Upgrading parquet-java".
 */
class HelixReadOptionsTest {

  @Test
  void theCodecFactoryIsOurs() throws Exception {
    Class.forName( "org.apache.parquet.ParquetReadOptions" ).getDeclaredConstructor( boolean.class, boolean.class,
      boolean.class, boolean.class, boolean.class, boolean.class, boolean.class, boolean.class, boolean.class,
      org.apache.parquet.filter2.compat.FilterCompat.Filter.class,
      org.apache.parquet.format.converter.ParquetMetadataConverter.MetadataFilter.class, CompressionCodecFactory.class,
      org.apache.parquet.bytes.ByteBufferAllocator.class, int.class, java.util.Map.class,
      org.apache.parquet.crypto.FileDecryptionProperties.class, org.apache.parquet.hadoop.ParquetMetricsCallback.class,
      org.apache.parquet.conf.ParquetConfiguration.class );
    CompressionCodecFactory codecs = new CompressionCodecFactory() {
      @Override
      public BytesInputCompressor getCompressor( org.apache.parquet.hadoop.metadata.CompressionCodecName c ) {
        return null;
      }

      @Override
      public BytesInputDecompressor getDecompressor( org.apache.parquet.hadoop.metadata.CompressionCodecName c ) {
        return null;
      }

      @Override
      public void release() {
      }
    };
    assertSame( codecs, HelixReadOptions.of( codecs ).getCodecFactory() );
  }
}
