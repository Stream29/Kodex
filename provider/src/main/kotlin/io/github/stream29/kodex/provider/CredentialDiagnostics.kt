package io.github.stream29.kodex.provider

import io.github.stream29.kodex.backend.http.CredentialDiagnostic
import io.github.stream29.kodex.backend.http.providerDenial
import io.github.stream29.kodex.openai.OpenAiLoginError
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.channels.UnresolvedAddressException
import javax.net.ssl.SSLHandshakeException
import kotlinx.serialization.SerializationException

public const val OAuthRefreshLeaseExpiredDiagnostic: String =
    "OAuth token refresh outcome unknown: previous refresh attempt did not finish before lease expiry; re-authenticate to recover."

internal const val OAuthRefreshMissingAccessTokenDiagnostic: String =
    "OAuth token refresh outcome unknown: response omitted access_token; re-authenticate to recover."

internal fun OpenAiLoginError.diagnostic(operation: String): CredentialDiagnostic =
    providerDenial(operation, statusCode, errorCode, message)

internal fun oauthRefreshHttpFailureDiagnostic(error: OpenAiLoginError): String {
    val base = requireNotNull(error.diagnostic("OAuth token refresh rejected").message)
    val code = error.errorCode
        ?.trim()
        ?.lowercase()
        ?.takeIf(ValidOAuthErrorCodeRegex::matches)
        ?: return base
    val marker = "; $code"
    val alreadyPresent = base.endsWith(marker) ||
        base.contains("$marker;") ||
        base.contains("$marker (")
    return if (alreadyPresent) base else "$base$marker"
}

internal fun oauthRefreshTransportRetryableDiagnostic(failure: Throwable): String {
    val chain = failure.boundedCauseChain()
    val detail = when {
        chain.any { it is UnknownHostException || it is UnresolvedAddressException } ->
            "DNS lookup failed."
        chain.any { it is ConnectException } ->
            "connection refused or unreachable."
        chain.any { it is NoRouteToHostException } ->
            "no route to host."
        chain.any { it is SSLHandshakeException } ->
            "TLS handshake failed."
        chain.any {
            it is SocketTimeoutException ||
                it.javaClass.name == "io.ktor.client.network.sockets.ConnectTimeoutException" ||
                it.javaClass.name == "io.ktor.client.plugins.HttpRequestTimeoutException"
        } ->
            "connection timed out."
        else ->
            "transport unavailable."
    }
    return "OAuth token refresh failed before sending request: $detail"
}

internal fun oauthRefreshOutcomeUnknownDiagnostic(failure: Throwable): String {
    val chain = failure.boundedCauseChain()
    val detail = when {
        chain.any { it is SerializationException } ->
            "response could not be decoded; re-authenticate to recover."
        chain.any {
            it is SocketTimeoutException ||
                it.javaClass.name == "io.ktor.client.plugins.HttpRequestTimeoutException"
        } ->
            "request timed out after sending refresh token; re-authenticate to recover."
        else ->
            "transport failed after sending refresh token; re-authenticate to recover."
    }
    return "OAuth token refresh outcome unknown: $detail"
}
