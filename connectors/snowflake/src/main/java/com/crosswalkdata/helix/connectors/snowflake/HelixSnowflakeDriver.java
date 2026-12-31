package com.crosswalkdata.helix.connectors.snowflake;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverPropertyInfo;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/**
 * Snowflake's driver, with the settings that would reach the server's own files or open other sites turned off.
 *
 * <p>Snowflake's driver can read and write local files ({@code PUT} and {@code GET}, a private key file, a client
 * configuration file), open a browser or fetch an identity provider's pages for sign-in, and turn off certificate
 * checks. On a Helix server or worker those would act on that machine, so a connection here:
 * <ul>
 *   <li>has {@code PUT} and {@code GET} off ({@code enablePutGet=false}, always);</li>
 *   <li>signs in with a password ({@code snowflake}) or a key pair ({@code snowflake_jwt}, the key given as
 *   {@code private_key_base64}), and nothing else;</li>
 *   <li>refuses the settings that name a local file, turn off certificate checks or send the driver's logs to the
 *   console.</li>
 * </ul>
 * The URL's own parameters are checked the same way as the connection's properties, since the driver reads both. Its
 * host must be a Snowflake host name: letters, digits, {@code .}, {@code -} and {@code _}.
 *
 * <p>This driver doesn't register itself: the connector registry hands it out.
 */
public final class HelixSnowflakeDriver implements Driver {

  public static final String PREFIX = "jdbc:snowflake://";

  /** Set whatever the connection says. Keys are compared without case, as the driver does. */
  static final Map<String, String> FIXED = Map.of( "enableputget", "false" );
  /** Refused when set at all. */
  static final Set<String> REFUSED = Set.of( "private_key_file", "private_key_file_pwd", "client_config_file",
    "diagnostics_allowlist_file", "enable_diagnostics", "insecuremode", "disableocspchecks", "okta_username",
    "oktausername", "java_logging_console_std_out", "http_header_customizers", "oauthredirecturi",
    "oauthauthorizationurl", "oauthtokenrequesturl", "workloadidentityprovider", "passcode", "passcodeinpassword" );
  static final Set<String> AUTHENTICATORS = Set.of( "snowflake", "snowflake_jwt" );
  private static final Pattern HOST = Pattern.compile( "^[A-Za-z0-9][A-Za-z0-9._-]{0,252}(:\\d{1,5})?$" );

  private final Driver snowflake;

  public HelixSnowflakeDriver() {
    this( newSnowflakeDriver() );
  }

  HelixSnowflakeDriver( Driver snowflake ) {
    this.snowflake = snowflake;
  }

  private static Driver newSnowflakeDriver() {
    try {
      return (Driver) Class.forName( "net.snowflake.client.jdbc.SnowflakeDriver" ).getConstructor().newInstance();
    } catch ( ReflectiveOperationException e ) {
      throw new IllegalStateException( "Snowflake's driver isn't in the package", e );
    }
  }

  /**
   * Snowflake's error codes for a refused sign-in: 390100 incorrect user or password, 390144 invalid JWT (key pair),
   * 390303 invalid OAuth token, 390318 expired OAuth token.
   */
  static final java.util.Set<Integer> SIGN_IN_CODES = java.util.Set.of( 390100, 390144, 390303, 390318 );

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
    int q = rest.indexOf( '?' );
    String query = q < 0 ? "" : rest.substring( q + 1 );
    String hostAndPath = q < 0 ? rest : rest.substring( 0, q );
    String host = hostAndPath.contains( "/" ) ? hostAndPath.substring( 0, hostAndPath.indexOf( '/' ) ) : hostAndPath;
    String path = hostAndPath.substring( host.length() );
    if ( !HOST.matcher( host ).matches() || !( path.isEmpty() || path.equals( "/" ) ) ) {
      throw new SQLException( "Snowflake: the host must be the account's host name, for example "
        + "myorg-myaccount.snowflakecomputing.com", "08001" );
    }
    Properties props = new Properties();
    for ( String pair : query.split( "&" ) ) {
      if ( pair.isEmpty() ) {
        continue;
      }
      int eq = pair.indexOf( '=' );
      String k = decode( eq < 0 ? pair : pair.substring( 0, eq ) );
      String v = eq < 0 ? "" : decode( pair.substring( eq + 1 ) );
      props.setProperty( k, v );
    }
    if ( info != null ) {
      for ( String k : info.stringPropertyNames() ) {
        props.setProperty( k, info.getProperty( k ) );
      }
    }
    Properties checked = checked( props );
    try {
      return snowflake.connect( PREFIX + host + "/", checked );
    } catch ( SQLException e ) {
      // Snowflake says a wrong password or key with SQLState 08001 and its own codes: CWBA-1041
      throw SignIn.refused( e, "Snowflake refused the sign-in: check the user and its password, key or token",
        SIGN_IN_CODES );
    }
  }

  /** The properties as they reach Snowflake's driver: refused ones fail, fixed ones are set. */
  static Properties checked( Properties in ) throws SQLException {
    Properties out = new Properties();
    for ( String k : in.stringPropertyNames() ) {
      String key = k.toLowerCase( Locale.ROOT );
      String v = in.getProperty( k );
      if ( REFUSED.contains( key ) ) {
        throw new SQLException( "Snowflake: the setting " + k + " can't be used from Helix", "42000" );
      }
      if ( key.equals( "authenticator" ) && v != null && !v.isBlank()
        && !AUTHENTICATORS.contains( v.trim().toLowerCase( Locale.ROOT ) ) ) {
        throw new SQLException( "Snowflake: sign in with a password or a key pair; the authenticator " + v
          + " isn't offered", "28000" );
      }
      if ( FIXED.containsKey( key ) ) {
        continue;
      }
      out.setProperty( k, v );
    }
    FIXED.forEach( out::setProperty );
    return out;
  }

  private static String decode( String s ) throws SQLException {
    try {
      return URLDecoder.decode( s, StandardCharsets.UTF_8 );
    } catch ( IllegalArgumentException e ) {
      throw new SQLException( "Snowflake: the URL has a bad parameter", "08001" );
    }
  }

  @Override
  public DriverPropertyInfo[] getPropertyInfo( String url, Properties info ) {
    return new DriverPropertyInfo[ 0 ];
  }

  @Override
  public int getMajorVersion() {
    return snowflake.getMajorVersion();
  }

  @Override
  public int getMinorVersion() {
    return snowflake.getMinorVersion();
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
