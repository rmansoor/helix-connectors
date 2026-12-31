package com.crosswalkdata.helix.connectors.mongodb;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.bson.BsonArray;
import org.bson.BsonDocument;
import org.bson.BsonString;
import org.bson.BsonType;
import org.bson.BsonValue;
import org.pentaho.helix.connector.spi.Column;
import org.pentaho.helix.connector.spi.PortableType;

/**
 * The columns of a collection. Nested documents become one column per field, named by its dotted path
 * ({@code address.city}); arrays, documents nested deeper than {@link #MAX_DEPTH}, and fields that are sometimes a
 * document and sometimes not, are one JSON column. The columns come from the collection's {@code $jsonSchema}
 * validator when it has one, otherwise from a sample of its documents, in the order fields first appear.
 */
final class Shape {

  /** Nested documents are flattened this many levels down; deeper ones are JSON. */
  static final int MAX_DEPTH = 5;

  /** What a column holds in MongoDB, which decides how its values are read, written and compared. */
  enum Kind {
    INT32( PortableType.INTEGER ), INT64( PortableType.INTEGER ), DOUBLE( PortableType.DOUBLE ),
    DECIMAL( PortableType.DECIMAL ), STRING( PortableType.STRING ), OBJECT_ID( PortableType.STRING ),
    UUID( PortableType.STRING ), BOOLEAN( PortableType.BOOLEAN ), DATE( PortableType.TIMESTAMP_TZ ),
    BINARY( PortableType.BINARY ), JSON( PortableType.JSON ),
    /** Values of different kinds: read as text, never pushed down. */
    MIXED( PortableType.STRING );

    final PortableType type;

    Kind( PortableType type ) {
      this.type = type;
    }

    boolean numeric() {
      return this == INT32 || this == INT64 || this == DOUBLE || this == DECIMAL;
    }

    /** The kind that holds values of both. */
    Kind and( Kind other ) {
      if ( other == null || other == this ) {
        return this;
      }
      if ( numeric() && other.numeric() ) {
        if ( this == DECIMAL || other == DECIMAL ) {
          return DECIMAL;
        }
        if ( this == DOUBLE || other == DOUBLE ) {
          return DOUBLE;
        }
        return INT64;
      }
      if ( this == JSON || other == JSON ) {
        return JSON;
      }
      return MIXED;
    }
  }

  /** One column: its dotted path, which is also its name, and what it holds. */
  record Field( String path, Kind kind ) {
    Column column() {
      return new Column( path, kind.type, 0, 0, true );
    }
  }

  /** A path seen as a document: its children are columns, or it becomes one JSON column. */
  private static final Kind OBJECT = null;

  private final Map<String, Kind> paths = new LinkedHashMap<>();
  /** Paths seen as a document and also as something else. */
  private final List<String> conflicts = new ArrayList<>();
  /** Paths seen as a document. */
  private final List<String> objects = new ArrayList<>();
  /** Paths seen only as null so far. */
  private final List<String> unknown = new ArrayList<>();

  // ---- from documents

  /** The columns of these sampled documents. */
  static List<Field> of( Iterable<BsonDocument> documents ) {
    Shape s = new Shape();
    for ( BsonDocument d : documents ) {
      s.walk( d, "", 1 );
    }
    return s.fields();
  }

  private void walk( BsonDocument doc, String prefix, int depth ) {
    for ( Map.Entry<String, BsonValue> e : doc.entrySet() ) {
      String key = e.getKey();
      if ( !usable( key ) ) {
        continue;
      }
      String path = prefix + key;
      BsonValue v = e.getValue();
      BsonType t = v.getBsonType();
      if ( t == BsonType.NULL || t == BsonType.UNDEFINED ) {
        if ( !paths.containsKey( path ) && !objects.contains( path ) ) {
          paths.put( path, Kind.MIXED );
          unknown.add( path );
        }
      } else if ( t == BsonType.DOCUMENT && depth < MAX_DEPTH ) {
        object( path );
        walk( v.asDocument(), path + ".", depth + 1 );
      } else {
        see( path, kind( v ) );
      }
    }
  }

  /** A field name that can be a column: not empty, no dot (it would read as a path), not an operator. */
  static boolean usable( String key ) {
    return !key.isEmpty() && key.indexOf( '.' ) < 0 && key.charAt( 0 ) != '$';
  }

  private void object( String path ) {
    if ( !objects.contains( path ) ) {
      objects.add( path );
    }
    if ( unknown.remove( path ) ) {
      // seen as null first: a document now, in the same place
      paths.put( path, OBJECT );
      return;
    }
    if ( paths.containsKey( path ) ) {
      if ( paths.get( path ) != OBJECT && !conflicts.contains( path ) ) {
        conflicts.add( path );
      }
    } else {
      paths.put( path, OBJECT );
    }
  }

