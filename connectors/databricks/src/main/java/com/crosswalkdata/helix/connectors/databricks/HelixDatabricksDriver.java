package com.crosswalkdata.helix.connectors.databricks;

import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverPropertyInfo;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/**
 * Databricks' open-source JDBC driver, with the settings that would reach the server's own files or open a browser
 * refused.
 *
 * <p>Databricks' driver can write log files and an OAuth token cache, read key files and trust stores from local paths,
 * copy local files to and from Unity Catalog volumes ({@code PUT}/{@code GET}), open a browser for sign-in and turn off
 * certificate checks. On a Helix server or worker those would act on that machine, so a connection here:
 * <ul>
 *   <li>signs in with a personal access token ({@code AuthMech=3}) or an OAuth service principal ({@code AuthMech=11},
 *   {@code Auth_Flow=1}, client id and secret; or {@code Auth_Flow=0}, a token given); the browser flow is refused;</li>
 *   <li>has no local paths for volume or staging operations, no token cache and no driver telemetry, whatever the
 *   connection says;</li>
 *   <li>refuses the settings that name a local file or write logs, and keeps TLS and certificate checks on.</li>
 * </ul>
 * The URL's own parameters ({@code ;key=value}) are checked the same way as the connection's properties, and passed on
 * as properties; the host must be a host name. When the connection gives an OAuth client id and no {@code AuthMech},
 * the service-principal flow is chosen; otherwise a token.
 *
 * <p>This driver doesn't register itself: the connector registry hands it out.
 */
public final class HelixDatabricksDriver implements Driver {

  public static final String PREFIX = "jdbc:databricks://";

  /** Set whatever the connection says; keys compared without case, as the driver does. */
  static final Map<String, String> FIXED = Map.of( "VolumeOperationAllowedLocalPaths", "", "StagingAllowedLocalPaths",
    "", "EnableTokenCache", "0", "EnableTelemetry", "0", "ForceEnableTelemetry", "0", "IgnoreTransactions", "1" );
  /** Refused when set at all. */
  static final Set<String> REFUSED = Set.of( "logpath", "loglevel", "telemetryloglevel", "logfilesize", "logfilecount",
    "auth_jwt_key_file", "googlecredentialsfile", "ssltruststore", "ssltruststorepwd", "ssltruststoretype",
    "ssltruststoreprovider", "sslkeystore", "sslkeystorepwd", "sslkeystoretype", "sslkeystoreprovider",
    "oauth2redirecturlport", "tokencachepassphrase", "enablerequesttracing" );
  private static final Pattern HOST = Pattern.compile( "^[A-Za-z0-9][A-Za-z0-9._-]{0,252}(:\\d{1,5})?$" );
  private static final Pattern SCHEMA = Pattern.compile( "^[A-Za-z0-9_`.-]{0,255}$" );

  private final Driver databricks;

  public HelixDatabricksDriver() {
    this( newDatabricksDriver() );
  }

  HelixDatabricksDriver( Driver databricks ) {
    this.databricks = databricks;
  }

  private static Driver newDatabricksDriver() {
    try {
      return (Driver) Class.forName( "com.databricks.client.jdbc.Driver" ).getConstructor().newInstance();
    } catch ( ReflectiveOperationException e ) {
      throw new IllegalStateException( "Databricks' driver isn't in the package", e );
    }
  }

  @Override
  public boolean acceptsURL( String url ) {
    return url != null && url.regionMatches( true, 0, PREFIX, 0, PREFIX.length() );
  }

