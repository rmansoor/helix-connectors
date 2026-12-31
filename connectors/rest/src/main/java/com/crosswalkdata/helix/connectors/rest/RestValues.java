package com.crosswalkdata.helix.connectors.rest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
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
 * JSON values and the portable types, both ways. A column's name is its place in a row object: {@code address.city}
 * is the field {@code city} of the object {@code address} (a field whose own name has a dot is found too). Dates and
 * times are ISO 8601 text, binary is base64 text, decimals are JSON numbers, and a JSON column holds JSON text.
 */
final class RestValues {

  static final int MAX_FLATTEN_DEPTH = 8;
  private static final JsonNodeFactory NODES = JsonNodeFactory.withExactBigDecimals( true );

  private RestValues() {
  }

  /** The value of {@code column} in a row object, or null when it isn't there. */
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

  /** {@code node} as a value of {@code type}; null for a missing or JSON null value. */
  static Object read( JsonNode node, Column column, ObjectMapper json ) {
    if ( node == null || node.isNull() || node.isMissingNode() ) {
      return null;
    }
    PortableType type = column.type();
    try {
      return switch ( type ) {
        case STRING -> node.isValueNode() ? node.asText() : json.writeValueAsString( node );
        case JSON -> json.writeValueAsString( node );
        case INTEGER -> {
          if ( node.isIntegralNumber() && node.canConvertToLong() ) {
            yield node.longValue();
          }
          if ( node.isTextual() ) {
            yield Long.parseLong( node.asText().trim() );
          }
          throw wrong( column );
        }
        case DECIMAL -> node.isNumber() ? node.decimalValue() : node.isTextual() ? new BigDecimal( node.asText().trim() )
          : fail( column );
        case DOUBLE -> node.isNumber() ? node.doubleValue() : node.isTextual() ? Double.parseDouble( node.asText().trim() )
          : fail( column );
        case BOOLEAN -> {
          if ( node.isBoolean() ) {
            yield node.booleanValue();
          }
          String t = node.asText().trim();
          if ( t.equalsIgnoreCase( "true" ) || t.equalsIgnoreCase( "false" ) ) {
            yield Boolean.parseBoolean( t );
          }
          throw wrong( column );
        }
        case DATE -> LocalDate.parse( text( node, column ) );
        case TIMESTAMP -> {
          String t = text( node, column );
          try {
            yield LocalDateTime.parse( t );
          } catch ( DateTimeParseException e ) {
            // an API that gives an offset: the local time as written
            yield OffsetDateTime.parse( t ).toLocalDateTime();
          }
        }
        case TIMESTAMP_TZ -> OffsetDateTime.parse( text( node, column ) );
        case BINARY -> Base64.getDecoder().decode( text( node, column ) );
      };
    } catch ( ConnectorException e ) {
      throw e;
    } catch ( Exception e ) {
      throw wrong( column );
    }
  }

  private static Object fail( Column column ) {
    throw wrong( column );
  }

  private static String text( JsonNode node, Column column ) {
    if ( !node.isTextual() ) {
      throw wrong( column );
    }
    return node.asText().trim();
  }

  /** The value is never in the message: it may be anything the API holds. */
  private static ConnectorException wrong( Column column ) {
    return new ConnectorException( Reason.DATA, "REST: a value of the column " + column.name() + " isn't "
      + column.type().json() );
  }

  /** {@code value} of {@code type} as JSON. */
  static JsonNode write( Object value, PortableType type, ObjectMapper json ) {
    if ( value == null ) {
      return NODES.nullNode();
    }
    return switch ( type ) {
      case STRING -> NODES.textNode( (String) value );
      case INTEGER -> NODES.numberNode( (Long) value );
      case DECIMAL -> NODES.numberNode( (BigDecimal) value );
      case DOUBLE -> NODES.numberNode( (Double) value );
      case BOOLEAN -> NODES.booleanNode( (Boolean) value );
      case DATE, TIMESTAMP, TIMESTAMP_TZ -> NODES.textNode( value.toString() );
      case BINARY -> NODES.textNode( Base64.getEncoder().encodeToString( (byte[]) value ) );
      case JSON -> {
        try {
          yield json.readTree( (String) value );
        } catch ( Exception e ) {
          yield NODES.textNode( (String) value );
        }
      }
    };
  }

  /** A row object for {@code columns}: a dotted name goes into nested objects. */
  static ObjectNode object( List<Column> columns, Object[] row, ObjectMapper json ) {
    ObjectNode out = NODES.objectNode();
    for ( int i = 0; i < columns.size(); i++ ) {
      Column c = columns.get( i );
      String[] parts = c.name().split( "\\.", -1 );
      ObjectNode at = out;
      for ( int p = 0; p < parts.length - 1; p++ ) {
        JsonNode inner = at.get( parts[ p ] );
        at = inner instanceof ObjectNode o ? o : at.putObject( parts[ p ] );
      }
      at.set( parts[ parts.length - 1 ], write( row[ i ], c.type(), json ) );
    }
    return out;
  }

  /**
   * The columns of these row objects, in the order fields first appear: nested objects become {@code a.b} columns
   * (up to {@link #MAX_FLATTEN_DEPTH} levels), arrays become JSON, and JSON's own types map to integer, decimal,
   * boolean or string. A field with values of different types is a string; one that is only ever null is a string.
   */
  static List<Column> infer( List<JsonNode> rows ) {
    Map<String, PortableType> found = new LinkedHashMap<>();
    for ( JsonNode row : rows ) {
      if ( row != null && row.isObject() ) {
        collect( "", row, found, 0 );
      }
    }
    List<Column> out = new ArrayList<>();
    found.forEach( ( name, type ) -> out.add( Column.of( name, type == null ? PortableType.STRING : type ) ) );
    return out;
  }

  private static void collect( String prefix, JsonNode obj, Map<String, PortableType> found, int depth ) {
    for ( Iterator<Map.Entry<String, JsonNode>> it = obj.fields(); it.hasNext(); ) {
      Map.Entry<String, JsonNode> e = it.next();
      String name = prefix + e.getKey();
      JsonNode v = e.getValue();
      if ( v.isObject() && depth < MAX_FLATTEN_DEPTH && v.size() > 0 ) {
        collect( name + ".", v, found, depth + 1 );
        continue;
      }
      PortableType t = v.isNull() ? null : v.isObject() || v.isArray() ? PortableType.JSON
        : v.isIntegralNumber() ? ( v.canConvertToLong() ? PortableType.INTEGER : PortableType.DECIMAL )
        : v.isNumber() ? PortableType.DECIMAL : v.isBoolean() ? PortableType.BOOLEAN : PortableType.STRING;
      if ( !found.containsKey( name ) ) {
        found.put( name, t );
      } else {
        PortableType before = found.get( name );
        if ( before == null ) {
          found.put( name, t );
        } else if ( t != null && t != before ) {
          found.put( name, before == PortableType.INTEGER && t == PortableType.DECIMAL
            || before == PortableType.DECIMAL && t == PortableType.INTEGER ? PortableType.DECIMAL : PortableType.STRING );
        }
      }
    }
  }

  /** {@code value} as text for a query parameter or a path segment. */
  static String text( Object value ) {
    if ( value instanceof BigDecimal d ) {
      return d.toPlainString();
    }
    if ( value instanceof byte[] b ) {
      return Base64.getEncoder().encodeToString( b );
    }
    if ( value instanceof BigInteger || value instanceof Number || value instanceof Boolean ) {
      return value.toString();
    }
    return String.valueOf( value );
  }
}
