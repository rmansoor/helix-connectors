package com.crosswalkdata.helix.connectors.duckdb;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverPropertyInfo;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/**
 * DuckDB's driver, kept inside the server's DuckDB folder.
 *
 * <p>The URL is {@value #PREFIX} and the database file is the {@value #FILE} property (a path can't go into a
 * connector's URL), or {@code jdbc:duckdb:<path>}.
 *
 * <p>DuckDB runs inside the JVM that opens it (the Helix server, a worker or the designer), and its SQL can read and
 * write any file, fetch URLs and install extensions. A connection here may only:
 * <ul>
 *   <li>open a database file inside the DuckDB folder ({@value #ROOT_PROPERTY}, or the environment variable
 *   {@value #ROOT_ENV}; on a Helix server without either, {@code pentaho-solutions/system/}{@value #DEFAULT_FOLDER},
 *   CWBA-1342); the path is relative, without {@code ..}, and doesn't leave the folder through a link;</li>
 *   <li>read and write files inside its own "files" folder, also inside the DuckDB folder, when it names one.</li>
 * </ul>
 * Everything else is off, and locked so SQL can't turn it on: other files, URLs, extensions (installing and loading).
 * DuckDB's memory and threads are limited, because DuckDB's memory is outside Java's heap.
 *
 * <p>Only the settings below reach DuckDB; any other property (a user, a password from a form) is dropped. This driver
 * doesn't register itself: the connector registry hands it out.
 */
public final class HelixDuckDBDriver implements Driver, org.pentaho.helix.connector.spi.FilesFolder, org.pentaho.helix.connector.spi.DataFolder {

  public static final String PREFIX = "jdbc:duckdb:";
  public static final String ROOT_PROPERTY = "helix.duckdb.root";

  /**
   * CWBA-1407: the SQLState of a database file (or files folder) path that is refused: absolute, invalid, climbing out
   * of the DuckDB folder, or a link leading out. Not {@code 08001} ("can't connect"), so the connection test can say
   * what is wrong. Class HX is implementation-defined; no driver uses it.
   */
  public static final String PATH_REFUSED = "HXP01";
  public static final String ROOT_ENV = "HELIX_DUCKDB_ROOT";
  /**
   * The DuckDB folder on a Helix server when neither setting is given (CWBA-1342), in {@code pentaho-solutions/system/}.
   * The package declares it as its data folder, so upgrades and removals keep it.
   */
  public static final String DEFAULT_FOLDER = "connector-duckdb-data";
  /** The connection's database file, relative to the DuckDB folder, when the URL is just {@value #PREFIX}. */
  public static final String FILE = "file";

  private static final Pattern MEMORY = Pattern.compile( "(?i)\\d{1,7}(\\.\\d{1,3})?\\s?(B|KB|MB|GB|TB|KIB|MIB|GIB|TIB)" );
  private static final int MAX_THREADS = 256;

  private final Driver duckdb;
  private final Function<String, String> config;
  /** This connector's jar, from which the server's {@code system} folder is found; null when it can't be told. */
  private final Supplier<Path> jar;
  /** CWBA-1369: opens the in-memory DuckDB, with no file access, in which {@link FilePaths} reads SQL. */
  private final FilePaths.DuckParser.Opener parserDb;

  public HelixDuckDBDriver() {
    this( new org.duckdb.DuckDBDriver(), HelixDuckDBDriver::fromSystem );
  }

  HelixDuckDBDriver( Driver duckdb, Function<String, String> config ) {
    this( duckdb, config, HelixDuckDBDriver::ownJar );
  }

  HelixDuckDBDriver( Driver duckdb, Function<String, String> config, Supplier<Path> jar ) {
    this.duckdb = duckdb;
    this.config = config;
    this.jar = jar;
    this.parserDb = () -> {
      Properties p = new Properties();
      p.setProperty( "enable_external_access", "false" );
      p.setProperty( "autoload_known_extensions", "false" );
      p.setProperty( "autoinstall_known_extensions", "false" );
      p.setProperty( "lock_configuration", "true" );
      return duckdb.connect( PREFIX, p );
    };
  }

  /** The files folder that {@link #settings} allowed, or null when the connection has none. */
  static Path filesFolder( Properties settings ) {
    String dirs = settings.getProperty( "allowed_directories" );
    if ( dirs == null ) {
      return null;
    }
    String folder = dirs.substring( 2, dirs.length() - 2 ).replace( "''", "'" );
    return Path.of( folder.endsWith( "/" ) ? folder.substring( 0, folder.length() - 1 ) : folder );
  }

