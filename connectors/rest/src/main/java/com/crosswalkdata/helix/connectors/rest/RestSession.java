package com.crosswalkdata.helix.connectors.rest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import org.pentaho.helix.connector.spi.Column;
import org.pentaho.helix.connector.spi.ConnectorContext;
import org.pentaho.helix.connector.spi.ConnectorException;
import org.pentaho.helix.connector.spi.ConnectorException.Reason;
import org.pentaho.helix.connector.spi.ConnectorSession;
import org.pentaho.helix.connector.spi.Filter;
import org.pentaho.helix.connector.spi.Namespace;
import org.pentaho.helix.connector.spi.ReadRequest;
import org.pentaho.helix.connector.spi.RowStream;
import org.pentaho.helix.connector.spi.Rows;
import org.pentaho.helix.connector.spi.TableRef;
import org.pentaho.helix.connector.spi.TableSchema;
import org.pentaho.helix.connector.spi.WriteMode;
import org.pentaho.helix.connector.spi.WriteRequest;
import org.pentaho.helix.connector.spi.WriteResult;

/**
 * One connection to an API. Its tables are the resources of the connection's settings and of its OpenAPI document
 * (read once, when first needed). A read follows the resource's pages lazily, so a limit stops the calls too;
 * projection and filters are applied here ({@link Rows#apply}), and an {@code =} filter on a column the resource maps
 * to a query parameter is also sent to the API.
 */
final class RestSession implements ConnectorSession {

  static final int INFER_ROWS = 1000;

  private final RestHttp http;
  private final RestUrls urls;
  private final Map<String, String> keyQuery;
  private final List<Resource> given;
  private final String openApi;
  private final long openApiCap;
  private final long maxPages;
  private final long maxRows;
  private final ConnectorContext context;
  private Map<String, Resource> resources;

  RestSession( RestHttp http, RestUrls urls, Map<String, String> keyQuery, List<Resource> given, String openApi,
               long openApiCap, long maxPages, long maxRows, ConnectorContext context ) {
    this.http = http;
    this.urls = urls;
    this.keyQuery = Map.copyOf( keyQuery );
    this.given = given;
    this.openApi = openApi == null || openApi.isEmpty() ? null : openApi;
    this.openApiCap = openApiCap;
    this.maxPages = maxPages;
    this.maxRows = maxRows;
    this.context = context;
  }

  // ---- resources

  synchronized Map<String, Resource> resources() {
    if ( resources == null ) {
      Map<String, Resource> all = new LinkedHashMap<>();
      if ( openApi != null ) {
        for ( Resource r : OpenApi.resources( openApiDocument() ) ) {
          all.put( r.name().toLowerCase( Locale.ROOT ), r );
        }
      }
      for ( Resource r : given ) {
        all.put( r.name().toLowerCase( Locale.ROOT ), r );
      }
      resources = all;
    }
    return resources;
  }

  /** The document itself, or the one at a path under the base URL; at most {@code openApiCap} bytes either way. */
  private JsonNode openApiDocument() {
    if ( openApi.startsWith( "{" ) ) {
      if ( openApi.length() > openApiCap ) {
        throw new ConnectorException( Reason.CONFIG, "REST: the OpenAPI document is larger than " + openApiCap
          + " bytes" );
      }
      try {
        return http.json().readTree( openApi );
      } catch ( Exception e ) {
        throw new ConnectorException( Reason.CONFIG, "REST: the OpenAPI document isn't JSON this connector reads ("
          + e.getClass().getSimpleName() + ")" );
      }
    }
    JsonNode doc = http.get( urls.resolve( openApi, keyQuery ), openApiCap ).json();
    if ( doc == null || !doc.isObject() ) {
      throw new ConnectorException( Reason.CONFIG, "REST: " + RestUrls.safe( openApi ) + " isn't an OpenAPI document" );
    }
    return doc;
  }

  private Resource resource( TableRef table ) {
    Resource r = table.namespace().path().isEmpty() ? resources().get( table.name().toLowerCase( Locale.ROOT ) ) : null;
    if ( r == null ) {
      throw new ConnectorException( Reason.NOT_FOUND, "REST: there is no resource " + table.name() );
    }
    return r;
  }

