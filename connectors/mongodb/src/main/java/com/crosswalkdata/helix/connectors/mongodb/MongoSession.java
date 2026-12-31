package com.crosswalkdata.helix.connectors.mongodb;

import com.mongodb.MongoCommandException;
import com.mongodb.MongoException;
import com.mongodb.MongoExecutionTimeoutException;
import com.mongodb.MongoSecurityException;
import com.mongodb.MongoSocketException;
import com.mongodb.MongoSocketOpenException;
import com.mongodb.MongoSocketReadTimeoutException;
import com.mongodb.MongoTimeoutException;
import com.mongodb.MongoWriteException;
import com.mongodb.MongoBulkWriteException;
import com.mongodb.client.FindIterable;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoCursor;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.BulkWriteOptions;
import com.mongodb.client.model.InsertManyOptions;
import com.mongodb.client.model.UpdateOneModel;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.model.WriteModel;
import java.net.ConnectException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.bson.BsonArray;
import org.bson.BsonDocument;
import org.bson.BsonInt32;
import org.bson.BsonNull;
import org.bson.BsonString;
import org.bson.BsonValue;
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
import com.crosswalkdata.helix.connectors.mongodb.Shape.Field;
import com.crosswalkdata.helix.connectors.mongodb.Shape.Kind;

/**
 * One MongoDB connection. A namespace is a database, a table a collection or view. Reads are {@code find}s with the
 * columns, filters and limit pushed down where MongoDB compares the way the filter does; writes are
 * {@code insertMany} in batches, REPLACE deletes every document first (not atomic), UPSERT updates or inserts one
 * document per row, matched on the key columns.
 */
final class MongoSession implements ConnectorSession {

  /** Databases MongoDB keeps for itself. */
  private static final Set<String> SYSTEM = Set.of( "admin", "local", "config" );
  private static final int BATCH = 1000;

  private final MongoClient client;
  private final Optional<String> database;
  private final int sample;
  private final ConnectorContext context;

  MongoSession( MongoClient client, Optional<String> database, int sample, ConnectorContext context ) {
    this.client = client;
    this.database = database;
    this.sample = sample;
    this.context = context;
  }

  @Override
  public void test() {
    try {
      // a command that needs the sign-in to have worked and the user to see something
      if ( database.isPresent() ) {
        client.getDatabase( database.get() ).listCollectionNames().maxTime( ms(), TimeUnit.MILLISECONDS ).first();
      } else {
        client.listDatabaseNames().first();
      }
    } catch ( MongoException e ) {
      throw failure( e );
    }
  }

  @Override
  public List<Namespace> namespaces() {
    if ( database.isPresent() ) {
      return List.of( Namespace.of( database.get() ) );
    }
    List<Namespace> out = new ArrayList<>();
    try {
      for ( BsonDocument d : client.listDatabases( BsonDocument.class ).nameOnly( true )
        .authorizedDatabasesOnly( true ) ) {
        String name = d.getString( "name" ).getValue();
        if ( !SYSTEM.contains( name ) ) {
          out.add( Namespace.of( name ) );
        }
      }
    } catch ( MongoException e ) {
      throw failure( e );
    }
    return out;
  }

  @Override
  public List<TableRef> tables( Namespace namespace ) {
    String db = database( namespace );
    List<TableRef> out = new ArrayList<>();
    try {
      for ( BsonDocument c : client.getDatabase( db ).listCollections( BsonDocument.class )
        .filter( new BsonDocument( "type", new BsonDocument( "$in", new BsonArray( List.of(
          new BsonString( "collection" ), new BsonString( "view" ), new BsonString( "timeseries" ) ) ) ) ) )
        .maxTime( ms(), TimeUnit.MILLISECONDS ) ) {
        String name = c.getString( "name" ).getValue();
        if ( !name.startsWith( "system." ) ) {
          out.add( new TableRef( Namespace.of( db ), name ) );
        }
      }
    } catch ( MongoException e ) {
      throw failure( e );
    }
    out.sort( ( a, b ) -> a.name().compareTo( b.name() ) );
    return out;
  }

  @Override
  public TableSchema describe( TableRef table ) {
    return new TableSchema( ref( table ), fields( table ).stream().map( Field::column ).toList() );
  }

