package com.crosswalkdata.helix.connectors.mongodb;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mongodb.MongoCredential;
import com.mongodb.MongoSecurityException;
import com.mongodb.ServerAddress;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.bson.BsonDocument;
import org.bson.BsonObjectId;
import org.bson.BsonValue;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.Test;
import org.pentaho.helix.connector.spi.Column;
import org.pentaho.helix.connector.spi.ConnectionSettings;
import org.pentaho.helix.connector.spi.ConnectorContext;
import org.pentaho.helix.connector.spi.ConnectorException;
import org.pentaho.helix.connector.spi.ConnectorException.Reason;
import org.pentaho.helix.connector.spi.Filter;
import org.pentaho.helix.connector.spi.PortableType;
import com.crosswalkdata.helix.connectors.mongodb.Shape.Field;
import com.crosswalkdata.helix.connectors.mongodb.Shape.Kind;

class MongoConnectorTest {

  private static ConnectorException refused( Map<String, String> settings, Map<String, String> secrets ) {
    return assertThrows( ConnectorException.class, () -> new MongoConnector( false ).open(
      new ConnectionSettings( settings ), secrets::get, ConnectorContext.of( Duration.ofSeconds( 5 ) ) ) );
  }

  @Test
  void hostsAreNamesOrAddressesOnly() {
    List<ServerAddress> h = MongoConnector.hosts( "a.example.com, 10.0.0.2:27018,[::1]:27019", 27017, false );
    assertEquals( List.of( new ServerAddress( "a.example.com", 27017 ), new ServerAddress( "10.0.0.2", 27018 ),
      new ServerAddress( "::1", 27019 ) ), h );
    for ( String bad : List.of( "mongodb://x", "user@host", "host/db", "host?tlsInsecure=true", "", "host:0",
      "host:99999", "a,,b" ) ) {
      assertThrows( ConnectorException.class, () -> MongoConnector.hosts( bad, 27017, false ), bad );
    }
    assertThrows( ConnectorException.class, () -> MongoConnector.hosts( "a.net,b.net", 27017, true ) );
    assertThrows( ConnectorException.class, () -> MongoConnector.hosts( "cluster0.x.mongodb.net:27017", 27017, true ) );
    assertEquals( "cluster0.x.mongodb.net", MongoConnector.hosts( "cluster0.x.mongodb.net", 27017, true ).get( 0 )
      .getHost() );
  }

  @Test
  void signInIsScramOrNothing() {
    assertNull( MongoConnector.credential( new ConnectionSettings( Map.of() ), n -> null ) );
    MongoCredential c = MongoConnector.credential( new ConnectionSettings( Map.of( "user", "app", "authSource",
      "reports" ) ), n -> "pw" );
    assertEquals( "app", c.getUserName() );
    assertEquals( "reports", c.getSource() );
    // the driver picks SCRAM-SHA-256 or SCRAM-SHA-1: never AWS, OIDC, X.509 or Kerberos
    assertNull( c.getMechanism() );
    assertEquals( Reason.AUTH, assertThrows( ConnectorException.class, () -> MongoConnector.credential(
      new ConnectionSettings( Map.of( "user", "app" ) ), n -> null ) ).reason() );
    assertEquals( Reason.CONFIG, assertThrows( ConnectorException.class, () -> MongoConnector.credential(
      new ConnectionSettings( Map.of() ), n -> "pw" ) ).reason() );
    assertThrows( ConnectorException.class, () -> MongoConnector.credential( new ConnectionSettings( Map.of( "user",
      "app", "authSource", "a/b" ) ), n -> "pw" ) );
  }

  @Test
  void badSettingsAreRefusedBeforeConnecting() {
    assertEquals( Reason.CONFIG, refused( Map.of( "host", "h", "readPreference", "anywhere" ), Map.of() ).reason() );
    assertEquals( Reason.CONFIG, refused( Map.of( "host", "h", "tls", "maybe" ), Map.of() ).reason() );
    assertEquals( Reason.CONFIG, refused( Map.of( "host", "h", "sampleSize", "0" ), Map.of() ).reason() );
    assertEquals( Reason.CONFIG, refused( Map.of( "host", "h", "database", "a.b" ), Map.of() ).reason() );
    assertEquals( Reason.CONFIG, refused( Map.of(), Map.of() ).reason() );
  }

