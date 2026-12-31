package com.crosswalkdata.helix.connectors.files;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.apache.parquet.HelixReadOptions;
import org.apache.parquet.column.page.PageReadStore;
import org.apache.parquet.conf.PlainParquetConfiguration;
import org.apache.parquet.example.data.Group;
import org.apache.parquet.example.data.simple.SimpleGroupFactory;
import org.apache.parquet.example.data.simple.convert.GroupRecordConverter;
import org.apache.parquet.hadoop.ParquetFileReader;
import org.apache.parquet.hadoop.ParquetFileWriter;
import org.apache.parquet.hadoop.ParquetWriter;
import org.apache.parquet.hadoop.example.ExampleParquetWriter;
import org.apache.parquet.hadoop.metadata.CompressionCodecName;
import org.apache.parquet.io.ColumnIOFactory;
import org.apache.parquet.io.LocalInputFile;
import org.apache.parquet.io.LocalOutputFile;
import org.apache.parquet.io.RecordReader;
import org.apache.parquet.io.api.Binary;
import org.apache.parquet.schema.LogicalTypeAnnotation;
import org.apache.parquet.schema.LogicalTypeAnnotation.DecimalLogicalTypeAnnotation;
import org.apache.parquet.schema.LogicalTypeAnnotation.TimeUnit;
import org.apache.parquet.schema.LogicalTypeAnnotation.TimestampLogicalTypeAnnotation;
import org.apache.parquet.schema.MessageType;
import org.apache.parquet.schema.PrimitiveType;
import org.apache.parquet.schema.PrimitiveType.PrimitiveTypeName;
import org.apache.parquet.schema.Type;
import org.apache.parquet.schema.Types;
import org.pentaho.helix.connector.spi.Column;
import org.pentaho.helix.connector.spi.ConnectorException;
import org.pentaho.helix.connector.spi.ConnectorException.Reason;
import org.pentaho.helix.connector.spi.PortableType;
import org.pentaho.helix.connector.spi.RowStream;
import org.pentaho.helix.connector.spi.Rows;

/**
 * Parquet files, read from and written to a local copy (the reader needs random access), with no Hadoop: our codecs
 * ({@link ParquetCodecs}), {@link HelixReadOptions}, {@code LocalInputFile} and {@code LocalOutputFile}. Top-level
 * primitive columns only; a nested or repeated column is refused. Decimals without a precision are written as
 * DECIMAL(38,9); timestamps as microseconds, with a zone as UTC (the offset isn't kept, as Parquet has none).
 */
final class ParquetFormat {

  private ParquetFormat() {
  }

  static List<Column> columns( MessageType schema, String file ) {
    List<Column> out = new ArrayList<>();
    for ( Type t : schema.getFields() ) {
      if ( !t.isPrimitive() || t.isRepetition( Type.Repetition.REPEATED ) ) {
        throw new ConnectorException( Reason.UNSUPPORTED, "Files: the column " + t.getName() + " of " + file + " is "
          + "nested or repeated, which this connector doesn't read" );
      }
      PrimitiveType p = t.asPrimitiveType();
      LogicalTypeAnnotation l = p.getLogicalTypeAnnotation();
      int precision = 0;
      int scale = 0;
      PortableType type;
      if ( l instanceof DecimalLogicalTypeAnnotation d ) {
        type = PortableType.DECIMAL;
        precision = Math.min( d.getPrecision(), 38 );
        scale = Math.min( d.getScale(), precision );
      } else if ( l instanceof LogicalTypeAnnotation.DateLogicalTypeAnnotation ) {
        type = PortableType.DATE;
      } else if ( l instanceof TimestampLogicalTypeAnnotation ts ) {
        type = ts.isAdjustedToUTC() ? PortableType.TIMESTAMP_TZ : PortableType.TIMESTAMP;
      } else if ( l instanceof LogicalTypeAnnotation.JsonLogicalTypeAnnotation ) {
        type = PortableType.JSON;
      } else if ( l instanceof LogicalTypeAnnotation.StringLogicalTypeAnnotation
        || l instanceof LogicalTypeAnnotation.EnumLogicalTypeAnnotation
        || l instanceof LogicalTypeAnnotation.UUIDLogicalTypeAnnotation ) {
        type = PortableType.STRING;
      } else {
        type = switch ( p.getPrimitiveTypeName() ) {
          case BOOLEAN -> PortableType.BOOLEAN;
          case INT32, INT64 -> PortableType.INTEGER;
          case INT96 -> PortableType.TIMESTAMP;
          case FLOAT, DOUBLE -> PortableType.DOUBLE;
          case BINARY, FIXED_LEN_BYTE_ARRAY -> PortableType.BINARY;
        };
      }
      out.add( new Column( t.getName(), type, precision, scale, true ) );
    }
    return out;
  }

  /** Rows of a local Parquet file, as {@code columns} (matched by name; a missing column is null). */
  static final class Reader implements AutoCloseable {
    private final ParquetFileReader in;
    private final MessageType schema;
    private final List<Column> columns;
    private final int[] at;
    private final String file;
    private RecordReader<Group> records;
    private long left;

