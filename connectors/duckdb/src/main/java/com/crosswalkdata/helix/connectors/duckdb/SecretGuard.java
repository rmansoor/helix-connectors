package com.crosswalkdata.helix.connectors.duckdb;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Refuses SQL that makes, changes or drops a DuckDB secret (CWBA-790, the reviewer's decision of 2026-12-26): S3
 * credentials come from the connection's settings only, never from SQL, and DuckDB 2.0.1 has no setting that turns
 * secrets off. The SQL is read as DuckDB reads it: strings ({@code '…'} with {@code ''}, {@code E'…'} with
 * backslashes), quoted names ({@code "…"}), dollar quotes ({@code $tag$…$tag$}), line comments and nested block
 * comments are skipped. Any statement that has {@code CREATE}, {@code ALTER} or {@code DROP}, then optionally
 * {@code OR REPLACE} and {@code PERSISTENT}, {@code TEMP} or {@code TEMPORARY}, then {@code SECRET}, anywhere (so
 * {@code PREPARE p AS CREATE SECRET …} too), is refused. SQL that ends inside a string or comment is refused as well.
 */
final class SecretGuard {

  private static final Set<String> VERBS = Set.of( "CREATE", "ALTER", "DROP" );
  private static final Set<String> BETWEEN = Set.of( "OR", "REPLACE", "PERSISTENT", "TEMP", "TEMPORARY", "IF", "EXISTS",
    "NOT" );

  private SecretGuard() {
  }

  static void check( String sql ) throws SQLException {
    check( sql, false );
  }

  /**
   * As {@link #check(String)}; with {@code noAttach} (a connection with the iceberg extension), every ATTACH is refused
   * too. iceberg's catalogs (REST, Glue, S3 Tables) are attached with ATTACH and reach AWS through iceberg's own AWS
   * SDK, outside DuckDB's allowed places; Iceberg tables are read with iceberg_scan on the connection's S3 prefixes.
   */
  static void check( String sql, boolean noAttach ) throws SQLException {
    if ( sql == null ) {
      return;
    }
    List<String> words = words( sql );
    if ( noAttach && words.contains( "ATTACH" ) ) {
      throw new SQLException( "DuckDB: with the iceberg extension, ATTACH is refused (catalogs would reach outside the "
        + "connection's S3 prefixes); read Iceberg tables with iceberg_scan('s3://…')", "42501" );
    }
    for ( int i = 0; i < words.size(); i++ ) {
      if ( !VERBS.contains( words.get( i ) ) ) {
        continue;
      }
      int j = i + 1;
      while ( j < words.size() && BETWEEN.contains( words.get( j ) ) ) {
        j++;
      }
      if ( j < words.size() && words.get( j ).equals( "SECRET" ) ) {
        throw new SQLException( "DuckDB: secrets can't be made, changed or dropped with SQL; the connection's S3 "
          + "settings give its credentials", "42501" );
      }
    }
  }

  /** The unquoted words of {@code sql}, upper-cased, with {@code ;} as a word; comments, strings and names skipped. */
  static List<String> words( String sql ) throws SQLException {
    List<String> out = new ArrayList<>();
    int n = sql.length();
    int i = 0;
    while ( i < n ) {
      char c = sql.charAt( i );
      if ( c == '-' && i + 1 < n && sql.charAt( i + 1 ) == '-' ) {
        while ( i < n && sql.charAt( i ) != '\n' ) {
          i++;
        }
      } else if ( c == '/' && i + 1 < n && sql.charAt( i + 1 ) == '*' ) {
        int depth = 1;
        i += 2;
        while ( depth > 0 ) {
          if ( i + 1 >= n ) {
            throw open();
          }
          if ( sql.charAt( i ) == '/' && sql.charAt( i + 1 ) == '*' ) {
            depth++;
            i += 2;
          } else if ( sql.charAt( i ) == '*' && sql.charAt( i + 1 ) == '/' ) {
            depth--;
            i += 2;
          } else {
            i++;
          }
        }
      } else if ( ( c == 'e' || c == 'E' ) && i + 1 < n && sql.charAt( i + 1 ) == '\''
        && ( i == 0 || !Character.isLetterOrDigit( sql.charAt( i - 1 ) ) && sql.charAt( i - 1 ) != '_' ) ) {
        i += 2;
        while ( true ) {
          if ( i >= n ) {
            throw open();
          }
          char d = sql.charAt( i );
          if ( d == '\\' ) {
            i += 2;
          } else if ( d == '\'' ) {
            if ( i + 1 < n && sql.charAt( i + 1 ) == '\'' ) {
              i += 2;
            } else {
              i++;
              break;
            }
          } else {
            i++;
          }
        }
      } else if ( c == '\'' || c == '"' ) {
        i++;
        while ( true ) {
          if ( i >= n ) {
            throw open();
          }
          if ( sql.charAt( i ) == c ) {
            if ( i + 1 < n && sql.charAt( i + 1 ) == c ) {
              i += 2;
            } else {
              i++;
              break;
            }
          } else {
            i++;
          }
        }
      } else if ( c == '$' && dollarTag( sql, i ) != null ) {
        String tag = dollarTag( sql, i );
        int end = sql.indexOf( tag, i + tag.length() );
        if ( end < 0 ) {
          throw open();
        }
        i = end + tag.length();
      } else if ( Character.isLetter( c ) || c == '_' ) {
        int s = i;
        while ( i < n && ( Character.isLetterOrDigit( sql.charAt( i ) ) || sql.charAt( i ) == '_'
          || sql.charAt( i ) == '$' ) ) {
          i++;
        }
        out.add( sql.substring( s, i ).toUpperCase( Locale.ROOT ) );
      } else {
        if ( c == ';' ) {
          out.add( ";" );
        }
        i++;
      }
    }
    return out;
  }

  /** {@code $tag$} starting at {@code i}, or null when it isn't a dollar quote. */
  private static String dollarTag( String sql, int i ) {
    int j = i + 1;
    while ( j < sql.length() && ( Character.isLetterOrDigit( sql.charAt( j ) ) || sql.charAt( j ) == '_' ) ) {
      j++;
    }
    if ( j < sql.length() && sql.charAt( j ) == '$' && ( j == i + 1 || !Character.isDigit( sql.charAt( i + 1 ) ) ) ) {
      return sql.substring( i, j + 1 );
    }
    return null;
  }

  private static SQLException open() {
    return new SQLException( "DuckDB: the SQL ends inside a string, a quoted name or a comment", "42601" );
  }
}
