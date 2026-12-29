package com.crosswalkdata.helix.connectors.postgresql;

import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverPropertyInfo;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.logging.Logger;
import org.postgresql.PGConnection;

/**
 * The PostgreSQL JDBC driver, for every connector of this package (CWBA-1244).
 *
 * <p>pgjdbc 42.7.15 writes the name patterns of its {@link java.sql.DatabaseMetaData} queries as
 * {@code OPERATOR(pg_catalog.~~)} (CVE-2026-134844). CockroachDB 26.2.10 to 26.2.12 can't parse that, so
 * {@code getTables}, {@code getColumns} and the other pattern calls fail there. A connection to such a server gets
 * {@link PatternMetadata}'s metadata, which asks pgjdbc without the patterns and applies them itself.
 *
 * <p>Every other connection is pgjdbc's own, unchanged: a server that doesn't report {@code crdb_version} at sign-in
 * (PostgreSQL, AlloyDB, Greenplum) costs nothing more. A CockroachDB server is checked with one query, once per
 * CockroachDB build this driver meets.
 *
 * <p>A connection to CockroachDB also gets {@code multiple_active_portals_enabled = true} (CWBA-1256), unless the
 * connection's {@code options} are set: pgjdbc keeps a cursor open for a result set read with a fetch size, and asks the
 * server for a column's nullability or type name while it is open, on the same connection. PostgreSQL allows that;
 * CockroachDB refuses it ("multiple active portals is in preview") unless the session variable is on. Setting it where
 * the connection is made protects every caller: datasets, reports, pipelines.
 *
 * <p>Kettle opens connections through {@link java.sql.DriverManager} by URL, so whichever of this package's
 * connectors registered first serves every {@code jdbc:postgresql:} URL: that is why all four use this driver.
 */
public final class HelixPostgresDriver implements Driver {

  /** CockroachDB's own version, sent at sign-in; PostgreSQL doesn't send it. */
  static final String CRDB_VERSION = "crdb_version";
  static final String PROBE = "SELECT 'a' OPERATOR(pg_catalog.~~) 'a'";
  private static final String SYNTAX_ERROR = "42601";
  /** CockroachDB's session variable for several open cursors on one connection (CWBA-1256). */
  static final String MULTIPLE_PORTALS = "multiple_active_portals_enabled";
  private static final String UNDEFINED_OBJECT = "42704";

  /** Whether a CockroachDB build (its {@code crdb_version}) rejects {@link #PROBE}. */
  private static final ConcurrentMap<String, Boolean> REJECTS = new ConcurrentHashMap<>();

  private final Driver pg;

  public HelixPostgresDriver() {
    this( new org.postgresql.Driver() );
  }

  HelixPostgresDriver( Driver pg ) {
    this.pg = pg;
  }

  @Override
  public Connection connect( String url, Properties info ) throws SQLException {
    Connection c = pg.connect( url, info );
    if ( c == null ) {
      return null;
    }
    try {
      enableMultiplePortals( c, url, info );
      return rejectsLikeOperator( c ) ? PatternMetadata.wrap( c ) : c;
    } catch ( SQLException | RuntimeException e ) {
      try {
        c.close();
      } catch ( SQLException closing ) {
        e.addSuppressed( closing );
      }
      throw e;
    }
  }

  /**
   * On a CockroachDB connection, turns {@link #MULTIPLE_PORTALS} on for the session, unless the user set the
   * connection's {@code options} (in the URL or the properties): then those decide. Any other server is left alone.
   * A CockroachDB that doesn't know the variable (an old release) is left as it is.
   */
  static void enableMultiplePortals( Connection c, String url, Properties info ) throws SQLException {
    if ( c.unwrap( PGConnection.class ).getParameterStatus( CRDB_VERSION ) == null || userSetOptions( url, info ) ) {
      return;
    }
    // a new connection is in autocommit mode, so a refused SET leaves no transaction behind
    try ( Statement s = c.createStatement() ) {
      s.execute( "SET " + MULTIPLE_PORTALS + " = true" );
    } catch ( SQLException e ) {
      if ( !UNDEFINED_OBJECT.equals( e.getSQLState() ) ) {
        throw e;
      }
    }
  }

  /** Whether the connection's {@code options} are set, in the properties or as a query parameter of the URL. */
  static boolean userSetOptions( String url, Properties info ) {
    String given = info == null ? null : info.getProperty( "options" );
    if ( given != null && !given.trim().isEmpty() ) {
      return true;
    }
    int query = url == null ? -1 : url.indexOf( '?' );
    if ( query < 0 ) {
      return false;
    }
    for ( String pair : url.substring( query + 1 ).split( "&" ) ) {
      if ( pair.regionMatches( true, 0, "options=", 0, 8 ) && pair.length() > 8 ) {
        return true;
      }
    }
    return false;
  }

  /** Whether the server is a CockroachDB whose parser rejects {@code OPERATOR(pg_catalog.~~)}. */
  static boolean rejectsLikeOperator( Connection c ) throws SQLException {
    String build = c.unwrap( PGConnection.class ).getParameterStatus( CRDB_VERSION );
    if ( build == null ) {
      return false;
    }
    Boolean known = REJECTS.get( build );
    if ( known != null ) {
      return known;
    }
    boolean rejects;
    // a new connection is in autocommit mode, so a failed probe leaves no transaction behind
    try ( Statement s = c.createStatement() ) {
      s.execute( PROBE );
      rejects = false;
    } catch ( SQLException e ) {
      if ( !SYNTAX_ERROR.equals( e.getSQLState() ) ) {
        throw e;
      }
      rejects = true;
    }
    REJECTS.put( build, rejects );
    return rejects;
  }

  @Override
  public boolean acceptsURL( String url ) throws SQLException {
    return pg.acceptsURL( url );
  }

  @Override
  public DriverPropertyInfo[] getPropertyInfo( String url, Properties info ) throws SQLException {
    return pg.getPropertyInfo( url, info );
  }

  @Override
  public int getMajorVersion() {
    return pg.getMajorVersion();
  }

  @Override
  public int getMinorVersion() {
    return pg.getMinorVersion();
  }

  @Override
  public boolean jdbcCompliant() {
    return pg.jdbcCompliant();
  }

  @Override
  public Logger getParentLogger() throws SQLFeatureNotSupportedException {
    return pg.getParentLogger();
  }
}
