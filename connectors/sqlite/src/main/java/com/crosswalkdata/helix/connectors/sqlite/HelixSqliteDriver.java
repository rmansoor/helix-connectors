package com.crosswalkdata.helix.connectors.sqlite;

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
import java.util.Locale;
import java.util.Properties;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.logging.Logger;

/**
 * SQLite's driver (sqlite-jdbc), kept inside the server's SQLite folder.
 *
 * <p>The URL is {@value #PREFIX} and the database file is the {@value #FILE} property (a path can't go into a
 * connector's URL), or {@code jdbc:sqlite:<path>}.
 *
 * <p>SQLite runs inside the JVM that opens it (the Helix server, a worker or the designer), and its SQL can open other
 * database files ({@code ATTACH}, and {@code VACUUM INTO}, which attaches its target) and load native extensions. A
 * connection here may only open a database file inside the SQLite folder ({@value #ROOT_PROPERTY}, or the environment
 * variable {@value #ROOT_ENV}; on a Helix server without either, {@code pentaho-solutions/system/}{@value
 * #DEFAULT_FOLDER}, CWBA-1342). The path is relative, without {@code ..}, and neither the file, its folder nor its
 * journal files may be links that lead out of the folder. Attaching is off (the attached-databases limit is 0) and so
 * is loading extensions; SQL can't change either.
 *
 * <p>Only the settings below reach SQLite; any other property (a user, a password from a form) is dropped. This driver
 * doesn't register itself: the connector registry hands it out.
 */
public final class HelixSqliteDriver implements Driver, org.pentaho.helix.connector.spi.DataFolder {

  public static final String PREFIX = "jdbc:sqlite:";
  public static final String ROOT_PROPERTY = "helix.sqlite.root";
  public static final String ROOT_ENV = "HELIX_SQLITE_ROOT";
  /**
   * The SQLite folder on a Helix server when neither setting is given (CWBA-1342), in {@code pentaho-solutions/system/}.
   * The package declares it as its data folder, so upgrades and removals keep it.
   */
  public static final String DEFAULT_FOLDER = "connector-sqlite-data";
  /** The connection's database file, relative to the SQLite folder, when the URL is just {@value #PREFIX}. */
  public static final String FILE = "file";

  /**
   * CWBA-1407: the SQLState of a database file (or files folder) path that is refused: absolute, invalid, climbing out
   * of the SQLite folder, or a link leading out. Not {@code 08001} ("can't connect"), so the connection test can say
   * what is wrong. Class HX is implementation-defined; no driver uses it.
   */
  public static final String PATH_REFUSED = "HXP01";
  /** The files SQLite keeps next to a database. */
  static final String[] SIDE_FILES = { "-journal", "-wal", "-shm" };
  static final int MAX_BUSY_MILLIS = 600_000;

  private final Driver sqlite;
  private final Function<String, String> config;
  /** This connector's jar, from which the server's {@code system} folder is found; null when it can't be told. */
  private final Supplier<Path> jar;

  public HelixSqliteDriver() {
    this( new org.sqlite.JDBC(), HelixSqliteDriver::fromSystem );
  }

  HelixSqliteDriver( Driver sqlite, Function<String, String> config ) {
    this( sqlite, config, HelixSqliteDriver::ownJar );
  }

  HelixSqliteDriver( Driver sqlite, Function<String, String> config, Supplier<Path> jar ) {
    this.sqlite = sqlite;
    this.config = config;
    this.jar = jar;
  }

  /** Where this class was loaded from, or null. */
  static Path ownJar() {
    try {
      return Path.of( HelixSqliteDriver.class.getProtectionDomain().getCodeSource().getLocation().toURI() );
    } catch ( java.net.URISyntaxException | RuntimeException e ) {
      return null;
    }
  }

  /**
   * The Helix server's {@code pentaho-solutions/system} folder when {@code jar} is this connector's jar in a server's
   * package layout ({@code <system>/<package>/connectors/sqlite/lib/<jar>}, with {@code <system>/pentaho.xml}), else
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
      || !"sqlite".equals( String.valueOf( connector.getFileName() ) )
      || !"connectors".equals( String.valueOf( connectors.getFileName() ) )
      || !Files.isRegularFile( system.resolve( "pentaho.xml" ) ) ) {
      return null;
    }
    return system;
  }

  private static String fromSystem( String name ) {
    return ROOT_PROPERTY.equals( name ) ? System.getProperty( name ) : System.getenv( name );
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
    Properties settings = settings( info == null ? new Properties() : info );
    boolean readOnly = "true".equals( settings.getProperty( "open_mode_read_only" ) );
    settings.remove( "open_mode_read_only" );
    if ( readOnly ) {
      settings.setProperty( "open_mode", "1" ); // SQLITE_OPEN_READONLY
    } else {
      try {
        Files.createDirectories( database.getParent() );
      } catch ( IOException e ) {
        throw new SQLException( "SQLite: can't make the database file's folder", "58030", e );
      }
    }
    insideReally( root, database.getParent(), "database file" );
    if ( Files.exists( database, LinkOption.NOFOLLOW_LINKS ) ) {
      insideReally( root, database, "database file" );
    } else if ( readOnly ) {
      throw new SQLException( "SQLite: the database file doesn't exist (read only opens no new file)", "08001" );
    }
    for ( String side : SIDE_FILES ) {
      if ( Files.isSymbolicLink( database.resolveSibling( database.getFileName() + side ) ) ) {
        throw new SQLException( "SQLite: the database file's " + side.substring( 1 ) + " file is a link", PATH_REFUSED );
      }
    }
    return Adapted.wrap( sqlite.connect( PREFIX + database, settings ) );
  }

  /** The SQLite settings for a connection: the allowed ones from {@code info}, then the fixed ones. */
  static Properties settings( Properties info ) throws SQLException {
    Properties p = new Properties();
    String mode = text( info, "access_mode" );
    if ( mode != null ) {
      switch ( mode.toLowerCase( Locale.ROOT ) ) {
        case "automatic" -> {
          // read and write, the file made when it isn't there
        }
        case "read_only" -> p.setProperty( "open_mode_read_only", "true" );
        default -> throw new SQLException( "SQLite: access must be automatic or read_only", "22023" );
      }
    }
    String busy = text( info, "busy_timeout" );
    int millis = 5_000;
    if ( busy != null ) {
      try {
        millis = Integer.parseInt( busy );
      } catch ( NumberFormatException e ) {
        millis = -1;
      }
      if ( millis < 0 || millis > MAX_BUSY_MILLIS ) {
        throw new SQLException( "SQLite: the wait for a locked file must be 0 to " + MAX_BUSY_MILLIS + " ms", "22023" );
      }
    }
    p.setProperty( "busy_timeout", Integer.toString( millis ) );
    // no other database files, and no native extensions
    p.setProperty( "limit_attached", "0" );
    p.setProperty( "enable_load_extension", "false" );
    // dates and times as ISO text, which other SQLite programs read too
    p.setProperty( "date_class", "TEXT" );
    p.setProperty( "date_string_format", "yyyy-MM-dd HH:mm:ss.SSS" );
    return p;
  }

