// SPDX-FileCopyrightText: 2026 CrossWalk Data
// SPDX-License-Identifier: Apache-2.0
package com.crosswalkdata.helix.connectors.opensearch;

import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverPropertyInfo;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.Properties;
import org.opensearch.jdbc.ConnectionImpl;
import org.opensearch.jdbc.config.ConnectionConfig;
import org.opensearch.jdbc.logging.NoOpLogger;
import org.opensearch.jdbc.protocol.http.JsonHttpProtocolFactory;
import org.opensearch.jdbc.transport.TransportFactory;
import org.opensearch.jdbc.transport.http.HttpTransport;

/**
 * OpenSearch's driver, connecting through {@link PreemptiveBasicAuthTransport} (CWBA-1265): what
 * {@code org.opensearch.jdbc.Driver.connect} does, through the {@link ConnectionImpl} constructor that takes the
 * transport. It logs nothing: the wrapper refuses the driver's log settings, so the driver's own logger was a no-op too.
 */
final class PreemptiveAuthDriver implements Driver {

  static final TransportFactory<HttpTransport> TRANSPORTS = PreemptiveBasicAuthTransport::new;

  private final Driver opensearch = new org.opensearch.jdbc.Driver();

  @Override
  public Connection connect( String url, Properties info ) throws SQLException {
    if ( !acceptsURL( url ) ) {
      return null;
    }
    ConnectionConfig config = ConnectionConfig.builder().setUrl( url ).setProperties( info ).build();
    return new ConnectionImpl( config, TRANSPORTS, JsonHttpProtocolFactory.INSTANCE, NoOpLogger.INSTANCE );
  }

  @Override
  public boolean acceptsURL( String url ) throws SQLException {
    return opensearch.acceptsURL( url );
  }

  @Override
  public DriverPropertyInfo[] getPropertyInfo( String url, Properties info ) throws SQLException {
    return opensearch.getPropertyInfo( url, info );
  }

  @Override
  public int getMajorVersion() {
    return opensearch.getMajorVersion();
  }

  @Override
  public int getMinorVersion() {
    return opensearch.getMinorVersion();
  }

  @Override
  public boolean jdbcCompliant() {
    return false;
  }

  @Override
  public java.util.logging.Logger getParentLogger() throws SQLFeatureNotSupportedException {
    throw new SQLFeatureNotSupportedException();
  }
}
