package com.crosswalkdata.helix.connectors.files;

import io.airlift.compress.snappy.SnappyCompressor;
import io.airlift.compress.snappy.SnappyDecompressor;
import io.airlift.compress.zstd.ZstdInputStream;
import io.airlift.compress.zstd.ZstdOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.ByteBuffer;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;
import org.apache.avro.Conversions;
import org.apache.avro.LogicalType;
import org.apache.avro.LogicalTypes;
import org.apache.avro.Schema;
import org.apache.avro.file.Codec;
import org.apache.avro.file.CodecFactory;
import org.apache.avro.file.DataFileStream;
import org.apache.avro.file.DataFileWriter;
import org.apache.avro.generic.GenericData;
import org.apache.avro.generic.GenericDatumReader;
import org.apache.avro.generic.GenericDatumWriter;
import org.apache.avro.generic.GenericRecord;
import org.apache.avro.util.Utf8;
import org.pentaho.helix.connector.spi.Column;
import org.pentaho.helix.connector.spi.ConnectorException;
import org.pentaho.helix.connector.spi.ConnectorException.Reason;
import org.pentaho.helix.connector.spi.PortableType;
import org.pentaho.helix.connector.spi.RowStream;
import org.pentaho.helix.connector.spi.Rows;

/**
 * Avro container files (the reviewer's decisions of 2026-12-26): null and deflate, and snappy and zstandard on
 * aircompressor (pure Java, no JNI), each block checked against the read's {@link Budget} as it uncompresses. xz and
 * bzip2 are refused. Records' fields are the columns; nested records, arrays and maps are JSON text.
 */
final class AvroFormat {

  /** The budget of the read on this thread, for the codecs Avro makes per file. */
  static final ThreadLocal<Budget> BUDGET = new ThreadLocal<>();

  static {
    CodecFactory.addCodec( "snappy", factory( SnappyCodec::new ) );
    CodecFactory.addCodec( "zstandard", factory( ZstdCodec::new ) );
    CodecFactory.addCodec( "deflate", factory( DeflateCodec::new ) );
    CodecFactory.addCodec( "xz", factory( () -> refused( "xz" ) ) );
    CodecFactory.addCodec( "bzip2", factory( () -> refused( "bzip2" ) ) );
  }

  /** Loads the class, so the codecs are registered before the first file. */
  static void init() {
  }

  private AvroFormat() {
  }

  private static Codec refused( String name ) {
    throw new ConnectorException( Reason.UNSUPPORTED, "Files: Avro compression " + name + " isn't read or written; use "
      + "snappy, zstandard, deflate or none" );
  }

  private static CodecFactory factory( java.util.function.Supplier<Codec> make ) {
    return new CodecFactory() {
      @Override
      protected Codec createInstance() {
        return make.get();
      }
    };
  }

  // ---- codecs

  private abstract static class Capped extends Codec {
    @Override
    public boolean equals( Object o ) {
      return o != null && o.getClass() == getClass();
    }

    @Override
    public int hashCode() {
      return getName().hashCode();
    }

    static byte[] bytes( ByteBuffer b ) {
      byte[] out = new byte[ b.remaining() ];
      b.duplicate().get( out );
      return out;
    }

    /** Reads {@code in} to its end, checking the budget on the way. */
    static ByteBuffer capped( InputStream in ) throws IOException {
      Budget budget = BUDGET.get();
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      byte[] buf = new byte[ 65536 ];
      for ( int n; ( n = in.read( buf ) ) > 0; ) {
        if ( budget != null ) {
          budget.checkPage( out.size() + (long) n );
        }
        out.write( buf, 0, n );
      }
      if ( budget != null && out.size() > 0 ) {
        // the block as a whole was counted step by step against the page limit; count it once against the file limit
        budget.fileOnly( out.size() );
      }
      return ByteBuffer.wrap( out.toByteArray() );
    }
  }

  static final class SnappyCodec extends Capped {
    @Override
    public String getName() {
      return "snappy";
    }

    @Override
    public ByteBuffer compress( ByteBuffer in ) {
      byte[] b = bytes( in );
      SnappyCompressor z = new SnappyCompressor();
      byte[] out = new byte[ z.maxCompressedLength( b.length ) + 4 ];
      int n = z.compress( b, 0, b.length, out, 0, out.length - 4 );
      CRC32 crc = new CRC32();
      crc.update( b );
      ByteBuffer r = ByteBuffer.wrap( out, 0, n + 4 );
      r.putInt( n, (int) crc.getValue() );
      return r;
    }

