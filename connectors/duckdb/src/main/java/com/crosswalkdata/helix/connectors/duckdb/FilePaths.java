/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */
package com.crosswalkdata.helix.connectors.duckdb;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * CWBA-1369: a relative file path in SQL ({@code read_parquet('orders.parquet')}) means a file in the connection's
 * files folder. DuckDB 2.0.1 can't do this with its settings alone: {@code allowed_directories} checks a path as
 * written, before {@code file_search_path} resolves it, and allowing relative paths lets one fall back to the server
 * process's working directory. So before DuckDB sees a statement, each relative path in a file position is replaced
 * by the absolute path inside the files folder, and nothing else in the SQL changes.
 *
 * <p>File positions are found by DuckDB's own parser ({@code json_serialize_sql}, which gives each constant's place),
 * never by text matching: the first argument, a string or a list of strings, of a file function
 * ({@link #FILE_FUNCTIONS}), and {@code FROM 'file'}. The parser reads SELECT statements only, so a small lexer
 * (the same SQL reading as {@link SecretGuard}) finds the path of {@code COPY … TO|FROM '…'} and the query inside
 * {@code COPY (…) TO}, {@code CREATE … AS}, {@code INSERT INTO …}, {@code PREPARE … AS}, {@code EXPLAIN},
 * {@code DESCRIBE} and {@code SUMMARIZE}. Each place the parser names must be exactly one string in the lexer's
 * reading, or it is left alone.
 *
 * <p>A relative path that leaves the folder ({@code ..}) is refused, and so is one whose existing part leads outside
 * through a link. Absolute paths, URLs and {@code ~} paths are left to DuckDB, whose {@code allowed_directories}
 * still guard them. Whatever isn't rewritten (a path given as a parameter, a statement shape not listed) reaches
 * DuckDB as written, and DuckDB refuses a relative path as before.
 */
final class FilePaths {

  /** DuckDB functions whose first argument is a file path, a glob or a list of them. */
  static final Set<String> FILE_FUNCTIONS = Set.of( "read_parquet", "parquet_scan", "read_csv", "read_csv_auto",
    "read_json", "read_json_auto", "read_json_objects", "read_json_objects_auto", "read_ndjson", "read_ndjson_auto",
    "read_ndjson_objects", "read_text", "read_blob", "glob", "parquet_metadata", "parquet_schema",
    "parquet_file_metadata", "parquet_kv_metadata", "sniff_csv", "read_xlsx", "delta_scan", "iceberg_scan" );

  private static final Set<String> QUERY_STARTS = Set.of( "SELECT", "WITH", "FROM", "VALUES", "TABLE" );
  private static final Pattern URL = Pattern.compile( "^[A-Za-z][A-Za-z0-9+.-]*://.*", Pattern.DOTALL );
  private static final Pattern DRIVE = Pattern.compile( "^[A-Za-z]:[\\\\/].*", Pattern.DOTALL );

  /** Reads one statement into {@code json_serialize_sql}'s JSON. */
  interface Parser extends AutoCloseable {
    String serialize( String sql ) throws SQLException;

    @Override
    default void close() throws SQLException {
    }
  }

  /** Rewrites a statement's relative paths; closed with its connection. */
  interface Rewriter extends AutoCloseable {
    String rewrite( String sql ) throws SQLException;

    @Override
    void close();
  }

  private final Path folder;
  private final Path realFolder;
  private final Parser parser;

  private FilePaths( Path folder, Parser parser ) throws SQLException {
    this.folder = folder.toAbsolutePath().normalize();
    this.parser = parser;
    try {
      this.realFolder = this.folder.toRealPath();
    } catch ( IOException e ) {
      throw new SQLException( "DuckDB: the files folder can't be read", "58030", e );
    }
  }

  /**
   * The rewriter for a connection whose files folder is {@code folder}, with its own parser (closed when the rewriter
   * is: a parser kept open after its connection would hold the connector's class loader); null when the connection
   * has no files folder (nothing changes).
   */
  static Rewriter forFolder( Path folder, Parser parser ) throws SQLException {
    if ( folder == null ) {
      return null;
    }
    FilePaths p = new FilePaths( folder, parser );
    return new Rewriter() {
      @Override
      public String rewrite( String sql ) throws SQLException {
        return p.rewrite( sql );
      }

      @Override
      public void close() {
        try {
          parser.close();
        } catch ( Exception e ) {
          // the parser's in-memory DuckDB holds nothing worth reporting
        }
      }
    };
  }

  /** {@code sql} with its relative file paths made absolute inside the files folder. */
  String rewrite( String sql ) throws SQLException {
    if ( sql == null ) {
      return null;
    }
    List<Tok> toks = lex( sql );
    if ( toks.stream().noneMatch( t -> t.kind == Kind.STRING && relative( t.value ) ) ) {
      return sql;
    }
    Map<Integer, Edit> edits = new LinkedHashMap<>();
    int s = 0;
    for ( int i = 0; i <= toks.size(); i++ ) {
      if ( i == toks.size() || toks.get( i ).is( ';' ) ) {
        statement( sql, toks.subList( s, i ), edits );
        s = i + 1;
      }
    }
    if ( edits.isEmpty() ) {
      return sql;
    }
    StringBuilder out = new StringBuilder( sql );
    List<Edit> sorted = new ArrayList<>( edits.values() );
    sorted.sort( Comparator.comparingInt( Edit::start ).reversed() );
    for ( Edit e : sorted ) {
      out.replace( e.start, e.end, e.text );
    }
    return out.toString();
  }

  private void statement( String sql, List<Tok> t, Map<Integer, Edit> edits ) throws SQLException {
    if ( t.isEmpty() ) {
      return;
    }
    String first = t.get( 0 ).word();
    switch ( first ) {
      case "COPY" -> copy( sql, t, edits );
      case "EXPLAIN" -> {
        int i = 1;
        if ( i < t.size() && "ANALYZE".equals( t.get( i ).word() ) ) {
          i++;
        }
        statement( sql, t.subList( i, t.size() ), edits );
      }
      case "DESCRIBE", "SUMMARIZE" -> statement( sql, t.subList( 1, t.size() ), edits );
      case "PREPARE" -> {
        int as = top( t, 1, "AS" );
        if ( as >= 0 ) {
          statement( sql, t.subList( as + 1, t.size() ), edits );
        }
      }
      case "CREATE" -> {
        int as = top( t, 1, "AS" );
        if ( as >= 0 && as + 1 < t.size() && ( QUERY_STARTS.contains( t.get( as + 1 ).word() ) || t.get( as + 1 )
          .is( '(' ) ) ) {
          query( sql, t.subList( as + 1, t.size() ), edits );
        }
      }
      case "INSERT" -> {
        for ( int i = 1, depth = 0; i < t.size(); i++ ) {
          depth += t.get( i ).is( '(' ) ? 1 : t.get( i ).is( ')' ) ? -1 : 0;
          if ( depth == 0 && QUERY_STARTS.contains( t.get( i ).word() ) && !"TABLE".equals( t.get( i ).word() ) ) {
            query( sql, t.subList( i, t.size() ), edits );
            break;
          }
        }
      }
      default -> query( sql, t, edits );
    }
  }

  /** {@code COPY table [(columns)] TO|FROM 'path'} and {@code COPY (query) TO 'path'}. */
  private void copy( String sql, List<Tok> t, Map<Integer, Edit> edits ) throws SQLException {
    int i = 1;
    if ( i < t.size() && t.get( i ).is( '(' ) ) {
      int close = closing( t, i );
      if ( close < 0 ) {
        return;
      }
      query( sql, t.subList( i + 1, close ), edits );
      i = close + 1;
    }
    for ( int depth = 0; i < t.size(); i++ ) {
      Tok k = t.get( i );
      depth += k.is( '(' ) ? 1 : k.is( ')' ) ? -1 : 0;
      if ( depth == 0 && ( "TO".equals( k.word() ) || "FROM".equals( k.word() ) ) ) {
        if ( i + 1 < t.size() && t.get( i + 1 ).kind == Kind.STRING ) {
          path( t.get( i + 1 ), edits );
        }
        return;
      }
    }
  }

  /** A query the parser reads: each file position it names, that is one string of the lexer's, is a path. */
  private void query( String sql, List<Tok> t, Map<Integer, Edit> edits ) throws SQLException {
    if ( t.isEmpty() ) {
      return;
    }
    int from = t.get( 0 ).start;
    int to = t.get( t.size() - 1 ).end;
    String part = sql.substring( from, to );
    Object tree = Json.parse( parser.serialize( part ) );
    if ( !( tree instanceof Map<?, ?> m ) || !Boolean.FALSE.equals( m.get( "error" ) ) ) {
      return;
    }
    List<long[]> places = new ArrayList<>();
    walk( tree, places );
    byte[] bytes = part.getBytes( StandardCharsets.UTF_8 );
    for ( long[] p : places ) {
      if ( p[ 0 ] < 0 || p[ 1 ] <= 0 || p[ 0 ] + p[ 1 ] > bytes.length ) {
        continue;
      }
      int start = from + chars( bytes, (int) p[ 0 ] );
      int end = from + chars( bytes, (int) ( p[ 0 ] + p[ 1 ] ) );
      for ( Tok k : t ) {
        if ( k.kind == Kind.STRING && k.start == start && k.end == end ) {
          path( k, edits );
        }
      }
    }
  }

  /** The places (byte offset, byte length) of file paths in a serialized statement. */
  private static void walk( Object n, List<long[]> places ) {
    if ( n instanceof List<?> l ) {
      l.forEach( x -> walk( x, places ) );
      return;
    }
    if ( !( n instanceof Map<?, ?> m ) ) {
      return;
    }
    Object type = m.get( "type" );
    if ( "TABLE_FUNCTION".equals( type ) && m.get( "function" ) instanceof Map<?, ?> f
      && f.get( "function_name" ) instanceof String name && "".equals( f.get( "schema" ) )
      && FILE_FUNCTIONS.contains( name.toLowerCase( Locale.ROOT ) ) && f.get( "arguments" ) instanceof List<?> args ) {
      for ( Object a : args ) {
        if ( a instanceof Map<?, ?> arg && "".equals( arg.get( "name" ) ) ) {
          constants( arg.get( "expression" ), places );
          break;
        }
      }
    }
    if ( "BASE_TABLE".equals( type ) && "".equals( m.get( "schema_name" ) ) && "".equals( m.get( "catalog_name" ) ) ) {
      place( m, places );
    }
    m.values().forEach( x -> walk( x, places ) );
  }

  /** A string constant, or each one of a list of them. */
  private static void constants( Object e, List<long[]> places ) {
    if ( !( e instanceof Map<?, ?> m ) ) {
      return;
    }
    if ( "CONSTANT".equals( m.get( "class" ) ) && m.get( "literal" ) instanceof Map<?, ?> lit
      && "STRING".equals( lit.get( "kind" ) ) ) {
      place( m, places );
    } else if ( "FUNCTION".equals( m.get( "class" ) ) && "list_value".equals( m.get( "function_name" ) )
      && m.get( "arguments" ) instanceof List<?> items ) {
      for ( Object i : items ) {
        if ( i instanceof Map<?, ?> a ) {
          constants( a.containsKey( "expression" ) ? a.get( "expression" ) : a, places );
        }
      }
    }
  }

  private static void place( Map<?, ?> m, List<long[]> places ) {
    if ( m.get( "query_location" ) instanceof Number at && m.get( "query_location_length" ) instanceof Number len
      && at instanceof Long && len instanceof Long ) {
      places.add( new long[] { at.longValue(), len.longValue() } );
    }
  }

  /** The string {@code k} as a path in the files folder, when it is relative. */
  private void path( Tok k, Map<Integer, Edit> edits ) throws SQLException {
    if ( !relative( k.value ) ) {
      return;
    }
    Path p = resolve( k.value );
    edits.put( k.start, new Edit( k.start, k.end, "'" + p.toString().replace( "'", "''" ) + "'" ) );
  }

  Path resolve( String relative ) throws SQLException {
    Path p;
    try {
      p = folder.resolve( relative ).normalize();
    } catch ( InvalidPathException e ) {
      throw new SQLException( "DuckDB: '" + relative + "' isn't a file path", "22023" );
    }
    if ( !p.startsWith( folder ) ) {
      throw outside( relative );
    }
    // the part before the first wildcard, then its deepest part that exists: a link there must not lead outside
    int wild = firstWildcard( relative );
    Path fixed = wild < 0 ? p : folder.resolve( relative.substring( 0, wild ) ).normalize();
    if ( !fixed.startsWith( folder ) ) {
      throw outside( relative );
    }
    Path existing = fixed;
    while ( existing != null && existing.startsWith( folder ) && !Files.exists( existing ) ) {
      existing = existing.getParent();
    }
    if ( existing != null && existing.startsWith( folder ) ) {
      try {
        if ( !existing.toRealPath().startsWith( realFolder ) ) {
          throw outside( relative );
        }
      } catch ( IOException e ) {
        throw new SQLException( "DuckDB: '" + relative + "' can't be read", "58030", e );
      }
    }
    return p;
  }

  private static int firstWildcard( String s ) {
    for ( int i = 0; i < s.length(); i++ ) {
      char c = s.charAt( i );
      if ( c == '*' || c == '?' || c == '[' || c == '{' ) {
        return i;
      }
    }
    return -1;
  }

  private static SQLException outside( String relative ) {
    return new SQLException( "DuckDB: '" + relative + "' leads outside the connection's files folder", "42501" );
  }

  /** A path that means a file in the files folder: not absolute, not a URL, not {@code ~}. */
  static boolean relative( String v ) {
    return v != null && !v.isEmpty() && !v.startsWith( "/" ) && !v.startsWith( "\\" ) && !v.startsWith( "~" )
      && !URL.matcher( v ).matches() && !DRIVE.matcher( v ).matches();
  }

  /** The number of characters in the first {@code n} UTF-8 bytes. */
  private static int chars( byte[] utf8, int n ) {
    return new String( utf8, 0, n, StandardCharsets.UTF_8 ).length();
  }

  private static int top( List<Tok> t, int from, String word ) {
    for ( int i = from, depth = 0; i < t.size(); i++ ) {
      depth += t.get( i ).is( '(' ) ? 1 : t.get( i ).is( ')' ) ? -1 : 0;
      if ( depth == 0 && word.equals( t.get( i ).word() ) ) {
        return i;
      }
    }
    return -1;
  }

  private static int closing( List<Tok> t, int open ) {
    for ( int i = open, depth = 0; i < t.size(); i++ ) {
      depth += t.get( i ).is( '(' ) ? 1 : t.get( i ).is( ')' ) ? -1 : 0;
      if ( depth == 0 ) {
        return i;
      }
    }
    return -1;
  }

  // ---- lexer: DuckDB's reading of strings, quoted names, dollar quotes and comments (as SecretGuard) ----

  enum Kind { WORD, STRING, NAME, PUNCT }

  record Tok( Kind kind, int start, int end, String value ) {
    boolean is( char c ) {
      return kind == Kind.PUNCT && value.charAt( 0 ) == c;
    }

    String word() {
      return kind == Kind.WORD ? value : "";
    }
  }

  private record Edit( int start, int end, String text ) { }

  static List<Tok> lex( String sql ) throws SQLException {
    List<Tok> out = new ArrayList<>();
    int n = sql.length();
    int i = 0;
    while ( i < n ) {
      char c = sql.charAt( i );
      int s = i;
      if ( c == '-' && i + 1 < n && sql.charAt( i + 1 ) == '-' ) {
        while ( i < n && sql.charAt( i ) != '\n' ) {
          i++;
        }
      } else if ( c == '/' && i + 1 < n && sql.charAt( i + 1 ) == '*' ) {
        int depth = 1;
        i += 2;
        while ( depth > 0 ) {
          if ( i + 1 >= n ) {
            throw open();
          }
          if ( sql.charAt( i ) == '/' && sql.charAt( i + 1 ) == '*' ) {
            depth++;
            i += 2;
          } else if ( sql.charAt( i ) == '*' && sql.charAt( i + 1 ) == '/' ) {
            depth--;
            i += 2;
          } else {
            i++;
          }
        }
      } else if ( ( c == 'e' || c == 'E' ) && i + 1 < n && sql.charAt( i + 1 ) == '\''
        && ( i == 0 || !Character.isLetterOrDigit( sql.charAt( i - 1 ) ) && sql.charAt( i - 1 ) != '_' ) ) {
        StringBuilder v = new StringBuilder();
        i += 2;
        while ( true ) {
          if ( i >= n ) {
            throw open();
          }
          char d = sql.charAt( i );
          if ( d == '\\' && i + 1 < n ) {
            char x = sql.charAt( i + 1 );
            v.append( x == 'n' ? '\n' : x == 't' ? '\t' : x == 'r' ? '\r' : x );
            i += 2;
          } else if ( d == '\'' ) {
            if ( i + 1 < n && sql.charAt( i + 1 ) == '\'' ) {
              v.append( '\'' );
              i += 2;
            } else {
              i++;
              break;
            }
          } else {
            v.append( d );
            i++;
          }
        }
        out.add( new Tok( Kind.STRING, s, i, v.toString() ) );
      } else if ( c == '\'' || c == '"' ) {
        StringBuilder v = new StringBuilder();
        i++;
        while ( true ) {
          if ( i >= n ) {
            throw open();
          }
          char d = sql.charAt( i );
          if ( d == c ) {
            if ( i + 1 < n && sql.charAt( i + 1 ) == c ) {
              v.append( c );
              i += 2;
            } else {
              i++;
              break;
            }
          } else {
            v.append( d );
            i++;
          }
        }
        out.add( new Tok( c == '\'' ? Kind.STRING : Kind.NAME, s, i, v.toString() ) );
      } else if ( c == '$' && dollarTag( sql, i ) != null ) {
        String tag = dollarTag( sql, i );
        int end = sql.indexOf( tag, i + tag.length() );
        if ( end < 0 ) {
          throw open();
        }
        i = end + tag.length();
        out.add( new Tok( Kind.STRING, s, i, sql.substring( s + tag.length(), end ) ) );
      } else if ( Character.isLetter( c ) || c == '_' ) {
        while ( i < n && ( Character.isLetterOrDigit( sql.charAt( i ) ) || sql.charAt( i ) == '_'
          || sql.charAt( i ) == '$' ) ) {
          i++;
        }
        out.add( new Tok( Kind.WORD, s, i, sql.substring( s, i ).toUpperCase( Locale.ROOT ) ) );
      } else if ( Character.isWhitespace( c ) ) {
        i++;
      } else {
        i++;
        out.add( new Tok( Kind.PUNCT, s, i, String.valueOf( c ) ) );
      }
    }
    return out;
  }

  private static String dollarTag( String sql, int i ) {
    int j = i + 1;
    while ( j < sql.length() && ( Character.isLetterOrDigit( sql.charAt( j ) ) || sql.charAt( j ) == '_' ) ) {
      j++;
    }
    if ( j < sql.length() && sql.charAt( j ) == '$' && ( j == i + 1 || !Character.isDigit( sql.charAt( i + 1 ) ) ) ) {
      return sql.substring( i, j + 1 );
    }
    return null;
  }

  private static SQLException open() {
    return new SQLException( "DuckDB: the SQL ends inside a string, a quoted name or a comment", "42601" );
  }

  // ---- the parser: an in-memory DuckDB of its own, with no file access, so reading SQL never touches a connection ----

  /** Serializes with a private in-memory DuckDB, opened on first use; it reads no files. */
  static final class DuckParser implements Parser {
    interface Opener {
      Connection open() throws SQLException;
    }

    private final Opener opener;
    private Connection c;

    DuckParser( Opener opener ) {
      this.opener = opener;
    }

    @Override
    public synchronized String serialize( String sql ) throws SQLException {
      if ( c == null || c.isClosed() ) {
        c = opener.open();
      }
      try ( PreparedStatement ps = c.prepareStatement( "SELECT json_serialize_sql(?)" ) ) {
        ps.setString( 1, sql );
        try ( ResultSet r = ps.executeQuery() ) {
          return r.next() ? r.getString( 1 ) : "{}";
        }
      }
    }

    @Override
    public synchronized void close() throws SQLException {
      if ( c != null ) {
        c.close();
        c = null;
      }
    }
  }

  // ---- a small JSON reader for the parser's output (the connector bundles no JSON library) ----

  static final class Json {
    private final String s;
    private int i;

    private Json( String s ) {
      this.s = s;
    }

    /** Objects as maps, arrays as lists, integers as Long (null when too large), strings, booleans and null. */
    static Object parse( String text ) throws SQLException {
      if ( text == null ) {
        return null;
      }
      Json j = new Json( text );
      Object v = j.value();
      j.space();
      if ( j.i != text.length() ) {
        throw j.bad();
      }
      return v;
    }

    private Object value() throws SQLException {
      space();
      if ( i >= s.length() ) {
        throw bad();
      }
      char c = s.charAt( i );
      switch ( c ) {
        case '{' -> {
          Map<String, Object> m = new LinkedHashMap<>();
          i++;
          space();
          if ( peek( '}' ) ) {
            return m;
          }
          do {
            space();
            String k = string();
            space();
            expect( ':' );
            m.put( k, value() );
            space();
          } while ( peek( ',' ) );
          expect( '}' );
          return m;
        }
        case '[' -> {
          List<Object> l = new ArrayList<>();
          i++;
          space();
          if ( peek( ']' ) ) {
            return l;
          }
          do {
            l.add( value() );
            space();
          } while ( peek( ',' ) );
          expect( ']' );
          return l;
        }
        case '"' -> {
          return string();
        }
        default -> {
          if ( s.startsWith( "true", i ) ) {
            i += 4;
            return Boolean.TRUE;
          }
          if ( s.startsWith( "false", i ) ) {
            i += 5;
            return Boolean.FALSE;
          }
          if ( s.startsWith( "null", i ) ) {
            i += 4;
            return null;
          }
          int start = i;
          while ( i < s.length() && "+-0123456789.eE".indexOf( s.charAt( i ) ) >= 0 ) {
            i++;
          }
          if ( start == i ) {
            throw bad();
          }
          String num = s.substring( start, i );
          try {
            return Long.parseLong( num );
          } catch ( NumberFormatException e ) {
            return Double.valueOf( num ); // too large for a long, or a fraction: never a place
          }
        }
      }
    }

    private String string() throws SQLException {
      expect( '"' );
      StringBuilder b = new StringBuilder();
      while ( true ) {
        if ( i >= s.length() ) {
          throw bad();
        }
        char c = s.charAt( i++ );
        if ( c == '"' ) {
          return b.toString();
        }
        if ( c != '\\' ) {
          b.append( c );
          continue;
        }
        if ( i >= s.length() ) {
          throw bad();
        }
        char e = s.charAt( i++ );
        switch ( e ) {
          case 'n' -> b.append( '\n' );
          case 't' -> b.append( '\t' );
          case 'r' -> b.append( '\r' );
          case 'b' -> b.append( '\b' );
          case 'f' -> b.append( '\f' );
          case 'u' -> {
            if ( i + 4 > s.length() ) {
              throw bad();
            }
            b.append( (char) Integer.parseInt( s.substring( i, i + 4 ), 16 ) );
            i += 4;
          }
          default -> b.append( e );
        }
      }
    }

    private void space() {
      while ( i < s.length() && Character.isWhitespace( s.charAt( i ) ) ) {
        i++;
      }
    }

    private boolean peek( char c ) {
      if ( i < s.length() && s.charAt( i ) == c ) {
        i++;
        return true;
      }
      return false;
    }

    private void expect( char c ) throws SQLException {
      if ( !peek( c ) ) {
        throw bad();
      }
    }

    private SQLException bad() {
      return new SQLException( "DuckDB: the SQL parser's answer couldn't be read", "XX000" );
    }
  }
}
