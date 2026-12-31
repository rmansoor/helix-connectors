/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */
package com.crosswalkdata.helix.connectors.duckdb;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** CWBA-1369: relative file paths in SQL mean files in the connection's files folder, and nowhere else. */
class FilePathsTest {

  @TempDir
  Path tmp;
  Path root;
  Path files;
  Path outside;
  HelixDuckDBDriver driver;

  @BeforeEach
  void setUp() throws Exception {
    root = Files.createDirectories( tmp.resolve( "duck" ) ).toRealPath();
    files = Files.createDirectories( root.resolve( "sales/files" ) );
    outside = Files.createDirectories( tmp.resolve( "outside" ) ).toRealPath();
    Files.writeString( files.resolve( "orders.csv" ), "id,amount\n1,10\n2,20\n" );
    Files.writeString( files.resolve( "more.csv" ), "id,amount\n3,30\n" );
    Files.createDirectories( files.resolve( "2026" ) );
    Files.writeString( files.resolve( "2026/jan.csv" ), "id,amount\n4,40\n" );
    Files.writeString( outside.resolve( "secret.csv" ), "id,amount\n99,99\n" );
    driver = new HelixDuckDBDriver( new org.duckdb.DuckDBDriver(), Map.of( HelixDuckDBDriver.ROOT_ENV,
      root.toString() )::get );
  }

  private Connection open( boolean withFiles ) throws SQLException {
    Properties p = new Properties();
    if ( withFiles ) {
      p.setProperty( "files", "sales/files" );
    }
    return driver.connect( HelixDuckDBDriver.PREFIX + "sales/s.duckdb", p );
  }

  private static long count( Statement st, String sql ) throws SQLException {
    try ( ResultSet rs = st.executeQuery( sql ) ) {
      assertTrue( rs.next(), sql );
      return rs.getLong( 1 );
    }
  }

  /** The error of {@code sql}, on a statement of its own: DuckDB closes a statement that failed. */
  private static String refusal( Connection c, String sql ) throws SQLException {
    try ( Statement st = c.createStatement() ) {
      return assertThrows( SQLException.class, () -> st.execute( sql ), sql ).getMessage();
    }
  }

  @Test
  void relativeReadsAreFilesInTheFilesFolder() throws Exception {
    try ( Connection c = open( true ); Statement st = c.createStatement() ) {
      assertEquals( 2, count( st, "SELECT count(*) FROM read_csv('orders.csv')" ) );
      assertEquals( 2, count( st, "SELECT count(*) FROM 'orders.csv'" ) );
      assertEquals( 2, count( st, "select count(*) from READ_CSV_AUTO('orders.csv', header = true)" ) );
      assertEquals( 3, count( st, "SELECT count(*) FROM read_csv('*.csv')" ) );
      assertEquals( 3, count( st, "SELECT count(*) FROM read_csv(['orders.csv', 'more.csv'])" ) );
      assertEquals( 1, count( st, "SELECT count(*) FROM read_csv('2026/jan.csv')" ) );
      assertEquals( 4, count( st, "SELECT count(*) FROM read_csv('**/*.csv')" ) );
      assertEquals( 2, count( st, "SELECT count(*) FROM glob('*.csv')" ) );
      assertEquals( 2, count( st, "WITH o AS (FROM 'orders.csv') SELECT count(*) FROM o JOIN read_csv('orders.csv') r "
        + "USING (id)" ) );
      assertEquals( 2, count( st, "SELECT count(*) FROM read_csv(E'orders.csv')" ) );
      assertEquals( 2, count( st, "SELECT count(*) FROM read_csv($$orders.csv$$)" ) );
      // a path with non-ASCII text before it: the parser's places are bytes, the SQL's are characters
      assertEquals( 2, count( st, "SELECT count(*) FROM (SELECT 'é€' AS z) a, read_csv('orders.csv')" ) );
      assertEquals( 2, count( st, "SELECT 1; SELECT count(*) FROM read_csv('./orders.csv')" ) );
    }
  }

  @Test
  void writesAndOtherStatementsLandInTheFilesFolder() throws Exception {
    try ( Connection c = open( true ); Statement st = c.createStatement() ) {
      st.execute( "CREATE TABLE t AS SELECT * FROM read_csv('orders.csv')" );
      st.execute( "COPY t TO 'out.parquet' (FORMAT parquet)" );
      assertTrue( Files.exists( files.resolve( "out.parquet" ) ) );
      st.execute( "COPY (SELECT 1 AS a) TO '2026/one.csv'" );
      assertTrue( Files.exists( files.resolve( "2026/one.csv" ) ) );
      st.execute( "COPY t FROM 'more.csv'" );
      st.execute( "INSERT INTO t SELECT * FROM 'more.csv'" );
      st.execute( "INSERT INTO t BY NAME FROM read_parquet('out.parquet')" );
      st.execute( "CREATE OR REPLACE VIEW v AS FROM 'orders.csv'" );
      st.execute( "CREATE TEMP TABLE u AS (SELECT * FROM 'more.csv')" );
      assertEquals( 6, count( st, "SELECT count(*) FROM t" ) );
      assertEquals( 2, count( st, "SELECT count(*) FROM v" ) );
      assertEquals( 1, count( st, "SELECT count(*) FROM u" ) );
      st.execute( "EXPLAIN SELECT * FROM 'orders.csv'" );
      st.execute( "DESCRIBE SELECT * FROM 'orders.csv'" );
      st.execute( "PREPARE p AS SELECT count(*) FROM 'orders.csv'" );
      assertEquals( 2, count( st, "EXECUTE p" ) );
      try ( PreparedStatement ps = c.prepareStatement( "SELECT count(*) FROM read_csv('orders.csv') WHERE id > ?" ) ) {
        ps.setInt( 1, 1 );
        try ( ResultSet rs = ps.executeQuery() ) {
          assertTrue( rs.next() );
          assertEquals( 1, rs.getLong( 1 ) );
        }
      }
    }
  }

