package com.crosswalkdata.helix.connectors.mongodb;

import com.mongodb.MongoCredential;
import com.mongodb.ReadPreference;
import com.mongodb.ServerAddress;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.connection.ClusterConnectionMode;
import java.io.IOException;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.pentaho.helix.connector.spi.ConnectionSettings;
import org.pentaho.helix.connector.spi.ConnectorContext;
import org.pentaho.helix.connector.spi.ConnectorException;
import org.pentaho.helix.connector.spi.ConnectorException.Reason;
import org.pentaho.helix.connector.spi.ConnectorSession;
import org.pentaho.helix.connector.spi.SecretResolver;
import org.pentaho.helix.connector.spi.SourceConnector;

/**
 * MongoDB (CWBA-649), on the MongoDB Java driver. A connection is built from its settings, never from a connection
 * string: a connection string could choose a sign-in that reads the server's own cloud identity or environment
 * (MONGODB-AWS, MONGODB-OIDC), turn certificate checks off ({@code tlsInsecure}) or load classes, and none of that is
 * offered. Sign-in is SCRAM with a user and password, or none.
 *
 * <p>The driver keeps one buffer pool for the whole JVM, with a thread that trims it every minute; {@link #close()},
 * which the server calls when the connector unloads, stops that thread, so the connector's class loader can go.
 */
public final class MongoConnector implements SourceConnector, AutoCloseable {

  /** host or host:port, with a DNS name, an IPv4 address or a bracketed IPv6 address. */
  static final Pattern HOST = Pattern.compile( "^(\\[[0-9A-Fa-f:.]+]|[A-Za-z0-9]([A-Za-z0-9.-]{0,252}))(?::(\\d{1,5}))?$" );
  /** A database name MongoDB accepts. */
  static final Pattern DATABASE = Pattern.compile( "^[^/\\\\. \"$*<>:|?\\x00]{1,63}$" );
  static final List<String> READ_FROM = List.of( "primary", "primaryPreferred", "secondary", "secondaryPreferred",
    "nearest" );

  private final boolean probe;

  public MongoConnector() {
    this( true );
  }

  /** {@code probe}: whether {@link #open} first checks that a host takes TCP connections (off in unit tests). */
  MongoConnector( boolean probe ) {
    this.probe = probe;
  }

  @Override
  public ConnectorSession open( ConnectionSettings settings, SecretResolver secrets, ConnectorContext context ) {
    boolean srv = flag( settings, "srv", false );
    boolean tls = srv || flag( settings, "tls", true );
    int port = port( settings );
    List<ServerAddress> hosts = hosts( settings.required( "host" ), port, srv );
    Optional<String> database = settings.get( "database" ).map( String::trim );
    database.ifPresent( MongoConnector::database );
    String readFrom = settings.get( "readPreference" ).map( String::trim ).orElse( "primary" );
    if ( !READ_FROM.contains( readFrom ) ) {
      throw new ConnectorException( Reason.CONFIG, "Read from must be one of " + READ_FROM );
    }
    int sample = settings.get( "sampleSize" ).map( v -> {
      try {
        return Integer.parseInt( v.trim() );
      } catch ( NumberFormatException e ) {
        return -1;
      }
    } ).orElse( 1000 );
    if ( sample < 1 || sample > 100_000 ) {
      throw new ConnectorException( Reason.CONFIG, "Documents sampled for columns must be from 1 to 100000" );
    }
    MongoCredential credential = credential( settings, secrets );
    Duration timeout = context.timeout();
    if ( probe && !srv ) {
      reachable( hosts, timeout );
    }
    long ms = Math.max( 1000, timeout.toMillis() );
    com.mongodb.MongoClientSettings.Builder b = com.mongodb.MongoClientSettings.builder()
      .applicationName( "Helix" )
      .readPreference( ReadPreference.valueOf( readFrom ) )
      .applyToSslSettings( s -> s.enabled( tls ).invalidHostNameAllowed( false ) )
      .applyToSocketSettings( s -> s.connectTimeout( (int) Math.min( ms, Integer.MAX_VALUE ), TimeUnit.MILLISECONDS )
        // a read waits for the server's own time limit (maxTimeMS) plus a margin
        .readTimeout( (int) Math.min( ms + 10_000, Integer.MAX_VALUE ), TimeUnit.MILLISECONDS ) )
      .applyToClusterSettings( c -> {
        c.serverSelectionTimeout( ms, TimeUnit.MILLISECONDS );
        if ( srv ) {
          c.srvHost( hosts.get( 0 ).getHost() ).mode( ClusterConnectionMode.MULTIPLE );
        } else {
          c.hosts( hosts );
        }
        settings.get( "replicaSet" ).map( String::trim ).ifPresent( rs -> c.requiredReplicaSetName( rs )
          .mode( ClusterConnectionMode.MULTIPLE ) );
      } )
      .applyToConnectionPoolSettings( p -> p.maxSize( 20 ).maxWaitTime( ms, TimeUnit.MILLISECONDS ) );
    if ( credential != null ) {
      b.credential( credential );
    }
    MongoClient client = MongoClients.create( b.build() );
    return new MongoSession( client, database, sample, context );
  }

