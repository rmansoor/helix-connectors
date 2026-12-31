package com.crosswalkdata.helix.connectors.rest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.pentaho.helix.connector.spi.Column;
import org.pentaho.helix.connector.spi.ConnectorException;
import org.pentaho.helix.connector.spi.ConnectorException.Reason;
import org.pentaho.helix.connector.spi.PortableType;

/**
 * One table of the API: where its rows are read (a path under the base URL, fixed query parameters, the JSON path to
 * the rows, how pages follow each other), its columns when they are given, and how it is written, if it is.
 *
 * @param columns empty: inferred from the first page
 * @param filterParams column name to query parameter: an {@code =} filter on that column is sent to the API
 */
record Resource( String name, String path, Map<String, String> query, JsonPaths rows, Paging paging,
                 List<Column> columns, Map<String, String> filterParams, Write write ) {

  static final int MAX_RESOURCES = 1000;
  static final int MAX_PAGE_SIZE = 100_000;

  enum PagingType { NONE, PAGE, OFFSET, CURSOR, LINK }

  /**
   * @param param   the page number, offset or cursor parameter
   * @param sizeParam the page size parameter (none: the API's own size)
   * @param next    the JSON path to the next cursor (cursor) or the next page's URL (link; none: the Link header)
   */
  record Paging( PagingType type, String param, String sizeParam, int size, long start, JsonPaths next ) {
    static final Paging NONE = new Paging( PagingType.NONE, null, null, 0, 0, null );
  }

  /**
   * @param path        where APPEND posts rows
   * @param batch       rows per POST: 1 posts one object, more post an array
   * @param replacePath where REPLACE sends its DELETE (none: REPLACE is refused)
   * @param upsertPath  where UPSERT sends a row with PUT, with {@code {key}} for the key's value (none: refused)
   */
  record Write( String path, int batch, String replacePath, String upsertPath ) { }

  /** The resources of a connection's {@code resources} setting: a JSON list. */
  static List<Resource> parseAll( String json, ObjectMapper mapper ) {
    if ( json == null || json.isBlank() ) {
      return List.of();
    }
    JsonNode root;
    try {
      root = mapper.readTree( json );
    } catch ( Exception e ) {
      throw new ConnectorException( Reason.CONFIG, "REST: the resources setting isn't valid JSON ("
        + e.getClass().getSimpleName() + ")" );
    }
    if ( !root.isArray() ) {
      throw new ConnectorException( Reason.CONFIG, "REST: the resources setting must be a JSON list of resources" );
    }
    if ( root.size() > MAX_RESOURCES ) {
      throw new ConnectorException( Reason.CONFIG, "REST: at most " + MAX_RESOURCES + " resources" );
    }
    List<Resource> out = new ArrayList<>();
    Set<String> names = new HashSet<>();
    for ( JsonNode n : root ) {
      Resource r = parse( n );
      if ( !names.add( r.name().toLowerCase( Locale.ROOT ) ) ) {
        throw new ConnectorException( Reason.CONFIG, "REST: the resource " + r.name() + " is named twice" );
      }
      out.add( r );
    }
    return out;
  }

  private static final Set<String> KEYS = Set.of( "name", "path", "query", "rows", "paging", "columns",
    "filterParams", "write" );

  static Resource parse( JsonNode n ) {
    if ( !n.isObject() ) {
      throw new ConnectorException( Reason.CONFIG, "REST: each resource must be a JSON object" );
    }
    String name = text( n, "name", null );
    if ( name == null || name.isBlank() || name.length() > 128 || name.matches( "(?s).*\\p{Cntrl}.*" ) ) {
      throw new ConnectorException( Reason.CONFIG, "REST: each resource needs a name (up to 128 printable characters)" );
    }
    String where = "REST: the resource " + name;
    unknown( n, KEYS, where );
    String path = text( n, "path", "" );
    Map<String, String> query = strings( n.get( "query" ), where + "'s query" );
    JsonPaths rows = JsonPaths.parse( text( n, "rows", "$" ) );
    Paging paging = paging( n.get( "paging" ), where );
    List<Column> columns = columns( n.get( "columns" ), where );
    Map<String, String> filterParams = strings( n.get( "filterParams" ), where + "'s filterParams" );
    Write write = write( n.get( "write" ), path, where );
    return new Resource( name.trim(), path, query, rows, paging, columns, filterParams, write );
  }

  private static Paging paging( JsonNode p, String where ) {
    if ( p == null || p.isNull() ) {
      return Paging.NONE;
    }
    if ( !p.isObject() ) {
      throw new ConnectorException( Reason.CONFIG, where + ": paging must be a JSON object" );
    }
    unknown( p, Set.of( "type", "param", "sizeParam", "size", "start", "next" ), where + "'s paging" );
    PagingType type;
    try {
      type = PagingType.valueOf( text( p, "type", "none" ).toUpperCase( Locale.ROOT ) );
    } catch ( IllegalArgumentException e ) {
      throw new ConnectorException( Reason.CONFIG, where + ": paging type must be none, page, offset, cursor or link" );
    }
    String param = text( p, "param", null );
    String sizeParam = text( p, "sizeParam", null );
    int size = p.has( "size" ) ? p.get( "size" ).asInt( -1 ) : 0;
    long start = p.has( "start" ) ? p.get( "start" ).asLong( -1 ) : type == PagingType.PAGE ? 1 : 0;
    JsonPaths next = p.has( "next" ) ? JsonPaths.parse( text( p, "next", null ) ) : null;
    switch ( type ) {
      case PAGE, OFFSET -> {
        if ( param == null || param.isBlank() ) {
          throw new ConnectorException( Reason.CONFIG, where + ": " + type.name().toLowerCase( Locale.ROOT )
            + " paging needs param" );
        }
        if ( size < 1 || size > MAX_PAGE_SIZE ) {
          throw new ConnectorException( Reason.CONFIG, where + ": paging needs a size from 1 to " + MAX_PAGE_SIZE );
        }
        if ( start < 0 ) {
          throw new ConnectorException( Reason.CONFIG, where + ": paging start can't be negative" );
        }
      }
      case CURSOR -> {
        if ( param == null || param.isBlank() || next == null ) {
          throw new ConnectorException( Reason.CONFIG, where + ": cursor paging needs param and next" );
        }
      }
      default -> {
      }
    }
    if ( size < 0 || size > MAX_PAGE_SIZE || sizeParam != null && size < 1 ) {
      throw new ConnectorException( Reason.CONFIG, where + ": paging size must be from 1 to " + MAX_PAGE_SIZE );
    }
    return new Paging( type, param, sizeParam, size, start, next );
  }

  private static List<Column> columns( JsonNode c, String where ) {
    if ( c == null || c.isNull() ) {
      return List.of();
    }
    if ( !c.isArray() ) {
      throw new ConnectorException( Reason.CONFIG, where + ": columns must be a JSON list" );
    }
    List<Column> out = new ArrayList<>();
    Set<String> seen = new HashSet<>();
    for ( JsonNode col : c ) {
      unknown( col, Set.of( "name", "type" ), where + "'s columns" );
      String name = text( col, "name", null );
      if ( name == null || name.isBlank() || name.length() > 256 || name.matches( "(?s).*\\p{Cntrl}.*" ) ) {
        throw new ConnectorException( Reason.CONFIG, where + ": each column needs a name" );
      }
      PortableType type = PortableType.fromJson( text( col, "type", "string" ) );
      if ( type == null ) {
        throw new ConnectorException( Reason.CONFIG, where + ": the column " + name + " has an unknown type (use string, "
          + "integer, decimal, double, boolean, date, timestamp, timestamp-tz, binary or json)" );
      }
      if ( !seen.add( name.toLowerCase( Locale.ROOT ) ) ) {
        throw new ConnectorException( Reason.CONFIG, where + ": the column " + name + " is there twice" );
      }
      out.add( Column.of( name, type ) );
    }
    return List.copyOf( out );
  }

  private static Write write( JsonNode w, String path, String where ) {
    if ( w == null || w.isNull() ) {
      return null;
    }
    if ( !w.isObject() ) {
      throw new ConnectorException( Reason.CONFIG, where + ": write must be a JSON object" );
    }
    unknown( w, Set.of( "path", "batch", "replace", "upsert" ), where + "'s write" );
    int batch = w.has( "batch" ) ? w.get( "batch" ).asInt( -1 ) : 1;
    if ( batch < 1 || batch > 10_000 ) {
      throw new ConnectorException( Reason.CONFIG, where + ": write batch must be from 1 to 10000" );
    }
    String upsert = text( w, "upsert", null );
    if ( upsert != null && !java.util.Arrays.asList( upsert.split( "/" ) ).contains( "{key}" ) ) {
      throw new ConnectorException( Reason.CONFIG, where + ": the upsert path needs {key} as a whole segment, such as "
        + "items/{key}" );
    }
    return new Write( text( w, "path", path ), batch, text( w, "replace", null ), upsert );
  }

  private static void unknown( JsonNode n, Set<String> allowed, String where ) {
    for ( Iterator<String> it = n.fieldNames(); it.hasNext(); ) {
      String f = it.next();
      if ( !allowed.contains( f ) ) {
        throw new ConnectorException( Reason.CONFIG, where + " has an unknown setting \"" + RestUrls.safe( f ) + "\"" );
      }
    }
  }

  private static String text( JsonNode n, String field, String otherwise ) {
    JsonNode v = n.get( field );
    if ( v == null || v.isNull() ) {
      return otherwise;
    }
    if ( !v.isValueNode() ) {
      throw new ConnectorException( Reason.CONFIG, "REST: \"" + field + "\" must be a text" );
    }
    return v.asText();
  }

  private static Map<String, String> strings( JsonNode n, String where ) {
    if ( n == null || n.isNull() ) {
      return Map.of();
    }
    if ( !n.isObject() ) {
      throw new ConnectorException( Reason.CONFIG, where + " must be a JSON object of texts" );
    }
    Map<String, String> out = new LinkedHashMap<>();
    n.fields().forEachRemaining( e -> {
      if ( !e.getValue().isValueNode() ) {
        throw new ConnectorException( Reason.CONFIG, where + ": \"" + RestUrls.safe( e.getKey() ) + "\" must be a text" );
      }
      out.put( e.getKey(), e.getValue().asText() );
    } );
    return java.util.Collections.unmodifiableMap( out );
  }
}
