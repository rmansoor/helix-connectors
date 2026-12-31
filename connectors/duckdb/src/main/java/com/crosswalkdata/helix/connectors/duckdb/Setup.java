package com.crosswalkdata.helix.connectors.duckdb;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Sets a DuckDB connection with extensions up before its SQL may run (CWBA-790), in this order:
 * <ol>
 *   <li>{@code LOAD} each vetted file (pinned by SHA-256; DuckDB checks the signature: unsigned ones are off);</li>
 *   <li>S3: DuckDB's s3 key, secret and session token blanked (httpfs takes them from AWS_* when it loads), the
 *   endpoint and region set, and, with the connection's key, one temporary secret per prefix, with an empty session
 *   token (persistent secrets are off);</li>
 *   <li>{@code allowed_directories}: the files folder and the S3 prefixes only;</li>
 *   <li>{@code enable_external_access=false}, then {@code lock_configuration=true}.</li>
 * </ol>
 * DuckDB shares one database between the connections to a file in this JVM. When it is already locked, the
 * connection is used only if that database has the same extensions, places and S3 key.
 */
final class Setup {

  private Setup() {
  }

  static void run( Connection c, List<String> extensions, List<Path> files, S3.Settings s3, List<String> allowed )
    throws SQLException {
    if ( "true".equalsIgnoreCase( setting( c, "lock_configuration" ) ) ) {
      same( c, extensions, s3, allowed );
      return;
    }
    for ( Path f : files ) {
      exec( c, "LOAD " + S3.quote( f.toString() ), "the extension " + f.getFileName() + " couldn't be loaded" );
    }
    if ( s3 != null ) {
      for ( String sql : S3.statements( s3 ) ) {
        // never the statement in a message: it may hold the secret
        exec( c, sql, sql.startsWith( "CREATE" ) ? "the S3 secret couldn't be made" : "an S3 setting couldn't be set" );
      }
    }
    StringBuilder dirs = new StringBuilder( "[" );
    for ( int i = 0; i < allowed.size(); i++ ) {
      dirs.append( i > 0 ? ", " : "" ).append( S3.quote( allowed.get( i ) ) );
    }
    exec( c, "SET GLOBAL allowed_directories=" + dirs.append( "]" ), "the allowed places couldn't be set" );
    if ( s3 != null && !caFiles().isEmpty() ) {
      // TLS needs the system's CA certificates, which httpfs reads as a file: that one file, named, and nothing else
      String ca = caFiles().get( 0 );
      exec( c, "SET GLOBAL ca_cert_file=" + S3.quote( ca ), "the CA certificates couldn't be set" );
      exec( c, "SET GLOBAL allowed_paths=[" + S3.quote( ca ) + "]", "the CA certificates couldn't be allowed" );
    }
    exec( c, "SET GLOBAL enable_external_access=false", "external access couldn't be turned off" );
    exec( c, "SET GLOBAL lock_configuration=true", "the configuration couldn't be locked" );
  }

  /** The already locked database must have what this connection asks for, or it isn't used. */
  private static void same( Connection c, List<String> extensions, S3.Settings s3, List<String> allowed )
    throws SQLException {
    // what each extension adds (duckdb_extensions() would read the home folder, which the lock forbids)
    Set<String> loaded = new HashSet<>();
    try ( Statement st = c.createStatement(); ResultSet r = st.executeQuery( "SELECT DISTINCT CASE function_name WHEN "
      + "'read_avro' THEN 'avro' ELSE 'iceberg' END FROM duckdb_functions() WHERE function_name IN ('read_avro', "
      + "'iceberg_scan')" ) ) {
      while ( r.next() ) {
        loaded.add( r.getString( 1 ) );
      }
    }
    try {
      setting( c, "s3_region" );
      loaded.add( "httpfs" );
    } catch ( SQLException e ) {
      // httpfs isn't loaded: its settings don't exist
    }
    // DuckDB adds the database's own temp folder (<file>.tmp/) to the allowed places
    Set<String> places = new HashSet<>();
    String dirs = setting( c, "allowed_directories" );
    if ( dirs != null && dirs.length() > 2 ) {
      for ( String d : dirs.substring( 1, dirs.length() - 1 ).split( ",\\s*" ) ) {
        String v = d.trim();
        v = v.startsWith( "'" ) && v.endsWith( "'" ) ? v.substring( 1, v.length() - 1 ) : v;
        if ( !v.endsWith( ".tmp/" ) ) {
          places.add( v );
        }
      }
    }
    boolean placesSame = places.equals( new HashSet<>( allowed ) );
    boolean keys = true;
    if ( s3 != null ) {
      List<String> want = new ArrayList<>();
      for ( String p : s3.prefixes() ) {
        want.add( "scope=" + p + ";" + ( s3.keyId() == null ? "" : "key_id=" + s3.keyId() ) );
      }
      List<String> have = new ArrayList<>();
      try ( Statement st = c.createStatement(); ResultSet r = st.executeQuery(
        "SELECT secret_string FROM duckdb_secrets() WHERE name LIKE 'helix_s3_%'" ) ) {
        while ( r.next() ) {
          have.add( r.getString( 1 ) );
        }
      }
      keys = s3.keyId() == null ? have.isEmpty() : have.size() == want.size()
        && want.stream().allMatch( w -> have.stream().anyMatch( h -> h.contains( w.substring( 0, w.indexOf( ';' ) + 1 ) )
        && h.contains( w.substring( w.indexOf( ';' ) + 1 ) ) ) );
    }
    if ( !loaded.containsAll( extensions ) || !placesSame || !keys
      || !"false".equalsIgnoreCase( setting( c, "enable_external_access" ) ) ) {
      throw new SQLException( "DuckDB: this database file is already open in this server with other extensions, places "
        + "or S3 keys; two connections to one file must use the same settings", "08001" );
    }
  }

  /** The CA bundles httpfs looks for (Debian and Ubuntu, RHEL and Fedora, Alpine and macOS, SUSE) that exist here. */
  static List<String> caFiles() {
    List<String> out = new ArrayList<>();
    for ( String f : List.of( "/etc/ssl/certs/ca-certificates.crt", "/etc/pki/tls/certs/ca-bundle.crt",
      "/etc/ssl/ca-bundle.pem", "/etc/pki/tls/cacert.pem", "/etc/pki/ca-trust/extracted/pem/tls-ca-bundle.pem",
      "/etc/ssl/cert.pem" ) ) {
      if ( java.nio.file.Files.isRegularFile( Path.of( f ) ) ) {
        out.add( f );
      }
    }
    return out;
  }

  private static String setting( Connection c, String name ) throws SQLException {
    try ( Statement st = c.createStatement(); ResultSet r = st.executeQuery( "SELECT current_setting("
      + S3.quote( name ) + ")::VARCHAR" ) ) {
      return r.next() ? r.getString( 1 ) : null;
    }
  }

  private static void exec( Connection c, String sql, String what ) throws SQLException {
    try ( Statement st = c.createStatement() ) {
      st.execute( sql );
    } catch ( SQLException e ) {
      throw new SQLException( "DuckDB: " + what, "58030" );
    }
  }
}
