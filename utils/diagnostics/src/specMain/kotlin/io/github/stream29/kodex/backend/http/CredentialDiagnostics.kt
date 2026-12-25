package io.github.stream29.kodex.backend.http

/** A projection, never a wrapper around a credential-bearing throwable. */
public class CredentialDiagnostic internal constructor(message: String) : IllegalStateException(message)

/** [operation] is a local operation name, never a URL, response, query, or exception message. */
public expect fun credentialFailure(operation: String, failure: Throwable): CredentialDiagnostic

public expect fun providerDenial(operation: String, status: Int?, vararg descriptions: String?): CredentialDiagnostic

/** Secondary guard for diagnostic text; credential-bearing producers must not attach raw payloads. */
public expect fun String.protectDiagnosticCredentials(): String
