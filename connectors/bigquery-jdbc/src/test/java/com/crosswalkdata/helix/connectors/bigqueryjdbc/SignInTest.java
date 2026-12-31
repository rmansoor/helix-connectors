package com.crosswalkdata.helix.connectors.bigqueryjdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.io.IOException;
import java.net.ConnectException;
import java.sql.SQLException;
import java.util.Set;
import org.junit.jupiter.api.Test;

class SignInTest {

  /** An HTTP library's exception with a status code, as Databricks' and Google's drivers have. */
  static final class HttpStatusException extends IOException {
    private final int status;

    HttpStatusException( String message, int status ) {
      super( message );
      this.status = status;
    }

    public int getStatusCode() {
      return status;
    }
  }

  enum Code { OK, UNAUTHENTICATED, PERMISSION_DENIED, UNAVAILABLE }

  /** A gRPC-style exception with a status code enum, as Spanner's driver has. */
  static final class GrpcException extends RuntimeException {
    private final Code code;

    GrpcException( Code code ) {
      super( "rpc failed" );
      this.code = code;
    }

    public Code getCode() {
      return code;
    }
  }

  private static SQLException refused( SQLException e ) {
    return SignIn.refused( e, "refused", Set.of( 390100 ) );
  }

  @Test
  void aForbiddenTokenInsideAConnectionErrorIsASignInFailure() {
    // the Databricks 3.5 chain from CWBA-1041: CONNECTION_ERROR, caused by an 08000 with HTTP 403 Invalid access token
    SQLException inner = new SQLException( "HTTP 403 Forbidden: Invalid access token", "08000" );
    SQLException outer = new SQLException( "Communication link failure. Failed to connect to server.",
      "CONNECTION_ERROR", inner );
    SQLException out = refused( outer );
    assertEquals( "28000", out.getSQLState() );
    assertEquals( "refused", out.getMessage() );
    assertSame( outer, out.getCause() );
  }

  @Test
  void statusCodesAndGrpcCodesAreFoundInTheChain() {
    assertEquals( "28000", refused( new SQLException( "failed", "08000", new HttpStatusException( "no", 401 ) ) )
      .getSQLState() );
    assertEquals( "28000", refused( new SQLException( "failed", "08001", new RuntimeException( "wrapped",
      new GrpcException( Code.PERMISSION_DENIED ) ) ) ).getSQLState() );
    assertEquals( "28000", refused( new SQLException( "failed", "08001", new GrpcException( Code.UNAUTHENTICATED ) ) )
      .getSQLState() );
    SQLException chained = new SQLException( "first", "08001" );
    chained.setNextException( new SQLException( "HTTP/1.1 401 Unauthorized", "08001" ) );
    assertEquals( "28000", refused( chained ).getSQLState() );
    assertEquals( "28000", refused( new SQLException( "Incorrect username or password was specified.", "08001",
      390100 ) ).getSQLState() );
  }

  @Test
  void networkFailuresAndOtherErrorsStayAsTheyAre() {
    for ( SQLException e : new SQLException[] {
      new SQLException( "Connection refused", "08001", new ConnectException( "Connection refused" ) ),
      new SQLException( "failed", "08000", new HttpStatusException( "not found", 404 ) ),
      new SQLException( "failed", "08000", new HttpStatusException( "server error", 503 ) ),
      new SQLException( "failed", "08001", new GrpcException( Code.UNAVAILABLE ) ),
      new SQLException( "listening on port 4030 and 4013", "08001" ),
      new SQLException( "Table 403 not found", "42S02" ),
      new SQLException( "query failed", "HY000", 390101 ) } ) {
      assertSame( e, refused( e ), e.getMessage() );
    }
  }

  @Test
  void anAlreadyRefusedSignInIsLeftAlone() {
    SQLException e = new SQLException( "bad password", "28000" );
    assertSame( e, refused( e ) );
  }

  @Test
  void aCycleInTheChainEnds() {
    SQLException a = new SQLException( "a", "08001" );
    SQLException b = new SQLException( "b", "08001", a );
    a.initCause( b );
    assertSame( b, refused( b ) );
  }
}
