/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */
package com.crosswalkdata.helix.connectors.duckdb;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pentaho.helix.connector.spi.FilesFolder;

/** CWBA-1370: the driver tells the server where a connection's files folder is, checked as the connection checks it. */
class FilesFolderTest {

  @TempDir
  Path tmp;
  Path root;
  Path outside;
  FilesFolder driver;

  @BeforeEach
  void setUp() throws Exception {
    root = Files.createDirectories( tmp.resolve( "duck" ) ).toRealPath();
    outside = Files.createDirectories( tmp.resolve( "outside" ) ).toRealPath();
    driver = new HelixDuckDBDriver( new org.duckdb.DuckDBDriver(), Map.of( HelixDuckDBDriver.ROOT_ENV,
      root.toString() )::get );
  }

  @Test
  void theFolderIsTheConnectionsOwnAndIsMade() throws Exception {
    assertEquals( Optional.of( root.resolve( "sales/files" ) ), driver.filesFolder( Map.of( "files", " sales/files " ) ) );
    assertTrue( Files.isDirectory( root.resolve( "sales/files" ) ) );
  }

  @Test
  void noFilesSettingMeansNoFolder() throws Exception {
    assertEquals( Optional.empty(), driver.filesFolder( Map.of() ) );
    assertEquals( Optional.empty(), driver.filesFolder( Map.of( "files", "  " ) ) );
  }

  @Test
  void aFolderOutsideIsRefused() throws Exception {
    assertThrows( SQLException.class, () -> driver.filesFolder( Map.of( "files", "../outside" ) ) );
    assertThrows( SQLException.class, () -> driver.filesFolder( Map.of( "files", outside.toString() ) ) );
    Files.createSymbolicLink( root.resolve( "link" ), outside );
    assertThrows( SQLException.class, () -> driver.filesFolder( Map.of( "files", "link" ) ) );
  }
}
