package com.crosswalkdata.helix.connectors.bigquery;

import com.google.cloud.bigquery.BigQuery;
import com.google.cloud.bigquery.BigQueryException;
import com.google.cloud.bigquery.Dataset;
import com.google.cloud.bigquery.DatasetId;
import com.google.cloud.bigquery.Field;
import com.google.cloud.bigquery.FieldValueList;
import com.google.cloud.bigquery.Job;
import com.google.cloud.bigquery.JobId;
import com.google.cloud.bigquery.JobInfo;
import com.google.cloud.bigquery.QueryJobConfiguration;
import com.google.cloud.bigquery.QueryParameterValue;
import com.google.cloud.bigquery.Schema;
import com.google.cloud.bigquery.Table;
import com.google.cloud.bigquery.TableId;
import com.google.cloud.bigquery.TableResult;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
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
 * One BigQuery connection. Reads are GoogleSQL queries with the columns, filters and limit pushed down (filter values
 * are positional query parameters, never SQL text); writes are DML in batches, as parameters too. REPLACE deletes then inserts
 * and is not atomic, so the descriptor doesn't list {@code transactions}; UPSERT is a MERGE on the request's keys.
 */
final class BigQuerySession implements ConnectorSession {

  /** A column or table name BigQuery accepts that is safe between backticks. */
  private static final Pattern NAME = Pattern.compile( "^[\\p{L}\\p{N}_ -]{1,300}$" );
  /** At most this many query parameters in one statement (BigQuery allows 10,000). */
  private static final int PARAMS_PER_STATEMENT = 5000;
  private static final long PAGE = 10_000;

  private final BigQuery bq;
  private final String project;
  private final Optional<String> dataset;
  private final Optional<String> location;
  private final Optional<Long> maxBytes;
  private final ConnectorContext context;

  BigQuerySession( BigQuery bq, String project, Optional<String> dataset, Optional<String> location,
                   Optional<Long> maxBytes, ConnectorContext context ) {
    this.bq = bq;
    this.project = project;
    this.dataset = dataset;
    this.location = location;
    this.maxBytes = maxBytes;
    this.context = context;
  }

  @Override
  public void test() {
    run( "SELECT 1", List.of() );
  }

  @Override
  public List<Namespace> namespaces() {
    if ( dataset.isPresent() ) {
      return List.of( Namespace.of( dataset.get() ) );
    }
    List<Namespace> out = new ArrayList<>();
    try {
      for ( Dataset d : bq.listDatasets( project ).iterateAll() ) {
        out.add( Namespace.of( d.getDatasetId().getDataset() ) );
      }
    } catch ( BigQueryException e ) {
      throw failure( e );
    }
    return out;
  }

  @Override
  public List<TableRef> tables( Namespace namespace ) {
    String ds = dataset( namespace );
    List<TableRef> out = new ArrayList<>();
    try {
      for ( Table t : bq.listTables( DatasetId.of( project, ds ) ).iterateAll() ) {
        out.add( new TableRef( Namespace.of( ds ), t.getTableId().getTable() ) );
      }
    } catch ( BigQueryException e ) {
      throw failure( e );
    }
    return out;
  }

  @Override
  public TableSchema describe( TableRef table ) {
    Table t;
    try {
      t = bq.getTable( tableId( table ) );
    } catch ( BigQueryException e ) {
      throw failure( e );
    }
    if ( t == null ) {
      throw new ConnectorException( Reason.NOT_FOUND, "There is no table " + table );
    }
    Schema s = t.getDefinition().getSchema();
    List<Column> columns = new ArrayList<>();
    if ( s != null ) {
      for ( Field f : s.getFields() ) {
        columns.add( Values.column( f ) );
      }
    }
    return new TableSchema( new TableRef( Namespace.of( dataset( table.namespace() ) ), table.name() ), columns );
  }

  @Override
  public RowStream read( TableRef table, ReadRequest request ) {
    TableSchema full = describe( table );
    TableSchema out = full.project( request.columns() );
    List<QueryParameterValue> params = new ArrayList<>();
    StringBuilder sql = new StringBuilder( "SELECT " );
    for ( int i = 0; i < out.columns().size(); i++ ) {
      sql.append( i == 0 ? "" : ", " ).append( quote( out.columns().get( i ).name() ) );
    }
    sql.append( " FROM " ).append( path( full.table() ) );
    List<String> where = new ArrayList<>();
    for ( Filter f : request.filters() ) {
      Column c = full.column( f.column() ).orElseThrow( () -> new ConnectorException( Reason.CONFIG,
        "The table " + full.table() + " has no column " + f.column() ) );
      where.add( Values.condition( quote( c.name() ), c, f, params ) );
    }
    if ( !where.isEmpty() ) {
      sql.append( " WHERE " ).append( String.join( " AND ", where ) );
    }
    long max = context.maxRows();
    long limit = request.limit() == 0 ? max : max == 0 ? request.limit() : Math.min( request.limit(), max );
    if ( limit > 0 ) {
      sql.append( " LIMIT " ).append( limit );
    }
    AtomicBoolean cancelled = new AtomicBoolean();
    Job job = start( sql.toString(), params );
    TableResult result = finish( job );
    Iterator<FieldValueList> it = result.iterateAll().iterator();
    List<Column> cols = out.columns();
    Iterator<Object[]> rows = new Iterator<>() {
      @Override
      public boolean hasNext() {
        if ( cancelled.get() ) {
          return false;
        }
        try {
          return it.hasNext();
        } catch ( BigQueryException e ) {
          throw failure( e );
        }
      }

      @Override
      public Object[] next() {
        FieldValueList r = it.next();
        Object[] row = new Object[ cols.size() ];
        for ( int i = 0; i < row.length; i++ ) {
          row[ i ] = Values.read( r.get( i ), cols.get( i ), result.getSchema().getFields().get( i ) );
        }
        return row;
      }
    };
    RowStream source = Rows.of( out, rows, () -> {
      cancelled.set( true );
      try {
        bq.cancel( job.getJobId() );
      } catch ( RuntimeException ignored ) {
        // the job had finished
      }
    } );
    // the same rows as every other connector, whatever was pushed down
    return Rows.apply( source, new ReadRequest( List.of(), request.filters(), request.limit() ), max );
  }