  @Test
  void aRelativePathNeverLeavesTheFolder() throws Exception {
    Files.createSymbolicLink( files.resolve( "link" ), outside );
    try ( Connection c = open( true ) ) {
      assertTrue( refusal( c, "SELECT * FROM read_csv('../../../outside/secret.csv')" ).contains( "leads outside" ) );
      assertTrue( refusal( c, "SELECT * FROM '2026/../../x.csv'" ).contains( "leads outside" ) );
      assertTrue( refusal( c, "COPY (SELECT 1) TO '../escape.csv'" ).contains( "leads outside" ) );
      assertTrue( refusal( c, "SELECT * FROM read_csv('link/secret.csv')" ).contains( "leads outside" ) );
      assertTrue( refusal( c, "SELECT * FROM read_csv('link/*.csv')" ).contains( "leads outside" ) );
      assertFalse( Files.exists( root.resolve( "sales/escape.csv" ) ) );
      // absolute paths are DuckDB's to refuse, as before
      refusal( c, "SELECT * FROM read_csv('" + outside.resolve( "secret.csv" ) + "')" );
    }
  }

  @Test
  void theServersWorkingFolderIsNeverRead() throws Exception {
    String name = "cwba1369-" + UUID.randomUUID() + ".csv";
    Path inWorkingFolder = Path.of( "" ).toAbsolutePath().resolve( name );
    Files.writeString( inWorkingFolder, "id\n1\n" );
    try ( Connection c = open( true ) ) {
      // the name means a file in the files folder, which doesn't exist: the working folder's file is not read
      refusal( c, "SELECT * FROM read_csv('" + name + "')" );
    } finally {
      Files.deleteIfExists( inWorkingFolder );
    }
  }

  @Test
  void otherStringsAndConnectionsWithoutAFilesFolderAreUnchanged() throws Exception {
    try ( Connection c = open( true ); Statement st = c.createStatement() ) {
      try ( ResultSet rs = st.executeQuery( "SELECT 'orders.csv' AS name, concat('a', 'orders.csv') -- 'x.csv'" ) ) {
        assertTrue( rs.next() );
        assertEquals( "orders.csv", rs.getString( 1 ) );
        assertEquals( "aorders.csv", rs.getString( 2 ) );
      }
    }
    try ( Connection c = open( false ); Statement st = c.createStatement() ) {
      refusal( c, "SELECT * FROM read_csv('orders.csv')" );
      try ( ResultSet rs = st.executeQuery( "SELECT 'orders.csv'" ) ) {
        assertTrue( rs.next() );
      }
    }
  }

  @Test
  void onlyFilePositionsAreRewrittenAndTheRestOfTheSqlIsKept() throws Exception {
    FilePaths.Parser parser = new FilePaths.DuckParser( () -> new org.duckdb.DuckDBDriver().connect(
      HelixDuckDBDriver.PREFIX, new Properties() ) );
    FilePaths.Rewriter r = FilePaths.forFolder( files, parser );
    String abs = "'" + files.resolve( "orders.csv" ) + "'";
    assertEquals( "SELECT 'orders.csv', * /* 'more.csv' */ FROM read_csv(" + abs + ") -- 'x.csv'",
      r.rewrite( "SELECT 'orders.csv', * /* 'more.csv' */ FROM read_csv('orders.csv') -- 'x.csv'" ) );
    assertEquals( "SELECT * FROM " + abs, r.rewrite( "SELECT * FROM 'orders.csv'" ) );
    assertEquals( "SELECT * FROM \"orders.csv\"", r.rewrite( "SELECT * FROM \"orders.csv\"" ) );
    assertEquals( "SELECT * FROM read_csv('/data/x.csv')", r.rewrite( "SELECT * FROM read_csv('/data/x.csv')" ) );
    assertEquals( "SELECT * FROM read_csv('s3://b/x.csv')", r.rewrite( "SELECT * FROM read_csv('s3://b/x.csv')" ) );
    assertEquals( "SELECT * FROM read_csv(?)", r.rewrite( "SELECT * FROM read_csv(?)" ) );
    assertEquals( "SELECT * FROM my.read_csv('x.csv')", r.rewrite( "SELECT * FROM my.read_csv('x.csv')" ) );
    assertEquals( "COPY t TO " + "'" + files.resolve( "o.csv" ) + "' (HEADER)", r.rewrite( "COPY t TO 'o.csv' (HEADER)" ) );
    assertEquals( "not sql 'a.csv'", r.rewrite( "not sql 'a.csv'" ) );
    assertEquals( null, FilePaths.forFolder( null, parser ) );
    r.close();
  }
}
