// SPDX-FileCopyrightText: 2026 CrossWalk Data
// SPDX-License-Identifier: Apache-2.0
package com.crosswalkdata.helix.connectors.opensearch;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import org.apache.http.Header;
import org.apache.http.HttpHeaders;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.message.BasicHeader;
import org.opensearch.jdbc.auth.AuthenticationType;
import org.opensearch.jdbc.config.ConnectionConfig;
import org.opensearch.jdbc.logging.Logger;
import org.opensearch.jdbc.transport.TransportException;
import org.opensearch.jdbc.transport.http.ApacheHttpTransport;
import org.opensearch.jdbc.transport.http.HttpParam;

/**
 * OpenSearch's driver's HTTP transport, with the credentials on every request (CWBA-1265).
 *
 * <p>The driver's own transport gives the user and password to Apache HttpClient as a credentials provider, with no
 * auth cache, so HttpClient sends every request without an {@code Authorization} header, waits for the 401 challenge
 * and sends it again with them. The security plugin counts each 401 as a failed sign-in, and Amazon OpenSearch Service
 * blocks the user after about ten: then every request fails, the right password included, for minutes. HttpClient's
 * retry also encodes the credentials as ISO-8859-1, so a password beyond ASCII never signs in; the security plugin
 * decodes them as UTF-8 ({@code HTTPHelper.extractCredentials}).
 *
 * <p>Only the headers of each request change: TLS, the trust store, host name checks, timeouts and the path stay the
 * driver's.
 */
final class PreemptiveBasicAuthTransport extends ApacheHttpTransport {

  private final Header authorization;

  PreemptiveBasicAuthTransport( ConnectionConfig config, Logger log, String userAgent ) throws TransportException {
    super( config, log, userAgent );
    this.authorization = config.getAuthenticationType() == AuthenticationType.BASIC && config.getUser() != null
      ? new BasicHeader( HttpHeaders.AUTHORIZATION, basic( config.getUser(), config.getPassword() ) ) : null;
  }

  /** The Authorization header's value for a user and password: Basic, UTF-8. */
  static String basic( String user, String password ) {
    return "Basic " + Base64.getEncoder().encodeToString( ( user + ":" + ( password == null ? "" : password ) )
      .getBytes( StandardCharsets.UTF_8 ) );
  }

  @Override
  public CloseableHttpResponse doGet( String path, Header[] headers, HttpParam[] params, int timeout )
    throws TransportException {
    return super.doGet( path, signed( headers ), params, timeout );
  }

  @Override
  public CloseableHttpResponse doPost( String path, Header[] headers, HttpParam[] params, String body, int timeout )
    throws TransportException {
    return super.doPost( path, signed( headers ), params, body, timeout );
  }

  private Header[] signed( Header[] headers ) {
    if ( authorization == null ) {
      return headers;
    }
    Header[] in = headers == null ? new Header[ 0 ] : headers;
    Header[] out = Arrays.copyOf( in, in.length + 1 );
    out[ in.length ] = authorization;
    return out;
  }
}
