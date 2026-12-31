package com.crosswalkdata.helix.connectors.rest;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.pentaho.helix.connector.spi.ConnectorException;
import org.pentaho.helix.connector.spi.ConnectorException.Reason;

/**
 * A small subset of JSONPath, enough to point at the rows or the next cursor in an answer: {@code $}, then any of
 * {@code .name} and {@code [index]}, such as {@code $.data.items} or {@code $.results[0].rows}. Names are letters,
 * digits, {@code _}, {@code -} and {@code $}. No wildcards, filters, slices or scripts.
 */
final class JsonPaths {

  private static final Pattern STEP = Pattern.compile( "\\.([A-Za-z0-9_$-]{1,128})|\\[(\\d{1,6})]" );
  static final int MAX_STEPS = 32;

  private final String text;
  private final List<Object> steps;

  private JsonPaths( String text, List<Object> steps ) {
    this.text = text;
    this.steps = steps;
  }

  static JsonPaths parse( String path ) {
    String p = path == null ? "$" : path.trim();
    if ( p.isEmpty() ) {
      p = "$";
    }
    if ( !p.startsWith( "$" ) ) {
      throw bad( path );
    }
    List<Object> steps = new ArrayList<>();
    Matcher m = STEP.matcher( p );
    int at = 1;
    while ( at < p.length() ) {
      if ( !m.find( at ) || m.start() != at ) {
        throw bad( path );
      }
      steps.add( m.group( 1 ) != null ? m.group( 1 ) : (Object) Integer.valueOf( m.group( 2 ) ) );
      at = m.end();
      if ( steps.size() > MAX_STEPS ) {
        throw bad( path );
      }
    }
    return new JsonPaths( p, List.copyOf( steps ) );
  }

  private static ConnectorException bad( String path ) {
    return new ConnectorException( Reason.CONFIG, "REST: \"" + RestUrls.safe( String.valueOf( path ) ) + "\" isn't a "
      + "JSON path this connector reads: use $, then .name or [index] steps, such as $.data.items" );
  }

  /** The node at this path, or null when a step is missing. */
  JsonNode at( JsonNode root ) {
    JsonNode n = root;
    for ( Object s : steps ) {
      if ( n == null ) {
        return null;
      }
      n = s instanceof Integer i ? n.get( i ) : n.get( (String) s );
    }
    return n;
  }

  boolean isRoot() {
    return steps.isEmpty();
  }

  @Override
  public String toString() {
    return text;
  }
}
