package com.crosswalkdata.helix.connectors.files;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.pentaho.helix.connector.spi.Column;
import org.pentaho.helix.connector.spi.ConnectionSettings;
import org.pentaho.helix.connector.spi.ConnectorContext;
import org.pentaho.helix.connector.spi.ConnectorException;
import org.pentaho.helix.connector.spi.ConnectorException.Reason;
import org.pentaho.helix.connector.spi.ConnectorSession;
import org.pentaho.helix.connector.spi.Filter;
import org.pentaho.helix.connector.spi.PortableType;
import org.pentaho.helix.connector.spi.ReadRequest;
import org.pentaho.helix.connector.spi.RowStream;
import org.pentaho.helix.connector.spi.Rows;
import org.pentaho.helix.connector.spi.SecretResolver;
import org.pentaho.helix.connector.spi.TableRef;
import org.pentaho.helix.connector.spi.TableSchema;
import org.pentaho.helix.connector.spi.WriteMode;
import org.pentaho.helix.connector.spi.WriteRequest;
import org.pentaho.helix.connector.testkit.LocalFiles;

/** CWBA-652: every format and codec round-trips every type; the limits, temp copies and write rules hold. */
class FilesConnectorTest {

  @TempDir
  Path dir;

  static final List<Column> TYPES = List.of( Column.of( "id", PortableType.INTEGER ), Column.of( "name", PortableType.STRING ),
    Column.of( "amount", PortableType.DECIMAL ), Column.of( "ratio", PortableType.DOUBLE ),
    Column.of( "ok", PortableType.BOOLEAN ), Column.of( "on_day", PortableType.DATE ),
    Column.of( "at_ts", PortableType.TIMESTAMP ), Column.of( "at_tz", PortableType.TIMESTAMP_TZ ),
    Column.of( "raw", PortableType.BINARY ), Column.of( "doc", PortableType.JSON ) );

  static List<Object[]> rows( boolean utc ) {
    return List.of(
      new Object[] { 1L, "Zoë – 東京, \"quoted\"\nline", new BigDecimal( "12.50" ), 0.25, true, LocalDate.of( 2026, 12, 22 ),
        LocalDateTime.of( 2026, 12, 22, 10, 15, 30, 123_456_000 ),
        OffsetDateTime.of( 2026, 12, 22, 10, 15, 30, 123_456_000, utc ? ZoneOffset.UTC : ZoneOffset.ofHours( 1 ) ),
        new byte[] { 1, 2, (byte) 0xFF }, "{\"a\":[1,2]}" },
      new Object[] { 2L, null, null, null, null, null, null, null, null, null },
      new Object[] { -3L, "", new BigDecimal( "-0.000000001" ), -1e300, false, LocalDate.of( 1900, 1, 1 ),
        LocalDateTime.of( 1960, 1, 1, 0, 0 ), OffsetDateTime.of( 2100, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC ), new byte[ 0 ],
        "[]" } );
  }

  ConnectorSession open( String tables, Map<String, String> more ) {
    Map<String, String> s = new HashMap<>( more );
    s.put( "storage", "vfs-1" );
    s.put( "tables", tables );
    return new FilesConnector().open( new ConnectionSettings( s ), SecretResolver.NONE, ConnectorContext.of(
      Duration.ofSeconds( 5 ), new LocalFiles( dir ) ) );
  }

  static String table( String name, String format, String extra ) {
    return "{\"name\":\"" + name + "\",\"folder\":\"data/" + name + "\",\"format\":\"" + format + "\"" + extra + "}";
  }

  static RowStream stream( List<Column> cols, List<Object[]> rows ) {
    return Rows.of( new TableSchema( TableRef.of( "x" ), cols ), rows );
  }

  static List<Object[]> all( RowStream s ) {
    try ( s ) {
      List<Object[]> out = new ArrayList<>();
      for ( Object[] r; ( r = s.next() ) != null; ) {
        out.add( r );
      }
      return out;
    }
  }

