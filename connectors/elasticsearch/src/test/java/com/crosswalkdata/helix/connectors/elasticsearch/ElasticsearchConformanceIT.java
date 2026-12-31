package com.crosswalkdata.helix.connectors.elasticsearch;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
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
 * The read-only conformance kit on the Elasticsearch connector. Run by hand only, with scripts/es-conformance.sh
 * (never in CI, which uses no Elastic software): it starts a trial cluster in Docker on 127.0.0.1 (HTTPS with its own
 * CA, {@code KIT_DB_CA}, user elastic), and the build fetches Elastic's JDBC driver for the run only (checksum pinned,
 * never packaged) into target/customer-drivers/. The kit installs it the way an administrator does. The fixture's
 * index is made through the REST API; Elasticsearch SQL lists an index's fields in name order, so the columns follow
 * that order, and the first has a value in every row, as the filter check needs.
 */
class ElasticsearchConformanceIT extends JdbcKit {

  private static final String MAPPING = "{\"mappings\":{\"properties\":{\"id\":{\"type\":\"long\"},"
    + "\"name\":{\"type\":\"keyword\"},\"ok\":{\"type\":\"boolean\"},\"ratio\":{\"type\":\"double\"},"
    + "\"ts\":{\"type\":\"date\"}}}}";

  private Driver driver;

  @Override
  protected String connectorId() {
    return "elasticsearch";
  }

  static List<Path> downloaded() {
    try ( Stream<Path> s = Files.list( Path.of( "target", "customer-drivers" ) ) ) {
      return s.filter( p -> p.getFileName().toString().endsWith( ".jar" ) ).sorted().toList();
    } catch ( IOException e ) {
      throw new IllegalStateException( "no driver in target/customer-drivers: run scripts/es-conformance.sh", e );
    }
  }

  @Override
  protected List<Path> customerDrivers() {
    return downloaded();
  }

  @Override
  protected Driver setupDriver() {
    if ( driver == null ) {
      try {
        URL[] urls = { downloaded().get( 0 ).toUri().toURL() };
        driver = (Driver) new URLClassLoader( urls, ClassLoader.getPlatformClassLoader() )
          .loadClass( HelixElasticsearchDriver.ES_DRIVER ).getDeclaredConstructor().newInstance();
      } catch ( ReflectiveOperationException | IOException e ) {
        throw new IllegalStateException( "can't load the test driver: " + e.getMessage(), e );
      }
    }
    return driver;
  }

  @Override
  protected String setupUrl( Endpoint e ) {
    return HelixElasticsearchDriver.PREFIX + e.host() + ":" + e.port();
  }

  private static String ca() {
    try {
      return Files.readString( Path.of( env( "KIT_DB_CA" ) ) );
    } catch ( IOException e ) {
      throw new IllegalStateException( "can't read KIT_DB_CA", e );
    }
  }

  @Override
  protected Map<String, String> settings( Endpoint e ) {
    // indexes are tables, with no database
    Map<String, String> s = new LinkedHashMap<>( super.settings( e ) );
    s.remove( "database" );
    return s;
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
    List<Column> columns = List.of( Column.of( "id", PortableType.INTEGER ), Column.of( "name", PortableType.STRING ),
      Column.of( "ok", PortableType.BOOLEAN ), Column.of( "ratio", PortableType.DOUBLE ),
      Column.of( "ts", PortableType.TIMESTAMP ) );
    List<Object[]> rows = List.of(
      new Object[] { 1L, "Zoë – 東京", true, 0.25, LocalDateTime.of( 2026, 12, 22, 10, 15, 30, 123_000_000 ) },
      new Object[] { 2L, "plain", null, null, null } );
    return Fixture.of( new TableRef( Namespace.DEFAULT, "kit_types" ), columns, rows );
  }
}
