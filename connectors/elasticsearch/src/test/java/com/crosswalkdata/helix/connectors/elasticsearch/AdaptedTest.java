package com.crosswalkdata.helix.connectors.elasticsearch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class AdaptedTest {

  private final List<String> calls = new ArrayList<>();

  /** A stand-in for the driver's objects: records the calls, and hands out more stand-ins. */
  private <T> T fake( Class<T> type ) {
    return type.cast( Proxy.newProxyInstance( getClass().getClassLoader(), new Class<?>[] { type }, ( p, m, a ) -> {
      calls.add( type.getSimpleName() + "." + m.getName() );
      Class<?> r = m.getReturnType();
      if ( r == Statement.class || r == PreparedStatement.class || r == ResultSet.class
        || r == DatabaseMetaData.class ) {
        return fake( r );
      }
      if ( r == boolean.class ) {
        return m.getName().equals( "execute" ) || m.getName().equals( "next" );
      }
      if ( r == int.class ) {
        return 0;
      }
      return null;
    } ) );
  }

  @Test
  void autocommitIsRememberedAndCommitDoesNothing() throws Exception {
    Connection c = Adapted.wrap( fake( Connection.class ) );
    assertTrue( c.getAutoCommit() );
    c.setAutoCommit( false );
    assertFalse( c.getAutoCommit() );
    c.commit();
    c.rollback();
    assertTrue( calls.isEmpty(), calls.toString() );
    assertThrows( SQLFeatureNotSupportedException.class, () -> c.setSavepoint() );
  }

  @Test
  void writesAreRefusedBeforeTheCluster() throws Exception {
    Connection c = Adapted.wrap( fake( Connection.class ) );
    Statement st = c.createStatement();
    PreparedStatement ps = c.prepareStatement( "SELECT 1" );
    calls.clear();
    for ( org.junit.jupiter.api.function.Executable x : List.<org.junit.jupiter.api.function.Executable>of(
      () -> st.executeUpdate( "DELETE FROM t" ), () -> st.executeLargeUpdate( "DELETE FROM t" ),
      () -> st.addBatch( "x" ), () -> st.executeBatch(), () -> ps.executeUpdate(), () -> ps.addBatch() ) ) {
      SQLFeatureNotSupportedException e = assertThrows( SQLFeatureNotSupportedException.class, x );
      assertTrue( e.getMessage().contains( "read-only" ) );
    }
    assertTrue( calls.isEmpty(), calls.toString() );
  }

  @Test
  void readsGoThroughAndKeepTheConnection() throws Exception {
    Connection c = Adapted.wrap( fake( Connection.class ) );
    Statement st = c.createStatement();
    ResultSet rs = st.executeQuery( "SELECT 1" );
    assertTrue( rs.next() );
    assertSame( c, st.getConnection() );
    assertSame( c, rs.getStatement().getConnection() );
    assertTrue( calls.contains( "Statement.executeQuery" ) );
  }

  @Test
  void readOnlyWithNoTransactions() throws Exception {
    Connection c = Adapted.wrap( fake( Connection.class ) );
    c.setReadOnly( false );
    assertTrue( c.isReadOnly() );
    DatabaseMetaData md = c.getMetaData();
    assertFalse( md.supportsTransactions() );
    assertEquals( Connection.TRANSACTION_NONE, md.getDefaultTransactionIsolation() );
    assertTrue( md.isReadOnly() );
    assertSame( c, md.getConnection() );
  }
}
