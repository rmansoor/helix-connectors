package com.crosswalkdata.helix.connectors.files;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedReader;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.UUID;
import org.pentaho.helix.connector.spi.Column;
import org.pentaho.helix.connector.spi.ConnectorContext;
import org.pentaho.helix.connector.spi.ConnectorException;
import org.pentaho.helix.connector.spi.ConnectorException.Reason;
import org.pentaho.helix.connector.spi.ConnectorFiles;
import org.pentaho.helix.connector.spi.ConnectorSession;
import org.pentaho.helix.connector.spi.Namespace;
import org.pentaho.helix.connector.spi.PortableType;
import org.pentaho.helix.connector.spi.ReadRequest;
import org.pentaho.helix.connector.spi.RowStream;
import org.pentaho.helix.connector.spi.Rows;
import org.pentaho.helix.connector.spi.TableRef;
import org.pentaho.helix.connector.spi.TableSchema;
import org.pentaho.helix.connector.spi.WriteMode;
import org.pentaho.helix.connector.spi.WriteRequest;
import org.pentaho.helix.connector.spi.WriteResult;

/**
 * One connection's tables. Reads go file by file, lazily, so a limit stops before the next file; Parquet files are
 * copied into the session's own temp folder first (never a path from the user), within the read's {@link Budget}, and
 * deleted as soon as they are read, on failure, and with the folder when the session closes. Writes make one new file
 * per call; REPLACE deletes the table's other files only after the new one is written.
 */
final class FilesSession implements ConnectorSession {

  static final int INFER_ROWS = 1000;
  static final int LIST_PAGE = 1000;

  private final ConnectorFiles files;
  private final Map<String, FileTable> tables = new LinkedHashMap<>();
  private final FilesConnector.Limits limits;
  private final ObjectMapper json;
  private final ConnectorContext context;
  private Path temp;

  FilesSession( ConnectorFiles files, List<FileTable> tables, FilesConnector.Limits limits, ObjectMapper json,
                ConnectorContext context ) {
    this.files = files;
    tables.forEach( t -> this.tables.put( t.name().toLowerCase( Locale.ROOT ), t ) );
    this.limits = limits;
    this.json = json;
    this.context = context;
  }

  private FileTable table( TableRef t ) {
    FileTable f = t.namespace().path().isEmpty() ? tables.get( t.name().toLowerCase( Locale.ROOT ) ) : null;
    if ( f == null ) {
      throw new ConnectorException( Reason.NOT_FOUND, "Files: there is no table " + t.name() );
    }
    return f;
  }

  // ---- browse

  @Override
  public void test() {
    if ( tables.isEmpty() ) {
      files.list( "", null, 1, null );
      return;
    }
    FileTable t = tables.values().iterator().next();
    files.list( t.folder(), t.glob(), 1, null );
  }

  @Override
  public List<Namespace> namespaces() {
    return List.of( Namespace.DEFAULT );
  }

  @Override
  public List<TableRef> tables( Namespace namespace ) {
    return namespace.path().isEmpty() ? tables.values().stream().map( t -> TableRef.of( t.name() ) ).toList() : List.of();
  }

  /** The table's files, in path order, at most maxFiles of them. */
  List<ConnectorFiles.Entry> list( FileTable t ) {
    List<ConnectorFiles.Entry> out = new ArrayList<>();
    String token = null;
    do {
      ConnectorFiles.Listing l = files.list( t.folder(), t.glob(), LIST_PAGE, token );
      for ( ConnectorFiles.Entry e : l.entries() ) {
        if ( !e.folder() ) {
          out.add( e );
          if ( out.size() > limits.maxFiles() ) {
            throw new ConnectorException( Reason.DATA, "Files: " + t.name() + " has more than " + limits.maxFiles()
              + " files, the connection's limit" );
          }
        }
      }
      token = l.nextPage();
    } while ( token != null );
    out.sort( Comparator.comparing( ConnectorFiles.Entry::path ) );
    return out;
  }

