package com.crosswalkdata.helix.connectors.kit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import org.pentaho.helix.connector.testkit.ConnectorConformance;
import org.pentaho.helix.connector.testkit.Endpoint;
import org.pentaho.helix.plugins.pkg.PackageWriter;

/**
 * The conformance kit for a JDBC connector in this repository. A connector's test extends it, names its connector, and
 * gives its fixture (made with {@link #execute(String...)}, which uses the driver on the test class path, never the
 * package's copy).
 *
 * <p>The test database comes from the environment, as scripts/kit-db.sh and the workflow set it: {@code KIT_DB_HOST},
 * {@code KIT_DB_PORT}, {@code KIT_DB_NAME}, {@code KIT_DB_USER} and {@code KIT_DB_PASSWORD}. The package is the system
 * property {@code helix.connector.hpk} when the workflow built one; otherwise it is built here from the module's
 * {@code target/server} and {@code target/bom.json}, the same way build-hpk does.
 */
public abstract class JdbcKit extends ConnectorConformance {

  private Path built;

  /** The driver class on the test class path, used only to set up the fixture. */
  protected abstract Driver setupDriver();

  /** The JDBC URL of the test database for the fixture set-up. */
  protected abstract String setupUrl( Endpoint e );

  /** Settings the connector needs on top of host, port, database, user and password (for example no TLS). */
  protected Map<String, String> extraSettings() {
    return Map.of();
  }

  protected static String env( String name ) {
    String v = System.getenv( name );
    if ( v == null || v.isBlank() ) {
      throw new IllegalStateException( name + " isn't set: start a test database with scripts/kit-db.sh" );
    }
    return v;
  }

  @Override
  protected Endpoint endpoint() {
    return new Endpoint( env( "KIT_DB_HOST" ), Integer.parseInt( env( "KIT_DB_PORT" ) ) );
  }

  @Override
  protected Map<String, String> settings( Endpoint e ) {
    Map<String, String> s = new LinkedHashMap<>();
    s.put( "host", e.host() );
    s.put( "port", "" + e.port() );
    s.put( "database", env( "KIT_DB_NAME" ) );
    s.put( "user", env( "KIT_DB_USER" ) );
    s.put( "password", env( "KIT_DB_PASSWORD" ) );
    defaults().forEach( s::putIfAbsent );
    s.putAll( extraSettings() );
    return s;
  }

  /**
   * The default of every non-secret property of the connector under test, as the console's connection form fills them
   * in (so a timeout the descriptor sets is what the kit tests).
   */
  protected Map<String, String> defaults() {
    Map<String, String> d = new LinkedHashMap<>();
    Path json = Path.of( System.getProperty( "connector.server", "target/server" ), "connectors", connectorId(),
      "connector.json" );
    try {
      JsonNode props = new ObjectMapper().readTree( json.toFile() ).path( "properties" );
      for ( JsonNode p : props ) {
        if ( p.has( "default" ) && !p.path( "secret" ).asBoolean( false ) ) {
          d.put( p.path( "name" ).asText(), p.get( "default" ).asText() );
        }
      }
    } catch ( java.io.IOException e ) {
      throw new IllegalStateException( "can't read " + json + ": " + e.getMessage(), e );
    }
    return d;
  }

  /** Runs set-up SQL on the test database, statement by statement. */
  protected void execute( String... sql ) {
    Properties p = new Properties();
    p.put( "user", env( "KIT_DB_USER" ) );
    p.put( "password", env( "KIT_DB_PASSWORD" ) );
    try ( Connection c = setupDriver().connect( setupUrl( endpoint() ), p ); Statement st = c.createStatement() ) {
      for ( String s : sql ) {
        st.execute( s );
      }
    } catch ( SQLException e ) {
      throw new IllegalStateException( "fixture set-up failed: " + e.getMessage(), e );
    }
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
