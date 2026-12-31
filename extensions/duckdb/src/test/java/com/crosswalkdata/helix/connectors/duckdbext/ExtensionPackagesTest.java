package com.crosswalkdata.helix.connectors.duckdbext;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipFile;
import org.junit.jupiter.api.Test;
import org.pentaho.helix.plugins.pkg.PackageWriter;

/**
 * CWBA-790: every extension package laid out by scripts/assemble-duckdb-extensions.py holds exactly the pinned files
 * of its platform, the licence text of every part, and packages as a valid .hpk (the Plugin Manager's own writer).
 */
class ExtensionPackagesTest {

  static final List<String> LICENCES = List.of( "duckdb", "duckdb-httpfs", "duckdb-iceberg", "duckdb-avro", "avro-c", "openssl",
    "curl", "jansson", "liblzma", "snappy", "zlib", "zstd", "bzip2", "roaring", "aws-sdk-cpp", "aws-crt-cpp", "brotli",
    "re2", "yyjson" );

  static String sha( Path p ) throws Exception {
    return HexFormat.of().formatHex( MessageDigest.getInstance( "SHA-256" ).digest( Files.readAllBytes( p ) ) );
  }

  @Test
  void eachPackageHasThePinnedFilesAndItsLicences() throws Exception {
    String pins = Files.readString( Path.of( System.getProperty( "pins" ) ) );
    Path dir = Path.of( System.getProperty( "packages.dir" ) );
    List<Path> platforms;
    try ( Stream<Path> s = Files.list( dir ) ) {
      platforms = s.filter( Files::isDirectory ).sorted().toList();
    }
    assertFalse( platforms.isEmpty() );
    for ( Path p : platforms ) {
      String platform = p.getFileName().toString();
      Matcher block = Pattern.compile( "\"" + platform + "\"\\s*:\\s*\\{([^}]*)}" ).matcher( pins );
      assertTrue( block.find(), platform );
      Matcher e = Pattern.compile( "\"(\\w+)\"\\s*:\\s*\"([0-9a-f]{64})\"" ).matcher( block.group( 1 ) );
      int n = 0;
      while ( e.find() ) {
        Path f = p.resolve( "server/extensions/" + e.group( 1 ) + ".duckdb_extension" );
        assertEquals( e.group( 2 ), sha( f ), f.toString() );
        n++;
      }
      try ( Stream<Path> files = Files.list( p.resolve( "server/extensions" ) ) ) {
        assertEquals( n, files.count(), platform + ": only the pinned files" );
      }
      for ( String l : LICENCES ) {
        assertTrue( Files.size( p.resolve( "server/licenses/" + l + "-LICENSE.txt" ) ) > 100, platform + " " + l );
      }
      Path out = Files.createDirectories( Path.of( System.getProperty( "packages.out" ) ) );
      Path hpk = PackageWriter.manifest( p.resolve( "helix-plugin.json" ) ).version( System.getProperty( "packages.version" ) )
        .server( p.resolve( "server" ) ).sbom( p.resolve( "bom.json" ) ).writeTo( out );
      try ( ZipFile z = new ZipFile( hpk.toFile() ) ) {
        assertTrue( z.stream().anyMatch( x -> x.getName().endsWith( "server/extensions/httpfs.duckdb_extension" ) ), hpk.toString() );
        assertTrue( z.stream().anyMatch( x -> x.getName().endsWith( "server/licenses/curl-LICENSE.txt" ) ), hpk.toString() );
      }
      assertTrue( hpk.getFileName().toString().startsWith( "connector-duckdb-extensions-" + platform.replace( '_', '-' ) ), hpk.toString() );
    }
  }
}
