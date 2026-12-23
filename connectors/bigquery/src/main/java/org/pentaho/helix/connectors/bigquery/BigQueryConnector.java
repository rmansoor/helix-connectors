package org.pentaho.helix.connectors.bigquery;

import com.google.api.gax.retrying.RetrySettings;
import com.google.auth.oauth2.ServiceAccountCredentials;
import com.google.cloud.NoCredentials;
import com.google.cloud.bigquery.BigQuery;
import com.google.cloud.bigquery.BigQueryOptions;
import com.google.cloud.http.HttpTransportOptions;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import org.pentaho.helix.connector.spi.ConnectionSettings;
import org.pentaho.helix.connector.spi.ConnectorContext;
import org.pentaho.helix.connector.spi.ConnectorException;
import org.pentaho.helix.connector.spi.ConnectorException.Reason;
import org.pentaho.helix.connector.spi.ConnectorSession;
import org.pentaho.helix.connector.spi.SecretResolver;
import org.pentaho.helix.connector.spi.SourceConnector;

/**
 * Google BigQuery (CWBA-641), on Google's BigQuery client for Java over its REST API. A connection is one Google Cloud
 * project, signing in with a service account key. Only a key of type {@code service_account} is accepted: other Google
 * credential files (external accounts among them) can make the client run programs or fetch URLs, so they are refused.
 *
 * <p>For tests, {@code emulatorHost} points the client at a local BigQuery emulator; then no key is read or sent, so
 * the address can't be used to collect a real token.
 */
public final class BigQueryConnector implements SourceConnector {

  static final Pattern PROJECT = Pattern.compile( "^[a-z][a-z0-9:.-]{1,127}$" );
  static final Pattern DATASET = Pattern.compile( "^[A-Za-z0-9_]{1,1024}$" );
  /**
   * Loggers that write HTTP requests with their headers, the Authorization header (the access token) included, and
   * Google's token exchange: Google's HTTP client ({@code HttpTransport}: headers and content at CONFIG, the token
   * itself at ALL) and the JDK's HttpURLConnection, which Google's client sends through (every header at FINE). A log
   * level set for troubleshooting must never write a token, so these stay at INFO. Held here so the setting stays (the
   * logging framework keeps loggers weakly). They are the JVM's loggers: INFO only hides their request-by-request
   * detail.
   */
  static final List<Logger> HEADER_LOGS = List.of( Logger.getLogger( "com.google.api.client.http.HttpTransport" ),
    Logger.getLogger( "sun.net.www.protocol.http.HttpURLConnection" ) );

  @Override
  public ConnectorSession open( ConnectionSettings settings, SecretResolver secrets, ConnectorContext context ) {
    HEADER_LOGS.forEach( l -> l.setLevel( Level.INFO ) );
    String project = settings.required( "project" ).trim();
    if ( !PROJECT.matcher( project ).matches() ) {
      throw new ConnectorException( Reason.CONFIG, "The project ID " + project + " isn't one Google Cloud accepts" );
    }
    Optional<String> dataset = settings.get( "dataset" ).map( String::trim );
    if ( dataset.isPresent() && !DATASET.matcher( dataset.get() ).matches() ) {
      throw new ConnectorException( Reason.CONFIG, "The dataset name may only have letters, digits and _" );
    }
    Optional<Long> maxBytes = settings.get( "maxBytesBilled" ).map( v -> {
      try {
        long n = Long.parseLong( v.trim() );
        if ( n <= 0 ) {
          throw new NumberFormatException();
        }
        return n;
      } catch ( NumberFormatException e ) {
        throw new ConnectorException( Reason.CONFIG, "The most bytes a query may bill must be a whole number above 0" );
      }
    } );
    // every call gives up within the connection's timeout: short HTTP timeouts, few retries
    long ms = Math.max( 1000, Math.min( context.timeout().toMillis(), 60_000 ) );
    BigQueryOptions.Builder b = BigQueryOptions.newBuilder().setProjectId( project )
      .setTransportOptions( HttpTransportOptions.newBuilder().setConnectTimeout( (int) ms ).setReadTimeout( (int) ms )
        .build() )
      .setRetrySettings( RetrySettings.newBuilder().setMaxAttempts( 3 )
        .setTotalTimeoutDuration( Duration.ofMillis( ms ) )
        .setInitialRetryDelayDuration( Duration.ofMillis( 200 ) ).setRetryDelayMultiplier( 2.0 )
        .setMaxRetryDelayDuration( Duration.ofSeconds( 2 ) ).build() );
    settings.get( "location" ).map( String::trim ).ifPresent( b::setLocation );
    Optional<String> emulator = settings.get( "emulatorHost" ).map( String::trim );
    if ( emulator.isPresent() ) {
      b.setHost( emulatorHost( emulator.get() ) ).setCredentials( NoCredentials.getInstance() );
    } else {
      b.setCredentials( credentials( secrets.secret( "serviceAccountKey" ) ) );
    }
    BigQuery bq = b.build().getService();
    return new BigQuerySession( bq, project, dataset, settings.get( "location" ).map( String::trim ), maxBytes, context );
  }

  /** An emulator's address: http(s)://host:port and nothing else. */
  static String emulatorHost( String value ) {
    URI u;
    try {
      u = URI.create( value );
    } catch ( IllegalArgumentException e ) {
      throw new ConnectorException( Reason.CONFIG, "The emulator address must be http://host:port" );
    }
    String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase( Locale.ROOT );
    if ( !( scheme.equals( "http" ) || scheme.equals( "https" ) ) || u.getHost() == null || u.getRawUserInfo() != null
      || u.getRawQuery() != null || u.getRawFragment() != null ) {
      throw new ConnectorException( Reason.CONFIG, "The emulator address must be http://host:port" );
    }
    return scheme + "://" + u.getHost() + ( u.getPort() > 0 ? ":" + u.getPort() : "" );
  }

  static ServiceAccountCredentials credentials( String key ) {
    if ( key == null || key.isBlank() ) {
      throw new ConnectorException( Reason.AUTH, "Give the service account key" );
    }
    try {
      // fromStream refuses any type but service_account, so no external-account or executable credentials
      return ServiceAccountCredentials.fromStream( new ByteArrayInputStream( key.getBytes( StandardCharsets.UTF_8 ) ) );
    } catch ( IOException | RuntimeException e ) {
      throw new ConnectorException( Reason.AUTH, "The service account key can't be read: give the JSON key file of a "
        + "service account" );
    }
  }
}
