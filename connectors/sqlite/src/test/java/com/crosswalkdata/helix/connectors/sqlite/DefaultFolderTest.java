// SPDX-FileCopyrightText: 2026 CrossWalk Data
// SPDX-License-Identifier: Apache-2.0
package com.crosswalkdata.helix.connectors.sqlite;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.Properties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * On a Helix server, a SQLite connection opens without HELIX_SQLITE_ROOT or -Dhelix.sqlite.root (CWBA-1342): the
 * connector uses pentaho-solutions/system/connector-sqlite-data, which it finds from its own jar's place in the package
 * layout.
 */
class DefaultFolderTest {

  @TempDir
  Path tmp;
  Path system;
  Path jar;

  @BeforeEach
  void serverLayout() throws Exception {
    system = Files.createDirectories( tmp.resolve( "pentaho-solutions/system" ) ).toRealPath();
    Files.writeString( system.resolve( "pentaho.xml" ), "<pentaho-system/>" );
    jar = Files.createDirectories( system.resolve( "connector-sqlite/connectors/sqlite/lib" ) )
      .resolve( "helix-sqlite-connector.jar" );
  }

  private HelixSqliteDriver driver( Map<String, String> settings ) {
    return new HelixSqliteDriver( new org.sqlite.JDBC(), settings::get, () -> jar );
  }

  private static Properties file( String path ) {
    Properties p = new Properties();
    p.setProperty( HelixSqliteDriver.FILE, path );
    return p;
  }

  @Test
  void onAServerWithoutASettingTheDefaultFolderIsMadeOwnerOnly() throws Exception {
    Path folder = system.resolve( HelixSqliteDriver.DEFAULT_FOLDER );
    assertFalse( Files.exists( folder ) );
    try ( Connection c = driver( Map.of() ).connect( HelixSqliteDriver.PREFIX, file( "sales/sales.db" ) );
          Statement st = c.createStatement() ) {
      st.execute( "CREATE TABLE t (a INTEGER)" );
      st.execute( "INSERT INTO t VALUES (42)" );
      try ( ResultSet rs = st.executeQuery( "SELECT a FROM t" ) ) {
        assertTrue( rs.next() );
        assertEquals( 42, rs.getInt( 1 ) );
      }
    }
    assertTrue( Files.isRegularFile( folder.resolve( "sales/sales.db" ) ) );
    assertEquals( "rwx------", PosixFilePermissions.toString( Files.getPosixFilePermissions( folder ) ) );
  }

  @Test
  void anExistingDefaultFolderIsKept() throws Exception {
    Path folder = Files.createDirectories( system.resolve( HelixSqliteDriver.DEFAULT_FOLDER ) );
    Files.setPosixFilePermissions( folder, PosixFilePermissions.fromString( "rwxr-x---" ) );
    try ( Connection c = driver( Map.of() ).connect( HelixSqliteDriver.PREFIX, file( "a.db" ) ) ) {
      assertFalse( c.isClosed() );
    }
    assertEquals( "rwxr-x---", PosixFilePermissions.toString( Files.getPosixFilePermissions( folder ) ) );
  }

  @Test
  void theSettingsStillWin() throws Exception {
    Path given = Files.createDirectories( tmp.resolve( "given" ) ).toRealPath();
    for ( String name : new String[] { HelixSqliteDriver.ROOT_ENV, HelixSqliteDriver.ROOT_PROPERTY } ) {
      try ( Connection c = driver( Map.of( name, given.toString() ) ).connect( HelixSqliteDriver.PREFIX,
        file( name + ".db" ) ) ) {
        assertFalse( c.isClosed() );
      }
      assertTrue( Files.isRegularFile( given.resolve( name + ".db" ) ), name );
    }
    assertFalse( Files.exists( system.resolve( HelixSqliteDriver.DEFAULT_FOLDER ) ), "no default folder is made" );
  }

  @Test
  void aDefaultFolderThatLinksOutsideIsRefused() throws Exception {
    Path outside = Files.createDirectories( tmp.resolve( "outside" ) );
    Files.createSymbolicLink( system.resolve( HelixSqliteDriver.DEFAULT_FOLDER ), outside );
    SQLException e = assertThrows( SQLException.class, () -> driver( Map.of() ).connect( HelixSqliteDriver.PREFIX,
      file( "a.db" ) ) );
    assertTrue( e.getMessage().contains( "inside pentaho-solutions/system" ), e.getMessage() );
    assertFalse( Files.exists( outside.resolve( "a.db" ) ) );
  }

  @Test
  void aWorkerOrTheDesignerStillNeedsTheSetting() throws Exception {
    Files.delete( system.resolve( "pentaho.xml" ) );
    SQLException e = assertThrows( SQLException.class, () -> driver( Map.of() ).connect( HelixSqliteDriver.PREFIX,
      file( "a.db" ) ) );
    assertEquals( "08001", e.getSQLState() );
    assertTrue( e.getMessage().contains( HelixSqliteDriver.ROOT_ENV ) && e.getMessage().contains( "worker" ),
      e.getMessage() );
    assertFalse( Files.exists( system.resolve( HelixSqliteDriver.DEFAULT_FOLDER ) ) );
  }

  @Test
  void onlyTheServerPackageLayoutCounts() throws Exception {
    assertEquals( system, HelixSqliteDriver.serverSystem( jar ) );
    assertNull( HelixSqliteDriver.serverSystem( null ) );
    assertNull( HelixSqliteDriver.serverSystem( Path.of( "x.jar" ) ) );
    assertNull( HelixSqliteDriver.serverSystem( system.resolve( "connector-sqlite/connectors/duckdb/lib/x.jar" ) ) );
    assertNull( HelixSqliteDriver.serverSystem( Files.createDirectories( tmp.resolve( "target/classes" ) ) ) );
  }
}
