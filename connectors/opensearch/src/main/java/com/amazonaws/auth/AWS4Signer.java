package com.amazonaws.auth;

/** A stand-in for the AWS SDK's SigV4 signer (see {@link AWSCredentialsProvider}); it can't be made. */
public class AWS4Signer implements Signer {

  public AWS4Signer() {
    throw new UnsupportedOperationException( "AWS sign-in isn't available in Helix's OpenSearch connector" );
  }
}
