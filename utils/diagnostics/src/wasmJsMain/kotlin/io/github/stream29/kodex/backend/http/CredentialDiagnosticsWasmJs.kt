package io.github.stream29.kodex.backend.http

public actual fun credentialFailure(operation: String, failure: Throwable): CredentialDiagnostic =
    nonJvmCredentialFailure(operation, failure)

public actual fun providerDenial(operation: String, status: Int?, vararg descriptions: String?): CredentialDiagnostic =
    buildProviderDenial(
        operation = operation,
        statusLabel = status?.let { "HTTP $it" },
        descriptions = descriptions,
    )