  /** Where this class was loaded from, or null. */
  static Path ownJar() {
    try {
      return Path.of( HelixDuckDBDriver.class.getProtectionDomain().getCodeSource().getLocation().toURI() );
    } catch ( java.net.URISyntaxException | RuntimeException e ) {
      return null;
    }
  }

  /**
   * The Helix server's {@code pentaho-solutions/system} folder when {@code jar} is this connector's jar in a server's
   * package layout ({@code <system>/<package>/connectors/duckdb/lib/<jar>}, with {@code <system>/pentaho.xml}), else
   * null: a Tray or Carte worker or the PDI designer has no such folder.
   */
  static Path serverSystem( Path jar ) {
    if ( jar == null ) {
      return null;
    }
    Path lib = jar.getParent();
    Path connector = lib == null ? null : lib.getParent();
    Path connectors = connector == null ? null : connector.getParent();
    Path pkg = connectors == null ? null : connectors.getParent();
    Path system = pkg == null ? null : pkg.getParent();
    if ( system == null || !"lib".equals( String.valueOf( lib.getFileName() ) )
      || !"duckdb".equals( String.valueOf( connector.getFileName() ) )
      || !"connectors".equals( String.valueOf( connectors.getFileName() ) )
      || !Files.isRegularFile( system.resolve( "pentaho.xml" ) ) ) {
      return null;
    }
    return system;
  }

  /** A dotted name ({@code helix.duckdb.*}) is a system property (-D), any other an environment variable. */
  static String fromSystem( String name ) {
    return name.contains( "." ) ? System.getProperty( name ) : System.getenv( name );
  }

  @Override
  public boolean acceptsURL( String url ) {
    return url != null && url.startsWith( PREFIX );
  }

  @Override
  public Connection connect( String url, Properties info ) throws SQLException {
    if ( !acceptsURL( url ) ) {
      return null;
    }
    Path root = root();
    String path = url.substring( PREFIX.length() );
    if ( path.isEmpty() && info != null ) {
      path = info.getProperty( FILE, "" );
    }
    Path database = inside( root, path, "database file" );
    try {
      Files.createDirectories( database.getParent() );
    } catch ( IOException e ) {
      throw new SQLException( "DuckDB: can't make the database file's folder", "58030", e );
    }
    insideReally( root, database.getParent(), "database file" );
    if ( Files.exists( database, LinkOption.NOFOLLOW_LINKS ) ) {
      insideReally( root, database, "database file" );
    }
    Properties given = info == null ? new Properties() : info;
    List<String> extensions = Extensions.chosen( text( given, "extensions" ), config );
    S3.Settings s3 = S3.settings( given, config );
    if ( s3 != null && !extensions.contains( "httpfs" ) ) {
      throw new SQLException( "DuckDB: S3 prefixes need the httpfs extension (Extensions: httpfs)", "22023" );
    }
    Properties p = settings( root, database, given );
    FilePaths.Rewriter paths = FilePaths.forFolder( filesFolder( p ), new FilePaths.DuckParser( parserDb ) );
    if ( extensions.isEmpty() ) {
      Connection c = duckdb.connect( PREFIX + database, p );
      return c == null ? null : MaxRows.wrap( c, false, paths );
    }
    // CWBA-790: the vetted extensions are loaded before the configuration is locked, so the lock moves to the end
    String platform = Extensions.platform( System.getProperty( "os.name" ), System.getProperty( "os.arch" ) );
    if ( platform == null ) {
      throw new SQLException( "DuckDB: there are no vetted extensions for this platform", "0A000" );
    }
    Path folder = Extensions.folder( config, platform );
    List<Path> files = new ArrayList<>();
    for ( String e : extensions ) {
      files.add( Extensions.checked( folder, platform, e ) );
    }
    List<String> allowed = new ArrayList<>();
    Path filesFolder = filesFolder( p );
    if ( filesFolder != null ) {
      allowed.add( filesFolder + "/" );
    }
    if ( s3 != null ) {
      allowed.addAll( s3.prefixes() );
    }
    p.remove( "enable_external_access" );
    p.remove( "lock_configuration" );
    p.remove( "allowed_directories" );
    p.setProperty( "allow_persistent_secrets", "false" );
    Connection c = duckdb.connect( PREFIX + database, p );
    if ( c == null ) {
      return null;
    }
    try {
      Setup.run( c, extensions, files, s3, allowed );
    } catch ( SQLException | RuntimeException e ) {
      try {
        c.close();
      } catch ( SQLException ignored ) {
        // already failing
      }
      throw e;
    }
    return MaxRows.wrap( c, extensions.contains( "iceberg" ), paths );
  }