  @Override
  public WriteResult write( TableRef table, WriteRequest request, RowStream rows ) {
    try ( rows ) {
      TableSchema target = describe( table );
      request.checkAgainst( target );
      List<Column> cols = rows.schema().columns();
      for ( Column c : cols ) {
        if ( target.column( c.name() ).isEmpty() ) {
          throw new ConnectorException( Reason.CONFIG, "The table " + table + " has no column " + c.name() );
        }
      }
      if ( request.mode() == WriteMode.REPLACE ) {
        run( "DELETE FROM " + path( target.table() ) + " WHERE TRUE", List.of() );
      }
      if ( request.mode() == WriteMode.UPSERT ) {
        return new WriteResult( upsert( target, cols, request.keys(), rows ) );
      }
      return new WriteResult( insert( path( target.table() ), target, cols, rows ) );
    }
  }

  private long insert( String into, TableSchema target, List<Column> cols, RowStream rows ) {
    int perBatch = Math.max( 1, Math.min( 1000, PARAMS_PER_STATEMENT / Math.max( 1, cols.size() ) ) );
    StringBuilder head = new StringBuilder( "INSERT INTO " ).append( into ).append( " (" );
    for ( int i = 0; i < cols.size(); i++ ) {
      head.append( i == 0 ? "" : ", " ).append( quote( cols.get( i ).name() ) );
    }
    head.append( ") VALUES " );
    long total = 0;
    List<Object[]> batch = new ArrayList<>();
    for ( Object[] r; ( r = rows.next() ) != null; ) {
      batch.add( r );
      if ( batch.size() == perBatch ) {
        total += insertBatch( head.toString(), target, cols, batch );
        batch.clear();
      }
    }
    if ( !batch.isEmpty() ) {
      total += insertBatch( head.toString(), target, cols, batch );
    }
    return total;
  }

  private long insertBatch( String head, TableSchema target, List<Column> cols, List<Object[]> batch ) {
    List<QueryParameterValue> params = new ArrayList<>();
    StringBuilder sql = new StringBuilder( head );
    for ( int r = 0; r < batch.size(); r++ ) {
      sql.append( r == 0 ? "(" : ", (" );
      for ( int c = 0; c < cols.size(); c++ ) {
        Column to = target.column( cols.get( c ).name() ).orElseThrow();
        params.add( Values.parameter( batch.get( r )[ c ], to ) );
        // typed in the SQL too, so a NULL or a decimal never arrives as STRING (CAST to JSON doesn't exist)
        sql.append( c == 0 ? "" : ", " ).append( to.type() == org.pentaho.helix.connector.spi.PortableType.JSON
          ? "?" : "CAST(? AS " + Values.sqlType( to ).name() + ")" );
      }
      sql.append( ")" );
    }
    run( sql.toString(), params );
    return batch.size();
  }

  /** Loads the rows into a staging table with the target's columns, MERGEs it on the keys, then drops it. */
  private long upsert( TableSchema target, List<Column> cols, List<String> keys, RowStream rows ) {
    TableRef stageRef = new TableRef( target.table().namespace(),
      "_helix_upsert_" + UUID.randomUUID().toString().replace( "-", "" ) );
    String stage = path( stageRef );
    run( "CREATE TABLE " + stage + " OPTIONS (expiration_timestamp = TIMESTAMP_ADD(CURRENT_TIMESTAMP(),"
      + " INTERVAL 1 DAY)) AS SELECT * FROM " + path( target.table() ) + " WHERE FALSE", List.of() );
    try {
      long n = insert( stage, target, cols, rows );
      StringBuilder on = new StringBuilder();
      for ( String k : keys ) {
        on.append( on.length() == 0 ? "" : " AND " ).append( "t." ).append( quote( k ) ).append( " = s." )
          .append( quote( k ) );
      }
      StringBuilder set = new StringBuilder();
      StringBuilder names = new StringBuilder();
      StringBuilder values = new StringBuilder();
      for ( Column c : cols ) {
        String q = quote( c.name() );
        if ( !keys.contains( c.name() ) ) {
          set.append( set.length() == 0 ? "" : ", " ).append( q ).append( " = s." ).append( q );
        }
        names.append( names.length() == 0 ? "" : ", " ).append( q );
        values.append( values.length() == 0 ? "" : ", " ).append( "s." ).append( q );
      }
      run( "MERGE " + path( target.table() ) + " t USING " + stage + " s ON " + on
        + ( set.length() == 0 ? "" : " WHEN MATCHED THEN UPDATE SET " + set )
        + " WHEN NOT MATCHED THEN INSERT (" + names + ") VALUES (" + values + ")", List.of() );
      return n;
    } finally {
      try {
        bq.delete( tableId( stageRef ) );
      } catch ( RuntimeException ignored ) {
        // it expires within a day
      }
    }
  }

