package com.crosswalkdata.helix.connectors.files;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.pentaho.helix.connector.spi.Column;
import org.pentaho.helix.connector.spi.ConnectorException;
import org.pentaho.helix.connector.spi.ConnectorException.Reason;
import org.pentaho.helix.connector.spi.ConnectorFiles;
import org.pentaho.helix.connector.spi.PortableType;

/**
 * One table: every file matching {@code glob} directly in {@code folder} of the VFS connection, all in one format with
 * the same columns.
 *
 * @param columns empty: from the first file (Parquet and Avro: its schema; CSV: its header, as text; JSON: learned)
 */
record FileTable( String name, String folder, String glob, Format format, List<Column> columns, Csv csv,
                  String compression ) {

  enum Format {
    CSV( "*.csv", ".csv" ), JSON( "*.json*", ".jsonl" ), PARQUET( "*.parquet", ".parquet" ), AVRO( "*.avro", ".avro" );

    final String glob;
    final String extension;

    Format( String glob, String extension ) {
      this.glob = glob;
      this.extension = extension;
    }
  }

  /** CSV options: one character between values, a header line or not, and the text's character set. */
  record Csv( char delimiter, boolean header, Charset encoding ) {
    static final Csv DEFAULT = new Csv( ',', true, StandardCharsets.UTF_8 );
  }

  static final int MAX_TABLES = 1000;
  private static final Set<String> KEYS = Set.of( "name", "folder", "glob", "format", "columns", "csv", "compression" );

  static List<FileTable> parseAll( String json, ObjectMapper mapper ) {
    if ( json == null || json.isBlank() ) {
      return List.of();
    }
    JsonNode root;
    try {
      root = mapper.readTree( json );
    } catch ( Exception e ) {
      throw new ConnectorException( Reason.CONFIG, "Files: the tables setting isn't valid JSON ("
        + e.getClass().getSimpleName() + ")" );
    }
    if ( !root.isArray() || root.size() > MAX_TABLES ) {
      throw new ConnectorException( Reason.CONFIG, "Files: the tables setting must be a JSON list of at most " + MAX_TABLES
        + " tables" );
    }
    List<FileTable> out = new ArrayList<>();
    Set<String> names = new HashSet<>();
    for ( JsonNode n : root ) {
      FileTable t = parse( n );
      if ( !names.add( t.name().toLowerCase( Locale.ROOT ) ) ) {
        throw new ConnectorException( Reason.CONFIG, "Files: the table " + t.name() + " is named twice" );
      }
      out.add( t );
    }
    return out;
  }

  static FileTable parse( JsonNode n ) {
    if ( !n.isObject() ) {
      throw new ConnectorException( Reason.CONFIG, "Files: each table must be a JSON object" );
    }
    String name = text( n, "name" );
    if ( name == null || name.isBlank() || name.length() > 128 || name.chars().anyMatch( Character::isISOControl ) ) {
      throw new ConnectorException( Reason.CONFIG, "Files: each table needs a name (up to 128 printable characters)" );
    }
    String where = "Files: the table " + name;
    for ( Iterator<String> it = n.fieldNames(); it.hasNext(); ) {
      String f = it.next();
      if ( !KEYS.contains( f ) ) {
        throw new ConnectorException( Reason.CONFIG, where + " has an unknown setting \"" + f.replaceAll( "\\p{Cntrl}", "?" )
          + "\"" );
      }
    }
    String folder = ConnectorFiles.checkedPath( text( n, "folder" ) == null ? "" : text( n, "folder" ), true );
    Format format;
    try {
      format = Format.valueOf( String.valueOf( text( n, "format" ) ).toUpperCase( Locale.ROOT ) );
    } catch ( IllegalArgumentException e ) {
      throw new ConnectorException( Reason.CONFIG, where + ": format must be csv, json, parquet or avro" );
    }
    String glob = text( n, "glob" );
    if ( glob == null ) {
      glob = format.glob;
    }
    if ( glob.isBlank() || glob.length() > 200 || glob.contains( "/" ) || glob.contains( "\\" )
      || glob.chars().anyMatch( Character::isISOControl ) ) {
      throw new ConnectorException( Reason.CONFIG, where + ": glob is a file name with * and ?, no / or \\" );
    }
    List<Column> columns = new ArrayList<>();
    JsonNode cols = n.get( "columns" );
    if ( cols != null && !cols.isNull() ) {
      if ( !cols.isArray() ) {
        throw new ConnectorException( Reason.CONFIG, where + ": columns must be a JSON list" );
      }
      Set<String> seen = new HashSet<>();
      for ( JsonNode c : cols ) {
        String cn = text( c, "name" );
        PortableType type = PortableType.fromJson( c.path( "type" ).asText( "string" ) );
        if ( cn == null || cn.isBlank() || cn.length() > 256 || type == null || !seen.add( cn.toLowerCase( Locale.ROOT ) ) ) {
          throw new ConnectorException( Reason.CONFIG, where + ": each column needs a unique name and a type (string, "
            + "integer, decimal, double, boolean, date, timestamp, timestamp-tz, binary or json)" );
        }
        int precision = c.path( "precision" ).asInt( 0 );
        int scale = c.path( "scale" ).asInt( 0 );
        if ( precision < 0 || precision > 38 || scale < 0 || scale > Math.max( precision, 0 ) && precision > 0 ) {
          throw new ConnectorException( Reason.CONFIG, where + ": the column " + cn + " has a bad precision or scale" );
        }
        columns.add( new Column( cn, type, precision, precision == 0 ? 0 : scale, true ) );
      }
    }
    Csv csv = Csv.DEFAULT;
    JsonNode c = n.get( "csv" );
    if ( c != null && !c.isNull() ) {
      if ( format != Format.CSV || !c.isObject() ) {
        throw new ConnectorException( Reason.CONFIG, where + ": csv options are for format csv, as an object" );
      }
      String d = c.path( "delimiter" ).asText( "," );
      if ( d.equals( "\\t" ) || d.equals( "tab" ) ) {
        d = "\t";
      }
      if ( d.length() != 1 || d.equals( "\"" ) || d.equals( "\n" ) || d.equals( "\r" ) ) {
        throw new ConnectorException( Reason.CONFIG, where + ": the CSV delimiter is one character (not a quote or a line "
          + "break)" );
      }
      Charset cs;
      try {
        cs = Charset.forName( c.path( "encoding" ).asText( "UTF-8" ) );
      } catch ( RuntimeException e ) {
        throw new ConnectorException( Reason.CONFIG, where + ": unknown CSV encoding" );
      }
      csv = new Csv( d.charAt( 0 ), c.path( "header" ).asBoolean( true ), cs );
    }
    String compression = text( n, "compression" );
    if ( compression != null ) {
      compression = compression.toUpperCase( Locale.ROOT );
      Set<String> ok = format == Format.PARQUET ? Set.of( "NONE", "SNAPPY", "ZSTD", "GZIP", "LZ4_RAW" )
        : format == Format.AVRO ? Set.of( "NONE", "SNAPPY", "ZSTANDARD", "DEFLATE" ) : Set.of( "NONE" );
      if ( !ok.contains( compression ) ) {
        throw new ConnectorException( Reason.CONFIG, where + ": compression for " + format.name().toLowerCase( Locale.ROOT )
          + " is one of " + new java.util.TreeSet<>( ok ) );
      }
    }
    return new FileTable( name.trim(), folder, glob, format, List.copyOf( columns ), csv, compression );
  }

  private static String text( JsonNode n, String f ) {
    JsonNode v = n.get( f );
    return v == null || v.isNull() ? null : v.isValueNode() ? v.asText() : null;
  }
}
