package com.crosswalkdata.helix.connectors.kit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.pentaho.helix.connector.spi.SourceConnector;
import org.pentaho.helix.connector.testkit.ConnectorConformance;
import org.pentaho.helix.plugins.connector.ConnectorDescriptor;
import org.pentaho.helix.plugins.connector.ConnectorDescriptor.Kind;
import org.pentaho.helix.plugins.connector.runtime.ConnectorRegistry;
import org.pentaho.helix.plugins.pkg.PackageWriter;
import org.pentaho.helix.plugins.pkg.PluginPackage;
import org.pentaho.helix.plugins.sign.SignatureVerifier;
import org.pentaho.helix.plugins.sign.TrustedKeys;

/**
 * The conformance kit's package checks, which need no database (CWBA-1106). connector-parent runs this class in every
 * connector module, so a connector whose own kit test can't run in CI (a cloud database, a customer's driver) is still
 * checked at every build and release: the package is valid and declares the connector, the SBOM lists every jar, the
 * signature verifies with allow-unsigned off when {@code helix.connector.trustedKeys} is set, and the connector loads
 * in its own class loader and unloads cleanly.
 *
 * <p>The same checks as helix-plugin-core's {@link ConnectorConformance} tests 1, 2 and 8, whose set-up needs the test
 * database. CWBA-1108 moves them into the testkit at its next release, and this class goes then.
 *
 * <p>The connector is the system property {@code connector.id}; the package is {@code helix.connector.hpk} when the
 * workflow built one, otherwise it is built from the module's {@code target/server} as {@link JdbcKit} does.
 */
@TestInstance( TestInstance.Lifecycle.PER_CLASS )
@TestMethodOrder( MethodOrderer.OrderAnnotation.class )
public class PackageConformanceIT {

  private String id;
  private Path hpk;
  private Path work;
  private ConnectorRegistry registry;

  @BeforeAll
  void unpack() throws Exception {
    id = System.getProperty( "connector.id" );
    assertTrue( id != null && !id.isBlank(), "no connector.id: connector-parent passes it to failsafe" );
    hpk = pluginPackage();
    assertTrue( Files.isRegularFile( hpk ), "no package at " + hpk );
    work = Files.createTempDirectory( "package-conformance" );
    try ( PluginPackage pkg = PluginPackage.open( hpk ) ) {
      pkg.unpack( PluginPackage.SERVER, work.resolve( "system" ).resolve( pkg.manifest().id() ) );
    }
  }

  @AfterAll
  void close() throws Exception {
    if ( registry != null ) {
      registry.close();
    }
  }

  private Path pluginPackage() throws Exception {
    String given = System.getProperty( ConnectorConformance.HPK );
    if ( given != null && !given.isBlank() ) {
      return Path.of( given );
    }
    Path out = Files.createDirectories( Path.of( System.getProperty( "connector.out" ) ) );
    return PackageWriter.manifest( Path.of( System.getProperty( "connector.manifest" ) ) )
      .version( System.getProperty( "connector.version" ) )
      .server( Path.of( System.getProperty( "connector.server" ) ) )
      .sbom( Path.of( System.getProperty( "connector.sbom" ) ) )
      .writeTo( out );
  }

  private ConnectorRegistry load() throws Exception {
    return ConnectorRegistry.load( work.resolve( "system" ), new ConnectorRegistry.Options(
      PackageConformanceIT.class.getClassLoader(), ConnectorRegistry.SHARED_PACKAGES, false ) );
  }

  @Test
  @Order( 1 )
  @DisplayName( "package: valid, and declares the connector" )
  void packageIsValid() throws Exception {
    try ( PluginPackage pkg = PluginPackage.open( hpk ) ) {
      assertNotNull( pkg.manifest().provides(), "the manifest has no provides" );
      assertTrue( pkg.manifest().provides().connectors().contains( id ), "the manifest's provides.connectors doesn't "
        + "list " + id );
      assertTrue( pkg.connectors().stream().anyMatch( d -> d.id().equals( id ) ), "the package has no "
        + "server/connectors/" + id + "/connector.json" );
    }
  }

  @Test
  @Order( 2 )
  @DisplayName( "package: the SBOM lists every jar in lib/" )
  void sbomListsEveryJar() throws Exception {
    Map<String, String> sums;
    try ( PluginPackage pkg = PluginPackage.open( hpk ) ) {
      sums = pkg.checksums();
    }
    String lib = PluginPackage.CONNECTORS + id + "/" + ConnectorDescriptor.LIB + "/";
    JsonNode sbom;
    try ( ZipFile zip = new ZipFile( hpk.toFile() ) ) {
      ZipEntry e = zip.getEntry( PluginPackage.SBOM );
      assertNotNull( e, "no sbom.json" );
      try ( InputStream in = zip.getInputStream( e ) ) {
        sbom = new ObjectMapper().readTree( in );
      }
    }
    List<JsonNode> components = new ArrayList<>();
    flatten( sbom.path( "components" ), components );
    List<String> missing = new ArrayList<>();
    sums.forEach( ( path, sha ) -> {
      if ( path.startsWith( lib ) && path.endsWith( ".jar" ) ) {
        String file = path.substring( path.lastIndexOf( '/' ) + 1 );
        if ( components.stream().noneMatch( c -> listsJar( c, file, sha ) ) ) {
          missing.add( file );
        }
      }
    } );
    assertEquals( List.of(), missing, "jars in lib/ that sbom.json doesn't list (by SHA-256, or by name-version.jar)" );
  }

