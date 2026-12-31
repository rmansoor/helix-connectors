package com.crosswalkdata.helix.connectors.rest;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.pentaho.helix.connector.spi.Column;
import org.pentaho.helix.connector.spi.ConnectorException;
import org.pentaho.helix.connector.spi.ConnectorException.Reason;
import org.pentaho.helix.connector.spi.PortableType;

/**
 * Resources from an OpenAPI 3.0 or 3.1 document (JSON). Each {@code GET} of a path without path parameters whose
 * {@code 200} JSON answer is a list, or an object with exactly one list property, is a resource; its columns come
 * from the list's item schema. The document's {@code servers} are ignored: every path is taken under the connection's
 * base URL, so the document can't send calls elsewhere. Paging isn't in OpenAPI: a resource that pages is given in the
 * resources setting, which wins over the imported one of the same name.
 */
final class OpenApi {

  static final int MAX_REF_DEPTH = 16;
  static final int MAX_OPERATIONS = 1000;

  private OpenApi() {
  }

  static List<Resource> resources( JsonNode doc ) {
    String version = doc.path( "openapi" ).asText( "" );
    if ( !version.startsWith( "3." ) ) {
      throw new ConnectorException( Reason.CONFIG, "REST: the OpenAPI document must be OpenAPI 3.0 or 3.1 (JSON); "
        + "Swagger 2.0 isn't read" );
    }
    List<Resource> out = new ArrayList<>();
    Set<String> names = new HashSet<>();
    JsonNode paths = doc.path( "paths" );
    int seen = 0;
    for ( Iterator<Map.Entry<String, JsonNode>> it = paths.fields(); it.hasNext(); ) {
      Map.Entry<String, JsonNode> e = it.next();
      if ( ++seen > MAX_OPERATIONS ) {
        throw new ConnectorException( Reason.CONFIG, "REST: the OpenAPI document has more than " + MAX_OPERATIONS
          + " paths" );
      }
      String path = e.getKey();
      JsonNode get = e.getValue().get( "get" );
      if ( get == null || path.contains( "{" ) || !path.startsWith( "/" ) ) {
        continue;
      }
      JsonNode schema = resolve( doc, get.path( "responses" ).path( "200" ).path( "content" )
        .path( "application/json" ).path( "schema" ), 0 );
      if ( schema == null ) {
        continue;
      }
      String rows;
      JsonNode items;
      if ( isArray( schema ) ) {
        rows = "$";
        items = resolve( doc, schema.path( "items" ), 0 );
      } else {
        String only = onlyListProperty( doc, schema );
        if ( only == null ) {
          continue;
        }
        rows = "$." + only;
        items = resolve( doc, resolve( doc, schema.path( "properties" ).path( only ), 0 ).path( "items" ), 0 );
      }
      String name = name( get.path( "operationId" ).asText( "" ), path );
      if ( !names.add( name.toLowerCase( Locale.ROOT ) ) ) {
        continue;
      }
      List<Column> columns = columns( doc, items );
      out.add( new Resource( name, path, Map.of(), JsonPaths.parse( rows ), Resource.Paging.NONE, columns, Map.of(),
        null ) );
    }
    return out;
  }

  private static boolean isArray( JsonNode schema ) {
    JsonNode t = schema.path( "type" );
    if ( t.isArray() ) {
      for ( JsonNode x : t ) {
        if ( "array".equals( x.asText() ) ) {
          return true;
        }
      }
      return false;
    }
    return "array".equals( t.asText() );
  }

  /** The name of the object's only list property (the rows of a wrapper such as {"data": [...], "total": 3}). */
  private static String onlyListProperty( JsonNode doc, JsonNode schema ) {
    String only = null;
    for ( Iterator<Map.Entry<String, JsonNode>> it = schema.path( "properties" ).fields(); it.hasNext(); ) {
      Map.Entry<String, JsonNode> p = it.next();
      JsonNode s = resolve( doc, p.getValue(), 0 );
      if ( s != null && isArray( s ) ) {
        if ( only != null ) {
          return null;
        }
        only = p.getKey();
      }
    }
    return only != null && only.matches( "[A-Za-z0-9_$-]{1,128}" ) ? only : null;
  }

  private static List<Column> columns( JsonNode doc, JsonNode items ) {
    List<Column> out = new ArrayList<>();
    if ( items == null ) {
      return out;
    }
    Set<String> seen = new HashSet<>();
    for ( Iterator<Map.Entry<String, JsonNode>> it = items.path( "properties" ).fields(); it.hasNext(); ) {
      Map.Entry<String, JsonNode> p = it.next();
      String n = p.getKey();
      if ( n.isBlank() || n.length() > 256 || n.matches( "(?s).*\\p{Cntrl}.*" ) || !seen.add( n.toLowerCase( Locale.ROOT ) ) ) {
        continue;
      }
      out.add( Column.of( n, type( resolve( doc, p.getValue(), 0 ) ) ) );
    }
    return out;
  }

  static PortableType type( JsonNode s ) {
    if ( s == null ) {
      return PortableType.STRING;
    }
    String t = s.path( "type" ).isArray() ? firstNotNull( s.path( "type" ) ) : s.path( "type" ).asText( "" );
    String f = s.path( "format" ).asText( "" );
    return switch ( t ) {
      case "integer" -> PortableType.INTEGER;
      case "number" -> f.equals( "double" ) || f.equals( "float" ) ? PortableType.DOUBLE : PortableType.DECIMAL;
      case "boolean" -> PortableType.BOOLEAN;
      case "string" -> switch ( f ) {
        case "date" -> PortableType.DATE;
        case "date-time" -> PortableType.TIMESTAMP_TZ;
        case "byte" -> PortableType.BINARY;
        default -> PortableType.STRING;
      };
      case "object", "array" -> PortableType.JSON;
      default -> PortableType.STRING;
    };
  }

  private static String firstNotNull( JsonNode types ) {
    for ( JsonNode t : types ) {
      if ( !"null".equals( t.asText() ) ) {
        return t.asText();
      }
    }
    return "";
  }

  /** {@code s}, following local {@code $ref}s ({@code #/components/...}) only; null when it can't be followed. */
  static JsonNode resolve( JsonNode doc, JsonNode s, int depth ) {
    if ( s == null || s.isMissingNode() || s.isNull() ) {
      return null;
    }
    JsonNode ref = s.get( "$ref" );
    if ( ref == null ) {
      return s;
    }
    String r = ref.asText( "" );
    if ( depth >= MAX_REF_DEPTH || !r.startsWith( "#/" ) ) {
      return null;
    }
    JsonNode at = doc;
    for ( String part : r.substring( 2 ).split( "/" ) ) {
      at = at.get( part.replace( "~1", "/" ).replace( "~0", "~" ) );
      if ( at == null ) {
        return null;
      }
    }
    return resolve( doc, at, depth + 1 );
  }

  /** The operation's id, or the path with its slashes as underscores ({@code /v1/orders} is {@code v1_orders}). */
  static String name( String operationId, String path ) {
    String n = operationId.isBlank() ? path.replaceAll( "^/+|/+$", "" ).replaceAll( "[^A-Za-z0-9_]+", "_" ) : operationId;
    n = n.replaceAll( "\\p{Cntrl}", "" ).trim();
    if ( n.isEmpty() ) {
      n = "root";
    }
    return n.length() > 128 ? n.substring( 0, 128 ) : n;
  }
}
