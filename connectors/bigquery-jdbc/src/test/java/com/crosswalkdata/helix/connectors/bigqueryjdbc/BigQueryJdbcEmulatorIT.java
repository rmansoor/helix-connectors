package com.crosswalkdata.helix.connectors.bigqueryjdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.cloud.NoCredentials;
import com.google.cloud.bigquery.BigQuery;
import com.google.cloud.bigquery.BigQueryOptions;
import com.google.cloud.bigquery.Job;
import com.google.cloud.bigquery.JobInfo;
import com.google.cloud.bigquery.QueryJobConfiguration;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.ServerSocket;
import java.net.Socket;
import java.sql.Connection;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * The BigQuery JDBC connector's wrapper and Google's driver against the BigQuery emulator scripts/kit-db.sh bigquery
 * starts (project {@code KIT_DB_USER}, dataset {@code KIT_DB_NAME}), over plain HTTP to 127.0.0.1 with a throwaway
 * token. It checks what the emulator answers as BigQuery does: reads and their types, browsing, a limit, DDL, the
 * connection checks, and that no log level writes the token. Prepared statements and DML row counts need answers the
 * emulator leaves out; {@code BigQueryJdbcConformanceIT} runs them against real BigQuery.
 */
@EnabledIfEnvironmentVariable( named = "KIT_DB_HOST", matches = ".+" )
class BigQueryJdbcEmulatorIT {

  private static String project;
  private static String dataset;
  private static String host;
  private static int port;
  private static final String TOKEN = "kit-token-" + Long.toHexString( System.nanoTime() );

  @BeforeAll
  static void fixture() throws Exception {
    project = System.getenv( "KIT_DB_USER" );
    dataset = System.getenv( "KIT_DB_NAME" );
    host = System.getenv( "KIT_DB_HOST" );
    port = Integer.parseInt( System.getenv( "KIT_DB_PORT" ) );
    BigQuery bq = BigQueryOptions.newBuilder().setProjectId( project ).setHost( "http://" + host + ":" + port )
      .setCredentials( NoCredentials.getInstance() ).build().getService();
    for ( String s : new String[] { "DROP TABLE IF EXISTS " + dataset + ".jdbc_types",
      "CREATE TABLE " + dataset + ".jdbc_types (id INT64, name STRING, amount NUMERIC, ratio FLOAT64, ok BOOL, "
        + "on_day DATE)",
      "INSERT INTO " + dataset + ".jdbc_types VALUES (1, 'Zoë – 東京', NUMERIC '12.50', 0.25, true, "
        + "DATE '2026-12-22'), (2, NULL, NULL, NULL, NULL, NULL)" } ) {
      Job job = bq.create( JobInfo.of( QueryJobConfiguration.newBuilder( s ).setUseLegacySql( false ).build() ) )
        .waitFor();
      assertTrue( job != null && job.getStatus().getError() == null, "set-up: " + s );
    }
  }

  private static Properties props( String timeout ) {
    Properties p = new Properties();
    p.setProperty( "OAuthAccessToken", TOKEN );
    p.setProperty( "DefaultDataset", dataset );
    p.setProperty( "tls", "false" );
    p.setProperty( "timeout", timeout );
    return p;
  }

  private static Connection connect( String h, int p, String timeout ) throws SQLException {
    return new HelixBigQueryJdbcDriver().connect( HelixBigQueryJdbcDriver.PREFIX + h + ":" + p + ";ProjectId="
      + project, props( timeout ) );
  }

  @Test
  void readsRowsWithTheirTypes() throws SQLException {
    try ( Connection c = connect( host, port, "30" ); Statement s = c.createStatement();
          ResultSet r = s.executeQuery( "SELECT * FROM `" + dataset + "`.jdbc_types ORDER BY id" ) ) {
      assertTrue( c.isValid( 10 ) );
      assertTrue( r.next() );
      assertEquals( 1L, r.getLong( "id" ) );
      assertEquals( "Zoë – 東京", r.getString( "name" ) );
      assertEquals( 0, new BigDecimal( "12.5" ).compareTo( r.getBigDecimal( "amount" ) ) );
      assertEquals( 0.25, r.getDouble( "ratio" ) );
      assertTrue( r.getBoolean( "ok" ) );
      assertEquals( Date.valueOf( "2026-12-22" ), r.getDate( "on_day" ) );
      assertTrue( r.next() );
      assertNull( r.getString( "name" ) );
      assertNull( r.getBigDecimal( "amount" ) );
      assertFalse( r.next() );
    }
  }