  private static void flatten( JsonNode list, List<JsonNode> out ) {
    for ( JsonNode c : list ) {
      out.add( c );
      flatten( c.path( "components" ), out );
    }
  }

  private static boolean listsJar( JsonNode c, String file, String sha ) {
    for ( JsonNode h : c.path( "hashes" ) ) {
      if ( "SHA-256".equalsIgnoreCase( h.path( "alg" ).asText() ) && sha != null
        && sha.equalsIgnoreCase( h.path( "content" ).asText() ) ) {
        return true;
      }
    }
    String name = c.path( "name" ).asText( "" );
    String version = c.path( "version" ).asText( "" );
    return !name.isEmpty() && ( file.equals( name + "-" + version + ".jar" ) || file.equals( name + ".jar" ) );
  }

  @Test
  @Order( 3 )
  @DisplayName( "package: signed by a trusted key (allow-unsigned off)" )
  void packageIsSigned() throws Exception {
    String keys = System.getProperty( ConnectorConformance.TRUSTED_KEYS );
    assumeTrue( keys != null && !keys.isBlank(), "no " + ConnectorConformance.TRUSTED_KEYS + ": an unsigned build" );
    try ( PluginPackage pkg = PluginPackage.open( hpk ) ) {
      assertTrue( SignatureVerifier.verify( pkg, TrustedKeys.read( Path.of( keys ) ), false ).signed() );
    }
  }

  @Test
  @Order( 10 )
  @DisplayName( "package: the connector loads in its own class loader and sees only the SPI" )
  void loadsInItsOwnClassLoader() throws Exception {
    registry = load();
    Set<String> waiting = new HashSet<>();
    registry.waiting().forEach( w -> waiting.add( w.descriptor().id() ) );
    // a connector whose driver the customer installs (CWBA-772) waits for it, and the registry lists that as its
    // problem; no driver is supplied here, so that is expected (the module's own kit test supplies it)
    assertEquals( List.of(), registry.problems().stream().filter( p -> !waiting.contains( p.connectorId() ) ).toList(),
      "the registry left connectors out" );
    assumeTrue( !waiting.contains( id ), id + " waits for a driver the customer installs" );
    ConnectorRegistry.Connector connector = registry.connector( id ).orElseThrow( () -> new AssertionError(
      "the registry didn't load " + id + ": " + registry.problems() ) );
    ConnectorDescriptor descriptor = connector.descriptor();
    ClassLoader loader = connector.classLoader();
    Class<?> own;
    if ( descriptor.kind() == Kind.JDBC ) {
      assumeTrue( descriptor.driver().source() != ConnectorDescriptor.Driver.Source.CUSTOMER
        || connector.driver().isPresent(), "a customer-supplied driver that isn't there" );
      own = Class.forName( descriptor.jdbc().driverClass(), false, loader );
    } else {
      own = connector.source().orElseThrow().getClass();
    }
    assertSame( loader, own.getClassLoader(), own.getName() + " doesn't come from the connector's own jars" );
    try {
      Class<?> hosts = Class.forName( own.getName(), false, PackageConformanceIT.class.getClassLoader() );
      assertNotSame( hosts, own, "the connector uses the server's copy of " + own.getName() );
    } catch ( ClassNotFoundException expected ) {
      // the server doesn't have it at all: better still
    }
    assertSame( SourceConnector.class, loader.loadClass( SourceConnector.class.getName() ), "the SPI must be the "
      + "server's" );
    assertThrows( ClassNotFoundException.class, () -> loader.loadClass( ConnectorRegistry.class.getName() ),
      "server classes other than the SPI are visible to the connector" );
  }

  @Test
  @Order( 20 )
  @DisplayName( "package: the connector unloads without leaving its class loader behind, and loads again" )
  void unloadsAndReloads() throws Exception {
    if ( registry == null ) {
      registry = load();
    }
    ConnectorRegistry.Connector connector = registry.connector( id ).orElse( null );
    assumeTrue( connector != null, id + " didn't load (see the class loader test)" );
    // a driver with native code can't be unloaded (driver.nativeCode): the registry keeps its loader
    assumeTrue( !connector.descriptor().driver().nativeCode(), "a driver with native code isn't unloaded" );
    WeakReference<ClassLoader> ref = new WeakReference<>( connector.classLoader() );
    connector = null;
    registry.close();
    registry = null;
    for ( int i = 0; i < 50 && ref.get() != null; i++ ) {
      System.gc();
      Thread.sleep( 100 );
    }
    assertNull( ref.get(), "the connector's class loader stays in memory after unloading: a thread, a static field "
      + "elsewhere or a registration still holds it" );
    registry = load();
    assertTrue( registry.connector( id ).isPresent(), id + " didn't load again" );
  }
}
