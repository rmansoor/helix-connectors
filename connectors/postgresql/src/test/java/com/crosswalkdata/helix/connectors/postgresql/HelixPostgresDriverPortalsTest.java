// SPDX-FileCopyrightText: 2026 CrossWalk Data
// SPDX-License-Identifier: Apache-2.0
package com.crosswalkdata.helix.connectors.postgresql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.postgresql.PGConnection;

/**
 * CockroachDB connections get {@code multiple_active_portals_enabled = true}; every other server is left alone
 * (CWBA-1256). The server is a stand-in that records the statements it is sent.
 */
class HelixPostgresDriverPortalsTest {

  private static final AtomicInteger BUILDS = new AtomicInteger();
  private static final String SET = "SET " + HelixPostgresDriver.MULTIPLE_PORTALS + " = true";

  /** A connection that reports {@code crdbVersion} at sign-in (null: not CockroachDB) and records what it executes. */
  private static final class Server {
    final List<String> executed = new ArrayList<>();
    boolean closed;
    /** The SQL state a SET is refused with, or null to accept it. */
    String refuseSetWith;
    final Connection connection;

    Server( String crdbVersion ) {
      PGConnection pg = (PGConnection) Proxy.newProxyInstance( getClass().getClassLoader(), new Class<?>[] { PGConnection.class },
        ( proxy, method, args ) -> "getParameterStatus".equals( method.getName() ) ? crdbVersion : null );
      Statement statement = (Statement) Proxy.newProxyInstance( getClass().getClassLoader(), new Class<?>[] { Statement.class },
        ( proxy, method, args ) -> {
          if ( "execute".equals( method.getName() ) ) {
            String sql = (String) args[ 0 ];
            executed.add( sql );
            if ( sql.startsWith( "SET " ) && refuseSetWith != null ) {
              throw new SQLException( "unknown variable", refuseSetWith );
            }
            return false;
          }
          return "close".equals( method.getName() ) ? null : defaultOf( method.getReturnType() );
        } );
      connection = (Connection) Proxy.newProxyInstance( getClass().getClassLoader(), new Class<?>[] { Connection.class },
        ( proxy, method, args ) -> {
          switch ( method.getName() ) {
            case "unwrap":
              return pg;
            case "createStatement":
              return statement;
            case "close":
              closed = true;
              return null;
            default:
              return defaultOf( method.getReturnType() );
          }
        } );
    }
  }

  private static Object defaultOf( Class<?> type ) {
    return type == boolean.class ? Boolean.FALSE : type == int.class ? Integer.valueOf( 0 ) : null;
  }

  /** A new CockroachDB build name each time: the driver remembers what a build did with its probe. */
  private static String build() {
    return "CockroachDB CCL v26.2.test" + BUILDS.incrementAndGet();
  }

  private static Connection connect( Server server, String url, Properties info ) throws SQLException {
    Driver pg = (Driver) Proxy.newProxyInstance( HelixPostgresDriverPortalsTest.class.getClassLoader(), new Class<?>[] { Driver.class },
      ( proxy, method, args ) -> "connect".equals( method.getName() ) ? server.connection : defaultOf( method.getReturnType() ) );
    return new HelixPostgresDriver( pg ).connect( url, info );
  }

  @Test
  void cockroachdbGetsTheVariableOn() throws SQLException {
    Server s = new Server( build() );
    Connection c = connect( s, "jdbc:postgresql://h:26257/db?sslmode=require", new Properties() );
    assertSame( s.connection, c );
    assertEquals( SET, s.executed.get( 0 ), "the first statement on a new CockroachDB connection" );
  }

  @Test
  void postgresqlIsLeftAlone() throws SQLException {
    Server s = new Server( null );
    Connection c = connect( s, "jdbc:postgresql://h:5432/db", new Properties() );
    assertSame( s.connection, c );
    assertEquals( List.of(), s.executed, "PostgreSQL, AlloyDB and Greenplum get no statement at all" );
  }

  @Test
  void optionsInThePropertiesAreTheUsers() throws SQLException {
    Server s = new Server( build() );
    Properties info = new Properties();
    info.setProperty( "options", "-c statement_timeout=5000" );
    connect( s, "jdbc:postgresql://h:26257/db", info );
    assertFalse( s.executed.contains( SET ), "the user's options decide" );
  }

  @Test
  void optionsInTheUrlAreTheUsers() throws SQLException {
    for ( String url : new String[] { "jdbc:postgresql://h:26257/db?options=-c%20x%3D1", "jdbc:postgresql://h:26257/db?sslmode=require&Options=-c%20x%3D1" } ) {
      Server s = new Server( build() );
      connect( s, url, new Properties() );
      assertFalse( s.executed.contains( SET ), url );
    }
  }

  @Test
  void emptyOptionsAreNotOptions() throws SQLException {
    Server s = new Server( build() );
    Properties info = new Properties();
    info.setProperty( "options", "  " );
    connect( s, "jdbc:postgresql://h:26257/db?options=&sslmode=require", info );
    assertTrue( s.executed.contains( SET ) );
  }

  @Test
  void aCockroachdbThatDoesntKnowTheVariableStillConnects() throws SQLException {
    Server s = new Server( build() );
    s.refuseSetWith = "42704"; // undefined object
    Connection c = connect( s, "jdbc:postgresql://h:26257/db", new Properties() );
    assertSame( s.connection, c );
    assertFalse( s.closed );
  }

  @Test
  void anyOtherRefusalFailsTheConnectionAndClosesIt() {
    Server s = new Server( build() );
    s.refuseSetWith = "28000";
    assertThrows( SQLException.class, () -> connect( s, "jdbc:postgresql://h:26257/db", new Properties() ) );
    assertTrue( s.closed );
  }

  @Test
  void theUrlsOptionsAreFoundOnlyAsAParameter() {
    assertFalse( HelixPostgresDriver.userSetOptions( "jdbc:postgresql://h/db", null ) );
    assertFalse( HelixPostgresDriver.userSetOptions( "jdbc:postgresql://h/db?sslmode=require&other=options=1", null ) );
    assertFalse( HelixPostgresDriver.userSetOptions( "jdbc:postgresql://options=h/db", null ) );
    assertTrue( HelixPostgresDriver.userSetOptions( "jdbc:postgresql://h/db?sslmode=require&options=-c%20a%3Db", null ) );
  }
}
