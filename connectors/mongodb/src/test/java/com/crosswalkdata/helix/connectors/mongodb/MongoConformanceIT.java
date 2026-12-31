package com.crosswalkdata.helix.connectors.mongodb;

import com.mongodb.MongoClientSettings;
import com.mongodb.MongoCredential;
import com.mongodb.ServerAddress;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.CreateCollectionOptions;
import com.mongodb.client.model.ValidationOptions;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.bson.BsonDocument;
import org.bson.Document;
import org.bson.types.Binary;
import org.bson.types.Decimal128;
import org.pentaho.helix.connector.spi.Column;
import org.pentaho.helix.connector.spi.Namespace;
import org.pentaho.helix.connector.spi.PortableType;
import org.pentaho.helix.connector.spi.TableRef;
import org.pentaho.helix.connector.testkit.Endpoint;
import org.pentaho.helix.connector.testkit.Fixture;
import com.crosswalkdata.helix.connectors.kit.NativeKit;

/**
 * The conformance kit on the MongoDB connector, against the MongoDB scripts/kit-db.sh mongodb starts (a root user
 * {@code KIT_DB_USER} in admin, database {@code KIT_DB_NAME}). kit_types has no validator, so its columns come from
 * sampling; kit_write has a $jsonSchema validator, so its columns come from that (it starts empty).
 */
class MongoConformanceIT extends NativeKit {

  @Override
  protected String connectorId() {
    return "mongodb";
  }

  @Override
  protected String passwordProperty() {
    return "password";
  }

  @Override
  protected Map<String, String> settings( Endpoint e ) {
    Map<String, String> s = new LinkedHashMap<>();
    s.put( "host", e.host() );
    s.put( "port", String.valueOf( e.port() ) );
    s.put( "database", env( "KIT_DB_NAME" ) );
    s.put( "user", env( "KIT_DB_USER" ) );
    s.put( "password", env( "KIT_DB_PASSWORD" ) );
    s.put( "authSource", "admin" );
    s.put( "tls", "false" );
    return s;
  }

  private static final String SCHEMA = "{bsonType: 'object', properties: {_id: {bsonType: 'long'}, "
    + "name: {bsonType: 'string'}, amount: {bsonType: 'decimal'}, ratio: {bsonType: 'double'}, ok: {bsonType: 'bool'}, "
    + "at: {bsonType: 'date'}, data: {bsonType: 'binData'}, "
    + "address: {bsonType: 'object', properties: {city: {bsonType: 'string'}}}, tags: {bsonType: 'array'}}}";

  @Override
  protected Fixture fixture() {
    Endpoint e = endpoint();
    String db = env( "KIT_DB_NAME" );
    MongoClientSettings settings = MongoClientSettings.builder()
      .applyToClusterSettings( c -> c.hosts( List.of( new ServerAddress( e.host(), e.port() ) ) ) )
      .credential( MongoCredential.createCredential( env( "KIT_DB_USER" ), "admin",
        env( "KIT_DB_PASSWORD" ).toCharArray() ) ).build();
    try ( MongoClient client = MongoClients.create( settings ) ) {
      MongoDatabase d = client.getDatabase( db );
      d.getCollection( "kit_types" ).drop();
      d.getCollection( "kit_write" ).drop();
      d.createCollection( "kit_write", new CreateCollectionOptions().validationOptions( new ValidationOptions()
        .validator( new Document( "$jsonSchema", BsonDocument.parse( SCHEMA ) ) ) ) );
      d.getCollection( "kit_types" ).insertMany( List.of(
        new Document( "_id", 1L ).append( "name", "Zoë – 東京" ).append( "amount", new Decimal128( new BigDecimal(
          "12.50" ) ) ).append( "ratio", 0.25 ).append( "ok", true )
          .append( "at", java.util.Date.from( java.time.Instant.parse( "2026-12-22T10:15:30.123Z" ) ) )
          .append( "data", new Binary( new byte[] { 1, 2 } ) ).append( "address", new Document( "city", "Lisbon" ) )
          .append( "tags", List.of( "a", "b" ) ),
        // null, missing and an empty sub-document all read as null
        new Document( "_id", 2L ).append( "name", null ).append( "address", new Document() ) ) );
    }
    List<Column> columns = List.of( Column.of( "_id", PortableType.INTEGER ), Column.of( "name", PortableType.STRING ),
      Column.of( "amount", PortableType.DECIMAL ), Column.of( "ratio", PortableType.DOUBLE ),
      Column.of( "ok", PortableType.BOOLEAN ), Column.of( "at", PortableType.TIMESTAMP_TZ ),
      Column.of( "data", PortableType.BINARY ), Column.of( "address.city", PortableType.STRING ),
      Column.of( "tags", PortableType.JSON ) );
    List<Object[]> rows = List.of(
      new Object[] { 1L, "Zoë – 東京", new BigDecimal( "12.50" ), 0.25, true,
        OffsetDateTime.of( 2026, 12, 22, 10, 15, 30, 123_000_000, ZoneOffset.UTC ), new byte[] { 1, 2 }, "Lisbon",
        "[\"a\", \"b\"]" },
      new Object[] { 2L, null, null, null, null, null, null, null, null } );
    Namespace ns = Namespace.of( db );
    return Fixture.of( new TableRef( ns, "kit_types" ), columns, rows ).withWriteTable( new TableRef( ns, "kit_write" ) );
  }
}