  @Test
  void aLimitAndBrowsingWork() throws SQLException {
    try ( Connection c = connect( host, port, "30" ) ) {
      try ( Statement s = c.createStatement();
            ResultSet r = s.executeQuery( "SELECT id FROM `" + dataset + "`.jdbc_types LIMIT 1" ) ) {
        assertTrue( r.next() );
        assertFalse( r.next() );
      }
      List<String> tables = new ArrayList<>();
      try ( ResultSet r = c.getMetaData().getTables( project, dataset, "%", null ) ) {
        while ( r.next() ) {
          tables.add( r.getString( "TABLE_NAME" ) );
        }
      }
      assertTrue( tables.contains( "jdbc_types" ), "tables: " + tables );
      int columns = 0;
      try ( ResultSet r = c.getMetaData().getColumns( project, dataset, "jdbc_types", "%" ) ) {
        while ( r.next() ) {
          columns++;
        }
      }
      assertEquals( 6, columns );
    }
  }

  @Test
  void autocommitIsOnlyRememberedWithoutASession() throws SQLException {
    try ( Connection c = connect( host, port, "30" ) ) {
      c.setAutoCommit( false );
      assertFalse( c.getAutoCommit() );
      try ( Statement s = c.createStatement(); ResultSet r = s.executeQuery( "SELECT 1" ) ) {
        assertTrue( r.next() );
        assertEquals( c, s.getConnection() );
      }
      c.commit();
      c.rollback();
      c.setAutoCommit( true );
      assertFalse( c.getMetaData().supportsTransactions() );
    }
  }

  @Test
  void ddlRuns() throws SQLException {
    try ( Connection c = connect( host, port, "30" ); Statement s = c.createStatement() ) {
      s.execute( "CREATE TABLE `" + dataset + "`.jdbc_ddl (id INT64)" );
      s.execute( "DROP TABLE `" + dataset + "`.jdbc_ddl" );
    }
  }

  @Test
  void aClosedPortFailsQuickly() throws IOException {
    int closed;
    try ( ServerSocket s = new ServerSocket( 0 ) ) {
      closed = s.getLocalPort();
    }
    long t0 = System.nanoTime();
    assertThrows( SQLException.class, () -> {
      try ( Connection c = connect( "127.0.0.1", closed, "5" ); Statement s = c.createStatement() ) {
        s.executeQuery( "SELECT 1" ).close();
      }
    } );
    assertTrue( System.nanoTime() - t0 < 20_000_000_000L, "took " + ( System.nanoTime() - t0 ) / 1_000_000 + " ms" );
  }

  @Test
  void aSilentHostTimesOut() throws Exception {
    try ( ServerSocket silent = new ServerSocket( 0 ) ) {
      List<Socket> held = new ArrayList<>();
      Thread accept = new Thread( () -> {
        try {
          while ( true ) {
            held.add( silent.accept() );
          }
        } catch ( IOException done ) {
          // closed
        }
      } );
      accept.setDaemon( true );
      accept.start();
      long t0 = System.nanoTime();
      assertThrows( SQLException.class, () -> {
        try ( Connection c = connect( "127.0.0.1", silent.getLocalPort(), "5" ); Statement s = c.createStatement() ) {
          s.executeQuery( "SELECT 1" ).close();
        }
      } );
      long ms = ( System.nanoTime() - t0 ) / 1_000_000;
      assertTrue( ms < 45_000, "took " + ms + " ms with a 5 s timeout" );
      for ( Socket s : held ) {
        s.close();
      }
    }
  }

  @Test
  void noLogLevelWritesTheToken() throws SQLException {
    Logger root = Logger.getLogger( "" );
    Level was = root.getLevel();
    List<String> seen = new ArrayList<>();
    Handler h = new Handler() {
      @Override
      public void publish( LogRecord r ) {
        seen.add( r.getLoggerName() + " " + r.getMessage() + " " + java.util.Arrays.toString( r.getParameters() ) );
      }

      @Override
      public void flush() {
      }

      @Override
      public void close() {
      }
    };
    h.setLevel( Level.ALL );
    root.setLevel( Level.ALL );
    root.addHandler( h );
    try ( Connection c = connect( host, port, "30" ); Statement s = c.createStatement();
          ResultSet r = s.executeQuery( "SELECT COUNT(*) FROM `" + dataset + "`.jdbc_types" ) ) {
      assertTrue( r.next() );
    } finally {
      root.removeHandler( h );
      root.setLevel( was );
    }
    assertFalse( seen.isEmpty(), "nothing was logged at ALL, so the check proves nothing" );
    List<String> leaks = seen.stream().filter( l -> l.contains( TOKEN ) ).map( l -> l.replace( TOKEN, "<token>" ) )
      .map( l -> l.length() > 300 ? l.substring( 0, 300 ) : l ).toList();
    assertTrue( leaks.isEmpty(), "the token shows in the log: " + leaks );
  }
}
