package com.crosswalkdata.helix.connectors.sqlite;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class HelixSqliteDriverTest {

  @TempDir
  Path tmp;

  private HelixSqliteDriver driver( Path root ) {
    return new HelixSqliteDriver( new org.sqlite.JDBC(), n -> n.equals( HelixSqliteDriver.ROOT_PROPERTY )
      ? root.toString() : null );
  }

  private static Properties file( String f ) {
    Properties p = new Properties();
    p.setProperty( HelixSqliteDriver.FILE, f );
    return p;
  }

  @Test
  void opensAFileInsideTheFolder() throws Exception {
    Path root = Files.createDirectories( tmp.resolve( "root" ) );
    try ( Connection c = driver( root ).connect( HelixSqliteDriver.PREFIX, file( "sales/sales.db" ) );
          Statement s = c.createStatement() ) {
      s.execute( "CREATE TABLE t (x INTEGER)" );
    }
    assertTrue( Files.exists( root.resolve( "sales/sales.db" ) ) );
  }

  @Test
  void refusesPathsOutsideTheFolder() throws Exception {
    Path root = Files.createDirectories( tmp.resolve( "root" ) );
    for ( String bad : new String[] { "/etc/passwd", "../x.db", "a/../../x.db", "~/x.db", ":memory:", "file:x.db",
      "x.db?mode=rwc", "x.db;y", "", "C:\\x.db" } ) {
      SQLException e = assertThrows( SQLException.class, () -> driver( root ).connect( HelixSqliteDriver.PREFIX, file( bad ) ), bad );
      // CWBA-1407: its own state, so the connection test says "path", not "no database answers"
      assertEquals( HelixSqliteDriver.PATH_REFUSED, e.getSQLState(), bad );
    }
  }

  @Test
  void refusesLinksThatLeadOutside() throws Exception {
    Path root = Files.createDirectories( tmp.resolve( "root" ) );
    Path outside = Files.createDirectories( tmp.resolve( "outside" ) );
    Files.createSymbolicLink( root.resolve( "out" ), outside );
    Files.createSymbolicLink( root.resolve( "x.db" ), outside.resolve( "x.db" ) );
    Files.writeString( outside.resolve( "x.db" ), "" );
    assertEquals( HelixSqliteDriver.PATH_REFUSED, assertThrows( SQLException.class,
      () -> driver( root ).connect( HelixSqliteDriver.PREFIX, file( "out/a.db" ) ) ).getSQLState() );
    assertEquals( HelixSqliteDriver.PATH_REFUSED, assertThrows( SQLException.class,
      () -> driver( root ).connect( HelixSqliteDriver.PREFIX, file( "x.db" ) ) ).getSQLState() );
    // a journal link would let SQLite write outside
    Files.createSymbolicLink( root.resolve( "j.db-journal" ), outside.resolve( "j" ) );
    assertEquals( HelixSqliteDriver.PATH_REFUSED, assertThrows( SQLException.class,
      () -> driver( root ).connect( HelixSqliteDriver.PREFIX, file( "j.db" ) ) ).getSQLState() );
  }

  @Test
  void sqlCantOpenOtherFilesOrLoadExtensions() throws Exception {
    Path root = Files.createDirectories( tmp.resolve( "root" ) );
    Path outside = tmp.resolve( "outside.db" );
    try ( Connection c = driver( root ).connect( HelixSqliteDriver.PREFIX, file( "a.db" ) );
          Statement s = c.createStatement() ) {
      s.execute( "CREATE TABLE t (x INTEGER)" );
      String q = outside.toString().replace( "'", "''" );
      assertThrows( SQLException.class, () -> s.execute( "ATTACH DATABASE '" + q + "' AS other" ) );
      assertThrows( SQLException.class, () -> s.execute( "VACUUM INTO '" + q + "'" ) );
      assertThrows( SQLException.class, () -> s.executeQuery( "SELECT load_extension('/tmp/x')" ).close() );
      // and SQL can't lift the limit: there is no pragma for it
      s.execute( "PRAGMA foreign_keys = ON" );
      assertThrows( SQLException.class, () -> s.execute( "ATTACH DATABASE '" + q + "' AS other" ) );
    }
    assertFalse( Files.exists( outside ) );
  }

  @Test
  void readOnlyNeverWrites() throws Exception {
    Path root = Files.createDirectories( tmp.resolve( "root" ) );
    Properties ro = file( "r.db" );
    ro.setProperty( "access_mode", "read_only" );
    assertThrows( SQLException.class, () -> driver( root ).connect( HelixSqliteDriver.PREFIX, ro ) );
    try ( Connection c = driver( root ).connect( HelixSqliteDriver.PREFIX, file( "r.db" ) );
          Statement s = c.createStatement() ) {
      s.execute( "CREATE TABLE t (x INTEGER)" );
    }
    try ( Connection c = driver( root ).connect( HelixSqliteDriver.PREFIX, ro ); Statement s = c.createStatement() ) {
      try ( ResultSet rs = s.executeQuery( "SELECT count(*) FROM t" ) ) {
        assertTrue( rs.next() );
        assertEquals( 0, rs.getInt( 1 ) );
      }
      assertThrows( SQLException.class, () -> s.execute( "INSERT INTO t VALUES (1)" ) );
    }
  }

  @Test
  void onlyItsOwnSettings() throws Exception {
    Properties in = new Properties();
    in.setProperty( "user", "x" );
    in.setProperty( "password", "secret" );
    in.setProperty( "enable_load_extension", "true" );
    in.setProperty( "limit_attached", "10" );
    in.setProperty( "busy_timeout", "2000" );
    Properties out = HelixSqliteDriver.settings( in );
    assertEquals( "false", out.getProperty( "enable_load_extension" ) );
    assertEquals( "0", out.getProperty( "limit_attached" ) );
    assertEquals( "2000", out.getProperty( "busy_timeout" ) );
    assertFalse( out.containsKey( "user" ) );
    assertFalse( out.containsKey( "password" ) );
    in.setProperty( "busy_timeout", "-1" );
    assertThrows( SQLException.class, () -> HelixSqliteDriver.settings( in ) );
    Properties mode = new Properties();
    mode.setProperty( "access_mode", "rwc" );
    assertThrows( SQLException.class, () -> HelixSqliteDriver.settings( mode ) );
  }

  @Test
  void noFolderNoConnection() {
    HelixSqliteDriver d = new HelixSqliteDriver( new org.sqlite.JDBC(), n -> null );
    SQLException e = assertThrows( SQLException.class, () -> d.connect( HelixSqliteDriver.PREFIX, file( "a.db" ) ) );
    assertTrue( e.getMessage().contains( HelixSqliteDriver.ROOT_ENV ), e.getMessage() );
  }
}