  @Test
  void sampledDocumentsGiveFlattenedColumnsInOrder() {
    List<BsonDocument> docs = List.of(
      BsonDocument.parse( "{_id: {$oid: '0123456789abcdef01234567'}, n: 1, a: {city: 'X', geo: {lat: 1.5}}, "
        + "tags: ['a'], v: null, mixed: 1, e: {}}" ),
      BsonDocument.parse( "{_id: {$oid: '0123456789abcdef01234568'}, n: {$numberLong: '2'}, a: {city: 'Y', zip: 'Z'}, "
        + "v: 'now text', mixed: 'one', d: {$date: '2026-12-22T00:00:00Z'}, flip: 1, 'x.y': 1, $bad: 1}" ),
      BsonDocument.parse( "{n: 2.5, flip: {now: 'a document'}, u: {$binary: {base64: 'AAECAwQFBgcICQoLDA0ODw==', "
        + "subType: '04'}}}" ) );
    List<Field> f = Shape.of( docs );
    assertEquals( List.of( new Field( "_id", Kind.OBJECT_ID ), new Field( "n", Kind.DOUBLE ),
      new Field( "a.city", Kind.STRING ), new Field( "a.geo.lat", Kind.DOUBLE ), new Field( "tags", Kind.JSON ),
      new Field( "v", Kind.STRING ), new Field( "mixed", Kind.MIXED ), new Field( "e", Kind.JSON ),
      new Field( "a.zip", Kind.STRING ), new Field( "d", Kind.DATE ), new Field( "flip", Kind.JSON ),
      new Field( "u", Kind.UUID ) ), f );
    assertEquals( PortableType.TIMESTAMP_TZ, new Field( "d", Kind.DATE ).column().type() );
  }

  @Test
  void aJsonSchemaGivesTheColumns() {
    BsonDocument schema = BsonDocument.parse( "{properties: {n: {bsonType: 'int'}, m: {bsonType: ['long', 'null']}, "
      + "a: {bsonType: 'object', properties: {c: {bsonType: 'string'}}}, o: {bsonType: 'object'}, t: {type: 'boolean'},"
      + " x: {}}}" );
    assertEquals( List.of( new Field( "_id", Kind.OBJECT_ID ), new Field( "n", Kind.INT32 ),
      new Field( "m", Kind.INT64 ), new Field( "a.c", Kind.STRING ), new Field( "o", Kind.JSON ),
      new Field( "t", Kind.BOOLEAN ), new Field( "x", Kind.MIXED ) ), Shape.of( schema, Kind.OBJECT_ID ) );
    assertNull( Shape.of( BsonDocument.parse( "{required: ['a']}" ), Kind.OBJECT_ID ) );
  }

  @Test
  void valuesReadAndWriteBack() {
    Field id = new Field( "_id", Kind.OBJECT_ID );
    String hex = "0123456789abcdef01234567";
    assertEquals( hex, Values.read( new BsonObjectId( new ObjectId( hex ) ), id ) );
    assertEquals( new BsonObjectId( new ObjectId( hex ) ), Values.write( hex, Kind.OBJECT_ID, "_id" ) );
    BsonValue dec = Values.write( new BigDecimal( "12.50" ), Kind.DECIMAL, "d" );
    assertEquals( 0, new BigDecimal( "12.5" ).compareTo( (BigDecimal) Values.read( dec, new Field( "d",
      Kind.DECIMAL ) ) ) );
    assertEquals( 7, Values.write( 7L, Kind.INT32, "n" ).asInt32().getValue() );
    assertTrue( Values.write( 7L, Kind.INT64, "n" ).isInt64() );
    assertTrue( Values.write( 1L << 40, Kind.INT32, "n" ).isInt64() );
    OffsetDateTime t = OffsetDateTime.of( 2026, 12, 22, 10, 15, 30, 123_000_000, ZoneOffset.ofHours( 2 ) );
    assertTrue( t.isEqual( (OffsetDateTime) Values.read( Values.write( t, Kind.DATE, "t" ), new Field( "t",
      Kind.DATE ) ) ) );
    String uuid = "00010203-0405-0607-0809-0a0b0c0d0e0f";
    assertEquals( uuid, Values.read( Values.write( uuid, Kind.UUID, "u" ), new Field( "u", Kind.UUID ) ) );
    assertEquals( "[\"a\", {\"b\": 1}]", Values.read( Values.write( "[\"a\", {\"b\": 1}]", Kind.JSON, "j" ),
      new Field( "j", Kind.JSON ) ) );
    assertEquals( Reason.DATA, assertThrows( ConnectorException.class, () -> Values.write( "not json", Kind.JSON,
      "j" ) ).reason() );
    // a value of another type than the sample's is refused, not guessed
    assertEquals( Reason.DATA, assertThrows( ConnectorException.class, () -> Values.read(
      Values.write( "text", null, "n" ), new Field( "n", Kind.INT64 ) ) ).reason() );
    assertEquals( 3L, Values.read( Values.write( 3.0, Kind.DOUBLE, "n" ), new Field( "n", Kind.INT64 ) ) );
    assertEquals( "12", Values.read( Values.write( 12L, null, "m" ), new Field( "m", Kind.MIXED ) ) );
  }