  static void same( List<Object[]> want, List<Object[]> got, String what ) {
    assertEquals( want.size(), got.size(), what );
    for ( int i = 0; i < want.size(); i++ ) {
      for ( int j = 0; j < want.get( i ).length; j++ ) {
        Object w = want.get( i )[ j ];
        Object g = got.get( i )[ j ];
        String at = what + " row " + i + " column " + TYPES.get( j ).name();
        if ( w instanceof BigDecimal d ) {
          assertEquals( 0, d.compareTo( (BigDecimal) g ), at + ": " + g );
        } else if ( w instanceof byte[] b ) {
          assertArrayEquals( b, (byte[]) g, at );
        } else if ( w instanceof String s && TYPES.get( j ).type() == PortableType.JSON && g != null ) {
          assertEquals( s.replace( " ", "" ), ( (String) g ).replace( " ", "" ), at );
        } else if ( w instanceof OffsetDateTime o && g instanceof OffsetDateTime h ) {
          assertEquals( o.toInstant(), h.toInstant(), at );
        } else {
          assertEquals( w, g, at );
        }
      }
    }
  }

  static Stream<Arguments> formats() {
    return Stream.of( Arguments.of( "csv", null ), Arguments.of( "json", null ), Arguments.of( "parquet", "SNAPPY" ),
      Arguments.of( "parquet", "ZSTD" ), Arguments.of( "parquet", "GZIP" ), Arguments.of( "parquet", "LZ4_RAW" ),
      Arguments.of( "parquet", "NONE" ), Arguments.of( "avro", "SNAPPY" ), Arguments.of( "avro", "ZSTANDARD" ),
      Arguments.of( "avro", "DEFLATE" ), Arguments.of( "avro", "NONE" ) );
  }

  @ParameterizedTest( name = "{0} {1}" )
  @MethodSource( "formats" )
  void everyTypeRoundTrips( String format, String codec ) throws Exception {
    String cols = ",\"columns\":[" + String.join( ",", TYPES.stream().map( c -> "{\"name\":\"" + c.name() + "\",\"type\":\""
      + c.type().json() + "\"}" ).toList() ) + "]" + ( codec == null ? "" : ",\"compression\":\"" + codec + "\"" );
    boolean utc = format.equals( "parquet" ) || format.equals( "avro" );
    List<Object[]> want = rows( utc );
    try ( ConnectorSession s = open( "[" + table( "t", format, cols ) + "]", Map.of() ) ) {
      assertEquals( 3, s.write( TableRef.of( "t" ), WriteMode.APPEND, stream( TYPES, want ) ).rowsWritten() );
      assertEquals( 3, s.write( TableRef.of( "t" ), WriteMode.APPEND, stream( TYPES, want ) ).rowsWritten() );
      List<Object[]> got = all( s.read( TableRef.of( "t" ), ReadRequest.ALL ) );
      List<Object[]> twice = new ArrayList<>( want );
      twice.addAll( want );
      // CSV can't tell an empty text from null
      if ( format.equals( "csv" ) ) {
        twice = twice.stream().map( r -> r[ 1 ] != null && r[ 1 ].equals( "" ) ? replace( replace( r, 1, null ), 8, null )
          : r ).toList();
      }
      same( twice, got, format + " " + codec );
      assertEquals( 1, all( s.read( TableRef.of( "t" ), ReadRequest.ALL.withFilters( Filter.eq( "id", 2L ) )
        .withLimit( 1 ) ) ).size() );
    }
    if ( !format.equals( "csv" ) && !format.equals( "json" ) ) {
      // the columns come from the file when the table gives none
      try ( ConnectorSession s = open( "[" + table( "t", format, "" ) + "]", Map.of() ) ) {
        List<PortableType> types = s.describe( TableRef.of( "t" ) ).columns().stream().map( Column::type ).toList();
        assertEquals( TYPES.stream().map( c -> c.type() == PortableType.JSON ? ( format.equals( "parquet" )
          ? PortableType.JSON : PortableType.STRING ) : c.type() ).toList(), types );
      }
    }
  }

  private static Object[] replace( Object[] r, int i, Object v ) {
    Object[] c = r.clone();
    c[ i ] = v;
    return c;
  }