  @Override
  public TableSchema describe( TableRef ref ) {
    FileTable t = table( ref );
    TableRef out = TableRef.of( t.name() );
    if ( !t.columns().isEmpty() ) {
      return new TableSchema( out, t.columns() );
    }
    List<ConnectorFiles.Entry> all = list( t );
    if ( all.isEmpty() ) {
      throw new ConnectorException( Reason.CONFIG, "Files: " + t.name() + " has no files to learn its columns from; give "
        + "its columns in the tables setting" );
    }
    Budget budget = budget();
    ConnectorFiles.Entry first = all.get( 0 );
    try {
      return new TableSchema( out, switch ( t.format() ) {
        case PARQUET -> {
          Path local = copy( first, budget );
          try ( ParquetFormat.Reader r = new ParquetFormat.Reader( local, List.of(), first.path(), budget ) ) {
            yield ParquetFormat.columns( r.schema(), first.path() );
          } finally {
            Files.deleteIfExists( local );
          }
        }
        case AVRO -> {
          try ( AvroFormat.Reader r = new AvroFormat.Reader( open( first ), List.of(), first.path(), budget ) ) {
            yield AvroFormat.columns( r.schema(), first.path() );
          }
        }
        case CSV -> {
          try ( Csv.Reader r = new Csv.Reader( open( first ), t.csv(), first.path() ) ) {
            List<String> head = r.next();
            List<Column> cols = new ArrayList<>();
            for ( int i = 0; head != null && i < head.size(); i++ ) {
              String n = t.csv().header() && !head.get( i ).isBlank() ? head.get( i ) : "column" + ( i + 1 );
              cols.add( Column.of( unique( cols, n ), PortableType.STRING ) );
            }
            yield cols;
          }
        }
        case JSON -> {
          List<JsonNode> sample = new ArrayList<>();
          try ( JsonLines r = new JsonLines( open( first ), first.path() ) ) {
            for ( JsonNode n; sample.size() < INFER_ROWS && ( n = r.next() ) != null; ) {
              sample.add( n );
            }
          }
          List<Column> cols = Values.infer( sample );
          if ( cols.isEmpty() ) {
            throw new ConnectorException( Reason.CONFIG, "Files: " + first.path() + " has no rows to learn " + t.name()
              + "'s columns from; give its columns" );
          }
          yield cols;
        }
      } );
    } catch ( IOException e ) {
      throw new ConnectorException( Reason.DATA, "Files: " + first.path() + " couldn't be read ("
        + e.getClass().getSimpleName() + ")" );
    }
  }

  private static String unique( List<Column> cols, String n ) {
    String name = n;
    for ( int i = 2; true; i++ ) {
      String c = name;
      if ( cols.stream().noneMatch( x -> x.name().equalsIgnoreCase( c ) ) ) {
        return name;
      }
      name = n + "_" + i;
    }
  }

  // ---- read

  private Budget budget() {
    return new Budget( limits.maxPage(), limits.maxUncompressed(), limits.maxRead() );
  }

  @Override
  public RowStream read( TableRef ref, ReadRequest request ) {
    FileTable t = table( ref );
    TableSchema schema = describe( ref );
    List<ConnectorFiles.Entry> all = list( t );
    Budget budget = budget();
    FileRows rows = new FileRows( t, schema.columns(), all, budget );
    return Rows.apply( Rows.of( schema, rows, rows::close ), request, context.maxRows() );
  }

  /** The rows of a table's files, one file at a time. */
  private final class FileRows implements Iterator<Object[]> {
    private final FileTable t;
    private final List<Column> columns;
    private final Iterator<ConnectorFiles.Entry> next;
    private final Budget budget;
    private FileReader current;
    private Object[] ahead;

    FileRows( FileTable t, List<Column> columns, List<ConnectorFiles.Entry> all, Budget budget ) {
      this.t = t;
      this.columns = columns;
      this.next = all.iterator();
      this.budget = budget;
    }

    @Override
    public boolean hasNext() {
      while ( ahead == null ) {
        if ( current == null ) {
          if ( !next.hasNext() ) {
            return false;
          }
          current = reader( t, next.next(), columns, budget );
        }
        try {
          ahead = current.next();
        } catch ( RuntimeException e ) {
          close();
          throw e;
        }
        if ( ahead == null ) {
          current.close();
          current = null;
        }
      }
      return true;
    }