  private static String text( Properties info, String name ) {
    String v = info.getProperty( name );
    return v == null || v.isBlank() ? null : v.trim();
  }

  /**
   * The SQLite folder: {@value #ROOT_PROPERTY}, else {@value #ROOT_ENV}, which must be an existing folder; else, on a
   * Helix server, {@code <system>/}{@value #DEFAULT_FOLDER}, made owner-only when it isn't there (CWBA-1342).
   */
  Path root() throws SQLException {
    return dataFolder().folder();
  }

  /**
   * CWBA-1371: the SQLite folder a new connection uses, and where it comes from. The first one set wins:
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
        throw new SQLException( "SQLite: the SQLite folder (" + from + ") must be an existing folder, given as a "
          + "full path", "08001" );
      }
      return new InUse( p.toRealPath(), source, ROOT_PROPERTY, ROOT_ENV );
    } catch ( IOException | InvalidPathException e ) {
      throw new SQLException( "SQLite: the SQLite folder (" + from + ") can't be read", "08001", e );
    }
  }

  /** CWBA-1371: the folder chosen in Administration; none outside a Helix server, or on a server without the choice. */
  private static java.util.Optional<Path> chosenInAdministration() {
    try {
      return org.pentaho.helix.connector.spi.DataFolders.chosen( "sqlite" );
    } catch ( LinkageError olderServer ) {
      return java.util.Optional.empty();
    }
  }


  /** The default SQLite folder of a Helix server, made when it isn't there. */
  private Path defaultRoot() throws SQLException {
    Path system = serverSystem( jar.get() );
    if ( system == null ) {
      throw new SQLException( "SQLite: no SQLite folder is set. On a Helix server the connector uses "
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
        throw new SQLException( "SQLite: pentaho-solutions/system/" + DEFAULT_FOLDER + " must be a folder inside "
          + "pentaho-solutions/system", "08001" );
      }
      return real;
    } catch ( IOException | InvalidPathException e ) {
      throw new SQLException( "SQLite: the SQLite folder pentaho-solutions/system/" + DEFAULT_FOLDER
        + " can't be made or read", "08001", e );
    }
  }

  /** {@code relative} resolved inside {@code root}; refused when it is absolute, empty or climbs out. */
  static Path inside( Path root, String relative, String what ) throws SQLException {
    String r = relative.trim();
    if ( r.isEmpty() || r.indexOf( '\0' ) >= 0 || r.contains( "?" ) || r.contains( ";" ) || r.contains( ":" )
      || r.startsWith( "/" ) || r.startsWith( "\\" ) || r.startsWith( "~" ) ) {
      throw new SQLException( "SQLite: the " + what + " must be a path inside the SQLite folder, such as "
        + "sales/sales.db", PATH_REFUSED );
    }
    Path p;
    try {
      p = root.resolve( r ).normalize();
    } catch ( InvalidPathException e ) {
      throw new SQLException( "SQLite: the " + what + " isn't a valid path", PATH_REFUSED );
    }
    for ( Path part : root.relativize( p ) ) {
      if ( part.toString().equals( ".." ) ) {
        throw new SQLException( "SQLite: the " + what + " must stay inside the SQLite folder", PATH_REFUSED );
      }
    }
    if ( !p.startsWith( root ) || p.equals( root ) ) {
      throw new SQLException( "SQLite: the " + what + " must stay inside the SQLite folder", PATH_REFUSED );
    }
    return p;
  }

  /** Refuses {@code p} when, with links followed, it is outside {@code root}. */
  static void insideReally( Path root, Path p, String what ) throws SQLException {
    try {
      if ( !p.toRealPath().startsWith( root ) ) {
        throw new SQLException( "SQLite: the " + what + " leads outside the SQLite folder", PATH_REFUSED );
      }
    } catch ( IOException e ) {
      throw new SQLException( "SQLite: the " + what + " can't be read", "08001", e );
    }
  }

  @Override
  public DriverPropertyInfo[] getPropertyInfo( String url, Properties info ) {
    return new DriverPropertyInfo[ 0 ];
  }

  @Override
  public int getMajorVersion() {
    return sqlite.getMajorVersion();
  }

  @Override
  public int getMinorVersion() {
    return sqlite.getMinorVersion();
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
