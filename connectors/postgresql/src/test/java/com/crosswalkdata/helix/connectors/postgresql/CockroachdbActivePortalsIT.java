// SPDX-FileCopyrightText: 2026 CrossWalk Data
// SPDX-License-Identifier: Apache-2.0
package com.crosswalkdata.helix.connectors.postgresql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * Column metadata read while a result set's cursor is open (CWBA-1256), against the database scripts/kit-db.sh
 * cockroachdb starts.
 *
 * <p>This is what the dataset sample, a report and a pipeline's Table Input do: run a query with a row cap and a fetch
 * size, autocommit off, and ask {@link ResultSetMetaData} for a column's nullability and type name while rows are
 * still to be read. pgjdbc then looks the column up on the same connection. CockroachDB 26.2 refuses that with
 * "multiple active portals is in preview" unless {@code multiple_active_portals_enabled} is on, so these tests fail
 * on a driver that doesn't turn it on, and pass when it does.
 */
@EnabledIfEnvironmentVariable( named = "KIT_DB_KIND", matches = "cockroachdb" )
class CockroachdbActivePortalsIT {

  private static final String TABLE = "kit_portals";
  private static final int ROWS = 50;
  private static final int CAP = 11;
  private static final int FETCH = 5;

  private static String url() {
    return "jdbc:postgresql://" + System.getenv( "KIT_DB_HOST" ) + ":" + System.getenv( "KIT_DB_PORT" ) + "/"
      + System.getenv( "KIT_DB_NAME" ) + "?sslmode=disable";
  }

  private static Properties credentials() {
    Properties p = new Properties();
    p.setProperty( "user", System.getenv( "KIT_DB_USER" ) );
    p.setProperty( "password", System.getenv( "KIT_DB_PASSWORD" ) );
    return p;
  }

  /** A connection as Helix makes it: through the connector package's driver, with only the user and password. */
  private static Connection helixConnection( String urlSuffix, Properties extra ) throws SQLException {
    Properties p = credentials();
    p.putAll( extra );
    Connection c = new HelixPostgresDriver().connect( url() + urlSuffix, p );
    assertNotNull( c );
    return c;
  }

  @BeforeAll
  static void table() throws SQLException {
    try ( Connection c = helixConnection( "", new Properties() ); Statement s = c.createStatement() ) {
      s.execute( "DROP TABLE IF EXISTS " + TABLE );
      s.execute( "CREATE TABLE " + TABLE + " (id BIGINT PRIMARY KEY, name VARCHAR(40) NOT NULL, amount NUMERIC(10,2))" );
      s.execute( "INSERT INTO " + TABLE + " SELECT g, 'n' || g::STRING, g * 1.5 FROM generate_series(1, " + ROWS + ") g" );
    }
  }

  @AfterAll
  static void dropTable() throws SQLException {
    try ( Connection c = helixConnection( "", new Properties() ); Statement s = c.createStatement() ) {
      s.execute( "DROP TABLE IF EXISTS " + TABLE );
    }
  }

  /** Runs the query the way data-access's sample did: fetch size and row cap set, then the metadata, then the rows. */
  private static String sampleThenMetadata( Connection c ) throws SQLException {
    c.setAutoCommit( false );
    try ( PreparedStatement ps = c.prepareStatement( "SELECT * FROM " + TABLE ) ) {
      ps.setMaxRows( CAP );
      ps.setFetchSize( FETCH );
      try ( ResultSet rs = ps.executeQuery() ) {
        ResultSetMetaData md = rs.getMetaData();
        StringBuilder columns = new StringBuilder();
        for ( int i = 1; i <= md.getColumnCount(); i++ ) {
          columns.append( md.getColumnLabel( i ) ).append( ':' ).append( md.getColumnTypeName( i ) ).append( ':' )
            .append( md.isNullable( i ) ).append( ' ' );
        }
        int rows = 0;
        while ( rs.next() ) {
          rows++;
        }
        assertEquals( CAP, rows );
        return columns.toString().trim();
      }
    } finally {
      c.rollback();
    }
  }

  @Test
  void metadataWhileTheCursorIsOpenWorksWithoutAnyOption() throws SQLException {
    try ( Connection c = helixConnection( "", new Properties() ) ) {
      assertEquals( "id:int8:0 name:text:0 amount:numeric:1", sampleThenMetadata( c ) );
    }
  }

  @Test
  void theSessionVariableIsOn() throws SQLException {
    try ( Connection c = helixConnection( "", new Properties() ); Statement s = c.createStatement();
          ResultSet rs = s.executeQuery( "SHOW " + HelixPostgresDriver.MULTIPLE_PORTALS ) ) {
      assertTrue( rs.next() );
      assertEquals( "on", rs.getString( 1 ) );
    }
  }

  @Test
  void optionsTheUserSetAreLeftAlone() throws SQLException {
    // the user's own options win: here they set the variable off, so the driver must not turn it on
    try ( Connection c = helixConnection( "&options=-c%20" + HelixPostgresDriver.MULTIPLE_PORTALS + "%3Dfalse", new Properties() );
          Statement s = c.createStatement(); ResultSet rs = s.executeQuery( "SHOW " + HelixPostgresDriver.MULTIPLE_PORTALS ) ) {
      assertTrue( rs.next() );
      assertEquals( "off", rs.getString( 1 ) );
    }
  }
}