    @Override
    public Object[] next() {
      if ( !hasNext() ) {
        throw new NoSuchElementException();
      }
      Object[] r = ahead;
      ahead = null;
      return r;
    }

    void close() {
      if ( current != null ) {
        current.close();
        current = null;
      }
    }
  }

  /** One file's rows; close deletes its temp copy. */
  interface FileReader {
    Object[] next();

    void close();
  }

  private FileReader reader( FileTable t, ConnectorFiles.Entry e, List<Column> columns, Budget budget ) {
    if ( e.size() > limits.maxFile() ) {
      throw new ConnectorException( Reason.DATA, "Files: " + e.path() + " is larger than the connection's file limit ("
        + limits.maxFile() / FilesConnector.MB + " MB)" );
    }
    budget.startFile();
    String file = e.path();
    try {
      switch ( t.format() ) {
        case PARQUET -> {
          Path local = copy( e, budget );
          ParquetFormat.Reader r;
          try {
            r = new ParquetFormat.Reader( local, columns, file, budget );
          } catch ( RuntimeException x ) {
            Files.deleteIfExists( local );
            throw x;
          }
          return new FileReader() {
            public Object[] next() {
              return r.next();
            }

            public void close() {
              quietly( r::close );
              quietly( () -> Files.deleteIfExists( local ) );
            }
          };
        }
        case AVRO -> {
          AvroFormat.Reader r = new AvroFormat.Reader( open( e ), columns, file, budget );
          return new FileReader() {
            public Object[] next() {
              return r.next();
            }

            public void close() {
              quietly( r::close );
            }
          };
        }
        case JSON -> {
          JsonLines r = new JsonLines( open( e ), file );
          return new FileReader() {
            public Object[] next() {
              JsonNode n = r.next();
              if ( n == null ) {
                return null;
              }
              Object[] out = new Object[ columns.size() ];
              for ( int i = 0; i < out.length; i++ ) {
                out[ i ] = Values.fromJson( Values.find( n, columns.get( i ).name() ), columns.get( i ), file, json );
              }
              return out;
            }

            public void close() {
              quietly( r::close );
            }
          };
        }
        default -> {
          Csv.Reader r = new Csv.Reader( open( e ), t.csv(), file );
          int[] at = new int[ columns.size() ];
          if ( t.csv().header() ) {
            List<String> head = r.next();
            for ( int i = 0; i < at.length; i++ ) {
              at[ i ] = indexOf( head, columns.get( i ).name(), i );
            }
          } else {
            for ( int i = 0; i < at.length; i++ ) {
              at[ i ] = i;
            }
          }
          return new FileReader() {
            public Object[] next() {
              List<String> v;
              try {
                v = r.next();
              } catch ( IOException x ) {
                throw new ConnectorException( Reason.DATA, "Files: " + file + " couldn't be read" );
              }
              if ( v == null ) {
                return null;
              }
              Object[] out = new Object[ at.length ];
              for ( int i = 0; i < at.length; i++ ) {
                out[ i ] = at[ i ] < 0 || at[ i ] >= v.size() ? null : Values.fromText( v.get( at[ i ] ), columns.get( i ),
                  file );
              }
              return out;
            }

            public void close() {
              quietly( r::close );
            }
          };
        }
      }
    } catch ( IOException x ) {
      throw new ConnectorException( Reason.DATA, "Files: " + file + " couldn't be read (" + x.getClass().getSimpleName()
        + ")" );
    }
  }

  /** The header's index of a column, or the column's own position when the header doesn't name it (column1...). */
  private static int indexOf( List<String> head, String name, int position ) {
    if ( head != null ) {
      for ( int i = 0; i < head.size(); i++ ) {
        if ( head.get( i ).equalsIgnoreCase( name ) ) {
          return i;
        }
      }
    }
    return name.matches( "column\\d+" ) ? Integer.parseInt( name.substring( 6 ) ) - 1 : -1;
  }

