// SPDX-FileCopyrightText: 2026 CrossWalk Data
// SPDX-License-Identifier: Apache-2.0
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
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pentaho.helix.connector.spi.DataFolder;
import org.pentaho.helix.connector.spi.DataFolders;

/**
 * CWBA-1371: the folder an administrator chose in Administration, between the environment variable and the default,
 * read on every connect: new connections use a new choice at once, open ones keep their files.
 */
class AdministrationFolderTest {

  @TempDir
  Path tmp;
  Path system;
  Path jar;
  final Map<String, Path> chosen = new HashMap<>();

  @BeforeEach
  void serverLayout() throws Exception {
    system = Files.createDirectories( tmp.resolve( "pentaho-solutions/system" ) ).toRealPath();
    Files.writeString( system.resolve( "pentaho.xml" ), "<pentaho-system/>" );
    jar = Files.createDirectories( system.resolve( "connector-sqlite/connectors/sqlite/lib" ) ).resolve( "connector.jar" );
    DataFolders.use( id -> Optional.ofNullable( chosen.get( id ) ) );
  }

  @AfterEach
  void reset() {
    DataFolders.use( null );
  }

  private HelixSqliteDriver driver( Map<String, String> settings ) {
    return new HelixSqliteDriver( new org.sqlite.JDBC(), settings::get, () -> jar );
  }

  private static Properties file( String path ) {
    Properties p = new Properties();
    p.setProperty( "file", path );
    return p;
  }

  private Path folder( String name ) throws Exception {
    return Files.createDirectories( tmp.resolve( name ) ).toRealPath();
  }

  @Test
  void theChosenFolderIsUsedWhenNothingElseIsSet() throws Exception {
    Path big = folder( "big-disk" );
    chosen.put( "sqlite", big );
    HelixSqliteDriver d = driver( Map.of() );
    assertEquals( new DataFolder.InUse( big, DataFolder.Source.ADMINISTRATION, HelixSqliteDriver.ROOT_PROPERTY, HelixSqliteDriver.ROOT_ENV ),
      d.dataFolder() );
    try ( Connection c = d.connect( HelixSqliteDriver.PREFIX, file( "a.db" ) ) ) {
      assertFalse( c.isClosed() );
    }
    assertTrue( Files.isRegularFile( big.resolve( "a.db" ) ) );
    assertFalse( Files.exists( system.resolve( HelixSqliteDriver.DEFAULT_FOLDER ) ), "no default folder is made" );
  }

  @Test
  void anotherConnectorsChoiceDoesntCount() throws Exception {
    chosen.put( "duckdb", folder( "theirs" ) );
    assertEquals( DataFolder.Source.DEFAULT, driver( Map.of() ).dataFolder().source() );
  }

  @Test
  void thePropertyAndTheEnvironmentVariableStillWin() throws Exception {
    chosen.put( "sqlite", folder( "chosen" ) );
    Path env = folder( "env" );
    Path prop = folder( "prop" );
    assertEquals( new DataFolder.InUse( env, DataFolder.Source.ENVIRONMENT, HelixSqliteDriver.ROOT_PROPERTY, HelixSqliteDriver.ROOT_ENV ),
      driver( Map.of( HelixSqliteDriver.ROOT_ENV, env.toString() ) ).dataFolder() );
    assertEquals( DataFolder.Source.PROPERTY, driver( Map.of( HelixSqliteDriver.ROOT_ENV, env.toString(), HelixSqliteDriver.ROOT_PROPERTY,
      prop.toString() ) ).dataFolder().source() );
    assertEquals( prop, driver( Map.of( HelixSqliteDriver.ROOT_PROPERTY, prop.toString() ) ).dataFolder().folder() );
  }

  @Test
  void aNewChoiceAppliesToNewConnectionsAndOpenOnesKeepTheirFiles() throws Exception {
    Path first = folder( "first" );
    Path second = folder( "second" );
    chosen.put( "sqlite", first );
    HelixSqliteDriver d = driver( Map.of() );
    try ( Connection open = d.connect( HelixSqliteDriver.PREFIX, file( "a.db" ) ); Statement st = open.createStatement() ) {
      st.execute( "CREATE TABLE t (x INTEGER)" );
      st.execute( "INSERT INTO t VALUES (1)" );
      chosen.put( "sqlite", second );
      try ( ResultSet r = st.executeQuery( "SELECT count(*) FROM t" ) ) {
        r.next();
        assertEquals( 1, r.getInt( 1 ) );
      }
      try ( Connection fresh = d.connect( HelixSqliteDriver.PREFIX, file( "a.db" ) ) ) {
        assertFalse( fresh.isClosed() );
      }
    }
    assertTrue( Files.isRegularFile( second.resolve( "a.db" ) ), "the new connection opened in the new folder" );
    assertTrue( Files.isRegularFile( first.resolve( "a.db" ) ), "the files in the old folder are not moved" );
  }

  @Test
  void aChosenFolderThatIsntThereFailsSayingWhere() throws Exception {
    chosen.put( "sqlite", tmp.resolve( "gone" ) );
    SQLException e = assertThrows( SQLException.class, () -> driver( Map.of() ).connect( HelixSqliteDriver.PREFIX,
      file( "a.db" ) ) );
    assertEquals( "08001", e.getSQLState() );
    assertTrue( e.getMessage().contains( "chosen in Administration" ), e.getMessage() );
  }

  @Test
  void nothingChosenIsTheDefault() throws Exception {
    DataFolder.InUse d = driver( Map.of() ).dataFolder();
    assertEquals( DataFolder.Source.DEFAULT, d.source() );
    assertEquals( system.resolve( HelixSqliteDriver.DEFAULT_FOLDER ), d.folder() );
  }
}