  // ---- browse

  @Override
  public void test() {
    if ( resources().isEmpty() ) {
      throw new ConnectorException( Reason.CONFIG, "REST: the connection has no resources; give them, or an OpenAPI "
        + "document" );
    }
    Resource first = resources().values().iterator().next();
    http.get( firstUrl( first, Map.of() ) );
  }

  @Override
  public List<Namespace> namespaces() {
    return List.of( Namespace.DEFAULT );
  }

  @Override
  public List<TableRef> tables( Namespace namespace ) {
    if ( !namespace.path().isEmpty() ) {
      return List.of();
    }
    return resources().values().stream().map( r -> TableRef.of( r.name() ) ).toList();
  }

  @Override
  public TableSchema describe( TableRef table ) {
    Resource r = resource( table );
    TableRef ref = TableRef.of( r.name() );
    if ( !r.columns().isEmpty() ) {
      return new TableSchema( ref, r.columns() );
    }
    List<JsonNode> sample = new ArrayList<>();
    Pages pages = new Pages( r, Map.of() );
    while ( sample.size() < INFER_ROWS && pages.hasNext() ) {
      sample.add( pages.next() );
    }
    List<Column> columns = RestValues.infer( sample );
    if ( columns.isEmpty() ) {
      throw new ConnectorException( Reason.CONFIG, "REST: " + r.name() + " gave no rows to learn its columns from; give "
        + "its columns in the resources setting" );
    }
    return new TableSchema( ref, columns );
  }

  // ---- read

  @Override
  public RowStream read( TableRef table, ReadRequest request ) {
    Resource r = resource( table );
    TableSchema schema = describe( table );
    Map<String, String> pushed = new LinkedHashMap<>();
    for ( Filter f : request.filters() ) {
      String param = r.filterParams().get( f.column() );
      if ( param != null && f.op() == Filter.Op.EQ ) {
        pushed.put( param, RestValues.text( f.values().get( 0 ) ) );
      }
    }
    Pages pages = new Pages( r, pushed );
    List<Column> columns = schema.columns();
    Iterator<Object[]> rows = new Iterator<>() {
      @Override
      public boolean hasNext() {
        return pages.hasNext();
      }

      @Override
      public Object[] next() {
        JsonNode row = pages.next();
        Object[] out = new Object[ columns.size() ];
        for ( int i = 0; i < out.length; i++ ) {
          out[ i ] = RestValues.read( RestValues.find( row, columns.get( i ).name() ), columns.get( i ), http.json() );
        }
        return out;
      }
    };
    return Rows.apply( Rows.of( schema, rows, () -> { } ), request, context.maxRows() );
  }

  /** The first page's URL: the resource's query, the pushed filters, the first page's paging and the API key. */
  private URI firstUrl( Resource r, Map<String, String> pushed ) {
    Map<String, String> q = new LinkedHashMap<>( r.query() );
    q.putAll( pushed );
    Resource.Paging p = r.paging();
    switch ( p.type() ) {
      case PAGE, OFFSET -> q.put( p.param(), Long.toString( p.start() ) );
      default -> {
      }
    }
    if ( p.sizeParam() != null ) {
      q.put( p.sizeParam(), Integer.toString( p.size() ) );
    }
    q.putAll( keyQuery );
    return urls.resolve( r.path(), q );
  }

  /** The rows of a resource, page after page, fetched only as they are asked for. */
  private final class Pages implements Iterator<JsonNode> {
    private final Resource r;
    private final Map<String, String> pushed;
    private final Set<String> seen = new HashSet<>();
    private URI next;
    private long position;
    private long pages;
    private long handed;
    private List<JsonNode> page = List.of();
    private int at;

    Pages( Resource r, Map<String, String> pushed ) {
      this.r = r;
      this.pushed = pushed;
      this.next = firstUrl( r, pushed );
      this.position = r.paging().start();
    }

    @Override
    public boolean hasNext() {
      while ( at >= page.size() ) {
        if ( next == null ) {
          return false;
        }
        fetch();
      }
      return true;
    }