  /** The file's content, refused after the connection's file limit. */
  private InputStream open( ConnectorFiles.Entry e ) {
    InputStream in = files.read( e.path() );
    long max = limits.maxFile();
    return new FilterInputStream( in ) {
      private long read;

      private void count( long n ) {
        read += n;
        if ( read > max ) {
          throw new ConnectorException( Reason.DATA, "Files: " + e.path() + " is larger than the connection's file "
            + "limit (" + max / FilesConnector.MB + " MB)" );
        }
      }

      @Override
      public int read() throws IOException {
        int b = super.read();
        if ( b >= 0 ) {
          count( 1 );
        }
        return b;
      }

      @Override
      public int read( byte[] b, int off, int len ) throws IOException {
        int n = super.read( b, off, len );
        if ( n > 0 ) {
          count( n );
        }
        return n;
      }
    };
  }

  /** A copy of the file in the session's temp folder, counted against the read's budget. */
  private Path copy( ConnectorFiles.Entry e, Budget budget ) throws IOException {
    Path local = tempFolder().resolve( UUID.randomUUID() + ".part" );
    try ( InputStream in = open( e ); OutputStream out = Files.newOutputStream( local ) ) {
      byte[] buf = new byte[ 65536 ];
      for ( int n; ( n = in.read( buf ) ) > 0; ) {
        budget.copy( n );
        out.write( buf, 0, n );
      }
    } catch ( IOException | RuntimeException x ) {
      Files.deleteIfExists( local );
      throw x;
    }
    return local;
  }

  /** The session's own temp folder: made on first use, readable only by this account where the file system allows. */
  synchronized Path tempFolder() throws IOException {
    if ( temp == null ) {
      try {
        temp = Files.createTempDirectory( "helix-files-", PosixFilePermissions.asFileAttribute(
          PosixFilePermissions.fromString( "rwx------" ) ) );
      } catch ( UnsupportedOperationException e ) {
        temp = Files.createTempDirectory( "helix-files-" );
      }
    }
    return temp;
  }

  // ---- write

  @Override
  public WriteResult write( TableRef table, WriteMode mode, RowStream rows ) {
    return write( table, WriteRequest.of( mode ), rows );
  }

  @Override
  public WriteResult write( TableRef ref, WriteRequest request, RowStream rows ) {
    try ( rows ) {
      FileTable t = table( ref );
      if ( request.mode() == WriteMode.UPSERT ) {
        throw new ConnectorException( Reason.UNSUPPORTED, "Files: files have no keys, so " + t.name() + " can't be "
          + "upserted; append or replace it" );
      }
      List<ConnectorFiles.Entry> before = request.mode() == WriteMode.REPLACE ? list( t ) : List.of();
      Path local = tempFolder().resolve( UUID.randomUUID() + ".out" );
      long n;
      String written = null;
      try {
        n = writeLocal( t, rows, local );
        if ( n > 0 ) {
          long size = Files.size( local );
          if ( size > limits.maxFile() ) {
            throw new ConnectorException( Reason.DATA, "Files: the new file of " + t.name() + " would be larger than the "
              + "connection's file limit (" + limits.maxFile() / FilesConnector.MB + " MB)" );
          }
          written = ( t.folder().isEmpty() ? "" : t.folder() + "/" ) + "part-" + Instant.now().toEpochMilli() + "-"
            + UUID.randomUUID() + t.format().extension;
          try ( InputStream in = Files.newInputStream( local ) ) {
            files.write( written, in, size, false );
          }
        }
      } finally {
        Files.deleteIfExists( local );
      }
      // the table's old files go only after the new one is there: a failed write deletes nothing
      for ( ConnectorFiles.Entry e : before ) {
        if ( !e.path().equals( written ) ) {
          files.delete( e.path() );
        }
      }
      return new WriteResult( n );
    } catch ( IOException e ) {
      throw new ConnectorException( Reason.OTHER, "Files: the new file couldn't be made (" + e.getClass().getSimpleName()
        + ")" );
    }
  }