  /** The collection's columns: from its $jsonSchema validator, otherwise from a sample of its documents. */
  private List<Field> fields( TableRef table ) {
    String db = database( table.namespace() );
    MongoDatabase d = client.getDatabase( db );
    String name = collection( table.name() );
    try {
      BsonDocument info = d.listCollections( BsonDocument.class ).filter( new BsonDocument( "name",
        new BsonString( name ) ) ).maxTime( ms(), TimeUnit.MILLISECONDS ).first();
      if ( info == null ) {
        throw new ConnectorException( Reason.NOT_FOUND, "There is no collection " + table );
      }
      MongoCollection<BsonDocument> c = d.getCollection( name, BsonDocument.class );
      BsonDocument validator = info.isDocument( "options" ) && info.getDocument( "options" ).isDocument( "validator" )
        ? info.getDocument( "options" ).getDocument( "validator" ) : null;
      if ( validator != null && validator.isDocument( "$jsonSchema" ) ) {
        BsonDocument first = c.find().projection( new BsonDocument( "_id", new BsonInt32( 1 ) ) )
          .maxTime( ms(), TimeUnit.MILLISECONDS ).first();
        Kind id = first == null || !first.containsKey( "_id" ) ? Kind.OBJECT_ID : Shape.kind( first.get( "_id" ) );
        List<Field> declared = Shape.of( validator.getDocument( "$jsonSchema" ), id );
        if ( declared != null ) {
          return declared;
        }
      }
      List<BsonDocument> docs = new ArrayList<>();
      c.find().limit( sample ).batchSize( Math.min( sample, BATCH ) ).maxTime( ms(), TimeUnit.MILLISECONDS )
        .into( docs );
      return Shape.of( docs );
    } catch ( MongoException e ) {
      throw failure( e );
    }
  }

  @Override
  public RowStream read( TableRef table, ReadRequest request ) {
    List<Field> fields = fields( table );
    TableSchema full = new TableSchema( ref( table ), fields.stream().map( Field::column ).toList() );
    // the columns asked for plus those filtered on, in the table's order
    Set<String> want = new LinkedHashSet<>( request.columns() );
    request.filters().forEach( f -> want.add( f.column() ) );
    List<Field> read = new ArrayList<>();
    for ( Field f : fields ) {
      if ( request.columns().isEmpty() || want.contains( f.path() ) ) {
        read.add( f );
      }
    }
    for ( String w : want ) {
      if ( full.column( w ).isEmpty() ) {
        throw new ConnectorException( Reason.CONFIG, "The collection " + full.table() + " has no column " + w );
      }
    }
    BsonDocument projection = new BsonDocument();
    boolean id = false;
    for ( Field f : read ) {
      projection.put( f.path(), new BsonInt32( 1 ) );
      id |= f.path().equals( "_id" );
    }
    if ( !id ) {
      projection.put( "_id", new BsonInt32( 0 ) );
    }
    BsonDocument query = new BsonDocument();
    List<BsonDocument> and = new ArrayList<>();
    for ( Filter f : request.filters() ) {
      Field field = fields.stream().filter( x -> x.path().equals( f.column() ) ).findFirst().orElseThrow();
      BsonDocument one = condition( field, f );
      if ( one != null ) {
        and.add( one );
      }
    }
    if ( !and.isEmpty() ) {
      query.put( "$and", new BsonArray( and ) );
    }
    long max = context.maxRows();
    long limit = request.limit() == 0 ? max : max == 0 ? request.limit() : Math.min( request.limit(), max );
    MongoCollection<BsonDocument> c = client.getDatabase( database( table.namespace() ) )
      .getCollection( collection( table.name() ), BsonDocument.class );
    FindIterable<BsonDocument> find = c.find( query ).projection( projection ).batchSize( BATCH )
      .maxTime( ms(), TimeUnit.MILLISECONDS );
    if ( limit > 0 && limit <= Integer.MAX_VALUE ) {
      find = find.limit( (int) limit );
    }
    MongoCursor<BsonDocument> cursor;
    try {
      cursor = find.iterator();
    } catch ( MongoException e ) {
      throw failure( e );
    }
    AtomicBoolean closed = new AtomicBoolean();
    TableSchema source = new TableSchema( full.table(), read.stream().map( Field::column ).toList() );
    java.util.Iterator<Object[]> rows = new java.util.Iterator<>() {
      @Override
      public boolean hasNext() {
        if ( closed.get() ) {
          return false;
        }
        try {
          return cursor.hasNext();
        } catch ( MongoException e ) {
          throw failure( e );
        }
      }

      @Override
      public Object[] next() {
        BsonDocument d;
        try {
          d = cursor.next();
        } catch ( MongoException e ) {
          throw failure( e );
        }
        Object[] row = new Object[ read.size() ];
        for ( int i = 0; i < row.length; i++ ) {
          row[ i ] = Values.read( at( d, read.get( i ).path() ), read.get( i ) );
        }
        return row;
      }
    };
    RowStream stream = Rows.of( source, rows, () -> {
      if ( closed.compareAndSet( false, true ) ) {
        cursor.close();
      }
    } );
    // the same rows as every other connector, whatever was pushed down
    return Rows.apply( stream, request, max );
  }

