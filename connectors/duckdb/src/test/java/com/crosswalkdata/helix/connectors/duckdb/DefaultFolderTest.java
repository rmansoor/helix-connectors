// SPDX-FileCopyrightText: 2026 CrossWalk Data
// SPDX-License-Identifier: Apache-2.0
package com.crosswalkdata.helix.connectors.duckdb;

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
 * On a Helix server, a DuckDB connection opens without HELIX_DUCKDB_ROOT or -Dhelix.duckdb.root (CWBA-1342): the
 * connector uses pentaho-solutions/system/connector-duckdb-data, which it finds from its own jar's place in the
 * package layout.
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
    jar = Files.createDirectories( system.resolve( "connector-duckdb/connectors/duckdb/lib" ) )
      .resolve( "helix-duckdb-connector.jar" );
  }

  private HelixDuckDBDriver driver( Map<String, String> settings ) {
    return new HelixDuckDBDriver( new org.duckdb.DuckDBDriver(), settings::get, () -> jar );
  }

  private static Properties props( String... kv ) {
    Properties p = new Properties();
    for ( int i = 0; i < kv.length; i += 2 ) {
      p.setProperty( kv[ i ], kv[ i + 1 ] );
    }
    return p;
  }

  @Test
  void onAServerWithoutASettingTheDefaultFolderIsMadeOwnerOnly() throws Exception {
    Path folder = system.resolve( HelixDuckDBDriver.DEFAULT_FOLDER );
    assertFalse( Files.exists( folder ) );
    try ( Connection c = driver( Map.of() ).connect( HelixDuckDBDriver.PREFIX, props( "file", "sales/sales.duckdb" ) );
          Statement st = c.createStatement() ) {
      st.execute( "CREATE TABLE t AS SELECT 42 AS a" );
      try ( ResultSet rs = st.executeQuery( "SELECT a FROM t" ) ) {
        assertTrue( rs.next() );
        assertEquals( 42, rs.getInt( 1 ) );
      }
    }
    assertTrue( Files.isRegularFile( folder.resolve( "sales/sales.duckdb" ) ) );
    assertEquals( "rwx------", PosixFilePermissions.toString( Files.getPosixFilePermissions( folder ) ) );
  }

  @Test
  void theFilesFolderWorksInTheDefaultFolder() throws Exception {
    Path files = Files.createDirectories( system.resolve( HelixDuckDBDriver.DEFAULT_FOLDER + "/sales/files" ) );
    Files.writeString( files.resolve( "orders.csv" ), "id,revenue\n1,2.50\n2,4.25\n" );
    try ( Connection c = driver( Map.of() ).connect( HelixDuckDBDriver.PREFIX, props( "file", "sales/sales.duckdb",
      "files", "sales/files" ) ); Statement st = c.createStatement() ) {
      st.execute( "COPY (SELECT * FROM read_csv('" + files.toRealPath() + "/orders.csv')) TO '" + files.toRealPath()
        + "/orders.parquet' (FORMAT parquet)" );
      try ( ResultSet rs = st.executeQuery( "SELECT count(*), sum(revenue) FROM read_parquet('" + files.toRealPath()
        + "/orders.parquet')" ) ) {
        assertTrue( rs.next() );
        assertEquals( 2, rs.getInt( 1 ) );
        assertEquals( 6.75, rs.getDouble( 2 ), 1e-9 );
      }
      SQLException e = assertThrows( SQLException.class, () -> st.executeQuery(
        "SELECT * FROM read_csv('" + system + "/pentaho.xml')" ) );
      assertTrue( e.getMessage().contains( "Permission" ), e.getMessage() );
    }
  }

  @Test
  void anExistingDefaultFolderIsKept() throws Exception {
    Path folder = Files.createDirectories( system.resolve( HelixDuckDBDriver.DEFAULT_FOLDER ) );
    Files.setPosixFilePermissions( folder, PosixFilePermissions.fromString( "rwxr-x---" ) );
    try ( Connection c = driver( Map.of() ).connect( HelixDuckDBDriver.PREFIX, props( "file", "a.duckdb" ) ) ) {
      assertFalse( c.isClosed() );
    }
    assertEquals( "rwxr-x---", PosixFilePermissions.toString( Files.getPosixFilePermissions( folder ) ),
      "an administrator's permissions are theirs" );
  }

  @Test
  void theSettingsStillWin() throws Exception {
    Path given = Files.createDirectories( tmp.resolve( "given" ) ).toRealPath();
    for ( String name : new String[] { HelixDuckDBDriver.ROOT_ENV, HelixDuckDBDriver.ROOT_PROPERTY } ) {
      try ( Connection c = driver( Map.of( name, given.toString() ) ).connect( HelixDuckDBDriver.PREFIX,
        props( "file", name + ".duckdb" ) ) ) {
        assertFalse( c.isClosed() );
      }
      assertTrue( Files.isRegularFile( given.resolve( name + ".duckdb" ) ), name );
    }
    assertFalse( Files.exists( system.resolve( HelixDuckDBDriver.DEFAULT_FOLDER ) ), "no default folder is made" );
  }

  @Test
  void aGivenFolderMustStillExist() {
    SQLException e = assertThrows( SQLException.class, () -> driver( Map.of( HelixDuckDBDriver.ROOT_ENV,
      tmp.resolve( "missing" ).toString() ) ).connect( HelixDuckDBDriver.PREFIX, props( "file", "a.duckdb" ) ) );
    assertTrue( e.getMessage().contains( "existing folder" ), e.getMessage() );
  }

  @Test
  void aDefaultFolderThatLinksOutsideIsRefused() throws Exception {
    Path outside = Files.createDirectories( tmp.resolve( "outside" ) );
    Files.createSymbolicLink( system.resolve( HelixDuckDBDriver.DEFAULT_FOLDER ), outside );
    SQLException e = assertThrows( SQLException.class, () -> driver( Map.of() ).connect( HelixDuckDBDriver.PREFIX,
      props( "file", "a.duckdb" ) ) );
    assertTrue( e.getMessage().contains( "inside pentaho-solutions/system" ), e.getMessage() );
    assertFalse( Files.exists( outside.resolve( "a.duckdb" ) ) );
  }

  @Test
  void aWorkerOrTheDesignerStillNeedsTheSetting() throws Exception {
    Files.delete( system.resolve( "pentaho.xml" ) );
    SQLException e = assertThrows( SQLException.class, () -> driver( Map.of() ).connect( HelixDuckDBDriver.PREFIX,
      props( "file", "a.duckdb" ) ) );
    assertEquals( "08001", e.getSQLState() );
    assertTrue( e.getMessage().contains( HelixDuckDBDriver.ROOT_ENV ) && e.getMessage().contains( "worker" ),
      e.getMessage() );
    assertFalse( Files.exists( system.resolve( HelixDuckDBDriver.DEFAULT_FOLDER ) ) );
  }

  @Test
  void onlyTheServerPackageLayoutCounts() throws Exception {
    assertEquals( system, HelixDuckDBDriver.serverSystem( jar ) );
    assertNull( HelixDuckDBDriver.serverSystem( null ) );
    assertNull( HelixDuckDBDriver.serverSystem( Path.of( "x.jar" ) ) );
    assertNull( HelixDuckDBDriver.serverSystem( system.resolve( "connector-duckdb/connectors/other/lib/x.jar" ) ) );
    assertNull( HelixDuckDBDriver.serverSystem( system.resolve( "connector-duckdb/lib/connectors/duckdb/x.jar" ) ) );
    Path classes = Files.createDirectories( tmp.resolve( "target/classes" ) );
    assertNull( HelixDuckDBDriver.serverSystem( classes ), "a build's classes folder is no server" );
  }
}
