package com.amazonaws.auth;

/**
 * A stand-in for the AWS SDK type that OpenSearch's JDBC driver names in its settings classes (Helix, CWBA-650). The AWS
 * SDK isn't in the package: the driver loads these names while reading any connection's settings, but only AWS SigV4
 * sign-in uses them, and the connector refuses that. Nothing here signs or reads credentials.
 */
public interface AWSCredentialsProvider {
}