    Reader( Path local, List<Column> columns, String file, Budget budget ) {
      this.columns = columns;
      this.file = file;
      try {
        this.in = ParquetFileReader.open( new LocalInputFile( local ), HelixReadOptions.of( new ParquetCodecs( budget ) ) );
      } catch ( ConnectorException e ) {
        throw e;
      } catch ( IOException | RuntimeException e ) {
        throw new ConnectorException( Reason.DATA, "Files: " + file + " isn't a Parquet file this connector reads ("
          + e.getClass().getSimpleName() + ")" );
      }
      this.schema = in.getFooter().getFileMetaData().getSchema();
      ParquetFormat.columns( schema, file );
      at = new int[ columns.size() ];
      for ( int i = 0; i < at.length; i++ ) {
        at[ i ] = schema.containsField( columns.get( i ).name() ) ? schema.getFieldIndex( columns.get( i ).name() ) : -1;
      }
    }

    MessageType schema() {
      return schema;
    }

    Object[] next() {
      try {
        while ( left == 0 ) {
          PageReadStore p = in.readNextRowGroup();
          if ( p == null ) {
            return null;
          }
          records = new ColumnIOFactory().getColumnIO( schema ).getRecordReader( p, new GroupRecordConverter( schema ) );
          left = p.getRowCount();
        }
        left--;
        Group g = records.read();
        Object[] out = new Object[ at.length ];
        for ( int i = 0; i < at.length; i++ ) {
          out[ i ] = at[ i ] < 0 || g.getFieldRepetitionCount( at[ i ] ) == 0 ? null
            : value( g, at[ i ], schema.getType( at[ i ] ).asPrimitiveType(), columns.get( i ), file );
        }
        return out;
      } catch ( ConnectorException e ) {
        throw e;
      } catch ( IOException | RuntimeException e ) {
        Throwable c = e;
        while ( c.getCause() != null && !( c instanceof ConnectorException ) ) {
          c = c.getCause();
        }
        if ( c instanceof ConnectorException ce ) {
          throw ce;
        }
        throw new ConnectorException( Reason.DATA, "Files: " + file + " has a Parquet page this connector can't read ("
          + e.getClass().getSimpleName() + ")" );
      }
    }

    @Override
    public void close() throws IOException {
      in.close();
    }
  }

  static Object value( Group g, int i, PrimitiveType p, Column c, String file ) {
    try {
      LogicalTypeAnnotation l = p.getLogicalTypeAnnotation();
      PrimitiveTypeName n = p.getPrimitiveTypeName();
      return switch ( c.type() ) {
        case BOOLEAN -> g.getBoolean( i, 0 );
        case INTEGER -> n == PrimitiveTypeName.INT32 ? (long) g.getInteger( i, 0 ) : g.getLong( i, 0 );
        case DOUBLE -> n == PrimitiveTypeName.FLOAT ? (double) g.getFloat( i, 0 ) : g.getDouble( i, 0 );
        case STRING, JSON -> g.getString( i, 0 );
        case BINARY -> g.getBinary( i, 0 ).getBytes();
        case DATE -> LocalDate.ofEpochDay( g.getInteger( i, 0 ) );
        case DECIMAL -> {
          int scale = ( (DecimalLogicalTypeAnnotation) l ).getScale();
          BigInteger unscaled = switch ( n ) {
            case INT32 -> BigInteger.valueOf( g.getInteger( i, 0 ) );
            case INT64 -> BigInteger.valueOf( g.getLong( i, 0 ) );
            default -> new BigInteger( g.getBinary( i, 0 ).getBytes() );
          };
          yield new BigDecimal( unscaled, scale );
        }
        case TIMESTAMP, TIMESTAMP_TZ -> {
          Instant t = n == PrimitiveTypeName.INT96 ? int96( g.getInt96( i, 0 ) )
            : instant( g.getLong( i, 0 ), ( (TimestampLogicalTypeAnnotation) l ).getUnit() );
          yield c.type() == PortableType.TIMESTAMP ? LocalDateTime.ofInstant( t, ZoneOffset.UTC )
            : OffsetDateTime.ofInstant( t, ZoneOffset.UTC );
        }
      };
    } catch ( RuntimeException e ) {
      throw Values.wrong( c, file );
    }
  }

  static Instant instant( long v, TimeUnit unit ) {
    return switch ( unit ) {
      case MILLIS -> Instant.ofEpochMilli( v );
      case MICROS -> Instant.ofEpochSecond( Math.floorDiv( v, 1_000_000L ), Math.floorMod( v, 1_000_000L ) * 1000 );
      case NANOS -> Instant.ofEpochSecond( Math.floorDiv( v, 1_000_000_000L ), Math.floorMod( v, 1_000_000_000L ) );
    };
  }

  /** A legacy INT96 timestamp (Impala, older Spark): nanoseconds of the day, then the Julian day. */
  static Instant int96( Binary b ) {
    ByteBuffer buf = b.toByteBuffer().order( ByteOrder.LITTLE_ENDIAN );
    long nanos = buf.getLong();
    int julian = buf.getInt();
    return Instant.ofEpochSecond( ( julian - 2_440_588L ) * 86_400L ).plusNanos( nanos );
  }