    @Override
    public ByteBuffer decompress( ByteBuffer in ) throws IOException {
      byte[] b = bytes( in );
      if ( b.length < 4 ) {
        throw new IOException( "an Avro snappy block is too short" );
      }
      int size = SnappyDecompressor.getUncompressedLength( b, 0 );
      Budget budget = BUDGET.get();
      if ( budget != null ) {
        budget.decompress( size );
      }
      byte[] out = new byte[ size ];
      int n = new SnappyDecompressor().decompress( b, 0, b.length - 4, out, 0, size );
      CRC32 crc = new CRC32();
      crc.update( out, 0, n );
      if ( n != size || (int) crc.getValue() != ByteBuffer.wrap( b, b.length - 4, 4 ).getInt() ) {
        throw new IOException( "an Avro snappy block fails its checksum" );
      }
      return ByteBuffer.wrap( out );
    }
  }

  static final class ZstdCodec extends Capped {
    @Override
    public String getName() {
      return "zstandard";
    }

    @Override
    public ByteBuffer compress( ByteBuffer in ) throws IOException {
      ByteArrayOutputStream o = new ByteArrayOutputStream();
      try ( OutputStream z = new ZstdOutputStream( o ) ) {
        z.write( bytes( in ) );
      }
      return ByteBuffer.wrap( o.toByteArray() );
    }

    @Override
    public ByteBuffer decompress( ByteBuffer in ) throws IOException {
      try ( InputStream z = new ZstdInputStream( new ByteArrayInputStream( bytes( in ) ) ) ) {
        return capped( z );
      }
    }
  }

  static final class DeflateCodec extends Capped {
    @Override
    public String getName() {
      return "deflate";
    }

    @Override
    public ByteBuffer compress( ByteBuffer in ) throws IOException {
      ByteArrayOutputStream o = new ByteArrayOutputStream();
      Deflater d = new Deflater( Deflater.DEFAULT_COMPRESSION, true );
      try ( OutputStream z = new DeflaterOutputStream( o, d ) ) {
        z.write( bytes( in ) );
      } finally {
        d.end();
      }
      return ByteBuffer.wrap( o.toByteArray() );
    }

    @Override
    public ByteBuffer decompress( ByteBuffer in ) throws IOException {
      Inflater i = new Inflater( true );
      try ( InputStream z = new InflaterInputStream( new ByteArrayInputStream( bytes( in ) ), i ) ) {
        return capped( z );
      } finally {
        i.end();
      }
    }
  }

  // ---- schema and values

  static List<Column> columns( Schema s, String file ) {
    if ( s.getType() != Schema.Type.RECORD ) {
      throw new ConnectorException( Reason.DATA, "Files: " + file + " holds Avro " + s.getType() + " values, not records" );
    }
    List<Column> out = new ArrayList<>();
    for ( Schema.Field f : s.getFields() ) {
      Schema t = nonNull( f.schema() );
      LogicalType l = t.getLogicalType();
      int precision = 0;
      int scale = 0;
      PortableType p;
      if ( l instanceof LogicalTypes.Decimal d ) {
        p = PortableType.DECIMAL;
        precision = Math.min( d.getPrecision(), 38 );
        scale = Math.min( d.getScale(), precision );
      } else if ( l instanceof LogicalTypes.Date ) {
        p = PortableType.DATE;
      } else if ( l instanceof LogicalTypes.TimestampMillis || l instanceof LogicalTypes.TimestampMicros
        || l instanceof LogicalTypes.TimestampNanos ) {
        p = PortableType.TIMESTAMP_TZ;
      } else if ( l instanceof LogicalTypes.LocalTimestampMillis || l instanceof LogicalTypes.LocalTimestampMicros
        || l instanceof LogicalTypes.LocalTimestampNanos ) {
        p = PortableType.TIMESTAMP;
      } else {
        p = switch ( t.getType() ) {
          case BOOLEAN -> PortableType.BOOLEAN;
          case INT, LONG -> PortableType.INTEGER;
          case FLOAT, DOUBLE -> PortableType.DOUBLE;
          case BYTES, FIXED -> PortableType.BINARY;
          case STRING, ENUM -> PortableType.STRING;
          default -> PortableType.JSON;
        };
      }
      out.add( new Column( f.name(), p, precision, scale, true ) );
    }
    return out;
  }