    @Override
    public JsonNode next() {
      if ( !hasNext() ) {
        throw new NoSuchElementException();
      }
      if ( ++handed > maxRows ) {
        throw new ConnectorException( Reason.DATA, "REST: " + r.name() + " has more than " + maxRows + " rows; ask for "
          + "fewer, or raise the connection's rows per read" );
      }
      return page.get( at++ );
    }

    private void fetch() {
      if ( ++pages > maxPages ) {
        throw new ConnectorException( Reason.DATA, "REST: " + r.name() + " has more than " + maxPages + " pages; ask "
          + "for fewer rows, or raise the connection's pages per read" );
      }
      RestHttp.Answer a = http.get( next );
      page = rowsOf( r, a.json(), pages == 1 );
      at = 0;
      next = nextUrl( a, page.size() );
    }

    private URI nextUrl( RestHttp.Answer a, int n ) {
      Resource.Paging p = r.paging();
      switch ( p.type() ) {
        case PAGE, OFFSET -> {
          if ( n == 0 || n < p.size() ) {
            return null;
          }
          position += p.type() == Resource.PagingType.PAGE ? 1 : n;
          Map<String, String> q = new LinkedHashMap<>( r.query() );
          q.putAll( pushed );
          q.put( p.param(), Long.toString( position ) );
          if ( p.sizeParam() != null ) {
            q.put( p.sizeParam(), Integer.toString( p.size() ) );
          }
          q.putAll( keyQuery );
          return urls.resolve( r.path(), q );
        }
        case CURSOR -> {
          JsonNode c = a.json() == null ? null : p.next().at( a.json() );
          if ( n == 0 || c == null || c.isNull() || !c.isValueNode() || c.asText().isEmpty() ) {
            return null;
          }
          once( c.asText() );
          Map<String, String> q = new LinkedHashMap<>( r.query() );
          q.putAll( pushed );
          q.put( p.param(), c.asText() );
          if ( p.sizeParam() != null ) {
            q.put( p.sizeParam(), Integer.toString( p.size() ) );
          }
          q.putAll( keyQuery );
          return urls.resolve( r.path(), q );
        }
        case LINK -> {
          String link;
          if ( p.next() != null ) {
            JsonNode l = a.json() == null ? null : p.next().at( a.json() );
            link = l == null || l.isNull() || !l.isTextual() ? null : l.asText();
          } else {
            link = a.nextLink().orElse( null );
          }
          if ( n == 0 || link == null || link.isBlank() ) {
            return null;
          }
          URI u = urls.follow( link, keyQuery );
          once( u.toString() );
          return u;
        }
        default -> {
          return null;
        }
      }
    }

    /** A cursor or link seen before would read the same pages again, without end. */
    private void once( String marker ) {
      if ( !seen.add( marker ) ) {
        throw new ConnectorException( Reason.DATA, "REST: " + r.name() + " gave the same next page twice; the read "
          + "stops" );
      }
    }
  }

  /** The rows of one answer at the resource's rows path: a list's items, or a single object as one row. */
  private static List<JsonNode> rowsOf( Resource r, JsonNode json, boolean first ) {
    if ( json == null ) {
      return List.of();
    }
    JsonNode at = r.rows().at( json );
    if ( at == null || at.isNull() ) {
      if ( first && !r.rows().isRoot() ) {
        throw new ConnectorException( Reason.DATA, "REST: " + r.name() + "'s answer has nothing at " + r.rows() );
      }
      return List.of();
    }
    List<JsonNode> out = new ArrayList<>();
    if ( at.isArray() ) {
      for ( JsonNode n : at ) {
        out.add( n.isObject() ? n : JsonNodeFactory.instance.objectNode().set( "value", n ) );
      }
    } else if ( at.isObject() ) {
      out.add( at );
    } else {
      throw new ConnectorException( Reason.DATA, "REST: " + r.name() + "'s answer has no list or object at " + r.rows() );
    }
    return out;
  }

  // ---- write

  @Override
  public WriteResult write( TableRef table, WriteMode mode, RowStream rows ) {
    return write( table, WriteRequest.of( mode ), rows );
  }

