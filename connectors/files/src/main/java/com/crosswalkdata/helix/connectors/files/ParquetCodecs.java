package com.crosswalkdata.helix.connectors.files;

import io.airlift.compress.Compressor;
import io.airlift.compress.Decompressor;
import io.airlift.compress.lz4.Lz4Compressor;
import io.airlift.compress.lz4.Lz4Decompressor;
import io.airlift.compress.snappy.SnappyCompressor;
import io.airlift.compress.snappy.SnappyDecompressor;
import io.airlift.compress.zstd.ZstdCompressor;
import io.airlift.compress.zstd.ZstdDecompressor;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import org.apache.parquet.bytes.BytesInput;
import org.apache.parquet.compression.CompressionCodecFactory;
import org.apache.parquet.hadoop.metadata.CompressionCodecName;
import org.pentaho.helix.connector.spi.ConnectorException;
import org.pentaho.helix.connector.spi.ConnectorException.Reason;

/**
 * Parquet's codecs in pure Java, with no Hadoop and no JNI (the spike of 2026-12-26): UNCOMPRESSED, SNAPPY, ZSTD and
 * LZ4_RAW from aircompressor, GZIP from java.util.zip. Every page's uncompressed size is checked against the read's
 * {@link Budget} before anything is allocated. BROTLI, LZO and LZ4 (Hadoop's framing) are refused.
 */
final class ParquetCodecs implements CompressionCodecFactory {

  private final Budget budget;

  ParquetCodecs( Budget budget ) {
    this.budget = budget;
  }

  @Override
  public BytesInputCompressor getCompressor( CompressionCodecName codec ) {
    supported( codec );
    return new BytesInputCompressor() {
      @Override
      public BytesInput compress( BytesInput in ) throws IOException {
        byte[] b = in.toByteArray();
        return BytesInput.from( switch ( codec ) {
          case UNCOMPRESSED -> b;
          case GZIP -> {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            try ( GZIPOutputStream g = new GZIPOutputStream( o ) ) {
              g.write( b );
            }
            yield o.toByteArray();
          }
          case SNAPPY -> air( new SnappyCompressor(), b );
          case ZSTD -> air( new ZstdCompressor(), b );
          default -> air( new Lz4Compressor(), b );
        } );
      }

      @Override
      public CompressionCodecName getCodecName() {
        return codec;
      }

      @Override
      public void release() {
      }
    };
  }

  @Override
  public BytesInputDecompressor getDecompressor( CompressionCodecName codec ) {
    supported( codec );
    return new BytesInputDecompressor() {
      @Override
      public BytesInput decompress( BytesInput in, int size ) throws IOException {
        budget.decompress( size );
        return BytesInput.from( uncompress( codec, in.toByteArray(), size ) );
      }

      @Override
      public void decompress( ByteBuffer in, int inSize, ByteBuffer out, int outSize ) throws IOException {
        budget.decompress( outSize );
        byte[] b = new byte[ inSize ];
        in.get( b );
        out.put( uncompress( codec, b, outSize ) );
      }

      @Override
      public void release() {
      }
    };
  }

  @Override
  public void release() {
  }

  static void supported( CompressionCodecName codec ) {
    switch ( codec ) {
      case UNCOMPRESSED, GZIP, SNAPPY, ZSTD, LZ4_RAW -> {
      }
      default -> throw new ConnectorException( Reason.UNSUPPORTED, "Files: Parquet compression " + codec + " isn't "
        + "read or written; use SNAPPY, ZSTD, GZIP, LZ4_RAW or none" );
    }
  }

  static byte[] air( Compressor z, byte[] b ) {
    byte[] out = new byte[ z.maxCompressedLength( b.length ) ];
    return Arrays.copyOf( out, z.compress( b, 0, b.length, out, 0, out.length ) );
  }

  static byte[] uncompress( CompressionCodecName codec, byte[] b, int size ) throws IOException {
    return switch ( codec ) {
      case UNCOMPRESSED -> {
        if ( b.length != size ) {
          throw new IOException( "an uncompressed page has the wrong size" );
        }
        yield b;
      }
      case GZIP -> {
        try ( GZIPInputStream g = new GZIPInputStream( new ByteArrayInputStream( b ) ) ) {
          byte[] out = g.readNBytes( size );
          if ( out.length != size || g.read() != -1 ) {
            throw new IOException( "a GZIP page doesn't have the size its header says" );
          }
          yield out;
        }
      }
      case SNAPPY -> air( new SnappyDecompressor(), b, size );
      case ZSTD -> air( new ZstdDecompressor(), b, size );
      default -> air( new Lz4Decompressor(), b, size );
    };
  }

  static byte[] air( Decompressor z, byte[] b, int size ) throws IOException {
    byte[] out = new byte[ size ];
    int n;
    try {
      n = z.decompress( b, 0, b.length, out, 0, size );
    } catch ( RuntimeException e ) {
      throw new IOException( "a page couldn't be uncompressed (" + e.getClass().getSimpleName() + ")" );
    }
    if ( n != size ) {
      throw new IOException( "a page doesn't have the size its header says" );
    }
    return out;
  }
}
