package com.crosswalkdata.helix.connectors.mongodb;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import org.bson.BsonBinary;
import org.bson.BsonBinarySubType;
import org.bson.BsonBoolean;
import org.bson.BsonDateTime;
import org.bson.BsonDecimal128;
import org.bson.BsonDocument;
import org.bson.BsonDouble;
import org.bson.BsonInt32;
import org.bson.BsonInt64;
import org.bson.BsonObjectId;
import org.bson.BsonString;
import org.bson.BsonType;
import org.bson.BsonValue;
import org.bson.UuidRepresentation;
import org.bson.json.JsonMode;
import org.bson.json.JsonParseException;
import org.bson.json.JsonWriterSettings;
import org.bson.types.Decimal128;
import org.bson.types.ObjectId;
import org.pentaho.helix.connector.spi.ConnectorException;
import org.pentaho.helix.connector.spi.ConnectorException.Reason;
import com.crosswalkdata.helix.connectors.mongodb.Shape.Field;
import com.crosswalkdata.helix.connectors.mongodb.Shape.Kind;

/** BSON values to portable ones and back. */
final class Values {

  private static final JsonWriterSettings JSON = JsonWriterSettings.builder().outputMode( JsonMode.RELAXED ).build();

  private Values() {
  }

  // ---- reading

  /** A field's value as its column's portable type; {@code null} for a missing or null field. */
  static Object read( BsonValue v, Field f ) {
    if ( v == null || v.isNull() || v.getBsonType() == BsonType.UNDEFINED ) {
      return null;
    }
    return switch ( f.kind() ) {
      case INT32, INT64 -> integer( v, f );
      case DOUBLE -> {
        if ( !v.isNumber() && !v.isDecimal128() ) {
          throw mismatch( v, f );
        }
        yield v.isDecimal128() ? v.asDecimal128().getValue().bigDecimalValue().doubleValue()
          : v.asNumber().doubleValue();
      }
      case DECIMAL -> decimal( v, f );
      case BOOLEAN -> {
        if ( !v.isBoolean() ) {
          throw mismatch( v, f );
        }
        yield v.asBoolean().getValue();
      }
      case DATE -> {
        if ( v.isDateTime() ) {
          yield Instant.ofEpochMilli( v.asDateTime().getValue() ).atOffset( ZoneOffset.UTC );
        }
        if ( v.isTimestamp() ) {
          yield Instant.ofEpochSecond( v.asTimestamp().getTime() ).atOffset( ZoneOffset.UTC );
        }
        throw mismatch( v, f );
      }
      case BINARY -> {
        if ( !v.isBinary() ) {
          throw mismatch( v, f );
        }
        yield v.asBinary().getData();
      }
      case JSON -> json( v );
      default -> text( v );
    };
  }

  private static Long integer( BsonValue v, Field f ) {
    if ( v.isInt32() || v.isInt64() ) {
      return v.asNumber().longValue();
    }
    try {
      BigDecimal d = v.isDouble() ? BigDecimal.valueOf( v.asDouble().getValue() )
        : v.isDecimal128() ? v.asDecimal128().getValue().bigDecimalValue() : null;
      if ( d != null ) {
        return d.longValueExact();
      }
    } catch ( ArithmeticException | NumberFormatException e ) {
      // not a whole number
    }
    throw mismatch( v, f );
  }

  private static BigDecimal decimal( BsonValue v, Field f ) {
    try {
      if ( v.isDecimal128() ) {
        return v.asDecimal128().getValue().bigDecimalValue();
      }
      if ( v.isInt32() || v.isInt64() ) {
        return BigDecimal.valueOf( v.asNumber().longValue() );
      }
      if ( v.isDouble() ) {
        return BigDecimal.valueOf( v.asDouble().getValue() );
      }
    } catch ( ArithmeticException | NumberFormatException e ) {
      // NaN or infinity
    }
    throw mismatch( v, f );
  }

  /** Any value as text: strings as they are, ObjectIds as hex, UUIDs in their usual form, the rest as JSON. */
  static String text( BsonValue v ) {
    return switch ( v.getBsonType() ) {
      case STRING -> v.asString().getValue();
      case SYMBOL -> v.asSymbol().getSymbol();
      case OBJECT_ID -> v.asObjectId().getValue().toHexString();
      case BINARY -> {
        BsonBinary b = v.asBinary();
        if ( b.getType() == BsonBinarySubType.UUID_STANDARD.getValue() && b.getData().length == 16 ) {
          yield b.asUuid().toString();
        }
        if ( b.getType() == BsonBinarySubType.UUID_LEGACY.getValue() && b.getData().length == 16 ) {
          yield b.asUuid( UuidRepresentation.JAVA_LEGACY ).toString();
        }
        yield json( v );
      }
      case INT32, INT64, DOUBLE, DECIMAL128, BOOLEAN -> json( v );
      case DATE_TIME -> Instant.ofEpochMilli( v.asDateTime().getValue() ).toString();
      default -> json( v );
    };
  }

  /** A value as relaxed Extended JSON. */
  static String json( BsonValue v ) {
    String doc = new BsonDocument( "v", v ).toJson( JSON );
    // {"v": <value>}
    return doc.substring( doc.indexOf( ':' ) + 1, doc.length() - 1 ).trim();
  }