  /** The DuckDB settings for a connection: the allowed ones from {@code info}, then the fixed ones. */
  Properties settings( Path root, Path database, Properties info ) throws SQLException {
    Properties p = new Properties();
    String mode = text( info, "access_mode" );
    if ( mode != null ) {
      switch ( mode.toLowerCase( Locale.ROOT ) ) {
        case "automatic" -> p.setProperty( "access_mode", "AUTOMATIC" );
        case "read_only" -> p.setProperty( "access_mode", "READ_ONLY" );
        default -> throw new SQLException( "DuckDB: access must be automatic or read_only", "22023" );
      }
    }
    String memory = text( info, "memory_limit" );
    if ( memory != null ) {
      if ( !MEMORY.matcher( memory ).matches() ) {
        throw new SQLException( "DuckDB: the memory limit must be a size such as 512MB or 2GB", "22023" );
      }
      p.setProperty( "memory_limit", memory.replace( " ", "" ) );
    }
    String threads = text( info, "threads" );
    if ( threads != null ) {
      int n;
      try {
        n = Integer.parseInt( threads );
      } catch ( NumberFormatException e ) {
        n = 0;
      }
      if ( n < 1 || n > MAX_THREADS ) {
        throw new SQLException( "DuckDB: threads must be between 1 and " + MAX_THREADS, "22023" );
      }
      p.setProperty( "threads", Integer.toString( n ) );
    }
    String files = text( info, "files" );
    if ( files != null ) {
      Path folder = filesFolder( root, files );
      p.setProperty( "allowed_directories", "['" + folder.toString().replace( "'", "''" ) + "/']" );
    }
    p.setProperty( "temp_directory", database + ".tmp" );
    p.setProperty( "enable_external_access", "false" );
    p.setProperty( "autoinstall_known_extensions", "false" );
    p.setProperty( "autoload_known_extensions", "false" );
    p.setProperty( "allow_community_extensions", "false" );
    p.setProperty( "allow_unsigned_extensions", "false" );
    p.setProperty( "lock_configuration", "true" );
    return p;
  }

  /**
   * CWBA-1370: a connection's files folder, for the server's uploads: the same folder, checked the same way, as the
   * connection's SQL reads and writes (inside the DuckDB folder, made when missing, no link leading outside).
   */
  @Override
  public java.util.Optional<Path> filesFolder( java.util.Map<String, String> settings ) throws SQLException {
    Properties p = new Properties();
    String files = settings.get( "files" );
    if ( files != null ) {
      p.setProperty( "files", files );
    }
    String name = text( p, "files" );
    return name == null ? java.util.Optional.empty() : java.util.Optional.of( filesFolder( root(), name ) );
  }

  private static Path filesFolder( Path root, String files ) throws SQLException {
    Path folder = inside( root, files, "files folder" );
    try {
      Files.createDirectories( folder );
    } catch ( IOException e ) {
      throw new SQLException( "DuckDB: can't make the files folder", "58030", e );
    }
    insideReally( root, folder, "files folder" );
    return folder;
  }

  private static String text( Properties info, String name ) {
    String v = info.getProperty( name );
    return v == null || v.isBlank() ? null : v.trim();
  }

  /**
   * The DuckDB folder: {@value #ROOT_PROPERTY}, else {@value #ROOT_ENV}, which must be an existing folder; else, on a
   * Helix server, {@code <system>/}{@value #DEFAULT_FOLDER}, made owner-only when it isn't there (CWBA-1342).
   */
  Path root() throws SQLException {
    return dataFolder().folder();
  }

  /**
   * CWBA-1371: the DuckDB folder a new connection uses, and where it comes from. The first one set wins:
   * {@value #ROOT_PROPERTY}, {@value #ROOT_ENV}, the folder an administrator chose in Administration (read on every
   * connect, so a change applies to new connections without a restart), else the default.
   */
  @Override
  public InUse dataFolder() throws SQLException {
    String r = config.apply( ROOT_PROPERTY );
    Source source = Source.PROPERTY;
    if ( r == null || r.isBlank() ) {
      r = config.apply( ROOT_ENV );
      source = Source.ENVIRONMENT;
    }
    if ( r == null || r.isBlank() ) {
      r = chosenInAdministration().map( Path::toString ).orElse( null );
      source = Source.ADMINISTRATION;
    }
    if ( r == null || r.isBlank() ) {
      return new InUse( defaultRoot(), Source.DEFAULT, ROOT_PROPERTY, ROOT_ENV );
    }
    String from = switch ( source ) {
      case PROPERTY -> "-D" + ROOT_PROPERTY;
      case ENVIRONMENT -> ROOT_ENV;
      default -> "the folder chosen in Administration";
    };
    try {
      Path p = Path.of( r );
      if ( !p.isAbsolute() || !Files.isDirectory( p ) ) {
        throw new SQLException( "DuckDB: the DuckDB folder (" + from + ") must be an existing folder, given as a "
          + "full path", "08001" );
      }
      return new InUse( p.toRealPath(), source, ROOT_PROPERTY, ROOT_ENV );
    } catch ( IOException | InvalidPathException e ) {
      throw new SQLException( "DuckDB: the DuckDB folder (" + from + ") can't be read", "08001", e );
    }
  }