  @Test
  void filtersArePushedDownOnlyWhereMongoComparesTheSame() {
    Field id = new Field( "_id", Kind.OBJECT_ID );
    assertEquals( BsonDocument.parse( "{_id: {$eq: {$oid: '0123456789abcdef01234567'}}}" ),
      MongoSession.condition( id, Filter.eq( "_id", "0123456789abcdef01234567" ) ) );
    assertNull( MongoSession.condition( id, Filter.eq( "_id", "not-an-id" ) ) );
    Field s = new Field( "a.city", Kind.STRING );
    assertNull( MongoSession.condition( s, Filter.of( "a.city", Filter.Op.LT, "m" ) ) );
    assertEquals( BsonDocument.parse( "{'a.city': {$in: ['x', 'y']}}" ), MongoSession.condition( s,
      Filter.of( "a.city", Filter.Op.IN, "x", "y" ) ) );
    assertEquals( BsonDocument.parse( "{n: {$gte: {$numberLong: '3'}}}" ), MongoSession.condition(
      new Field( "n", Kind.INT32 ), Filter.of( "n", Filter.Op.GE, 3L ) ) );
    assertEquals( BsonDocument.parse( "{n: null}" ), MongoSession.condition( new Field( "n", Kind.MIXED ),
      Filter.of( "n", Filter.Op.IS_NULL ) ) );
    assertNull( MongoSession.condition( new Field( "j", Kind.JSON ), Filter.eq( "j", "[]" ) ) );
  }

  @Test
  void rowsBecomeNestedDocuments() {
    List<Column> cols = List.of( Column.of( "_id", PortableType.INTEGER ), Column.of( "a.city", PortableType.STRING ),
      Column.of( "a.zip", PortableType.STRING ), Column.of( "n", PortableType.STRING ) );
    assertEquals( BsonDocument.parse( "{_id: {$numberLong: '1'}, a: {city: 'X', zip: 'Z'}}" ), MongoSession.document(
      cols, new Kind[] { Kind.INT64, Kind.STRING, Kind.STRING, Kind.STRING }, new Object[] { 1L, "X", "Z", null } ) );
    assertTrue( MongoSession.path( "a.b" ) );
    for ( String bad : List.of( "a..b", ".a", "a.", "$where", "a.$b" ) ) {
      assertFalse( MongoSession.path( bad ), bad );
    }
    assertNull( MongoSession.at( BsonDocument.parse( "{a: 1}" ), "a.b" ) );
    assertEquals( 1, MongoSession.at( BsonDocument.parse( "{a: {b: 1}}" ), "a.b" ).asInt32().getValue() );
  }

  @Test
  void errorsSayWhatHappenedWithoutData() {
    MongoCredential c = MongoCredential.createCredential( "u", "admin", "pw".toCharArray() );
    assertEquals( Reason.AUTH, MongoSession.failure( new MongoSecurityException( c, "Exception authenticating" ) )
      .reason() );
    com.mongodb.MongoCommandException dup = new com.mongodb.MongoCommandException( BsonDocument.parse(
      "{ok: 0, code: 11000, errmsg: 'E11000 duplicate key error collection: kit.t index: _id_ dup key: { _id: "
        + "\"secret-value\" }'}" ), new ServerAddress() );
    ConnectorException e = MongoSession.failure( dup );
    assertEquals( Reason.DATA, e.reason() );
    assertFalse( e.getMessage().contains( "secret-value" ), e.getMessage() );
  }

  @Test
  void aNestedNameKeepsItsBytes() {
    byte[] b = { 1, 2 };
    assertArrayEquals( b, (byte[]) Values.read( Values.write( b, Kind.BINARY, "b" ), new Field( "b", Kind.BINARY ) ) );
  }
}
