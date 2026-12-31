package com.crosswalkdata.helix.connectors.pinot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.net.URI;
import java.net.URISyntaxException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.temporal.ChronoField;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import org.pentaho.helix.connector.spi.Column;
import org.pentaho.helix.connector.spi.ConnectorContext;
import org.pentaho.helix.connector.spi.ConnectorException;
import org.pentaho.helix.connector.spi.ConnectorException.Reason;
import org.pentaho.helix.connector.spi.ConnectorSession;
import org.pentaho.helix.connector.spi.Filter;
import org.pentaho.helix.connector.spi.Namespace;
import org.pentaho.helix.connector.spi.PortableType;
import org.pentaho.helix.connector.spi.ReadRequest;
import org.pentaho.helix.connector.spi.RowStream;
import org.pentaho.helix.connector.spi.Rows;
import org.pentaho.helix.connector.spi.TableRef;
import org.pentaho.helix.connector.spi.TableSchema;

/**
 * One Pinot connection: tables and schemas from the controller, reads as SQL to a broker.
 *
 * <p>Pinot's types as portable types: INT and LONG are INTEGER, FLOAT and DOUBLE are DOUBLE, BIG_DECIMAL is DECIMAL,
 * BOOLEAN, TIMESTAMP (UTC) and STRING as named, BYTES is BINARY, JSON and multi-value columns are JSON (as text).
 * Columns are listed by name. Null handling is on for every query.
 *
 * <p>Every read has a row limit: the request's or the server's cap; with neither, at most {@value #MAX_ROWS} rows, and
 * a table with more is refused rather than cut short.
 */
final class PinotSession implements ConnectorSession {

  static final long MAX_ROWS = 1_000_000;
  private static final DateTimeFormatter PINOT_TIME = new DateTimeFormatterBuilder()
    .append( DateTimeFormatter.ISO_LOCAL_DATE ).optionalStart().appendLiteral( ' ' ).optionalEnd()
    .optionalStart().appendLiteral( 'T' ).optionalEnd().append( DateTimeFormatter.ISO_LOCAL_TIME )
    .optionalStart().appendLiteral( 'Z' ).optionalEnd().toFormatter( Locale.ROOT );

  private final PinotHttp http;
  private final URI controller;
  private final Optional<URI> brokerUrl;
  private final boolean multistage;
  private final ConnectorContext context;

  PinotSession( PinotHttp http, URI controller, Optional<URI> brokerUrl, boolean multistage, ConnectorContext context ) {
    this.http = http;
    this.controller = controller;
    this.brokerUrl = brokerUrl;
    this.multistage = multistage;
    this.context = context;
  }

  /** The controller lists the tables only with a valid sign-in, so this tests the password too. */
  @Override
  public void test() {
    http.get( controller.resolve( "/tables" ) );
  }

  @Override
  public List<Namespace> namespaces() {
    return List.of( Namespace.DEFAULT );
  }

  @Override
  public List<TableRef> tables( Namespace namespace ) {
    JsonNode t = http.get( controller.resolve( "/tables" ) ).path( "tables" );
    List<TableRef> out = new ArrayList<>();
    for ( JsonNode n : t ) {
      out.add( new TableRef( Namespace.DEFAULT, n.asText() ) );
    }
    out.sort( Comparator.comparing( TableRef::name ) );
    return out;
  }

  @Override
  public TableSchema describe( TableRef table ) {
    JsonNode s = http.get( path( "/tables/", table.name(), "/schema" ) );
    List<Column> columns = new ArrayList<>();
    for ( String group : new String[] { "dimensionFieldSpecs", "metricFieldSpecs", "dateTimeFieldSpecs" } ) {
      for ( JsonNode f : s.path( group ) ) {
        columns.add( Column.of( f.path( "name" ).asText(), type( f.path( "dataType" ).asText(),
          f.path( "singleValueField" ).asBoolean( true ) ) ) );
      }
    }
    JsonNode time = s.path( "timeFieldSpec" ).path( "incomingGranularitySpec" );
    if ( !time.isMissingNode() ) {
      columns.add( Column.of( time.path( "name" ).asText(), type( time.path( "dataType" ).asText(), true ) ) );
    }
    if ( columns.isEmpty() ) {
      throw new ConnectorException( Reason.NOT_FOUND, "Pinot: the table " + table.name() + " has no columns" );
    }
    columns.sort( Comparator.comparing( Column::name ) );
    return new TableSchema( new TableRef( Namespace.DEFAULT, table.name() ), columns );
  }