  @Override
  public WriteResult write( TableRef table, WriteRequest request, RowStream rows ) {
    try ( rows ) {
      Resource r = resource( table );
      Resource.Write w = r.write();
      if ( w == null ) {
        throw new ConnectorException( Reason.UNSUPPORTED, "REST: the resource " + r.name() + " can't be written (it has "
          + "no write settings)" );
      }
      List<Column> columns = rows.schema().columns();
      return switch ( request.mode() ) {
        case APPEND -> new WriteResult( append( r, w, columns, rows ) );
        case REPLACE -> {
          if ( w.replacePath() == null ) {
            throw new ConnectorException( Reason.UNSUPPORTED, "REST: the resource " + r.name() + " has no replace "
              + "path, so it can't be replaced" );
          }
          // the DELETE goes only after the resource's path answered with its rows: a wrong path can't wipe data
          RestHttp.Answer a = http.get( firstUrl( r, Map.of() ) );
          JsonNode at = a.json() == null ? null : r.rows().at( a.json() );
          if ( at == null || !( at.isArray() || at.isObject() ) ) {
            throw new ConnectorException( Reason.DATA, "REST: " + r.name() + " wasn't replaced: its first read didn't "
              + "give rows at " + r.rows() + ", so nothing was deleted" );
          }
          http.send( "DELETE", urls.resolve( w.replacePath(), keyQuery ), null );
          yield new WriteResult( append( r, w, columns, rows ) );
        }
        case UPSERT -> new WriteResult( upsert( r, w, request, columns, rows ) );
      };
    }
  }

  private long append( Resource r, Resource.Write w, List<Column> columns, RowStream rows ) {
    URI target = urls.resolve( w.path(), keyQuery );
    long written = 0;
    ArrayNode batch = JsonNodeFactory.instance.arrayNode();
    for ( Object[] row; ( row = rows.next() ) != null; ) {
      Rows.check( rows.schema(), row );
      JsonNode obj = RestValues.object( columns, row, http.json() );
      if ( w.batch() == 1 ) {
        post( r, target, obj, written + 1 );
        written++;
      } else {
        batch.add( obj );
        if ( batch.size() == w.batch() ) {
          post( r, target, batch, written + 1 );
          written += batch.size();
          batch = JsonNodeFactory.instance.arrayNode();
        }
      }
    }
    if ( batch.size() > 0 ) {
      post( r, target, batch, written + 1 );
      written += batch.size();
    }
    return written;
  }

  private void post( Resource r, URI target, JsonNode body, long firstRow ) {
    try {
      http.send( "POST", target, body );
    } catch ( ConnectorException e ) {
      throw new ConnectorException( e.reason(), "REST: writing " + r.name() + " stopped at row " + firstRow + ": "
        + e.getMessage(), e );
    }
  }

  private long upsert( Resource r, Resource.Write w, WriteRequest request, List<Column> columns, RowStream rows ) {
    if ( w.upsertPath() == null ) {
      throw new ConnectorException( Reason.UNSUPPORTED, "REST: the resource " + r.name() + " has no upsert path, so it "
        + "can't be upserted" );
    }
    if ( request.keys().size() != 1 ) {
      throw new ConnectorException( Reason.UNSUPPORTED, "REST: an upsert takes one key column; "
        + request.keys().size() + " were given" );
    }
    int key = rows.schema().indexOf( request.keys().get( 0 ) );
    if ( key < 0 ) {
      throw new ConnectorException( Reason.CONFIG, "REST: the rows have no key column " + request.keys().get( 0 ) );
    }
    long written = 0;
    for ( Object[] row; ( row = rows.next() ) != null; ) {
      Rows.check( rows.schema(), row );
      if ( row[ key ] == null ) {
        throw new ConnectorException( Reason.DATA, "REST: row " + ( written + 1 ) + " has no key" );
      }
      URI target = urls.resolve( w.upsertPath(), keyQuery, RestValues.text( row[ key ] ) );
      try {
        http.send( "PUT", target, RestValues.object( columns, row, http.json() ) );
      } catch ( ConnectorException e ) {
        throw new ConnectorException( e.reason(), "REST: upserting " + r.name() + " stopped at row " + ( written + 1 )
          + ": " + e.getMessage(), e );
      }
      written++;
    }
    return written;
  }

  @Override
  public void close() {
    http.close();
  }
}