  private static Schema nonNull( Schema s ) {
    if ( s.getType() == Schema.Type.UNION ) {
      List<Schema> not = s.getTypes().stream().filter( x -> x.getType() != Schema.Type.NULL ).toList();
      return not.size() == 1 ? not.get( 0 ) : Schema.create( Schema.Type.STRING );
    }
    return s;
  }

  /** Rows of an Avro container file, as {@code columns} (matched by name; a missing field is null). */
  static final class Reader implements AutoCloseable {
    private final DataFileStream<GenericRecord> in;
    private final List<Column> columns;
    private final String file;
    private final Budget budget;
    private final List<Schema.Field> fields = new ArrayList<>();

    Reader( InputStream stream, List<Column> columns, String file, Budget budget ) throws IOException {
      init();
      this.columns = columns;
      this.file = file;
      this.budget = budget;
      BUDGET.set( budget );
      try {
        this.in = new DataFileStream<>( stream, new GenericDatumReader<>() );
      } catch ( ConnectorException e ) {
        throw e;
      } catch ( IOException | RuntimeException e ) {
        throw new ConnectorException( Reason.DATA, "Files: " + file + " isn't an Avro container file this connector "
          + "reads (" + e.getClass().getSimpleName() + ")" );
      } finally {
        BUDGET.remove();
      }
      for ( Column c : columns ) {
        fields.add( in.getSchema().getField( c.name() ) );
      }
    }

    Schema schema() {
      return in.getSchema();
    }

    Object[] next() {
      BUDGET.set( budget );
      try {
        if ( !in.hasNext() ) {
          return null;
        }
        GenericRecord r = in.next();
        Object[] out = new Object[ columns.size() ];
        for ( int i = 0; i < out.length; i++ ) {
          Schema.Field f = fields.get( i );
          out[ i ] = f == null ? null : value( r.get( f.pos() ), nonNull( f.schema() ), columns.get( i ), file );
        }
        return out;
      } catch ( ConnectorException e ) {
        throw e;
      } catch ( RuntimeException e ) {
        Throwable c = e.getCause() instanceof ConnectorException ce ? ce : null;
        if ( c != null ) {
          throw (ConnectorException) c;
        }
        throw new ConnectorException( Reason.DATA, "Files: " + file + " has an Avro block this connector can't read ("
          + e.getClass().getSimpleName() + ")" );
      } finally {
        BUDGET.remove();
      }
    }

    @Override
    public void close() throws IOException {
      in.close();
    }
  }

  static Object value( Object v, Schema s, Column c, String file ) {
    if ( v == null ) {
      return null;
    }
    try {
      LogicalType l = s.getLogicalType();
      return switch ( c.type() ) {
        case STRING, JSON -> v instanceof Utf8 || v instanceof CharSequence || v instanceof GenericData.EnumSymbol
          ? v.toString() : GenericData.get().toString( v );
        case INTEGER -> ( (Number) v ).longValue();
        case DOUBLE -> ( (Number) v ).doubleValue();
        case BOOLEAN -> (Boolean) v;
        case BINARY -> v instanceof ByteBuffer b ? Capped.bytes( b ) : ( (GenericData.Fixed) v ).bytes().clone();
        case DATE -> LocalDate.ofEpochDay( ( (Number) v ).longValue() );
        case DECIMAL -> {
          LogicalTypes.Decimal d = (LogicalTypes.Decimal) l;
          yield v instanceof ByteBuffer b ? new Conversions.DecimalConversion().fromBytes( b.duplicate(), s, d )
            : new Conversions.DecimalConversion().fromFixed( (GenericData.Fixed) v, s, d );
        }
        case TIMESTAMP -> LocalDateTime.ofInstant( instant( ( (Number) v ).longValue(), l ), ZoneOffset.UTC );
        case TIMESTAMP_TZ -> OffsetDateTime.ofInstant( instant( ( (Number) v ).longValue(), l ), ZoneOffset.UTC );
      };
    } catch ( RuntimeException e ) {
      throw Values.wrong( c, file );
    }
  }

  private static Instant instant( long v, LogicalType l ) {
    String n = l == null ? "" : l.getName();
    if ( n.endsWith( "millis" ) ) {
      return Instant.ofEpochMilli( v );
    }
    if ( n.endsWith( "nanos" ) ) {
      return Instant.ofEpochSecond( Math.floorDiv( v, 1_000_000_000L ), Math.floorMod( v, 1_000_000_000L ) );
    }
    return Instant.ofEpochSecond( Math.floorDiv( v, 1_000_000L ), Math.floorMod( v, 1_000_000L ) * 1000 );
  }

