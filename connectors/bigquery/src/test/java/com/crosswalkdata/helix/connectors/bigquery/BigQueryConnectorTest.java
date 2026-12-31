package com.crosswalkdata.helix.connectors.bigquery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.google.cloud.bigquery.Field;
import com.google.cloud.bigquery.FieldValue;
import com.google.cloud.bigquery.QueryParameterValue;
import com.google.cloud.bigquery.StandardSQLTypeName;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.pentaho.helix.connector.spi.Column;
import org.pentaho.helix.connector.spi.ConnectionSettings;
import org.pentaho.helix.connector.spi.ConnectorContext;
import org.pentaho.helix.connector.spi.ConnectorException;
import org.pentaho.helix.connector.spi.ConnectorException.Reason;
import org.pentaho.helix.connector.spi.Filter;
import org.pentaho.helix.connector.spi.PortableType;

class BigQueryConnectorTest {

  private static ConnectorException open( Map<String, String> settings, String key ) {
    return assertThrows( ConnectorException.class, () -> new BigQueryConnector().open( new ConnectionSettings(
      settings ), name -> key, ConnectorContext.of( Duration.ofSeconds( 2 ) ) ) );
  }

  @Test
  void onlyAServiceAccountKeyIsAccepted() {
    // an external-account file can make the client run a program or fetch a URL: refused, and its text never shown
    String external = "{\"type\":\"external_account\",\"audience\":\"x\",\"subject_token_type\":\"y\","
      + "\"token_url\":\"https://sts.googleapis.com/v1/token\",\"credential_source\":{\"executable\":{\"command\":"
      + "\"/bin/secret-maker\"}}}";
    ConnectorException e = open( Map.of( "project", "kit-project" ), external );
    assertEquals( Reason.AUTH, e.reason() );
    assertFalse( e.getMessage().contains( "secret-maker" ), e.getMessage() );
    assertEquals( Reason.AUTH, open( Map.of( "project", "kit-project" ), "not json" ).reason() );
    assertEquals( Reason.AUTH, open( Map.of( "project", "kit-project" ), null ).reason() );
  }

  @Test
  void noLoggerWritesRequestHeaders() throws Exception {
    java.util.logging.Logger.getLogger( "sun.net.www.protocol.http.HttpURLConnection" ).setLevel(
      java.util.logging.Level.ALL );
    new BigQueryConnector().open( new ConnectionSettings( Map.of( "project", "kit-project", "emulatorHost",
      "http://127.0.0.1:9" ) ), name -> null, ConnectorContext.of( Duration.ofSeconds( 2 ) ) ).close();
    // CWBA-791: the shared guard holds them, whatever level was set before
    assertTrue( org.pentaho.helix.connector.spi.HttpHeaderLogs.held() );
  }

  @Test
  void settingsAreChecked() {
    assertEquals( Reason.CONFIG, open( Map.of( "project", "Bad Project!" ), "" ).reason() );
    assertEquals( Reason.CONFIG, open( Map.of( "project", "kit-project", "dataset", "a.b" ), "" ).reason() );
    Map<String, String> s = new LinkedHashMap<>( Map.of( "project", "kit-project", "maxBytesBilled", "-1" ) );
    assertEquals( Reason.CONFIG, open( s, "" ).reason() );
    for ( String bad : new String[] { "file:///etc/passwd", "http://user:pw@host:1", "http://h:1/?x=1", "h:1" } ) {
      assertEquals( Reason.CONFIG, open( Map.of( "project", "kit-project", "emulatorHost", bad ), null ).reason(),
        bad );
    }
    assertEquals( "http://127.0.0.1:9050", BigQueryConnector.emulatorHost( "http://127.0.0.1:9050/" ) );
  }

  @Test
  void namesCantBreakOutOfTheirQuotes() {
    assertEquals( "`a b_1`", BigQuerySession.quote( "a b_1" ) );
    for ( String bad : new String[] { "a`b", "a\\b", "a.b", "", "a;DROP" } ) {
      assertThrows( ConnectorException.class, () -> BigQuerySession.quote( bad ), bad );
    }
  }

  @Test
  void typesMap() {
    assertEquals( PortableType.TIMESTAMP_TZ, Values.column( Field.of( "t", StandardSQLTypeName.TIMESTAMP ) ).type() );
    assertEquals( PortableType.TIMESTAMP, Values.column( Field.of( "t", StandardSQLTypeName.DATETIME ) ).type() );
    assertEquals( PortableType.JSON, Values.column( Field.newBuilder( "a", StandardSQLTypeName.INT64 )
      .setMode( Field.Mode.REPEATED ).build() ).type() );
    assertEquals( PortableType.STRING, Values.column( Field.of( "g", StandardSQLTypeName.GEOGRAPHY ) ).type() );
    // the REST answer for a timestamp is seconds since the epoch
    FieldValue ts = FieldValue.of( FieldValue.Attribute.PRIMITIVE, "1798020930.000000" );
    assertEquals( OffsetDateTime.of( 2026, 12, 23, 10, 15, 30, 0, ZoneOffset.UTC ).toInstant(),
      Values.timestamp( ts ) );
    FieldValue list = FieldValue.of( FieldValue.Attribute.REPEATED, java.util.List.of(
      FieldValue.of( FieldValue.Attribute.PRIMITIVE, "1" ), FieldValue.of( FieldValue.Attribute.PRIMITIVE, "2" ) ) );
    Field f = Field.newBuilder( "a", StandardSQLTypeName.INT64 ).setMode( Field.Mode.REPEATED ).build();
    assertEquals( "[1,2]", Values.read( list, Values.column( f ), f ) );
    Field raw = Field.of( "raw", StandardSQLTypeName.BYTES );
    org.junit.jupiter.api.Assertions.assertArrayEquals( new byte[] { 1, 2 }, (byte[]) Values.read( FieldValue.of(
      FieldValue.Attribute.PRIMITIVE, "AQI=" ), Values.column( raw ), raw ) );
    assertEquals( "2026-12-22 10:15:30.000000", Values.parameter( java.time.LocalDateTime.of( 2026, 12, 22, 10, 15,
      30 ), Column.of( "at", PortableType.TIMESTAMP ) ).getValue() );
  }

  @Test
  void filterValuesArePassedAsParameters() {
    java.util.List<QueryParameterValue> p = new java.util.ArrayList<>();
    Column c = Column.of( "name", PortableType.STRING );
    assertEquals( "`name` IN (?, ?)", Values.condition( "`name`", c, Filter.of( "name", Filter.Op.IN, "x' OR 1=1",
      "y" ), p ) );
    assertEquals( "x' OR 1=1", p.get( 0 ).getValue() );
    assertEquals( "y", p.get( 1 ).getValue() );
    assertEquals( "TRUE", Values.condition( "`j`", Column.of( "j", PortableType.JSON ), Filter.eq( "j", "{}" ), p ) );
  }

  @Test
  void errorReasons() {
    assertEquals( Reason.AUTH, Values.reason( "accessDenied" ) );
    assertEquals( Reason.CONFIG, Values.reason( "bytesBilledLimitExceeded" ) );
    assertEquals( Reason.NOT_FOUND, Values.reason( "notFound" ) );
  }
}
