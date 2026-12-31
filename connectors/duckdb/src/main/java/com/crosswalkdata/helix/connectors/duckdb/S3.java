package com.crosswalkdata.helix.connectors.duckdb;

import java.net.URI;
import java.net.URISyntaxException;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * A DuckDB connection's S3 settings (CWBA-790, the reviewer's rules of 2026-12-26):
 * <ul>
 *   <li><b>Endpoints</b> come from the server's list, {@value #ENDPOINTS_PROPERTY} ({@code name=https://host[:port]},
 *   comma-separated, set by administrators). A connection names one; it never gives a URL. The default list has only
 *   {@code aws}, AWS's public endpoints ({@code s3.<region>.amazonaws.com}). An endpoint is https, except localhost,
 *   which must be in the list itself;</li>
 *   <li><b>Prefixes</b> ({@code s3://bucket/path/}) are the only S3 places the connection's SQL may reach;</li>
 *   <li><b>Credentials</b> are only the connection's own key id and secret. Without them, access is anonymous. The
 *   server's own (AWS_* variables, files, instance metadata, credential_chain) are never used: the driver blanks
 *   DuckDB's s3 key, secret and session token after loading httpfs, and its secret has an empty session token.</li>
 * </ul>
 */
final class S3 {

  static final String ENDPOINTS_PROPERTY = "helix.duckdb.s3Endpoints";
  static final String AWS = "aws";
  private static final Pattern NAME = Pattern.compile( "[A-Za-z0-9_-]{1,40}" );
  private static final Pattern REGION = Pattern.compile( "[a-z]{2}(-gov|-iso[a-z]*)?-[a-z]+-\\d{1,2}" );
  private static final Pattern PREFIX = Pattern.compile( "s3://([a-z0-9][a-z0-9.-]{1,61}[a-z0-9])/((?:[A-Za-z0-9!_.*'()=-]+/)*)" );
  private static final Pattern KEY_ID = Pattern.compile( "[A-Za-z0-9/+=_-]{1,128}" );
  private static final Set<String> LOOPBACK = Set.of( "localhost", "127.0.0.1", "::1", "[::1]" );

  /** One endpoint: its host and port for DuckDB, and whether it's TLS. Null host: AWS for the region. */
  record Endpoint( String name, String hostPort, boolean tls ) { }

  /** The connection's S3 place: endpoint, region, prefixes and, when given, the key id and secret. */
  record Settings( Endpoint endpoint, String region, List<String> prefixes, String keyId, String secret ) { }

  private S3() {
  }

  /** The administrators' endpoints by name. */
  static Map<String, Endpoint> endpoints( Function<String, String> config ) throws SQLException {
    String list = config.apply( ENDPOINTS_PROPERTY );
    Map<String, Endpoint> out = new LinkedHashMap<>();
    if ( list == null || list.isBlank() ) {
      out.put( AWS, new Endpoint( AWS, null, true ) );
      return out;
    }
    for ( String raw : list.split( "," ) ) {
      String e = raw.trim();
      if ( e.isEmpty() ) {
        continue;
      }
      if ( e.equals( AWS ) ) {
        out.put( AWS, new Endpoint( AWS, null, true ) );
        continue;
      }
      int eq = e.indexOf( '=' );
      String name = eq < 0 ? "" : e.substring( 0, eq ).trim();
      if ( !NAME.matcher( name ).matches() ) {
        throw new SQLException( "DuckDB: " + ENDPOINTS_PROPERTY + " entries are name=https://host[:port] or aws", "22023" );
      }
      out.put( name, endpoint( name, e.substring( eq + 1 ).trim() ) );
    }
    return out;
  }

  private static Endpoint endpoint( String name, String url ) throws SQLException {
    URI u;
    try {
      u = new URI( url );
    } catch ( URISyntaxException e ) {
      throw new SQLException( "DuckDB: the S3 endpoint " + name + " isn't a URL", "22023" );
    }
    String scheme = String.valueOf( u.getScheme() ).toLowerCase( Locale.ROOT );
    String host = u.getHost() == null ? "" : u.getHost().toLowerCase( Locale.ROOT );
    boolean bare = ( u.getRawPath() == null || u.getRawPath().isEmpty() || u.getRawPath().equals( "/" ) )
      && u.getRawQuery() == null && u.getRawFragment() == null && u.getRawUserInfo() == null;
    if ( host.isEmpty() || !bare || !( scheme.equals( "https" ) || scheme.equals( "http" ) ) ) {
      throw new SQLException( "DuckDB: the S3 endpoint " + name + " must be https://host[:port], nothing else", "22023" );
    }
    if ( scheme.equals( "http" ) && !LOOPBACK.contains( host ) ) {
      throw new SQLException( "DuckDB: the S3 endpoint " + name + " must be https (http only for localhost)", "22023" );
    }
    return new Endpoint( name, host + ( u.getPort() > 0 ? ":" + u.getPort() : "" ), scheme.equals( "https" ) );
  }

  /** The connection's S3 settings, or null when it has no S3 prefixes. */
  static Settings settings( Properties info, Function<String, String> config ) throws SQLException {
    String prefixes = text( info, "s3_prefixes" );
    String keyId = text( info, "s3_key_id" );
    String secret = info.getProperty( "s3_secret" );
    if ( prefixes == null ) {
      if ( keyId != null || ( secret != null && !secret.isEmpty() ) ) {
        throw new SQLException( "DuckDB: S3 keys need the S3 prefixes they are for", "22023" );
      }
      return null;
    }
    List<String> list = new ArrayList<>();
    for ( String raw : prefixes.split( "[,\\n]" ) ) {
      String p = raw.trim();
      if ( p.isEmpty() ) {
        continue;
      }
      if ( !PREFIX.matcher( p ).matches() || p.contains( "//" + "/" ) || p.substring( 5 ).contains( "//" )
        || p.contains( "/../" ) || p.contains( "/./" ) ) {
        throw new SQLException( "DuckDB: an S3 prefix is s3://bucket/ or s3://bucket/path/ (ending with /, no .. or //)",
          "22023" );
      }
      list.add( p );
    }
    if ( list.isEmpty() || list.size() > 20 ) {
      throw new SQLException( "DuckDB: give from 1 to 20 S3 prefixes", "22023" );
    }
    Map<String, Endpoint> endpoints = endpoints( config );
    String name = text( info, "s3_endpoint" );
    Endpoint endpoint = endpoints.get( name == null ? AWS : name );
    if ( endpoint == null ) {
      throw new SQLException( "DuckDB: the S3 endpoint must be one the administrator lists (" + ENDPOINTS_PROPERTY
        + "): " + String.join( ", ", endpoints.keySet() ), "22023" );
    }
    String region = text( info, "s3_region" );
    region = region == null ? "us-east-1" : region;
    if ( !REGION.matcher( region ).matches() ) {
      throw new SQLException( "DuckDB: the S3 region looks like us-east-1", "22023" );
    }
    if ( keyId != null && !KEY_ID.matcher( keyId ).matches() ) {
      throw new SQLException( "DuckDB: the S3 key id has characters a key id doesn't", "22023" );
    }
    if ( ( keyId == null ) != ( secret == null || secret.isEmpty() ) ) {
      throw new SQLException( "DuckDB: give both the S3 key id and its secret, or neither (anonymous)", "22023" );
    }
    if ( secret != null && secret.chars().anyMatch( Character::isISOControl ) ) {
      throw new SQLException( "DuckDB: the S3 secret has a control character", "22023" );
    }
    return new Settings( endpoint, region, List.copyOf( list ), keyId, secret == null || secret.isEmpty() ? null : secret );
  }

  /** The statements that set S3 up before the lock (the secret's values quoted, never in a message). */
  static List<String> statements( Settings s ) {
    List<String> out = new ArrayList<>();
    // never the server's credentials: httpfs fills these from AWS_* when it loads. GLOBAL, so every connection to this
    // database has them blank, not only this one
    out.add( "SET GLOBAL s3_access_key_id=''" );
    out.add( "SET GLOBAL s3_secret_access_key=''" );
    out.add( "SET GLOBAL s3_session_token=''" );
    out.add( "SET GLOBAL s3_region=" + quote( s.region() ) );
    String host = s.endpoint().hostPort() == null ? "s3." + s.region() + ".amazonaws.com" : s.endpoint().hostPort();
    out.add( "SET GLOBAL s3_endpoint=" + quote( host ) );
    out.add( "SET GLOBAL s3_use_ssl=" + s.endpoint().tls() );
    out.add( "SET GLOBAL s3_url_style=" + quote( s.endpoint().hostPort() == null ? "vhost" : "path" ) );
    if ( s.keyId() != null ) {
      for ( int i = 0; i < s.prefixes().size(); i++ ) {
        out.add( "CREATE TEMPORARY SECRET helix_s3_" + i + " (TYPE s3, PROVIDER config, KEY_ID " + quote( s.keyId() )
          + ", SECRET " + quote( s.secret() ) + ", SESSION_TOKEN '', REGION " + quote( s.region() ) + ", ENDPOINT "
          + quote( host ) + ", USE_SSL " + s.endpoint().tls() + ", URL_STYLE " + quote( s.endpoint().hostPort() == null
          ? "vhost" : "path" ) + ", SCOPE " + quote( s.prefixes().get( i ) ) + ")" );
      }
    }
    return out;
  }

  static String quote( String v ) {
    return "'" + v.replace( "'", "''" ) + "'";
  }

  private static String text( Properties info, String name ) {
    String v = info.getProperty( name );
    return v == null || v.isBlank() ? null : v.trim();
  }
}