  /** A filter as a MongoDB condition, or {@code null} when it runs in the connector only. */
  static BsonDocument condition( Field field, Filter f ) {
    Kind k = field.kind();
    String p = field.path();
    switch ( f.op() ) {
      case IS_NULL:
        // null or missing
        return new BsonDocument( p, BsonNull.VALUE );
      case IS_NOT_NULL:
        return new BsonDocument( p, new BsonDocument( "$ne", BsonNull.VALUE ) );
      default:
        break;
    }
    // ranges only where MongoDB orders values as Java does
    boolean ordered = k.numeric() || k == Kind.DATE || k == Kind.BOOLEAN;
    List<BsonValue> values = new ArrayList<>();
    for ( Object o : f.values() ) {
      BsonValue v;
      try {
        v = Values.compare( o, k );
      } catch ( ConnectorException e ) {
        v = null;
      }
      if ( v == null ) {
        return null;
      }
      values.add( v );
    }
    String op = switch ( f.op() ) {
      case EQ -> "$eq";
      // $ne also matches a missing field; the connector drops those rows again
      case NE -> "$ne";
      case IN -> "$in";
      case LT -> ordered ? "$lt" : null;
      case LE -> ordered ? "$lte" : null;
      case GT -> ordered ? "$gt" : null;
      case GE -> ordered ? "$gte" : null;
      default -> null;
    };
    if ( op == null ) {
      return null;
    }
    return new BsonDocument( p, new BsonDocument( op, op.equals( "$in" ) ? new BsonArray( values ) : values.get( 0 ) ) );
  }

  /** The value at a dotted path, or {@code null}. */
  static BsonValue at( BsonDocument d, String path ) {
    BsonValue v = d;
    int from = 0;
    while ( true ) {
      if ( !( v instanceof BsonDocument doc ) ) {
        return null;
      }
      int dot = path.indexOf( '.', from );
      String key = dot < 0 ? path.substring( from ) : path.substring( from, dot );
      v = doc.get( key );
      if ( dot < 0 || v == null ) {
        return v;
      }
      from = dot + 1;
    }
  }

  @Override
  public WriteResult write( TableRef table, WriteRequest request, RowStream rows ) {
    try ( rows ) {
      List<Field> fields = fields( table );
      TableSchema target = new TableSchema( ref( table ), fields.stream().map( Field::column ).toList() );
      request.checkAgainst( rows.schema() );
      List<Column> cols = rows.schema().columns();
      Kind[] kinds = new Kind[ cols.size() ];
      for ( int i = 0; i < cols.size(); i++ ) {
        String name = cols.get( i ).name();
        Optional<Field> f = fields.stream().filter( x -> x.path().equals( name ) ).findFirst();
        // a collection with no documents and no validator takes any columns
        if ( f.isEmpty() && !fields.isEmpty() ) {
          throw new ConnectorException( Reason.CONFIG, "The collection " + target.table() + " has no column " + name );
        }
        if ( !path( name ) ) {
          throw new ConnectorException( Reason.CONFIG, "The column name " + name + " can't be a MongoDB field path" );
        }
        kinds[ i ] = f.map( Field::kind ).orElse( null );
      }
      for ( int i = 0; i < cols.size(); i++ ) {
        for ( int j = 0; j < cols.size(); j++ ) {
          if ( i != j && cols.get( j ).name().startsWith( cols.get( i ).name() + "." ) ) {
            throw new ConnectorException( Reason.CONFIG, "The columns " + cols.get( i ).name() + " and "
              + cols.get( j ).name() + " overlap" );
          }
        }
      }
      MongoCollection<BsonDocument> c = client.getDatabase( database( table.namespace() ) )
        .getCollection( collection( table.name() ), BsonDocument.class );
      try {
        if ( request.mode() == WriteMode.REPLACE ) {
          c.deleteMany( new BsonDocument() );
        }
        if ( request.mode() == WriteMode.UPSERT ) {
          return new WriteResult( upsert( c, cols, kinds, request.keys(), rows ) );
        }
        long total = 0;
        List<BsonDocument> batch = new ArrayList<>();
        for ( Object[] r; ( r = rows.next() ) != null; ) {
          batch.add( document( cols, kinds, r ) );
          if ( batch.size() == BATCH ) {
            c.insertMany( batch, new InsertManyOptions().ordered( true ) );
            total += batch.size();
            batch.clear();
          }
        }
        if ( !batch.isEmpty() ) {
          c.insertMany( batch, new InsertManyOptions().ordered( true ) );
          total += batch.size();
        }
        return new WriteResult( total );
      } catch ( MongoException e ) {
        throw failure( e );
      }
    }
  }

