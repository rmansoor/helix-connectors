package com.crosswalkdata.helix.connectors.files;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.pentaho.helix.connector.spi.Column;
import org.pentaho.helix.connector.spi.ConnectorException;
import org.pentaho.helix.connector.spi.ConnectorException.Reason;
import org.pentaho.helix.connector.spi.PortableType;

/**
 * Values as text (CSV) and as JSON (JSON lines), both ways: dates and times are ISO 8601, binary is base64, decimals
 * keep every digit. A value that doesn't fit its column fails the read naming the column and the file, never the value.
 */
final class Values {

  private static final JsonNodeFactory NODES = JsonNodeFactory.withExactBigDecimals( true );

  private Values() {
  }

  static ConnectorException wrong( Column c, String file ) {
    return new ConnectorException( Reason.DATA, "Files: a value of the column " + c.name() + " in " + file + " isn't "
      + c.type().json() );
  }

  /** {@code text} as a value of the column; an empty text is null (CSV has no other way to say it). */
  static Object fromText( String text, Column c, String file ) {
    if ( text == null || text.isEmpty() ) {
      return null;
    }
    try {
      return switch ( c.type() ) {
        case STRING, JSON -> text;
        case INTEGER -> Long.parseLong( text.trim() );
        case DECIMAL -> new BigDecimal( text.trim() );
        case DOUBLE -> Double.parseDouble( text.trim() );
        case BOOLEAN -> {
          String t = text.trim();
          if ( t.equalsIgnoreCase( "true" ) || t.equalsIgnoreCase( "false" ) ) {
            yield Boolean.parseBoolean( t );
          }
          throw wrong( c, file );
        }
        case DATE -> LocalDate.parse( text.trim() );
        case TIMESTAMP -> LocalDateTime.parse( text.trim().replace( ' ', 'T' ) );
        case TIMESTAMP_TZ -> OffsetDateTime.parse( text.trim().replace( ' ', 'T' ) );
        case BINARY -> Base64.getDecoder().decode( text.trim() );
      };
    } catch ( ConnectorException e ) {
      throw e;
    } catch ( RuntimeException e ) {
      throw wrong( c, file );
    }
  }

  static String toText( Object v ) {
    if ( v == null ) {
      return "";
    }
    if ( v instanceof BigDecimal d ) {
      return d.toPlainString();
    }
    if ( v instanceof byte[] b ) {
      return Base64.getEncoder().encodeToString( b );
    }
    return v.toString();
  }

  /** The value of {@code column} in a row object: a dotted name is a nested field (a field with a dot is found too). */
  static JsonNode find( JsonNode row, String column ) {
    if ( row == null || !row.isObject() ) {
      return null;
    }
    JsonNode direct = row.get( column );
    if ( direct != null ) {
      return direct;
    }
    int dot = column.indexOf( '.' );
    while ( dot > 0 ) {
      JsonNode inner = row.get( column.substring( 0, dot ) );
      if ( inner != null && inner.isObject() ) {
        JsonNode v = find( inner, column.substring( dot + 1 ) );
        if ( v != null ) {
          return v;
        }
      }
      dot = column.indexOf( '.', dot + 1 );
    }
    return null;
  }

  static Object fromJson( JsonNode n, Column c, String file, ObjectMapper json ) {
    if ( n == null || n.isNull() || n.isMissingNode() ) {
      return null;
    }
    try {
      return switch ( c.type() ) {
        case STRING -> n.isValueNode() ? n.asText() : json.writeValueAsString( n );
        case JSON -> json.writeValueAsString( n );
        case INTEGER -> n.isIntegralNumber() && n.canConvertToLong() ? n.longValue() : n.isTextual()
          ? Long.parseLong( n.asText().trim() ) : fail( c, file );
        case DECIMAL -> n.isNumber() ? n.decimalValue() : n.isTextual() ? new BigDecimal( n.asText().trim() )
          : fail( c, file );
        case DOUBLE -> n.isNumber() ? n.doubleValue() : n.isTextual() ? Double.parseDouble( n.asText().trim() )
          : fail( c, file );
        case BOOLEAN -> n.isBoolean() ? n.booleanValue() : fromText( n.asText(), c, file );
        case BINARY -> n.isTextual() ? ( n.asText().isEmpty() ? new byte[ 0 ] : fromText( n.asText(), c, file ) )
          : fail( c, file );
        default -> n.isTextual() ? fromText( n.asText(), c, file ) : fail( c, file );
      };
    } catch ( ConnectorException e ) {
      throw e;
    } catch ( Exception e ) {
      throw wrong( c, file );
    }
  }

