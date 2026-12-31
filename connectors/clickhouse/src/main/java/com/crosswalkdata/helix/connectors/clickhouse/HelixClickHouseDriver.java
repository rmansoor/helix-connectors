package com.crosswalkdata.helix.connectors.clickhouse;

import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverPropertyInfo;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.Properties;
import java.util.TimeZone;
import java.util.logging.Logger;

/**
 * ClickHouse's JDBC driver, with dates and times that round-trip unchanged (CWBA-643).
 *
 * <p>ClickHouse's DateTime is an instant shown in a time zone, and the driver writes a Java date-time without a zone
 * as a time in this JVM's zone, but reads it back in the server's. On a Helix server whose zone isn't the database's,
 * a value written as 10:15 would read back shifted. So, unless the connection names a zone itself
 * ({@code use_time_zone}), the driver and the server session both use this JVM's zone: what Helix writes, it reads
 * back the same, and ClickHouse stores the matching instant.
 */
public final class HelixClickHouseDriver implements Driver {

  static final String USE_SERVER_ZONE = "use_server_time_zone";
  static final String USE_ZONE = "use_time_zone";
  static final String SESSION_ZONE = "clickhouse_setting_session_timezone";

  private final Driver driver = new com.clickhouse.jdbc.Driver();

  @Override
  public Connection connect( String url, Properties info ) throws SQLException {
    if ( !acceptsURL( url ) ) {
      return null;
    }
    return driver.connect( url, withZone( url, info, TimeZone.getDefault().getID() ) );
  }

  static Properties withZone( String url, Properties info, String zone ) {
    Properties p = new Properties();
    if ( info != null ) {
      p.putAll( info );
    }
    if ( !p.containsKey( USE_ZONE ) && !url.contains( USE_ZONE + "=" ) ) {
      p.setProperty( USE_SERVER_ZONE, "false" );
      p.setProperty( USE_ZONE, zone );
      p.setProperty( SESSION_ZONE, zone );
    }
    return p;
  }

  @Override
  public boolean acceptsURL( String url ) throws SQLException {
    return driver.acceptsURL( url );
  }

  @Override
  public DriverPropertyInfo[] getPropertyInfo( String url, Properties info ) throws SQLException {
    return driver.getPropertyInfo( url, info );
  }

  @Override
  public int getMajorVersion() {
    return driver.getMajorVersion();
  }

  @Override
  public int getMinorVersion() {
    return driver.getMinorVersion();
  }

  @Override
  public boolean jdbcCompliant() {
    return false;
  }

  @Override
  public Logger getParentLogger() throws SQLFeatureNotSupportedException {
    return driver.getParentLogger();
  }
}