  @Test
  void replaceDeletesTheOldFilesOnlyAfterTheNewOneIsWritten() throws Exception {
    List<Column> c = List.of( Column.of( "id", PortableType.INTEGER ) );
    String t = "[" + table( "t", "csv", ",\"columns\":[{\"name\":\"id\",\"type\":\"integer\"}]" ) + "]";
    try ( ConnectorSession s = open( t, Map.of() ) ) {
      s.write( TableRef.of( "t" ), WriteMode.APPEND, stream( c, List.<Object[]>of( new Object[] { 1L } ) ) );
      s.write( TableRef.of( "t" ), WriteMode.APPEND, stream( c, List.<Object[]>of( new Object[] { 2L } ) ) );
      // a row the table can't hold fails the write: the old files stay
      RowStream bad = stream( List.of( Column.of( "id", PortableType.STRING ) ), List.<Object[]>of( new Object[] { 7L } ) );
      assertThrows( ConnectorException.class, () -> s.write( TableRef.of( "t" ), WriteMode.REPLACE, bad ) );
      assertEquals( 2, all( s.read( TableRef.of( "t" ), ReadRequest.ALL ) ).size() );
      s.write( TableRef.of( "t" ), WriteMode.REPLACE, stream( c, List.<Object[]>of( new Object[] { 3L } ) ) );
      assertEquals( List.of( 3L ), all( s.read( TableRef.of( "t" ), ReadRequest.ALL ) ).stream().map( r -> r[ 0 ] ).toList() );
      try ( Stream<Path> files = Files.list( dir.resolve( "data/t" ) ) ) {
        assertEquals( 1, files.count() );
      }
      s.write( TableRef.of( "t" ), WriteMode.REPLACE, stream( c, List.<Object[]>of() ) );
      assertEquals( 0, all( s.read( TableRef.of( "t" ), ReadRequest.ALL ) ).size() );
      assertEquals( Reason.UNSUPPORTED, assertThrows( ConnectorException.class, () -> s.write( TableRef.of( "t" ),
        WriteRequest.upsert( "id" ), stream( c, List.<Object[]>of() ) ) ).reason() );
    }
  }

  @Test
  void aPageOrFileThatUncompressesTooFarIsRefused() throws Exception {
    List<Column> c = List.of( Column.of( "s", PortableType.STRING ) );
    String big = "x".repeat( 3 * 1024 * 1024 );
    for ( String format : List.of( "parquet", "avro" ) ) {
      String t = "[" + table( "b" + format, format, ",\"columns\":[{\"name\":\"s\"}],\"compression\":\""
        + ( format.equals( "parquet" ) ? "ZSTD" : "ZSTANDARD" ) + "\"" ) + "]";
      try ( ConnectorSession s = open( t, Map.of() ) ) {
        s.write( TableRef.of( "b" + format ), WriteMode.APPEND, stream( c, List.<Object[]>of( new Object[] { big }, new Object[] { big } ) ) );
      }
      try ( ConnectorSession s = open( t, Map.of( "maxPageMB", "1" ) ) ) {
        ConnectorException e = assertThrows( ConnectorException.class, () -> all( s.read( TableRef.of( "b" + format ),
          ReadRequest.ALL ) ), format );
        assertEquals( Reason.DATA, e.reason(), format + ": " + e.getMessage() );
        assertTrue( e.getMessage().contains( "uncompress" ), e.getMessage() );
      }
      try ( ConnectorSession s = open( t, Map.of( "maxUncompressedMB", "5" ) ) ) {
        ConnectorException e = assertThrows( ConnectorException.class, () -> all( s.read( TableRef.of( "b" + format ),
          ReadRequest.ALL ) ), format );
        assertTrue( e.getMessage().contains( "uncompress" ), e.getMessage() );
      }
    }
  }

  @Test
  void tempCopiesStayInTheSessionsFolderAndAreDeleted() throws Exception {
    List<Column> c = List.of( Column.of( "id", PortableType.INTEGER ) );
    String t = "[" + table( "p", "parquet", ",\"columns\":[{\"name\":\"id\",\"type\":\"integer\"}]" ) + "]";
    Path temp;
    try ( ConnectorSession s = open( t, Map.of() ) ) {
      for ( int i = 0; i < 3; i++ ) {
        s.write( TableRef.of( "p" ), WriteMode.APPEND, stream( c, List.<Object[]>of( new Object[] { (long) i } ) ) );
      }
      assertEquals( 3, all( s.read( TableRef.of( "p" ), ReadRequest.ALL ) ).size() );
      temp = ( (FilesSession) s ).tempIfMade();
      assertTrue( temp.getFileName().toString().startsWith( "helix-files-" ) );
      assertFalse( temp.startsWith( dir ), "never under the storage folder" );
      try ( Stream<Path> left = Files.list( temp ) ) {
        assertEquals( 0, left.count(), "each copy is deleted once read" );
      }
      // a read that needs more copies than the limit stops, and leaves nothing behind
    }
    assertFalse( Files.exists( temp ), "the folder goes with the session" );
    try ( ConnectorSession s = open( t, Map.of( "maxReadMB", "1" ) ) ) {
      Files.write( dir.resolve( "data/p/zz.parquet" ), new byte[ 2 * 1024 * 1024 ] );
      assertThrows( ConnectorException.class, () -> all( s.read( TableRef.of( "p" ), ReadRequest.ALL ) ) );
      try ( Stream<Path> left = Files.list( ( (FilesSession) s ).tempIfMade() ) ) {
        assertEquals( 0, left.count() );
      }
    }
  }

