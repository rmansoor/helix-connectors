package com.amazonaws.auth;

/**
 * A stand-in for the AWS SDK's default credentials chain (see {@link AWSCredentialsProvider}). The real one would read
 * the Helix server's own AWS identity; this one can't be made.
 */
public class DefaultAWSCredentialsProviderChain implements AWSCredentialsProvider {

  public DefaultAWSCredentialsProviderChain() {
    throw new UnsupportedOperationException( "AWS sign-in isn't available in Helix's OpenSearch connector" );
  }
}
