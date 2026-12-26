package org.pentaho.helix.connectors.sqlite;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverPropertyInfo;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.Locale;
import java.util.Properties;
import java.util.function.Function;
import java.util.logging.Logger;

/**
 * SQLite's driver (sqlite-jdbc), kept inside a folder the administrator sets.
 *
 * <p>The URL is {@value #PREFIX} and the database file is the {@value #FILE} property (a path can't go into a
 * connector's URL), or {@code jdbc:sqlite:<path>}.
 *
 * <p>SQLite runs inside the JVM that opens it (the Helix server, a worker or the designer), and its SQL can open other
 * database files ({@code ATTACH}, and {@code VACUUM INTO}, which attaches its target) and load native extensions. A
 * connection here may only open a database file inside the SQLite folder ({@value #ROOT_PROPERTY}, or the environment
 * variable {@value #ROOT_ENV}). The path is relative, without {@code ..}, and neither the file, its folder nor its
 * journal files may be links that lead out of the folder. Attaching is off (the attached-databases limit is 0) and so
 * is loading extensions; SQL can't change either.
 *
 * <p>Only the settings below reach SQLite; any other property (a user, a password from a form) is dropped. This driver
 * doesn't register itself: the connector registry hands it out.
 */
public final class HelixSqliteDriver implements Driver {

  public static final String PREFIX = "jdbc:sqlite:";
  public static final String ROOT_PROPERTY = "helix.sqlite.root";
  public static final String ROOT_ENV = "HELIX_SQLITE_ROOT";
  /** The connection's database file, relative to the SQLite folder, when the URL is just {@value #PREFIX}. */
  public static final String FILE = "file";
  /** The files SQLite keeps next to a database. */
  static final String[] SIDE_FILES = { "-journal", "-wal", "-shm" };
  static final int MAX_BUSY_MILLIS = 600_000;

  private final Driver sqlite;
  private final Function<String, String> config;

  public HelixSqliteDriver() {
    this( new org.sqlite.JDBC(), HelixSqliteDriver::fromSystem );
  }

  HelixSqliteDriver( Driver sqlite, Function<String, String> config ) {
    this.sqlite = sqlite;
    this.config = config;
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
        throw new SQLException( "SQLite: the database file's " + side.substring( 1 ) + " file is a link", "08001" );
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

  /** The SQLite folder, which must exist. */
  Path root() throws SQLException {
    String r = config.apply( ROOT_PROPERTY );
    if ( r == null || r.isBlank() ) {
      r = config.apply( ROOT_ENV );
    }
    if ( r == null || r.isBlank() ) {
      throw new SQLException( "SQLite: no SQLite folder is set. The administrator sets it with " + ROOT_ENV
        + " (or -D" + ROOT_PROPERTY + ")", "08001" );
    }
    try {
      Path p = Path.of( r );
      if ( !p.isAbsolute() || !Files.isDirectory( p ) ) {
        throw new SQLException( "SQLite: the SQLite folder must be an existing folder, given as a full path", "08001" );
      }
      return p.toRealPath();
    } catch ( IOException | InvalidPathException e ) {
      throw new SQLException( "SQLite: the SQLite folder can't be read", "08001", e );
    }
  }

  /** {@code relative} resolved inside {@code root}; refused when it is absolute, empty or climbs out. */
  static Path inside( Path root, String relative, String what ) throws SQLException {
    String r = relative.trim();
    if ( r.isEmpty() || r.indexOf( '\0' ) >= 0 || r.contains( "?" ) || r.contains( ";" ) || r.contains( ":" )
      || r.startsWith( "/" ) || r.startsWith( "\\" ) || r.startsWith( "~" ) ) {
      throw new SQLException( "SQLite: the " + what + " must be a path inside the SQLite folder, such as "
        + "sales/sales.db", "08001" );
    }
    Path p;
    try {
      p = root.resolve( r ).normalize();
    } catch ( InvalidPathException e ) {
      throw new SQLException( "SQLite: the " + what + " isn't a valid path", "08001" );
    }
    for ( Path part : root.relativize( p ) ) {
      if ( part.toString().equals( ".." ) ) {
        throw new SQLException( "SQLite: the " + what + " must stay inside the SQLite folder", "08001" );
      }
    }
    if ( !p.startsWith( root ) || p.equals( root ) ) {
      throw new SQLException( "SQLite: the " + what + " must stay inside the SQLite folder", "08001" );
    }
    return p;
  }

  /** Refuses {@code p} when, with links followed, it is outside {@code root}. */
  static void insideReally( Path root, Path p, String what ) throws SQLException {
    try {
      if ( !p.toRealPath().startsWith( root ) ) {
        throw new SQLException( "SQLite: the " + what + " leads outside the SQLite folder", "08001" );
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