  // ---- writing

  static MessageType schema( List<Column> columns ) {
    Types.MessageTypeBuilder b = Types.buildMessage();
    for ( Column c : columns ) {
      Type.Repetition o = Type.Repetition.OPTIONAL;
      Type t = switch ( c.type() ) {
        case STRING -> Types.primitive( PrimitiveTypeName.BINARY, o ).as( LogicalTypeAnnotation.stringType() ).named( c.name() );
        case JSON -> Types.primitive( PrimitiveTypeName.BINARY, o ).as( LogicalTypeAnnotation.jsonType() ).named( c.name() );
        case INTEGER -> Types.primitive( PrimitiveTypeName.INT64, o ).named( c.name() );
        case DOUBLE -> Types.primitive( PrimitiveTypeName.DOUBLE, o ).named( c.name() );
        case BOOLEAN -> Types.primitive( PrimitiveTypeName.BOOLEAN, o ).named( c.name() );
        case BINARY -> Types.primitive( PrimitiveTypeName.BINARY, o ).named( c.name() );
        case DATE -> Types.primitive( PrimitiveTypeName.INT32, o ).as( LogicalTypeAnnotation.dateType() ).named( c.name() );
        case TIMESTAMP -> Types.primitive( PrimitiveTypeName.INT64, o )
          .as( LogicalTypeAnnotation.timestampType( false, TimeUnit.MICROS ) ).named( c.name() );
        case TIMESTAMP_TZ -> Types.primitive( PrimitiveTypeName.INT64, o )
          .as( LogicalTypeAnnotation.timestampType( true, TimeUnit.MICROS ) ).named( c.name() );
        case DECIMAL -> Types.primitive( PrimitiveTypeName.FIXED_LEN_BYTE_ARRAY, o ).length( 16 )
          .as( LogicalTypeAnnotation.decimalType( AvroFormat.scale( c ), AvroFormat.precision( c ) ) ).named( c.name() );
      };
      b.addField( t );
    }
    return b.named( "row" );
  }

  static long write( Path local, List<Column> columns, RowStream rows, String compression, Budget budget )
    throws IOException {
    MessageType schema = schema( columns );
    CompressionCodecName codec = compression == null ? CompressionCodecName.SNAPPY
      : compression.equals( "NONE" ) ? CompressionCodecName.UNCOMPRESSED : CompressionCodecName.valueOf( compression );
    long n = 0;
    try ( ParquetWriter<Group> w = ExampleParquetWriter.builder( new LocalOutputFile( local ) )
      .withConf( new PlainParquetConfiguration() ).withType( schema ).withCodecFactory( new ParquetCodecs( budget ) )
      .withCompressionCodec( codec ).withWriteMode( ParquetFileWriter.Mode.OVERWRITE ).build() ) {
      SimpleGroupFactory groups = new SimpleGroupFactory( schema );
      for ( Object[] row; ( row = rows.next() ) != null; ) {
        Rows.check( rows.schema(), row );
        Group g = groups.newGroup();
        for ( int i = 0; i < columns.size(); i++ ) {
          Object v = row[ i ];
          if ( v == null ) {
            continue;
          }
          Column c = columns.get( i );
          switch ( c.type() ) {
            case STRING, JSON -> g.append( c.name(), (String) v );
            case INTEGER -> g.append( c.name(), (Long) v );
            case DOUBLE -> g.append( c.name(), (Double) v );
            case BOOLEAN -> g.append( c.name(), (Boolean) v );
            case BINARY -> g.append( c.name(), Binary.fromConstantByteArray( (byte[]) v ) );
            case DATE -> g.append( c.name(), (int) ( (LocalDate) v ).toEpochDay() );
            case TIMESTAMP -> g.append( c.name(), AvroFormat.micros( ( (LocalDateTime) v ).toInstant( ZoneOffset.UTC ) ) );
            case TIMESTAMP_TZ -> g.append( c.name(), AvroFormat.micros( ( (OffsetDateTime) v ).toInstant() ) );
            case DECIMAL -> g.append( c.name(), Binary.fromConstantByteArray( sixteen( AvroFormat.scaled( (BigDecimal) v,
              c ).unscaledValue() ) ) );
          }
        }
        w.write( g );
        n++;
      }
    }
    return n;
  }

  /** Two's complement in 16 bytes, sign-extended. */
  static byte[] sixteen( BigInteger v ) {
    byte[] b = v.toByteArray();
    if ( b.length > 16 ) {
      throw new ConnectorException( Reason.DATA, "Files: a decimal is too large for DECIMAL(38)" );
    }
    byte[] out = new byte[ 16 ];
    Arrays.fill( out, 0, 16 - b.length, v.signum() < 0 ? (byte) 0xFF : 0 );
    System.arraycopy( b, 0, out, 16 - b.length, b.length );
    return out;
  }
}