  private static ConnectorException mismatch( BsonValue v, Field f ) {
    return new ConnectorException( Reason.DATA, "A document holds a " + v.getBsonType().name().toLowerCase()
      + " in " + f.path() + ", which the sampled documents (or the collection's $jsonSchema) give as "
      + f.kind().type.json() + ". Raise \"Documents sampled for columns\", or add a $jsonSchema validator" );
  }

  // ---- writing and filters

  /**
   * A portable value as BSON for a field of {@code kind} ({@code null} when the collection gives no column for it:
   * the value's own type decides).
   */
  static BsonValue write( Object o, Kind kind, String path ) {
    if ( o == null ) {
      return null;
    }
    try {
      if ( o instanceof Long n ) {
        return number( BigDecimal.valueOf( n ), kind, true );
      }
      if ( o instanceof Integer n ) {
        return number( BigDecimal.valueOf( n ), kind, true );
      }
      if ( o instanceof Double d ) {
        if ( kind == Kind.DECIMAL && Double.isFinite( d ) ) {
          return new BsonDecimal128( new Decimal128( BigDecimal.valueOf( d ) ) );
        }
        return new BsonDouble( d );
      }
      if ( o instanceof BigDecimal d ) {
        return number( d, kind, false );
      }
      if ( o instanceof Boolean b ) {
        return BsonBoolean.valueOf( b );
      }
      if ( o instanceof OffsetDateTime t ) {
        return new BsonDateTime( t.toInstant().toEpochMilli() );
      }
      if ( o instanceof LocalDateTime t ) {
        return new BsonDateTime( t.toInstant( ZoneOffset.UTC ).toEpochMilli() );
      }
      if ( o instanceof LocalDate d ) {
        return new BsonDateTime( d.atStartOfDay( ZoneOffset.UTC ).toInstant().toEpochMilli() );
      }
      if ( o instanceof byte[] b ) {
        return new BsonBinary( b );
      }
      if ( o instanceof String s ) {
        return string( s, kind, path );
      }
    } catch ( NumberFormatException | ArithmeticException e ) {
      throw new ConnectorException( Reason.DATA, "The value for " + path + " doesn't fit MongoDB's "
        + ( kind == null ? "types" : kind.name().toLowerCase() ) );
    }
    throw new ConnectorException( Reason.DATA, "A " + o.getClass().getSimpleName() + " can't be written to " + path );
  }

  private static BsonValue number( BigDecimal d, Kind kind, boolean whole ) {
    if ( kind == Kind.DOUBLE ) {
      return new BsonDouble( d.doubleValue() );
    }
    if ( kind == Kind.DECIMAL || !whole && ( kind == null || kind == Kind.MIXED || kind == Kind.STRING ) ) {
      // Decimal128 holds 34 digits; more fail with NumberFormatException
      return new BsonDecimal128( new Decimal128( d ) );
    }
    long n = d.longValueExact();
    if ( kind == Kind.INT32 && n >= Integer.MIN_VALUE && n <= Integer.MAX_VALUE ) {
      return new BsonInt32( (int) n );
    }
    return new BsonInt64( n );
  }

  private static BsonValue string( String s, Kind kind, String path ) {
    if ( kind == Kind.OBJECT_ID && ObjectId.isValid( s ) ) {
      return new BsonObjectId( new ObjectId( s ) );
    }
    if ( kind == Kind.UUID ) {
      try {
        return new BsonBinary( UUID.fromString( s ), UuidRepresentation.STANDARD );
      } catch ( IllegalArgumentException e ) {
        return new BsonString( s );
      }
    }
    if ( kind == Kind.JSON ) {
      try {
        return BsonDocument.parse( "{\"v\": " + s + "}" ).get( "v" );
      } catch ( JsonParseException | IllegalArgumentException e ) {
        throw new ConnectorException( Reason.DATA, "The value for " + path + " isn't JSON" );
      }
    }
    return new BsonString( s );
  }

  /**
   * A filter value as BSON MongoDB compares the way the filter does, or {@code null} when the filter has to run in the
   * connector (for example a text that isn't an ObjectId on an ObjectId column).
   */
  static BsonValue compare( Object o, Kind kind ) {
    return switch ( kind ) {
      case INT32, INT64, DOUBLE, DECIMAL -> o instanceof Long || o instanceof Double || o instanceof BigDecimal
        ? write( o, o instanceof BigDecimal ? Kind.DECIMAL : o instanceof Double ? Kind.DOUBLE : Kind.INT64, "" )
        : null;
      case STRING -> o instanceof String s ? new BsonString( s ) : null;
      case OBJECT_ID -> o instanceof String s && ObjectId.isValid( s ) ? new BsonObjectId( new ObjectId( s ) ) : null;
      case BOOLEAN -> o instanceof Boolean b ? BsonBoolean.valueOf( b ) : null;
      case DATE -> o instanceof OffsetDateTime t ? new BsonDateTime( t.toInstant().toEpochMilli() ) : null;
      case BINARY -> o instanceof byte[] b ? new BsonBinary( b ) : null;
      default -> null;
    };
  }
}
