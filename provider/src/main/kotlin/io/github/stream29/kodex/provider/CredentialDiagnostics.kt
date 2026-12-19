package io.github.stream29.kodex.provider

import io.github.stream29.kodex.backend.http.CredentialDiagnostic
import io.github.stream29.kodex.backend.http.providerDenial
import io.github.stream29.kodex.openai.OpenAiLoginError

internal fun OpenAiLoginError.diagnostic(operation: String): CredentialDiagnostic =
    providerDenial(operation, statusCode, message)