  @Override
  public Connection connect( String url, Properties info ) throws SQLException {
    if ( !acceptsURL( url ) ) {
      return null;
    }
    String rest = url.substring( PREFIX.length() );
    int semi = rest.indexOf( ';' );
    String params = semi < 0 ? "" : rest.substring( semi + 1 );
    String hostAndPath = semi < 0 ? rest : rest.substring( 0, semi );
    int slash = hostAndPath.indexOf( '/' );
    String host = slash < 0 ? hostAndPath : hostAndPath.substring( 0, slash );
    String schema = slash < 0 ? "" : hostAndPath.substring( slash + 1 );
    if ( !HOST.matcher( host ).matches() || !SCHEMA.matcher( schema ).matches() ) {
      throw new SQLException( "Databricks: the URL must be jdbc:databricks://host:port/schema", "08001" );
    }
    Properties props = new Properties();
    for ( String pair : params.split( ";" ) ) {
      if ( pair.isBlank() ) {
        continue;
      }
      int eq = pair.indexOf( '=' );
      props.setProperty( ( eq < 0 ? pair : pair.substring( 0, eq ) ).trim(), eq < 0 ? "" : pair.substring( eq + 1 ) );
    }
    if ( info != null ) {
      for ( String k : info.stringPropertyNames() ) {
        props.setProperty( k, info.getProperty( k ) );
      }
    }
    Properties checked = checked( props );
    try {
      return databricks.connect( PREFIX + host + "/" + ( schema.isEmpty() ? "default" : schema ), checked );
    } catch ( SQLException e ) {
      // a wrong token is an HTTP 401 or 403 that the driver reports as a connection error (08000): CWBA-1041
      throw SignIn.refused( e, "Databricks refused the token or service principal: check it, and that it is for this "
        + "workspace", java.util.Set.of() );
    }
  }

  /** The properties as they reach Databricks' driver: refused ones fail, fixed ones are set, sign-in is checked. */
  static Properties checked( Properties in ) throws SQLException {
    Map<String, String> byKey = new TreeMap<>( String.CASE_INSENSITIVE_ORDER );
    Properties out = new Properties();
    for ( String k : in.stringPropertyNames() ) {
      String key = k.toLowerCase( Locale.ROOT );
      String v = in.getProperty( k );
      if ( REFUSED.contains( key ) ) {
        throw new SQLException( "Databricks: the setting " + k + " can't be used from Helix", "42000" );
      }
      if ( FIXED.keySet().stream().anyMatch( f -> f.equalsIgnoreCase( k ) ) ) {
        continue;
      }
      if ( ( key.equals( "ssl" ) && "0".equals( v.trim() ) )
        || ( key.equals( "allowselfsignedcerts" ) && !"0".equals( v.trim() ) )
        || ( key.equals( "checkcertrevocation" ) && "0".equals( v.trim() ) ) ) {
        throw new SQLException( "Databricks: TLS and its certificate checks can't be turned off (" + k + ")", "42000" );
      }
      byKey.put( k, v );
      out.setProperty( k, v );
    }
    String mech = byKey.get( "AuthMech" );
    if ( mech == null || mech.isBlank() ) {
      mech = byKey.containsKey( "OAuth2ClientId" ) ? "11" : "3";
      out.setProperty( "AuthMech", mech );
      if ( mech.equals( "11" ) && !byKey.containsKey( "Auth_Flow" ) ) {
        out.setProperty( "Auth_Flow", "1" );
        byKey.put( "Auth_Flow", "1" );
      }
    }
    String flow = byKey.getOrDefault( "Auth_Flow", "" ).trim();
    boolean ok = switch ( mech.trim() ) {
      case "3" -> true;
      case "11" -> flow.equals( "0" ) || flow.equals( "1" );
      default -> false;
    };
    if ( !ok ) {
      throw new SQLException( "Databricks: sign in with a personal access token (AuthMech 3) or a service principal"
        + " (AuthMech 11, Auth_Flow 1 or 0); AuthMech " + mech + " Auth_Flow " + flow + " isn't offered", "28000" );
    }
    FIXED.forEach( out::setProperty );
    return out;
  }

  @Override
  public DriverPropertyInfo[] getPropertyInfo( String url, Properties info ) {
    return new DriverPropertyInfo[ 0 ];
  }

  @Override
  public int getMajorVersion() {
    return databricks.getMajorVersion();
  }

  @Override
  public int getMinorVersion() {
    return databricks.getMinorVersion();
  }

  @Override
  public boolean jdbcCompliant() {
    return false;
  }

  @Override
  public Logger getParentLogger() throws SQLFeatureNotSupportedException {
    throw new SQLFeatureNotSupportedException();
  }
}