  // ---- queries

  private TableResult run( String sql, List<QueryParameterValue> params ) {
    return finish( start( sql, params ) );
  }

  private Job start( String sql, List<QueryParameterValue> params ) {
    QueryJobConfiguration.Builder c = QueryJobConfiguration.newBuilder( sql ).setUseLegacySql( false )
      .setPositionalParameters( params ).setJobTimeoutMs( context.timeout().toMillis() );
    maxBytes.ifPresent( c::setMaximumBytesBilled );
    JobId.Builder id = JobId.newBuilder().setProject( project ).setJob( "helix_" + UUID.randomUUID() );
    location.ifPresent( id::setLocation );
    try {
      return bq.create( JobInfo.of( id.build(), c.build() ) );
    } catch ( BigQueryException e ) {
      throw failure( e );
    }
  }

  private TableResult finish( Job job ) {
    Duration timeout = context.timeout();
    long end = System.nanoTime() + timeout.toNanos();
    try {
      Job done = job;
      while ( !done.isDone() ) {
        if ( System.nanoTime() > end ) {
          bq.cancel( job.getJobId() );
          throw new ConnectorException( Reason.TIMEOUT, "BigQuery didn't answer within " + timeout.toSeconds()
            + " seconds" );
        }
        Thread.sleep( 200 );
        done = done.reload();
        if ( done == null ) {
          throw new ConnectorException( Reason.OTHER, "BigQuery lost the query" );
        }
      }
      if ( done.getStatus() != null && done.getStatus().getError() != null ) {
        throw new ConnectorException( Values.reason( done.getStatus().getError().getReason() ),
          "BigQuery refused the query: " + done.getStatus().getError().getMessage() );
      }
      return done.getQueryResults( BigQuery.QueryResultsOption.pageSize( PAGE ) );
    } catch ( InterruptedException e ) {
      Thread.currentThread().interrupt();
      bq.cancel( job.getJobId() );
      throw new ConnectorException( Reason.TIMEOUT, "The query was stopped" );
    } catch ( BigQueryException e ) {
      throw failure( e );
    }
  }

  // ---- names

  private String dataset( Namespace ns ) {
    if ( ns == null || ns.path().isEmpty() ) {
      return dataset.orElseThrow( () -> new ConnectorException( Reason.CONFIG, "Name the dataset" ) );
    }
    if ( ns.path().size() != 1 || !BigQueryConnector.DATASET.matcher( ns.path().get( 0 ) ).matches() ) {
      throw new ConnectorException( Reason.CONFIG, "A BigQuery namespace is one dataset name" );
    }
    if ( dataset.isPresent() && !dataset.get().equals( ns.path().get( 0 ) ) ) {
      throw new ConnectorException( Reason.CONFIG, "This connection uses only the dataset " + dataset.get() );
    }
    return ns.path().get( 0 );
  }

  private TableId tableId( TableRef t ) {
    return TableId.of( project, dataset( t.namespace() ), name( t.name() ) );
  }

  private String path( TableRef t ) {
    return "`" + project + "." + dataset( t.namespace() ) + "." + name( t.name() ) + "`";
  }

  static String quote( String column ) {
    return "`" + name( column ) + "`";
  }

  static String name( String n ) {
    if ( n == null || !NAME.matcher( n ).matches() ) {
      throw new ConnectorException( Reason.CONFIG, "The name " + n + " can't be used with BigQuery" );
    }
    return n;
  }

  static ConnectorException failure( BigQueryException e ) {
    for ( Throwable c = e; c != null; c = c.getCause() ) {
      if ( c instanceof java.net.SocketTimeoutException ) {
        return new ConnectorException( Reason.TIMEOUT, "BigQuery didn't answer in time", e );
      }
    }
    Reason r = e.getCode() == 401 || e.getCode() == 403 ? Values.reason( e.getReason() ) : e.getCode() == 404 ? Reason.NOT_FOUND : e.getCode() == 0 || e.getCode() >= 500 ? Reason.UNREACHABLE
      : Reason.OTHER;
    return new ConnectorException( r, "BigQuery answered: " + Values.safe( e.getMessage() ), e );
  }

  @Override
  public void close() {
    // the client holds no connection of its own between calls
  }
}
