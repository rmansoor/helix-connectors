package com.crosswalkdata.helix.connectors.kit;

import java.nio.file.Files;
import java.nio.file.Path;
import org.pentaho.helix.connector.testkit.ConnectorConformance;
import org.pentaho.helix.connector.testkit.Endpoint;
import org.pentaho.helix.plugins.pkg.PackageWriter;

/**
 * The conformance kit for a native connector in this repository (one that implements the connector SPI). The test
 * source comes from the environment as for {@link JdbcKit} ({@code KIT_DB_HOST}, {@code KIT_DB_PORT} and so on, from
 * scripts/kit-db.sh); the package is {@code helix.connector.hpk} or built here from {@code target/server}.
 */
public abstract class NativeKit extends ConnectorConformance {

  private Path built;

  protected static String env( String name ) {
    String v = System.getenv( name );
    if ( v == null || v.isBlank() ) {
      throw new IllegalStateException( name + " isn't set: start the test source with scripts/kit-db.sh" );
    }
    return v;
  }

  @Override
  protected Endpoint endpoint() {
    return new Endpoint( env( "KIT_DB_HOST" ), Integer.parseInt( env( "KIT_DB_PORT" ) ) );
  }

  @Override
  protected Path pluginPackage() {
    String given = System.getProperty( HPK );
    if ( given != null && !given.isBlank() ) {
      return Path.of( given );
    }
    if ( built == null ) {
      try {
        Path out = Files.createDirectories( Path.of( System.getProperty( "connector.out" ) ) );
        built = PackageWriter.manifest( Path.of( System.getProperty( "connector.manifest" ) ) )
          .version( System.getProperty( "connector.version" ) )
          .server( Path.of( System.getProperty( "connector.server" ) ) )
          .sbom( Path.of( System.getProperty( "connector.sbom" ) ) )
          .writeTo( out );
      } catch ( Exception e ) {
        throw new IllegalStateException( "couldn't build the package from target/: " + e.getMessage(), e );
      }
    }
    return built;
  }
}
