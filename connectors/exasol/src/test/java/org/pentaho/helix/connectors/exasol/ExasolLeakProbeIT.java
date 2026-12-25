package org.pentaho.helix.connectors.exasol;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.net.URL;
import java.net.URLClassLoader;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import org.junit.jupiter.api.Test;

/**
 * TEMPORARY (CWBA-647): finds what keeps Exasol's driver in memory after a session. Prints what it finds; removed once
 * the cause is known.
 */
class ExasolLeakProbeIT {

  @Test
  void probe() throws Exception {
    String host = System.getenv( "KIT_DB_HOST" );
    if ( host == null ) {
      return;
    }
    URL jar = ExasolConformanceIT.downloaded().get( 0 ).toUri().toURL();
    URLClassLoader l = new URLClassLoader( new URL[] { jar }, ClassLoader.getPlatformClassLoader() );
    WeakReference<ClassLoader> ref = new WeakReference<>( l );
    for ( String step : new String[] { "connect", "query", "metadata", "prepared" } ) {
      run( l, host, step );
      deregister( l );
      System.out.println( "PROBE after " + step + ": " + suspects( l ) );
    }
    l.close();
    l = null;
    for ( int i = 0; i < 50 && ref.get() != null; i++ ) {
      System.gc();
      Thread.sleep( 100 );
    }
    System.out.println( "PROBE loader collected: " + ( ref.get() == null ) );
    if ( ref.get() != null ) {
      System.out.println( "PROBE still held; suspects: " + suspects( ref.get() ) );
    }
  }

  private static void run( ClassLoader l, String host, String step ) throws Exception {
    Driver d = (Driver) Class.forName( "com.exasol.jdbc.EXADriver", true, l ).getConstructor().newInstance();
    Properties p = new Properties();
    p.setProperty( "user", System.getenv( "KIT_DB_USER" ) );
    p.setProperty( "password", System.getenv( "KIT_DB_PASSWORD" ) );
    p.setProperty( "validateservercertificate", "0" );
    try ( Connection c = d.connect( "jdbc:exa:" + host + ":" + System.getenv( "KIT_DB_PORT" ), p ) ) {
      switch ( step ) {
        case "query" -> {
          try ( Statement s = c.createStatement(); ResultSet rs = s.executeQuery( "SELECT 1" ) ) {
            rs.next();
          }
        }
        case "metadata" -> {
          try ( ResultSet rs = c.getMetaData().getColumns( null, "KIT", "%", "%" ) ) {
            while ( rs.next() ) {
              rs.getInt( "DATA_TYPE" );
            }
          }
        }
        case "prepared" -> {
          try ( var ps = c.prepareStatement( "SELECT ? FROM DUAL" ) ) {
            ps.setLong( 1, 1 );
            ps.executeQuery().close();
          }
        }
        default -> {
          // connect only
        }
      }
    }
  }

  private static void deregister( ClassLoader l ) throws Exception {
    Field f = DriverManager.class.getDeclaredField( "registeredDrivers" );
    f.setAccessible( true );
    List<?> infos = (List<?>) f.get( null );
    for ( Object info : new ArrayList<>( infos ) ) {
      Field df = info.getClass().getDeclaredField( "driver" );
      df.setAccessible( true );
      if ( df.get( info ).getClass().getClassLoader() == l ) {
        infos.remove( info );
      }
    }
  }

  private static boolean from( Object o, ClassLoader l ) {
    if ( o == null ) {
      return false;
    }
    Class<?> c = o instanceof Class<?> k ? k : o.getClass();
    return c.getClassLoader() == l || o == l;
  }

  private static List<String> suspects( ClassLoader l ) {
    List<String> out = new ArrayList<>();
    try {
      for ( java.security.Provider p : java.security.Security.getProviders() ) {
        if ( from( p, l ) ) {
          out.add( "security provider " + p.getName() );
        }
      }
      for ( Thread t : Thread.getAllStackTraces().keySet() ) {
        if ( t.getContextClassLoader() == l ) {
          out.add( "thread context " + t.getName() );
        }
        if ( from( t, l ) ) {
          out.add( "thread class " + t.getName() );
        }
        for ( String fn : new String[] { "threadLocals", "inheritableThreadLocals" } ) {
          Field f = Thread.class.getDeclaredField( fn );
          f.setAccessible( true );
          Object map = f.get( t );
          if ( map == null ) {
            continue;
          }
          Field tf = map.getClass().getDeclaredField( "table" );
          tf.setAccessible( true );
          for ( Object e : (Object[]) tf.get( map ) ) {
            if ( e == null ) {
              continue;
            }
            Field vf = e.getClass().getDeclaredField( "value" );
            vf.setAccessible( true );
            Object v = vf.get( e );
            Object k = ( (java.lang.ref.Reference<?>) e ).get();
            if ( from( v, l ) || from( k, l ) || v instanceof java.lang.ref.Reference<?> r && from( r.get(), l ) ) {
              out.add( fn + " of " + t.getName() + ": " + ( v == null ? "null" : v.getClass().getName() )
                + " key " + ( k == null ? "null" : k.getClass().getName() ) );
            }
          }
        }
      }
      java.util.logging.LogManager lm = java.util.logging.LogManager.getLogManager();
      for ( var names = lm.getLoggerNames(); names.hasMoreElements(); ) {
        String n = names.nextElement();
        java.util.logging.Logger lg = lm.getLogger( n );
        if ( lg != null ) {
          for ( var h : lg.getHandlers() ) {
            if ( from( h, l ) ) {
              out.add( "log handler on " + n );
            }
          }
          if ( from( lg, l ) ) {
            out.add( "logger " + n );
          }
        }
      }
      for ( String cn : new String[] { "javax.crypto.JceSecurity" } ) {
        Class<?> c = Class.forName( cn );
        for ( Field f : c.getDeclaredFields() ) {
          if ( java.lang.reflect.Modifier.isStatic( f.getModifiers() ) && java.util.Map.class.isAssignableFrom(
            f.getType() ) ) {
            f.setAccessible( true );
            java.util.Map<?, ?> m = (java.util.Map<?, ?>) f.get( null );
            if ( m != null ) {
              for ( var en : m.entrySet() ) {
                Object k = en.getKey();
                try {
                  Field inner = k.getClass().getDeclaredField( "obj" );
                  inner.setAccessible( true );
                  k = inner.get( k );
                } catch ( NoSuchFieldException ignored ) {
                  // not a wrapper
                }
                if ( k instanceof java.lang.ref.Reference<?> r ) {
                  k = r.get();
                }
                if ( from( k, l ) || from( en.getValue(), l ) ) {
                  out.add( cn + "." + f.getName() + " holds " + k );
                }
              }
            }
          }
        }
      }
      out.add( "system props: " + System.getProperties().keySet().stream().filter( k -> String.valueOf( k )
        .toLowerCase().contains( "exa" ) ).toList() );
      out.add( "default locale " + java.util.Locale.getDefault() );
    } catch ( Exception e ) {
      out.add( "probe error " + e );
    }
    return out;
  }
}
