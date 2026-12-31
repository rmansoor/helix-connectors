package com.crosswalkdata.helix.connectors.duckdb;

import java.io.IOException;
import java.io.InputStream;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The vetted DuckDB extensions (CWBA-790): httpfs (S3) and iceberg (with avro, which iceberg needs), DuckDB's own
 * signed builds for this DuckDB version, each pinned by its SHA-256 in {@code extensions.json} (in this jar). They
 * come from the optional package of this platform ({@code connector-duckdb-extensions-<platform>}, "_" written "-"), never from the
 * network; a file whose SHA-256 isn't the pinned one isn't loaded, and DuckDB checks its signature too.
 *
 * <p>Where the package's files are: the system property {@value #DIR_PROPERTY} when set, else
 * {@code <system>/connector-duckdb-extensions-<platform>/extensions}, next to this connector's own package.
 * An administrator can allow fewer than all with {@value #ALLOWED_PROPERTY} (default {@code httpfs,iceberg}).
 */
final class Extensions {

  static final String DIR_PROPERTY = "helix.duckdb.extensions.dir";
  static final String ALLOWED_PROPERTY = "helix.duckdb.extensions";
  static final Set<String> CHOOSABLE = Set.of( "httpfs", "iceberg" );
  static final String PACKAGE = "connector-duckdb-extensions-";

  /** The package id of {@code platform}: plugin ids allow no "_", so linux_amd64 is connector-duckdb-extensions-linux-amd64. */
  static String packageOf( String platform ) {
    return PACKAGE + platform.replace( '_', '-' );
  }

  /** platform -> extension -> SHA-256 */
  static final Map<String, Map<String, String>> PINS = pins();

  private Extensions() {
  }

  private static Map<String, Map<String, String>> pins() {
    try ( InputStream in = Extensions.class.getResourceAsStream( "extensions.json" ) ) {
      String json = new String( in.readAllBytes(), StandardCharsets.UTF_8 );
      Map<String, Map<String, String>> out = new LinkedHashMap<>();
      Matcher platform = Pattern.compile( "\"(\\w+_\\w+)\"\\s*:\\s*\\{([^}]*)}" ).matcher( json );
      while ( platform.find() ) {
        Map<String, String> m = new LinkedHashMap<>();
        Matcher e = Pattern.compile( "\"(\\w+)\"\\s*:\\s*\"([0-9a-f]{64})\"" ).matcher( platform.group( 2 ) );
        while ( e.find() ) {
          m.put( e.group( 1 ), e.group( 2 ) );
        }
        out.put( platform.group( 1 ), Map.copyOf( m ) );
      }
      return Map.copyOf( out );
    } catch ( IOException | NullPointerException e ) {
      throw new IllegalStateException( "the DuckDB extension pins are missing from the connector", e );
    }
  }

  /** DuckDB's name for this JVM's platform, or null for one without extensions. */
  static String platform( String os, String arch ) {
    String o = os.toLowerCase( Locale.ROOT );
    String a = arch.toLowerCase( Locale.ROOT );
    boolean x64 = a.equals( "amd64" ) || a.equals( "x86_64" );
    boolean arm = a.equals( "aarch64" ) || a.equals( "arm64" );
    if ( o.contains( "linux" ) ) {
      return x64 ? "linux_amd64" : arm ? "linux_arm64" : null;
    }
    if ( o.contains( "mac" ) || o.contains( "darwin" ) ) {
      return arm ? "osx_arm64" : null;
    }
    if ( o.contains( "windows" ) ) {
      return x64 ? "windows_amd64" : null;
    }
    return null;
  }

  /**
   * The extensions a connection asks for ({@code httpfs}, {@code iceberg}), in the order to load them (iceberg needs
   * avro and httpfs), each checked against what the administrator allows.
   */
  static List<String> chosen( String setting, Function<String, String> config ) throws SQLException {
    if ( setting == null || setting.isBlank() ) {
      return List.of();
    }
    String allowedText = config.apply( ALLOWED_PROPERTY );
    Set<String> allowed = allowedText == null ? CHOOSABLE : Set.of( allowedText.toLowerCase( Locale.ROOT )
      .replace( " ", "" ).split( "," ) );
    java.util.LinkedHashSet<String> want = new java.util.LinkedHashSet<>();
    for ( String raw : setting.toLowerCase( Locale.ROOT ).split( "," ) ) {
      String e = raw.trim();
      if ( e.isEmpty() ) {
        continue;
      }
      if ( !CHOOSABLE.contains( e ) ) {
        throw new SQLException( "DuckDB: extensions are httpfs and iceberg; \"" + e.replaceAll( "\\p{Cntrl}", "?" )
          + "\" isn't one", "22023" );
      }
      if ( !allowed.contains( e ) ) {
        throw new SQLException( "DuckDB: the administrator doesn't allow the " + e + " extension on this server ("
          + ALLOWED_PROPERTY + ")", "42501" );
      }
      want.add( e );
    }
    List<String> order = new java.util.ArrayList<>();
    if ( want.contains( "httpfs" ) || want.contains( "iceberg" ) ) {
      order.add( "httpfs" );
    }
    if ( want.contains( "iceberg" ) ) {
      order.add( "avro" );
      order.add( "iceberg" );
    }
    return List.copyOf( order );
  }

  /** The folder of this platform's extension package. */
  static Path folder( Function<String, String> config, String platform ) throws SQLException {
    String given = config.apply( DIR_PROPERTY );
    if ( given != null && !given.isBlank() ) {
      return Path.of( given );
    }
    try {
      Path jar = Path.of( Extensions.class.getProtectionDomain().getCodeSource().getLocation().toURI() );
      // <system>/<connector package>/connectors/duckdb/lib/<jar>
      Path system = jar.getParent().getParent().getParent().getParent().getParent();
      return system.resolve( packageOf( platform ) ).resolve( "extensions" );
    } catch ( URISyntaxException | RuntimeException e ) {
      throw new SQLException( "DuckDB: the extensions' folder can't be found; set -D" + DIR_PROPERTY, "58030" );
    }
  }

  /** The file of {@code name} for {@code platform} in {@code folder}, after its SHA-256 matched the pin. */
  static Path checked( Path folder, String platform, String name ) throws SQLException {
    String pin = PINS.getOrDefault( platform, Map.of() ).get( name );
    if ( pin == null ) {
      throw new SQLException( "DuckDB: there is no vetted " + name + " extension for " + platform, "0A000" );
    }
    Path f = folder.resolve( name + ".duckdb_extension" );
    if ( !Files.isRegularFile( f, LinkOption.NOFOLLOW_LINKS ) ) {
      throw new SQLException( "DuckDB: the " + name + " extension isn't installed. Install the package "
        + packageOf( platform ) + " (Administration > Plugins)", "58030" );
    }
    String sha;
    try ( InputStream in = Files.newInputStream( f, LinkOption.NOFOLLOW_LINKS ) ) {
      MessageDigest md = MessageDigest.getInstance( "SHA-256" );
      byte[] buf = new byte[ 1 << 16 ];
      for ( int n; ( n = in.read( buf ) ) > 0; ) {
        md.update( buf, 0, n );
      }
      sha = HexFormat.of().formatHex( md.digest() );
    } catch ( IOException | NoSuchAlgorithmException e ) {
      throw new SQLException( "DuckDB: the " + name + " extension can't be read", "58030", e );
    }
    if ( !sha.equals( pin ) ) {
      throw new SQLException( "DuckDB: the " + name + " extension in " + packageOf( platform ) + " isn't the vetted build "
        + "(its SHA-256 differs); it isn't loaded", "42501" );
    }
    return f;
  }
}