  @Test
  void csvHeadersQuotesAndDelimiters() throws Exception {
    Files.createDirectories( dir.resolve( "data/c" ) );
    Files.writeString( dir.resolve( "data/c/a.csv" ), "\uFEFFid;note\r\n1;\"a;b\"\"c\r\nd\"\r\n\r\n2;plain\r\n",
      StandardCharsets.UTF_8 );
    String t = "[" + table( "c", "csv", ",\"csv\":{\"delimiter\":\";\"}" ) + "]";
    try ( ConnectorSession s = open( t, Map.of() ) ) {
      assertEquals( List.of( "id", "note" ), s.describe( TableRef.of( "c" ) ).columns().stream().map( Column::name ).toList() );
      List<Object[]> r = all( s.read( TableRef.of( "c" ), ReadRequest.ALL ) );
      assertEquals( "a;b\"c\r\nd", r.get( 0 )[ 1 ] );
      assertEquals( "plain", r.get( 1 )[ 1 ] );
    }
    Files.writeString( dir.resolve( "data/c/b.csv" ), "id;note\n3;\"open\n", StandardCharsets.UTF_8 );
    try ( ConnectorSession s = open( t, Map.of() ) ) {
      assertEquals( Reason.DATA, assertThrows( ConnectorException.class, () -> all( s.read( TableRef.of( "c" ),
        ReadRequest.ALL ) ) ).reason() );
    }
  }

  @Test
  void settingsAndPathsAreChecked() {
    for ( String bad : List.of( "{}", "[{\"folder\":\"a\",\"format\":\"csv\"}]", "[{\"name\":\"t\",\"format\":\"xls\"}]",
      "[{\"name\":\"t\",\"format\":\"csv\",\"folder\":\"../x\"}]", "[{\"name\":\"t\",\"format\":\"csv\",\"glob\":\"a/*\"}]",
      "[{\"name\":\"t\",\"format\":\"csv\",\"extra\":1}]", "[{\"name\":\"t\",\"format\":\"parquet\",\"compression\":\"BROTLI\"}]",
      "[{\"name\":\"t\",\"format\":\"avro\",\"compression\":\"xz\"}]", "[{\"name\":\"t\",\"format\":\"json\",\"csv\":{}}]",
      "[{\"name\":\"t\",\"format\":\"csv\"},{\"name\":\"T\",\"format\":\"csv\"}]" ) ) {
      assertEquals( Reason.CONFIG, assertThrows( ConnectorException.class, () -> open( bad, Map.of() ), bad ).reason(), bad );
    }
    assertEquals( Reason.CONFIG, assertThrows( ConnectorException.class, () -> new FilesConnector().open(
      new ConnectionSettings( Map.of( "tables", "[]" ) ), SecretResolver.NONE, ConnectorContext.of( Duration.ofSeconds( 1 ) ) ) )
      .reason(), "no files: a worker, or no VFS connection" );
  }

  @Test
  void avroNamesMustBeAvroNames() {
    String t = "[" + table( "a", "avro", ",\"columns\":[{\"name\":\"a.b\"}]" ) + "]";
    try ( ConnectorSession s = open( t, Map.of() ) ) {
      assertEquals( Reason.CONFIG, assertThrows( ConnectorException.class, () -> s.write( TableRef.of( "a" ),
        WriteMode.APPEND, stream( List.of( Column.of( "a.b", PortableType.STRING ) ), List.<Object[]>of( new Object[] { "x" } ) ) ) )
        .reason() );
    }
  }

  @Test
  void aDecimalThatWouldRoundIsRefused() {
    String t = "[" + table( "d", "parquet", ",\"columns\":[{\"name\":\"v\",\"type\":\"decimal\",\"precision\":5,\"scale\":2}]" ) + "]";
    try ( ConnectorSession s = open( t, Map.of() ) ) {
      ConnectorException e = assertThrows( ConnectorException.class, () -> s.write( TableRef.of( "d" ), WriteMode.APPEND,
        stream( List.of( new Column( "v", PortableType.DECIMAL, 5, 2, true ) ), List.<Object[]>of( new Object[] {
          new BigDecimal( "1.005" ) } ) ) ) );
      assertTrue( e.getMessage().contains( "rounding" ), e.getMessage() );
    }
  }
}