  // ---- writing

  private static final java.util.regex.Pattern NAME = java.util.regex.Pattern.compile( "[A-Za-z_][A-Za-z0-9_]{0,127}" );

  static Schema schema( List<Column> columns ) {
    List<Schema.Field> fields = new ArrayList<>();
    for ( Column c : columns ) {
      if ( !NAME.matcher( c.name() ).matches() ) {
        throw new ConnectorException( Reason.CONFIG, "Files: Avro names are letters, digits and _, so the column "
          + c.name() + " can't be written to Avro" );
      }
      Schema t = switch ( c.type() ) {
        case STRING, JSON -> Schema.create( Schema.Type.STRING );
        case INTEGER -> Schema.create( Schema.Type.LONG );
        case DOUBLE -> Schema.create( Schema.Type.DOUBLE );
        case BOOLEAN -> Schema.create( Schema.Type.BOOLEAN );
        case BINARY -> Schema.create( Schema.Type.BYTES );
        case DATE -> LogicalTypes.date().addToSchema( Schema.create( Schema.Type.INT ) );
        case TIMESTAMP -> LogicalTypes.localTimestampMicros().addToSchema( Schema.create( Schema.Type.LONG ) );
        case TIMESTAMP_TZ -> LogicalTypes.timestampMicros().addToSchema( Schema.create( Schema.Type.LONG ) );
        case DECIMAL -> LogicalTypes.decimal( precision( c ), scale( c ) ).addToSchema( Schema.create( Schema.Type.BYTES ) );
      };
      fields.add( new Schema.Field( c.name(), Schema.createUnion( Schema.create( Schema.Type.NULL ), t ), null,
        Schema.Field.NULL_DEFAULT_VALUE ) );
    }
    return Schema.createRecord( "row", null, "helix.files", false, fields );
  }

  static int precision( Column c ) {
    return c.precision() > 0 ? c.precision() : 38;
  }

  static int scale( Column c ) {
    return c.precision() > 0 ? c.scale() : 9;
  }

  static BigDecimal scaled( BigDecimal v, Column c ) {
    try {
      BigDecimal s = v.setScale( scale( c ), RoundingMode.UNNECESSARY );
      if ( s.precision() > precision( c ) ) {
        throw new ArithmeticException();
      }
      return s;
    } catch ( ArithmeticException e ) {
      throw new ConnectorException( Reason.DATA, "Files: a value of " + c.name() + " doesn't fit DECIMAL("
        + precision( c ) + "," + scale( c ) + ") without rounding" );
    }
  }

  static long write( OutputStream out, List<Column> columns, RowStream rows, String compression ) throws IOException {
    init();
    Schema s = schema( columns );
    long n = 0;
    try ( DataFileWriter<GenericRecord> w = new DataFileWriter<>( new GenericDatumWriter<>( s ) ) ) {
      String codec = compression == null ? "snappy" : compression.toLowerCase( Locale.ROOT );
      w.setCodec( codec.equals( "none" ) ? CodecFactory.nullCodec() : CodecFactory.fromString( codec ) );
      w.create( s, out );
      for ( Object[] row; ( row = rows.next() ) != null; ) {
        Rows.check( rows.schema(), row );
        GenericData.Record r = new GenericData.Record( s );
        for ( int i = 0; i < columns.size(); i++ ) {
          Column c = columns.get( i );
          Object v = row[ i ];
          r.put( i, v == null ? null : switch ( c.type() ) {
            case BINARY -> ByteBuffer.wrap( (byte[]) v );
            case DATE -> (int) ( (LocalDate) v ).toEpochDay();
            case TIMESTAMP -> micros( ( (LocalDateTime) v ).toInstant( ZoneOffset.UTC ) );
            case TIMESTAMP_TZ -> micros( ( (OffsetDateTime) v ).toInstant() );
            case DECIMAL -> new Conversions.DecimalConversion().toBytes( scaled( (BigDecimal) v, c ),
              nonNull( s.getField( c.name() ).schema() ), LogicalTypes.decimal( precision( c ), scale( c ) ) );
            default -> v;
          } );
        }
        w.append( r );
        n++;
      }
    }
    return n;
  }

  static long micros( Instant i ) {
    return Math.addExact( Math.multiplyExact( i.getEpochSecond(), 1_000_000L ), i.getNano() / 1000 );
  }
}