  /** Whether a column name can be a field path: parts that aren't empty and don't start with $. */
  static boolean path( String name ) {
    for ( String part : name.split( "\\.", -1 ) ) {
      if ( part.isEmpty() || part.charAt( 0 ) == '$' || part.indexOf( 0 ) >= 0 ) {
        return false;
      }
    }
    return true;
  }

  /** One row as a document: dotted columns become nested documents; null values are left out. */
  static BsonDocument document( List<Column> cols, Kind[] kinds, Object[] row ) {
    BsonDocument d = new BsonDocument();
    for ( int i = 0; i < cols.size(); i++ ) {
      BsonValue v = Values.write( row[ i ], kinds[ i ], cols.get( i ).name() );
      if ( v == null ) {
        continue;
      }
      String[] parts = cols.get( i ).name().split( "\\." );
      BsonDocument at = d;
      for ( int p = 0; p < parts.length - 1; p++ ) {
        BsonValue next = at.get( parts[ p ] );
        if ( next == null ) {
          next = new BsonDocument();
          at.put( parts[ p ], next );
        }
        at = next.asDocument();
      }
      at.put( parts[ parts.length - 1 ], v );
    }
    return d;
  }

  private long upsert( MongoCollection<BsonDocument> c, List<Column> cols, Kind[] kinds, List<String> keys,
                       RowStream rows ) {
    long total = 0;
    List<WriteModel<BsonDocument>> batch = new ArrayList<>();
    for ( Object[] r; ( r = rows.next() ) != null; ) {
      BsonDocument match = new BsonDocument();
      BsonDocument set = new BsonDocument();
      BsonDocument unset = new BsonDocument();
      for ( int i = 0; i < cols.size(); i++ ) {
        String name = cols.get( i ).name();
        BsonValue v = Values.write( r[ i ], kinds[ i ], name );
        if ( keys.contains( name ) ) {
          match.put( name, v == null ? BsonNull.VALUE : v );
        } else if ( v == null ) {
          unset.put( name, new BsonString( "" ) );
        } else {
          set.put( name, v );
        }
      }
      BsonDocument update = new BsonDocument();
      if ( !set.isEmpty() ) {
        update.put( "$set", set );
      }
      if ( !unset.isEmpty() ) {
        update.put( "$unset", unset );
      }
      if ( update.isEmpty() ) {
        // only key columns: insert the keys when no document matches
        update.put( "$set", match.clone() );
      }
      batch.add( new UpdateOneModel<>( match, update, new UpdateOptions().upsert( true ) ) );
      total++;
      if ( batch.size() == BATCH ) {
        c.bulkWrite( batch, new BulkWriteOptions().ordered( true ) );
        batch.clear();
      }
    }
    if ( !batch.isEmpty() ) {
      c.bulkWrite( batch, new BulkWriteOptions().ordered( true ) );
    }
    return total;
  }

  // ---- names

  private String database( Namespace ns ) {
    if ( ns == null || ns.path().isEmpty() ) {
      return database.orElseThrow( () -> new ConnectorException( Reason.CONFIG, "Name the database" ) );
    }
    if ( ns.path().size() != 1 ) {
      throw new ConnectorException( Reason.CONFIG, "A MongoDB namespace is one database name" );
    }
    String db = MongoConnector.database( ns.path().get( 0 ) );
    if ( database.isPresent() && !database.get().equals( db ) ) {
      throw new ConnectorException( Reason.CONFIG, "This connection uses only the database " + database.get() );
    }
    return db;
  }

