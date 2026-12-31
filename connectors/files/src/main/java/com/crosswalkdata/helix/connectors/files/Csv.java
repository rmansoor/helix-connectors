package com.crosswalkdata.helix.connectors.files;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.util.ArrayList;
import java.util.List;
import org.pentaho.helix.connector.spi.ConnectorException;
import org.pentaho.helix.connector.spi.ConnectorException.Reason;

/**
 * CSV as RFC 4180 has it: values between a one-character delimiter, quoted with {@code "} when they hold the delimiter, a
 * quote or a line break, a quote inside doubled; lines end with LF or CRLF. A byte-order mark at the start is skipped.
 * A record has at most {@link #MAX_COLUMNS} values, each at most {@link #MAX_VALUE} characters.
 */
final class Csv {

  static final int MAX_COLUMNS = 10_000;
  static final int MAX_VALUE = 16 * 1024 * 1024;

  private Csv() {
  }

  /** Records from a stream, one at a time. */
  static final class Reader implements AutoCloseable {
    private final BufferedReader in;
    private final char delimiter;
    private final String file;
    private boolean first = true;
    private long line = 1;

    Reader( InputStream in, FileTable.Csv options, String file ) {
      this.in = new BufferedReader( new InputStreamReader( in, options.encoding() ), 65536 );
      this.delimiter = options.delimiter();
      this.file = file;
    }

    /** The next record, or null at the end. An empty line is skipped. */
    List<String> next() throws IOException {
      while ( true ) {
        List<String> r = record();
        if ( r == null ) {
          return null;
        }
        if ( !( r.size() == 1 && r.get( 0 ).isEmpty() ) ) {
          return r;
        }
      }
    }

    private List<String> record() throws IOException {
      int ch = in.read();
      if ( first ) {
        first = false;
        if ( ch == '\uFEFF' ) {
          ch = in.read();
        }
      }
      if ( ch == -1 ) {
        return null;
      }
      List<String> out = new ArrayList<>();
      StringBuilder v = new StringBuilder();
      boolean quoted = false;
      boolean wasQuoted = false;
      while ( true ) {
        if ( quoted ) {
          if ( ch == -1 ) {
            throw new ConnectorException( Reason.DATA, "Files: " + file + " ends inside a quoted value (from line " + line
              + ")" );
          }
          if ( ch == '"' ) {
            int nx = in.read();
            if ( nx == '"' ) {
              v.append( '"' );
            } else {
              quoted = false;
              ch = nx;
              continue;
            }
          } else {
            if ( ch == '\n' ) {
              line++;
            }
            v.append( (char) ch );
          }
        } else if ( ch == '"' && v.length() == 0 && !wasQuoted ) {
          quoted = true;
          wasQuoted = true;
        } else if ( ch == delimiter ) {
          add( out, v );
          v.setLength( 0 );
          wasQuoted = false;
        } else if ( ch == '\n' || ch == -1 ) {
          if ( ch == '\n' ) {
            line++;
          }
          if ( v.length() > 0 && v.charAt( v.length() - 1 ) == '\r' && !wasQuoted ) {
            v.setLength( v.length() - 1 );
          }
          add( out, v );
          return out;
        } else if ( ch == '\r' && wasQuoted ) {
          // CR of a CRLF after a closing quote
        } else {
          if ( wasQuoted ) {
            throw new ConnectorException( Reason.DATA, "Files: " + file + " has text after a closing quote on line " + line );
          }
          v.append( (char) ch );
        }
        if ( v.length() > MAX_VALUE ) {
          throw new ConnectorException( Reason.DATA, "Files: a value in " + file + " is longer than " + MAX_VALUE
            + " characters (line " + line + ")" );
        }
        ch = in.read();
      }
    }

    private void add( List<String> out, StringBuilder v ) {
      if ( out.size() >= MAX_COLUMNS ) {
        throw new ConnectorException( Reason.DATA, "Files: a line of " + file + " has more than " + MAX_COLUMNS
          + " values" );
      }
      out.add( v.toString() );
    }

    long line() {
      return line;
    }

    @Override
    public void close() throws IOException {
      in.close();
    }
  }

  /** Records to a stream. */
  static final class Writer2 implements AutoCloseable {
    private final Writer out;
    private final char delimiter;

    Writer2( OutputStream out, FileTable.Csv options ) {
      this.out = new java.io.BufferedWriter( new OutputStreamWriter( out, options.encoding() ), 65536 );
      this.delimiter = options.delimiter();
    }

    void write( List<String> values ) throws IOException {
      for ( int i = 0; i < values.size(); i++ ) {
        if ( i > 0 ) {
          out.write( delimiter );
        }
        String v = values.get( i );
        if ( v.indexOf( delimiter ) >= 0 || v.indexOf( '"' ) >= 0 || v.indexOf( '\n' ) >= 0 || v.indexOf( '\r' ) >= 0
          || ( i == 0 && values.size() == 1 && v.isEmpty() ) ) {
          out.write( '"' );
          out.write( v.replace( "\"", "\"\"" ) );
          out.write( '"' );
        } else {
          out.write( v );
        }
      }
      out.write( "\r\n" );
    }

    @Override
    public void close() throws IOException {
      out.close();
    }
  }
}