  private void see( String path, Kind kind ) {
    if ( unknown.remove( path ) ) {
      paths.put( path, kind );
      return;
    }
    if ( paths.containsKey( path ) && paths.get( path ) == OBJECT ) {
      if ( !conflicts.contains( path ) ) {
        conflicts.add( path );
      }
      return;
    }
    Kind before = paths.get( path );
    paths.put( path, before == null ? kind : before.and( kind ) );
  }

  private List<Field> fields() {
    // a path that was a document and something else is one JSON column; its children go
    for ( String c : conflicts ) {
      paths.put( c, Kind.JSON );
      paths.keySet().removeIf( p -> p.startsWith( c + "." ) );
    }
    List<Field> out = new ArrayList<>();
    for ( Iterator<Map.Entry<String, Kind>> it = paths.entrySet().iterator(); it.hasNext(); ) {
      Map.Entry<String, Kind> e = it.next();
      if ( e.getValue() == OBJECT ) {
        String p = e.getKey();
        // a document with no usable field is a JSON column, so it isn't lost
        if ( paths.keySet().stream().noneMatch( k -> k.startsWith( p + "." ) ) ) {
          out.add( new Field( p, Kind.JSON ) );
        }
        continue;
      }
      out.add( new Field( e.getKey(), unknown.contains( e.getKey() ) ? Kind.STRING : e.getValue() ) );
    }
    return out;
  }

  static Kind kind( BsonValue v ) {
    return switch ( v.getBsonType() ) {
      case INT32 -> Kind.INT32;
      case INT64 -> Kind.INT64;
      case DOUBLE -> Kind.DOUBLE;
      case DECIMAL128 -> Kind.DECIMAL;
      case STRING, SYMBOL -> Kind.STRING;
      case OBJECT_ID -> Kind.OBJECT_ID;
      case BOOLEAN -> Kind.BOOLEAN;
      case DATE_TIME -> Kind.DATE;
      case BINARY -> {
        byte sub = v.asBinary().getType();
        yield ( sub == 3 || sub == 4 ) && v.asBinary().getData().length == 16 ? Kind.UUID : Kind.BINARY;
      }
      case ARRAY, DOCUMENT -> Kind.JSON;
      default -> Kind.MIXED;
    };
  }

  // ---- from a $jsonSchema validator

  /**
   * The columns a {@code $jsonSchema} declares, or {@code null} when it declares no properties. A schema that leaves
   * {@code _id} out gets an {@code _id} column first, of {@code idKind}.
   */
  static List<Field> of( BsonDocument jsonSchema, Kind idKind ) {
    if ( jsonSchema == null || !jsonSchema.isDocument( "properties" ) ) {
      return null;
    }
    Shape s = new Shape();
    BsonDocument props = jsonSchema.getDocument( "properties" );
    if ( !props.containsKey( "_id" ) ) {
      s.paths.put( "_id", idKind );
    }
    s.declare( props, "", 1 );
    return s.fields();
  }

  private void declare( BsonDocument properties, String prefix, int depth ) {
    for ( Map.Entry<String, BsonValue> e : properties.entrySet() ) {
      if ( !usable( e.getKey() ) || !e.getValue().isDocument() ) {
        continue;
      }
      String path = prefix + e.getKey();
      BsonDocument p = e.getValue().asDocument();
      List<String> types = types( p );
      if ( types.size() == 1 && types.get( 0 ).equals( "object" ) && p.isDocument( "properties" )
        && depth < MAX_DEPTH ) {
        object( path );
        declare( p.getDocument( "properties" ), path + ".", depth + 1 );
        continue;
      }
      Kind k = null;
      for ( String t : types ) {
        Kind one = declared( t );
        k = k == null ? one : k.and( one );
      }
      see( path, k == null ? Kind.MIXED : k );
    }
  }

  /** The bsonType (or JSON type) names a property allows, "null" left out. */
  private static List<String> types( BsonDocument p ) {
    BsonValue t = p.containsKey( "bsonType" ) ? p.get( "bsonType" ) : p.get( "type" );
    List<String> out = new ArrayList<>();
    if ( t instanceof BsonString s ) {
      out.add( s.getValue() );
    } else if ( t instanceof BsonArray a ) {
      for ( BsonValue v : a ) {
        if ( v.isString() ) {
          out.add( v.asString().getValue() );
        }
      }
    }
    out.remove( "null" );
    return out;
  }

  private static Kind declared( String bsonType ) {
    return switch ( bsonType ) {
      case "int" -> Kind.INT32;
      case "long" -> Kind.INT64;
      case "double", "number" -> Kind.DOUBLE;
      case "decimal" -> Kind.DECIMAL;
      case "string" -> Kind.STRING;
      case "objectId" -> Kind.OBJECT_ID;
      case "bool", "boolean" -> Kind.BOOLEAN;
      case "date" -> Kind.DATE;
      case "binData" -> Kind.BINARY;
      case "object", "array" -> Kind.JSON;
      default -> Kind.MIXED;
    };
  }
}