  private TableRef ref( TableRef t ) {
    return new TableRef( Namespace.of( database( t.namespace() ) ), collection( t.name() ) );
  }

  static String collection( String name ) {
    if ( name == null || name.isEmpty() || name.length() > 255 || name.contains( "$" ) || name.indexOf( 0 ) >= 0
      || name.startsWith( "system." ) ) {
      throw new ConnectorException( Reason.CONFIG, "The collection name " + name + " can't be used" );
    }
    return name;
  }

  private long ms() {
    return Math.max( 1000, context.timeout().toMillis() );
  }

  static ConnectorException failure( MongoException e ) {
    if ( e instanceof MongoSecurityException ) {
      return new ConnectorException( Reason.AUTH, "MongoDB refused the sign-in: check the user, password and "
        + "authentication database", e );
    }
    if ( e instanceof MongoExecutionTimeoutException || e instanceof MongoSocketReadTimeoutException ) {
      return new ConnectorException( Reason.TIMEOUT, "MongoDB didn't answer in time", e );
    }
    if ( e instanceof MongoTimeoutException t ) {
      // no server could be chosen: say why, from what the driver saw of each server
      for ( Throwable c = t.getCause(); c != null; c = c.getCause() ) {
        if ( c instanceof MongoSecurityException ) {
          return failure( (MongoSecurityException) c );
        }
      }
      String m = String.valueOf( t.getMessage() );
      if ( m.contains( "MongoSecurityException" ) ) {
        return new ConnectorException( Reason.AUTH, "MongoDB refused the sign-in: check the user, password and "
          + "authentication database", e );
      }
      if ( m.contains( "ConnectException" ) || m.contains( "UnknownHostException" ) ) {
        return new ConnectorException( Reason.UNREACHABLE, "No MongoDB server could be reached", e );
      }
      if ( m.contains( "SSL" ) || m.contains( "certificate" ) ) {
        return new ConnectorException( Reason.UNREACHABLE, "The TLS connection to MongoDB failed: check the TLS "
          + "setting and the server's certificate", e );
      }
      return new ConnectorException( Reason.TIMEOUT, "No MongoDB server answered in time", e );
    }
    if ( e instanceof MongoSocketOpenException ) {
      for ( Throwable c = e.getCause(); c != null; c = c.getCause() ) {
        if ( c instanceof ConnectException || c instanceof UnknownHostException ) {
          return new ConnectorException( Reason.UNREACHABLE, "No MongoDB server could be reached", e );
        }
      }
    }
    if ( e instanceof MongoSocketException ) {
      return new ConnectorException( Reason.UNREACHABLE, "The connection to MongoDB failed", e );
    }
    int code = e.getCode();
    if ( code == 13 || code == 18 ) {
      // Unauthorized, AuthenticationFailed
      return new ConnectorException( Reason.AUTH, "MongoDB refused: " + safe( e ), e );
    }
    if ( code == 26 ) {
      return new ConnectorException( Reason.NOT_FOUND, "MongoDB answered: " + safe( e ), e );
    }
    if ( e instanceof MongoWriteException || e instanceof MongoBulkWriteException || code == 121 || code == 11000 ) {
      // document validation, duplicate key
      return new ConnectorException( Reason.DATA, "MongoDB refused the write: " + safe( e ), e );
    }
    return new ConnectorException( Reason.OTHER, "MongoDB answered: " + safe( e ), e );
  }

  /** The server's message without the values of the documents it names. */
  static String safe( MongoException e ) {
    String m = e instanceof MongoCommandException c ? c.getErrorMessage() : String.valueOf( e.getMessage() );
    if ( e instanceof MongoBulkWriteException b && !b.getWriteErrors().isEmpty() ) {
      m = b.getWriteErrors().get( 0 ).getMessage();
    } else if ( e instanceof MongoWriteException w ) {
      m = w.getError().getMessage();
    }
    // a duplicate key message quotes the key's value
    int dup = m.indexOf( " dup key:" );
    if ( dup >= 0 ) {
      m = m.substring( 0, dup ) + " (duplicate key)";
    }
    return m.length() > 300 ? m.substring( 0, 300 ) + "…" : m;
  }

  @Override
  public void close() {
    client.close();
  }
}
