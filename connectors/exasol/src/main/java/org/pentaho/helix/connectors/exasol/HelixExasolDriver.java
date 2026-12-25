package org.pentaho.helix.connectors.exasol;

import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverPropertyInfo;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;
import java.util.logging.Logger;

/**
 * Exasol's JDBC driver, which the customer installs (CWBA-772), as Helix's JDBC code expects it. The driver is loaded
 * by name from the connector's own class loader, which holds this wrapper and the customer's jar; this package carries
 * no Exasol code.
 *
 * <p>Settings that make the driver write or read files on the Helix server (its debug log, a Kerberos configuration)
 * are refused. The connections are {@link Adapted}: dates and timestamps as {@code java.time} values, and Exasol's
 * whole numbers ({@code DECIMAL(p,0)}, p up to 18, which is what Exasol's BIGINT and INTEGER are) as BIGINT.
 *
 * <p>This driver doesn't register itself: the connector registry hands it out.
 */
public final class HelixExasolDriver implements Driver {

  public static final String PREFIX = "jdbc:exa:";
  static final String EXASOL_DRIVER = "com.exasol.jdbc.EXADriver";

  /** Driver settings refused when set at all, lower case: they reach the Helix server's own files. */
  static final Set<String> REFUSED = Set.of( "debug", "logdir", "kerberosconfig", "kerberosrealm", "kerberoshostname",
    "kerberosservicename", "kerberosusername" );

  private final Driver exasol;

  public HelixExasolDriver() {
    this( newDriver() );
  }

  HelixExasolDriver( Driver exasol ) {
    this.exasol = exasol;
  }

  private static Driver newDriver() {
    try {
      return (Driver) Class.forName( EXASOL_DRIVER, true, HelixExasolDriver.class.getClassLoader() ).getConstructor()
        .newInstance();
    } catch ( ReflectiveOperationException | LinkageError e ) {
      throw new IllegalStateException( "Exasol's JDBC driver isn't installed (Plugins > Connector drivers)", e );
    }
  }

  @Override
  public boolean acceptsURL( String url ) {
    return url != null && url.regionMatches( true, 0, PREFIX, 0, PREFIX.length() );
  }

  @Override
  public Connection connect( String url, Properties info ) throws SQLException {
    if ( !acceptsURL( url ) ) {
      return null;
    }
    check( url, info );
    return Adapted.wrap( exasol.connect( url, info ) );
  }

  /** Refuses the settings in {@link #REFUSED}, given as properties or in the URL ({@code ;name=value}). */
  static void check( String url, Properties info ) throws SQLException {
    if ( info != null ) {
      for ( String k : info.stringPropertyNames() ) {
        if ( REFUSED.contains( k.toLowerCase( Locale.ROOT ) ) ) {
          throw new SQLException( "Exasol: the setting " + k + " can't be used from Helix", "42000" );
        }
      }
    }
    int semi = url.indexOf( ';' );
    if ( semi >= 0 ) {
      for ( String part : url.substring( semi + 1 ).split( ";" ) ) {
        int eq = part.indexOf( '=' );
        String k = ( eq < 0 ? part : part.substring( 0, eq ) ).trim().toLowerCase( Locale.ROOT );
        if ( REFUSED.contains( k ) ) {
          throw new SQLException( "Exasol: the setting " + k + " can't be used from Helix", "42000" );
        }
      }
    }
  }

  @Override
  public DriverPropertyInfo[] getPropertyInfo( String url, Properties info ) {
    return new DriverPropertyInfo[ 0 ];
  }

  @Override
  public int getMajorVersion() {
    return exasol.getMajorVersion();
  }

  @Override
  public int getMinorVersion() {
    return exasol.getMinorVersion();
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
