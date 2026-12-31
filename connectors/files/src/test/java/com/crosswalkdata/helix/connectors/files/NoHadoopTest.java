package com.crosswalkdata.helix.connectors.files;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * CWBA-652, the reviewer's rule: the connector reads and writes Parquet and Avro with NO Hadoop class at all. The
 * probe runs in a class loader made from the test class path without any Hadoop jar, which also refuses (and records)
 * every request for a class in org.apache.hadoop. hadoop-client-api is only on the compile class path.
 */
class NoHadoopTest {

  @TempDir
  Path dir;

  @Test
  void noHadoopClassIsTouched() throws Exception {
    List<URL> urls = new ArrayList<>();
    for ( String p : System.getProperty( "java.class.path" ).split( File.pathSeparator ) ) {
      // every jar of the org.apache.hadoop group (hadoop-client-api), not parquet-hadoop, which is parquet's
      if ( !p.replace( File.separatorChar, '/' ).contains( "/org/apache/hadoop/" ) ) {
        urls.add( Path.of( p ).toUri().toURL() );
      }
    }
    List<String> asked = Collections.synchronizedList( new ArrayList<>() );
    try ( URLClassLoader loader = new URLClassLoader( urls.toArray( URL[]::new ), ClassLoader.getPlatformClassLoader() ) {
      @Override
      protected Class<?> loadClass( String name, boolean resolve ) throws ClassNotFoundException {
        if ( name.startsWith( "org.apache.hadoop." ) ) {
          asked.add( name );
          throw new ClassNotFoundException( name );
        }
        return super.loadClass( name, resolve );
      }
    } ) {
      Class<?> probe = loader.loadClass( NoHadoopProbe.class.getName() );
      Object rows = probe.getMethod( "run", Path.class ).invoke( null, dir );
      assertEquals( 2L * 4, rows, "rows read back, parquet and avro, two codecs each" );
    }
    assertTrue( asked.isEmpty(), "Hadoop classes were asked for: " + asked );
  }
}
