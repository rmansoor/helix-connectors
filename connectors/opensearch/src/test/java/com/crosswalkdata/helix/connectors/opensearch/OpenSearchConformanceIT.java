package com.crosswalkdata.helix.connectors.opensearch;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.sql.Driver;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import org.pentaho.helix.connector.spi.Column;
import org.pentaho.helix.connector.spi.Namespace;
import org.pentaho.helix.connector.spi.PortableType;
import org.pentaho.helix.connector.spi.TableRef;
import org.pentaho.helix.connector.testkit.Endpoint;
import org.pentaho.helix.connector.testkit.Fixture;
import com.crosswalkdata.helix.connectors.kit.JdbcKit;

/**
 * The conformance kit on the OpenSearch connector, against the OpenSearch scripts/kit-db.sh opensearch starts: HTTPS
 * with the security plugin's demo certificates, whose CA ({@code KIT_DB_CA}) is the connection's {@code caCertificate},
 * and the admin user. OpenSearch's SQL is read-only, so the fixture's index is made through the REST API, and the
 * connector declares no write. The driver lists an index's fields in the order OpenSearch keeps them (not the order
 * they were mapped), so the fixture's columns follow that order; its first column has a value in every row, as the
 * filter check needs.
 */
class OpenSearchConformanceIT extends JdbcKit {

  private static final String MAPPING = "{\"mappings\":{\"properties\":{\"id\":{\"type\":\"long\"},"
    + "\"name\":{\"type\":\"keyword\"},\"ok\":{\"type\":\"boolean\"},\"ratio\":{\"type\":\"double\"},"
    + "\"ts\":{\"type\":\"date\"}}}}";

  @Override
  protected String connectorId() {
    return "opensearch";
  }

  @Override
  protected Driver setupDriver() {
    return new HelixOpenSearchDriver();
  }

  @Override
  protected String setupUrl( Endpoint e ) {
    return HelixOpenSearchDriver.PREFIX + e.host() + ":" + e.port();
  }

  private static String ca() {
    try {
      return Files.readString( Path.of( env( "KIT_DB_CA" ) ) );
    } catch ( IOException e ) {
      throw new IllegalStateException( "can't read KIT_DB_CA", e );
    }
  }

  @Override
  protected Map<String, String> extraSettings() {
    return Map.of( "caCertificate", ca() );
  }

  private HttpResponse<String> rest( HttpClient http, String method, String path, String body ) throws Exception {
    Endpoint e = endpoint();
    String auth = Base64.getEncoder().encodeToString( ( env( "KIT_DB_USER" ) + ":" + env( "KIT_DB_PASSWORD" ) )
      .getBytes( StandardCharsets.UTF_8 ) );
    HttpRequest.Builder b = HttpRequest.newBuilder( URI.create( "https://" + e.host() + ":" + e.port() + path ) )
      .header( "Authorization", "Basic " + auth ).header( "Content-Type", path.contains( "_bulk" )
        ? "application/x-ndjson" : "application/json" );
    b.method( method, body == null ? HttpRequest.BodyPublishers.noBody()
      : HttpRequest.BodyPublishers.ofString( body, StandardCharsets.UTF_8 ) );
    return http.send( b.build(), HttpResponse.BodyHandlers.ofString() );
  }

  @Override
  protected Fixture fixture() {
    try {
      KeyStore ks = KeyStore.getInstance( "PKCS12" );
      ks.load( null, null );
      try ( InputStream in = Files.newInputStream( Path.of( env( "KIT_DB_CA" ) ) ) ) {
        ks.setCertificateEntry( "ca", CertificateFactory.getInstance( "X.509" ).generateCertificate( in ) );
      }
      TrustManagerFactory tmf = TrustManagerFactory.getInstance( TrustManagerFactory.getDefaultAlgorithm() );
      tmf.init( ks );
      SSLContext ssl = SSLContext.getInstance( "TLS" );
      ssl.init( null, tmf.getTrustManagers(), null );
      HttpClient http = HttpClient.newBuilder().sslContext( ssl ).build();
      rest( http, "DELETE", "/kit_types", null );
      HttpResponse<String> made = rest( http, "PUT", "/kit_types", MAPPING );
      if ( made.statusCode() != 200 ) {
        throw new IllegalStateException( "fixture set-up failed: " + made.body() );
      }
      HttpResponse<String> bulk = rest( http, "POST", "/kit_types/_bulk?refresh=true",
        "{\"index\":{\"_id\":\"1\"}}\n{\"id\":1,\"name\":\"Zoë – 東京\",\"ok\":true,\"ratio\":0.25,"
          + "\"ts\":\"2026-12-22T10:15:30.123Z\"}\n{\"index\":{\"_id\":\"2\"}}\n{\"id\":2,\"name\":\"plain\"}\n" );
      if ( bulk.statusCode() != 200 || bulk.body().contains( "\"errors\":true" ) ) {
        throw new IllegalStateException( "fixture set-up failed: " + bulk.body() );
      }
    } catch ( InterruptedException e ) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException( e );
    } catch ( Exception e ) {
      throw new IllegalStateException( "fixture set-up failed: " + e.getMessage(), e );
    }
    List<Column> columns = List.of( Column.of( "name", PortableType.STRING ), Column.of( "id", PortableType.INTEGER ),
      Column.of( "ok", PortableType.BOOLEAN ), Column.of( "ratio", PortableType.DOUBLE ),
      Column.of( "ts", PortableType.TIMESTAMP ) );
    List<Object[]> rows = List.of(
      new Object[] { "Zoë – 東京", 1L, true, 0.25, LocalDateTime.of( 2026, 12, 22, 10, 15, 30, 123_000_000 ) },
      new Object[] { "plain", 2L, null, null, null } );
    return Fixture.of( new TableRef( Namespace.DEFAULT, "kit_types" ), columns, rows );
  }
}
