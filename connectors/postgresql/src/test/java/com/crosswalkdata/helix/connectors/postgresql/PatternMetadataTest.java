package com.crosswalkdata.helix.connectors.postgresql;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/** The LIKE rules PatternMetadata applies in place of the server (CWBA-1244). */
class PatternMetadataTest {

  private static boolean like( String pattern, String value ) {
    Pattern p = PatternMetadata.like( pattern );
    return p.matcher( value ).matches();
  }

  @Test
  void percentMatchesAnyRun() {
    assertTrue( like( "%", "" ) );
    assertTrue( like( "%", "flights" ) );
    assertTrue( like( "fl%", "flights" ) );
    assertTrue( like( "%ts", "flights" ) );
    assertTrue( like( "f%s", "flights" ) );
    assertFalse( like( "fl%", "airlines" ) );
  }

  @Test
  void underscoreMatchesOneCharacter() {
    assertTrue( like( "kit_types", "kit_types" ) );
    assertTrue( like( "kit_types", "kitXtypes" ) );
    assertFalse( like( "kit_types", "kittypes" ) );
  }

  @Test
  void backslashEscapes() {
    assertTrue( like( "kit\\_types", "kit_types" ) );
    assertFalse( like( "kit\\_types", "kitXtypes" ) );
    assertTrue( like( "100\\%", "100%" ) );
    assertFalse( like( "100\\%", "1000" ) );
    assertTrue( like( "a\\\\b", "a\\b" ) );
  }

  @Test
  void exactAndCaseSensitive() {
    assertTrue( like( "public", "public" ) );
    assertFalse( like( "public", "Public" ) );
    assertFalse( like( "public", "public2" ) );
    assertFalse( like( "", "public" ) );
    assertTrue( like( "", "" ) );
  }

  @Test
  void regexCharactersAreLiteral() {
    assertTrue( like( "a.b[c]*", "a.b[c]*" ) );
    assertFalse( like( "a.b", "aXb" ) );
    assertTrue( like( "line\nbreak%", "line\nbreak and more" ) );
  }
}