  private static Object fail( Column c, String file ) {
    throw wrong( c, file );
  }

  static JsonNode toJson( Object v, PortableType type, ObjectMapper json ) {
    if ( v == null ) {
      return NODES.nullNode();
    }
    return switch ( type ) {
      case STRING -> NODES.textNode( (String) v );
      case INTEGER -> NODES.numberNode( (Long) v );
      case DECIMAL -> NODES.numberNode( (BigDecimal) v );
      case DOUBLE -> NODES.numberNode( (Double) v );
      case BOOLEAN -> NODES.booleanNode( (Boolean) v );
      case BINARY -> NODES.textNode( Base64.getEncoder().encodeToString( (byte[]) v ) );
      case JSON -> {
        try {
          yield json.readTree( (String) v );
        } catch ( Exception e ) {
          yield NODES.textNode( (String) v );
        }
      }
      default -> NODES.textNode( v.toString() );
    };
  }

  static ObjectNode object( List<Column> columns, Object[] row, ObjectMapper json ) {
    ObjectNode out = NODES.objectNode();
    for ( int i = 0; i < columns.size(); i++ ) {
      String[] parts = columns.get( i ).name().split( "\\.", -1 );
      ObjectNode at = out;
      for ( int p = 0; p < parts.length - 1; p++ ) {
        JsonNode inner = at.get( parts[ p ] );
        at = inner instanceof ObjectNode o ? o : at.putObject( parts[ p ] );
      }
      at.set( parts[ parts.length - 1 ], toJson( row[ i ], columns.get( i ).type(), json ) );
    }
    return out;
  }

  /** Columns learned from JSON rows, as the REST connector learns them (nested objects as a.b, lists as JSON). */
  static List<Column> infer( List<JsonNode> rows ) {
    Map<String, PortableType> found = new LinkedHashMap<>();
    for ( JsonNode r : rows ) {
      if ( r != null && r.isObject() ) {
        collect( "", r, found, 0 );
      }
    }
    List<Column> out = new ArrayList<>();
    found.forEach( ( n, t ) -> out.add( Column.of( n, t == null ? PortableType.STRING : t ) ) );
    return out;
  }

  private static void collect( String prefix, JsonNode obj, Map<String, PortableType> found, int depth ) {
    for ( Iterator<Map.Entry<String, JsonNode>> it = obj.fields(); it.hasNext(); ) {
      Map.Entry<String, JsonNode> e = it.next();
      String name = prefix + e.getKey();
      JsonNode v = e.getValue();
      if ( v.isObject() && v.size() > 0 && depth < 8 ) {
        collect( name + ".", v, found, depth + 1 );
        continue;
      }
      PortableType t = v.isNull() ? null : v.isContainerNode() ? PortableType.JSON : v.isIntegralNumber()
        ? ( v.canConvertToLong() ? PortableType.INTEGER : PortableType.DECIMAL ) : v.isNumber() ? PortableType.DECIMAL
        : v.isBoolean() ? PortableType.BOOLEAN : PortableType.STRING;
      PortableType before = found.get( name );
      if ( !found.containsKey( name ) || before == null ) {
        found.put( name, t );
      } else if ( t != null && t != before ) {
        boolean numbers = ( before == PortableType.INTEGER || before == PortableType.DECIMAL )
          && ( t == PortableType.INTEGER || t == PortableType.DECIMAL );
        found.put( name, numbers ? PortableType.DECIMAL : PortableType.STRING );
      }
    }
  }
}
