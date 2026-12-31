package com.crosswalkdata.helix.connectors.duckdb;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.pentaho.helix.plugins.connector.ConnectorDescriptor;
import org.pentaho.helix.plugins.connector.ConnectorReader;
import org.pentaho.helix.plugins.connector.ServerChoices;

/**
 * CWBA-1061: the connection form's S3 endpoint list (a server-choice from helix.duckdb.s3Endpoints) offers exactly the
 * names the driver accepts.
 */
class S3EndpointChoicesTest {

  static ConnectorDescriptor.Property endpoint() throws Exception {
    ConnectorDescriptor d = ConnectorReader.read( new com.fasterxml.jackson.databind.ObjectMapper().readTree(
      Path.of( "src/main/connector/duckdb/connector.json" ).toFile() ), "connector.json" );
    return d.property( "s3_endpoint" ).orElseThrow();
  }

  @Test
  void theFormListsTheDriversEndpointNames() throws Exception {
    ConnectorDescriptor.Property p = endpoint();
    assertEquals( ConnectorDescriptor.PropertyType.SERVER_CHOICE, p.type() );
    assertEquals( S3.ENDPOINTS_PROPERTY, p.choicesFrom() );
    for ( String setting : new String[] { null, "aws", "aws,minio=http://localhost:9000",
      "minio=http://localhost:9000, r2=https://acct.r2.cloudflarestorage.com" } ) {
      Map<String, String> config = new java.util.HashMap<>();
      if ( setting != null ) {
        config.put( S3.ENDPOINTS_PROPERTY, setting );
      }
      List<String> driver = new ArrayList<>( S3.endpoints( config::get ).keySet() );
      assertEquals( driver, ServerChoices.of( p, config::get ), String.valueOf( setting ) );
    }
  }
}