  /** Stops the driver's buffer pool pruner thread (the server calls this on unload, after the sessions closed). */
  @Override
  public void close() {
    try {
      Class<?> pool = Class.forName( "com.mongodb.internal.connection.PowerOfTwoBufferPool", false,
        MongoConnector.class.getClassLoader() );
      Object shared = pool.getField( "DEFAULT" ).get( null );
      java.lang.reflect.Method stop = pool.getDeclaredMethod( "disablePruning" );
      stop.setAccessible( true );
      stop.invoke( shared );
    } catch ( ReflectiveOperationException | RuntimeException | LinkageError e ) {
      // another driver version: its thread may keep the loader in memory until the server stops
    }
  }

  static boolean flag( ConnectionSettings settings, String name, boolean otherwise ) {
    return settings.get( name ).map( v -> {
      String t = v.trim().toLowerCase( Locale.ROOT );
      if ( t.equals( "true" ) || t.equals( "false" ) ) {
        return t.equals( "true" );
      }
      throw new ConnectorException( Reason.CONFIG, "The setting " + name + " must be true or false" );
    } ).orElse( otherwise );
  }

  static int port( ConnectionSettings settings ) {
    int port;
    try {
      port = settings.get( "port" ).map( v -> Integer.parseInt( v.trim() ) ).orElse( 27017 );
    } catch ( NumberFormatException e ) {
      throw new ConnectorException( Reason.CONFIG, "The port must be a number" );
    }
    if ( port < 1 || port > 65535 ) {
      throw new ConnectorException( Reason.CONFIG, "The port must be from 1 to 65535" );
    }
    return port;
  }

  /** The hosts, comma-separated; with {@code srv}, exactly one name and no port. */
  static List<ServerAddress> hosts( String value, int port, boolean srv ) {
    List<ServerAddress> out = new ArrayList<>();
    for ( String part : value.split( "," ) ) {
      String h = part.trim();
      Matcher m = HOST.matcher( h );
      if ( h.isEmpty() || !m.matches() ) {
        throw new ConnectorException( Reason.CONFIG, "A host must be a name or address, with :port if it isn't the "
          + "default" );
      }
      String name = m.group( 1 );
      if ( name.startsWith( "[" ) ) {
        name = name.substring( 1, name.length() - 1 );
      }
      int p = m.group( 3 ) == null ? port : Integer.parseInt( m.group( 3 ) );
      if ( p < 1 || p > 65535 ) {
        throw new ConnectorException( Reason.CONFIG, "The port of " + h + " must be from 1 to 65535" );
      }
      if ( srv && m.group( 3 ) != null ) {
        throw new ConnectorException( Reason.CONFIG, "With a DNS seed list, give the cluster's name without a port" );
      }
      out.add( new ServerAddress( name, p ) );
    }
    if ( srv && out.size() != 1 ) {
      throw new ConnectorException( Reason.CONFIG, "With a DNS seed list, give one name: the cluster's" );
    }
    if ( out.size() > 50 ) {
      throw new ConnectorException( Reason.CONFIG, "At most 50 hosts" );
    }
    return out;
  }

  static String database( String name ) {
    if ( name == null || !DATABASE.matcher( name ).matches() ) {
      throw new ConnectorException( Reason.CONFIG, "The database name " + name + " isn't one MongoDB accepts" );
    }
    return name;
  }

  static MongoCredential credential( ConnectionSettings settings, SecretResolver secrets ) {
    Optional<String> user = settings.get( "user" ).map( String::trim );
    String password = secrets.secret( "password" );
    if ( user.isEmpty() ) {
      if ( password != null && !password.isEmpty() ) {
        throw new ConnectorException( Reason.CONFIG, "A password needs a user" );
      }
      return null;
    }
    if ( password == null || password.isEmpty() ) {
      throw new ConnectorException( Reason.AUTH, "Give the password of " + user.get() );
    }
    String source = database( settings.get( "authSource" ).map( String::trim ).orElse( "admin" ) );
    // SCRAM-SHA-256 or SCRAM-SHA-1, whichever the server offers for the user
    return MongoCredential.createCredential( user.get(), source, password.toCharArray() );
  }

  /**
   * Fails fast with UNREACHABLE when no host takes a TCP connection: the driver itself would keep retrying until its
   * server selection timeout and then report a timeout.
   */
  static void reachable( List<ServerAddress> hosts, Duration timeout ) {
    int ms = (int) Math.max( 1000, Math.min( timeout.toMillis(), 30_000 ) );
    ConnectorException last = null;
    for ( ServerAddress a : hosts ) {
      try ( Socket s = new Socket() ) {
        s.connect( new InetSocketAddress( a.getHost(), a.getPort() ), ms );
        return;
      } catch ( UnknownHostException e ) {
        last = new ConnectorException( Reason.UNREACHABLE, "The host " + a.getHost() + " isn't known" );
      } catch ( ConnectException e ) {
        last = new ConnectorException( Reason.UNREACHABLE, "Nothing answers on " + a );
      } catch ( SocketTimeoutException e ) {
        last = new ConnectorException( Reason.TIMEOUT, a + " didn't answer within " + ms / 1000 + " seconds" );
      } catch ( IOException e ) {
        last = new ConnectorException( Reason.UNREACHABLE, a + " can't be reached" );
      }
    }
    throw last;
  }
}