  /** CWBA-1371: the folder chosen in Administration; none outside a Helix server, or on a server without the choice. */
  private static java.util.Optional<Path> chosenInAdministration() {
    try {
      return org.pentaho.helix.connector.spi.DataFolders.chosen( "duckdb" );
    } catch ( LinkageError olderServer ) {
      return java.util.Optional.empty();
    }
  }


  /** The default DuckDB folder of a Helix server, made when it isn't there. */
  private Path defaultRoot() throws SQLException {
    Path system = serverSystem( jar.get() );
    if ( system == null ) {
      throw new SQLException( "DuckDB: no DuckDB folder is set. On a Helix server the connector uses "
        + "pentaho-solutions/system/" + DEFAULT_FOLDER + "; here (a Tray or Carte worker, or the PDI designer) set "
        + ROOT_ENV + " or -D" + ROOT_PROPERTY + " to a full path", "08001" );
    }
    Path folder = system.resolve( DEFAULT_FOLDER );
    try {
      if ( !Files.exists( folder, LinkOption.NOFOLLOW_LINKS ) ) {
        try {
          Files.createDirectory( folder, PosixFilePermissions.asFileAttribute(
            PosixFilePermissions.fromString( "rwx------" ) ) );
        } catch ( UnsupportedOperationException notPosix ) {
          Files.createDirectory( folder );
        } catch ( java.nio.file.FileAlreadyExistsException made ) {
          // another connection made it first
        }
      }
      Path real = folder.toRealPath();
      if ( !Files.isDirectory( real ) || !real.startsWith( system.toRealPath() ) ) {
        throw new SQLException( "DuckDB: pentaho-solutions/system/" + DEFAULT_FOLDER + " must be a folder inside "
          + "pentaho-solutions/system", "08001" );
      }
      return real;
    } catch ( IOException | InvalidPathException e ) {
      throw new SQLException( "DuckDB: the DuckDB folder pentaho-solutions/system/" + DEFAULT_FOLDER
        + " can't be made or read", "08001", e );
    }
  }

  /** {@code relative} resolved inside {@code root}; refused when it is absolute, empty or climbs out. */
  static Path inside( Path root, String relative, String what ) throws SQLException {
    String r = relative.trim();
    if ( r.isEmpty() || r.indexOf( '\0' ) >= 0 || r.contains( "?" ) || r.contains( ";" ) || r.contains( ":" )
      || r.startsWith( "/" ) || r.startsWith( "\\" ) || r.startsWith( "~" ) ) {
      throw new SQLException( "DuckDB: the " + what + " must be a path inside the DuckDB folder, such as "
        + "sales/sales.duckdb", PATH_REFUSED );
    }
    Path p;
    try {
      p = root.resolve( r ).normalize();
    } catch ( InvalidPathException e ) {
      throw new SQLException( "DuckDB: the " + what + " isn't a valid path", PATH_REFUSED );
    }
    for ( Path part : root.relativize( p ) ) {
      if ( part.toString().equals( ".." ) ) {
        throw new SQLException( "DuckDB: the " + what + " must stay inside the DuckDB folder", PATH_REFUSED );
      }
    }
    if ( !p.startsWith( root ) || p.equals( root ) ) {
      throw new SQLException( "DuckDB: the " + what + " must stay inside the DuckDB folder", PATH_REFUSED );
    }
    return p;
  }

  /** Refuses {@code p} when, with links followed, it is outside {@code root}. */
  static void insideReally( Path root, Path p, String what ) throws SQLException {
    try {
      if ( !p.toRealPath().startsWith( root ) ) {
        throw new SQLException( "DuckDB: the " + what + " leads outside the DuckDB folder", PATH_REFUSED );
      }
    } catch ( IOException e ) {
      throw new SQLException( "DuckDB: the " + what + " can't be read", "08001", e );
    }
  }

  @Override
  public DriverPropertyInfo[] getPropertyInfo( String url, Properties info ) {
    return new DriverPropertyInfo[ 0 ];
  }

  @Override
  public int getMajorVersion() {
    return duckdb.getMajorVersion();
  }

  @Override
  public int getMinorVersion() {
    return duckdb.getMinorVersion();
  }

  @Override
  public boolean jdbcCompliant() {
    return false;
  }

  @Override
  public Logger getParentLogger() throws SQLFeatureNotSupportedException {
    throw new SQLFeatureNotSupportedException();
  }
}