  static PortableType type( String pinot, boolean singleValue ) {
    if ( !singleValue ) {
      return PortableType.JSON;
    }
    return switch ( pinot.toUpperCase( Locale.ROOT ) ) {
      case "INT", "LONG" -> PortableType.INTEGER;
      case "FLOAT", "DOUBLE" -> PortableType.DOUBLE;
      case "BIG_DECIMAL" -> PortableType.DECIMAL;
      case "BOOLEAN" -> PortableType.BOOLEAN;
      case "TIMESTAMP" -> PortableType.TIMESTAMP;
      case "BYTES" -> PortableType.BINARY;
      case "JSON", "MAP", "LIST", "STRUCT" -> PortableType.JSON;
      default -> PortableType.STRING;
    };
  }

  @Override
  public RowStream read( TableRef table, ReadRequest request ) {
    TableSchema full = describe( table );
    Set<String> want = new LinkedHashSet<>( request.columns() );
    request.filters().forEach( f -> want.add( f.column() ) );
    for ( String w : want ) {
      if ( full.column( w ).isEmpty() ) {
        throw new ConnectorException( Reason.CONFIG, "Pinot: the table " + table.name() + " has no column " + w );
      }
    }
    List<Column> read = new ArrayList<>();
    for ( Column c : full.columns() ) {
      if ( request.columns().isEmpty() || want.contains( c.name() ) ) {
        read.add( c );
      }
    }
    // only filters on single-value columns go to Pinot; the rest run here (Rows.apply)
    List<Filter> pushed = new ArrayList<>();
    for ( Filter f : request.filters() ) {
      if ( full.column( f.column() ).map( c -> c.type() != PortableType.JSON ).orElse( false ) ) {
        pushed.add( f );
      }
    }
    long max = context.maxRows();
    long cap = request.limit() == 0 ? max : max == 0 ? request.limit() : Math.min( request.limit(), max );
    boolean ownCap = cap == 0;
    long limit = ownCap ? MAX_ROWS + 1 : Math.min( cap, MAX_ROWS + 1 );
    String sql = PinotSql.select( table.name(), read.stream().map( Column::name ).toList(), pushed, limit );
    ObjectNode body = http.json().createObjectNode();
    body.put( "sql", sql );
    body.put( "queryOptions", "enableNullHandling=true;timeoutMs=" + Math.max( 1000, context.timeout().toMillis() )
      + ( multistage ? ";useMultistageEngine=true" : "" ) );
    JsonNode answer = http.post( broker( table.name() ).resolve( "/query/sql" ), body.toString() );
    failure( answer );
    JsonNode result = answer.path( "resultTable" );
    List<String> names = new ArrayList<>();
    result.path( "dataSchema" ).path( "columnNames" ).forEach( n -> names.add( n.asText() ) );
    int[] at = new int[ read.size() ];
    for ( int i = 0; i < at.length; i++ ) {
      at[ i ] = names.indexOf( read.get( i ).name() );
      if ( at[ i ] < 0 ) {
        throw new ConnectorException( Reason.DATA, "Pinot: the answer has no column " + read.get( i ).name() );
      }
    }
    List<Object[]> rows = new ArrayList<>();
    for ( JsonNode r : result.path( "rows" ) ) {
      if ( ownCap && rows.size() >= MAX_ROWS ) {
        throw new ConnectorException( Reason.DATA, "Pinot: the table " + table.name() + " has more than " + MAX_ROWS
          + " rows that match; give a row limit or filters" );
      }
      Object[] row = new Object[ read.size() ];
      for ( int i = 0; i < row.length; i++ ) {
        row[ i ] = value( r.path( at[ i ] ), read.get( i ).type() );
      }
      rows.add( row );
    }
    RowStream stream = Rows.of( new TableSchema( full.table(), read ), rows );
    return Rows.apply( stream, request, max );
  }