  private long writeLocal( FileTable t, RowStream rows, Path local ) throws IOException {
    List<Column> columns = rows.schema().columns();
    switch ( t.format() ) {
      case PARQUET -> {
        return ParquetFormat.write( local, columns, rows, t.compression(), budget() );
      }
      case AVRO -> {
        try ( OutputStream out = Files.newOutputStream( local ) ) {
          return AvroFormat.write( out, columns, rows, t.compression() );
        }
      }
      case JSON -> {
        long n = 0;
        try ( OutputStream out = new java.io.BufferedOutputStream( Files.newOutputStream( local ) ) ) {
          for ( Object[] row; ( row = rows.next() ) != null; ) {
            Rows.check( rows.schema(), row );
            out.write( json.writeValueAsBytes( Values.object( columns, row, json ) ) );
            out.write( '\n' );
            n++;
          }
        }
        return n;
      }
      default -> {
        long n = 0;
        try ( Csv.Writer2 w = new Csv.Writer2( Files.newOutputStream( local ), t.csv() ) ) {
          if ( t.csv().header() ) {
            w.write( columns.stream().map( Column::name ).toList() );
          }
          for ( Object[] row; ( row = rows.next() ) != null; ) {
            Rows.check( rows.schema(), row );
            List<String> v = new ArrayList<>();
            for ( Object o : row ) {
              v.add( Values.toText( o ) );
            }
            w.write( v );
            n++;
          }
        }
        return n;
      }
    }
  }

  // ---- close

  @Override
  public synchronized void close() {
    if ( temp != null ) {
      try {
        Files.walkFileTree( temp, new SimpleFileVisitor<>() {
          @Override
          public FileVisitResult visitFile( Path file, BasicFileAttributes attrs ) throws IOException {
            Files.deleteIfExists( file );
            return FileVisitResult.CONTINUE;
          }

          @Override
          public FileVisitResult postVisitDirectory( Path dir, IOException exc ) throws IOException {
            Files.deleteIfExists( dir );
            return FileVisitResult.CONTINUE;
          }
        } );
      } catch ( IOException e ) {
        // left to the system's temp clean-up
      }
      temp = null;
    }
  }

  /** The session's temp folder, if made (tests). */
  synchronized Path tempIfMade() {
    return temp;
  }

  private interface Io {
    void run() throws Exception;
  }

  private static void quietly( Io io ) {
    try {
      io.run();
    } catch ( Exception e ) {
      // closing a reader or deleting a copy: nothing more to do
    }
  }

  /** JSON lines: one JSON object per line, each line at most {@link Csv#MAX_VALUE} characters; blank lines skipped. */
  final class JsonLines implements AutoCloseable {
    private final BufferedReader in;
    private final String file;
    private long line;

    JsonLines( InputStream in, String file ) {
      this.in = new BufferedReader( new InputStreamReader( in, StandardCharsets.UTF_8 ), 65536 );
      this.file = file;
    }

    JsonNode next() {
      try {
        while ( true ) {
          StringBuilder b = new StringBuilder();
          int ch;
          while ( ( ch = in.read() ) != -1 && ch != '\n' ) {
            b.append( (char) ch );
            if ( b.length() > Csv.MAX_VALUE ) {
              throw new ConnectorException( Reason.DATA, "Files: line " + ( line + 1 ) + " of " + file + " is longer than "
                + Csv.MAX_VALUE + " characters" );
            }
          }
          if ( ch == -1 && b.length() == 0 ) {
            return null;
          }
          line++;
          String s = b.toString().strip();
          if ( s.isEmpty() ) {
            continue;
          }
          JsonNode n;
          try {
            n = json.readTree( s );
          } catch ( IOException e ) {
            throw new ConnectorException( Reason.DATA, "Files: line " + line + " of " + file + " isn't JSON" );
          }
          if ( !n.isObject() ) {
            throw new ConnectorException( Reason.DATA, "Files: line " + line + " of " + file + " isn't a JSON object" );
          }
          return n;
        }
      } catch ( IOException e ) {
        throw new UncheckedIOException( e );
      }
    }

    @Override
    public void close() throws IOException {
      in.close();
    }
  }
}