  /** Pinot reports a failed query in the answer's exceptions, with HTTP 200. */
  static void failure( JsonNode answer ) {
    JsonNode ex = answer.path( "exceptions" );
    if ( !ex.isArray() || ex.isEmpty() ) {
      return;
    }
    int code = ex.get( 0 ).path( "errorCode" ).asInt();
    String message = ex.get( 0 ).path( "message" ).asText( "" );
    if ( message.length() > 300 ) {
      message = message.substring( 0, 300 ) + "…";
    }
    Reason reason = switch ( code ) {
      case 190 -> Reason.NOT_FOUND;
      case 180, 210 -> Reason.AUTH;
      case 250 -> Reason.TIMEOUT;
      case 150, 700, 710 -> Reason.DATA;
      default -> Reason.OTHER;
    };
    throw new ConnectorException( reason, "Pinot: the query failed (error " + code + "): " + message );
  }

  /** One cell of Pinot's answer as a value of {@code type}. */
  static Object value( JsonNode v, PortableType type ) {
    if ( v == null || v.isMissingNode() || v.isNull() ) {
      return null;
    }
    try {
      return switch ( type ) {
        case INTEGER -> v.isNumber() ? v.longValue() : Long.parseLong( v.asText().trim() );
        case DOUBLE -> v.isNumber() ? v.doubleValue() : Double.parseDouble( v.asText().trim() );
        case DECIMAL -> new BigDecimal( v.isNumber() ? v.decimalValue().toPlainString() : v.asText().trim() );
        case BOOLEAN -> v.isBoolean() ? v.booleanValue() : v.isNumber() ? v.intValue() != 0
          : Boolean.parseBoolean( v.asText().trim() );
        case TIMESTAMP -> v.isNumber() ? LocalDateTime.ofInstant( Instant.ofEpochMilli( v.longValue() ), ZoneOffset.UTC )
          : LocalDateTime.parse( v.asText().trim(), PINOT_TIME );
        case BINARY -> HexFormat.of().parseHex( v.asText().trim() );
        case JSON -> v.isTextual() ? v.asText() : v.toString();
        default -> v.isTextual() ? v.asText() : v.toString();
      };
    } catch ( RuntimeException e ) {
      throw new ConnectorException( Reason.DATA, "Pinot: a value isn't a " + type.json() );
    }
  }

  /**
   * The broker to query for {@code table}: the connection's broker URL, or one the controller lists for the table on the
   * controller's own host. Any other broker is refused, so the password never goes to a host the controller names.
   */
  URI broker( String table ) {
    if ( brokerUrl.isPresent() ) {
      return brokerUrl.get();
    }
    JsonNode brokers = http.get( path( "/v2/brokers/tables/", table, "" ) );
    List<String> others = new ArrayList<>();
    for ( JsonNode b : brokers ) {
      String host = b.path( "host" ).asText( "" ).toLowerCase( Locale.ROOT );
      int port = b.path( "port" ).asInt( -1 );
      if ( host.equals( controller.getHost().toLowerCase( Locale.ROOT ) ) && port > 0 && port <= 65535 ) {
        return PinotConnector.uri( controller.getScheme(), host, port );
      }
      if ( others.size() < 5 ) {
        others.add( host + ":" + port );
      }
    }
    throw new ConnectorException( Reason.CONFIG, "Pinot: the controller lists brokers for " + table + " only on other "
      + "hosts " + others + "; they aren't used, so the password can't go to a host the controller names. Set the "
      + "connection's broker URL to the broker to use" );
  }

  /** The controller URL {@code prefix + table + suffix}, the table name checked and encoded as one path segment. */
  URI path( String prefix, String table, String suffix ) {
    PinotSql.identifier( table );
    if ( table.contains( "/" ) || table.contains( "\\" ) || table.contains( "?" ) || table.contains( "#" )
      || table.equals( "." ) || table.equals( ".." ) ) {
      throw new ConnectorException( Reason.CONFIG, "Pinot: the table name " + table + " can't be used" );
    }
    try {
      URI u = new URI( controller.getScheme(), null, controller.getHost(), controller.getPort(), prefix + table + suffix,
        null, null );
      return u;
    } catch ( URISyntaxException e ) {
      throw new ConnectorException( Reason.CONFIG, "Pinot: the table name " + table + " can't be used" );
    }
  }

  @Override
  public void close() {
    http.close();
  }
}
