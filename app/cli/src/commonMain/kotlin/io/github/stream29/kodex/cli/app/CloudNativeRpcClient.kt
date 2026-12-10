package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.backend.BackendBusinessProtocol
import io.github.stream29.kodex.env.protocol.BackendPreflightProtocolMismatch
import io.github.stream29.kodex.env.protocol.HttpUpgradeRejection
import io.github.stream29.kodex.env.protocol.classifyHttpUpgradeStatus
import io.github.stream29.kodex.env.protocol.parseNormalizedBackendEndpoint
import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import io.github.stream29.kodex.rpc.client.http.withBearerBusinessHttpClient
import io.github.stream29.kodex.utils.ktorclientext.createPlatformHttpClient
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineFileSystem
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path

internal data class CloudBackendConfig(
    val backendUrl: String,
    val token: String,
) {
    override fun toString(): String = "CloudBackendConfig(backendUrl=$backendUrl, token=<redacted>)"
}

internal class MissingCloudBackendConfigurationException(message: String) : IllegalStateException(message)
internal class CloudBackendAuthenticationRequiredException(message: String) : IllegalStateException(message)

internal suspend fun resolveCloudBackendConfig(
    target: CliBackendTarget?,
    env: (String) -> String? = ::environmentVariable,
    defaultHome: () -> Path = { KodexHome },
    fileSystem: CoroutineFileSystem = SystemCoroutineFileSystem,
): CloudBackendConfig {
    val explicitUrl = target?.backendUrl?.trim()?.takeIf { it.isNotEmpty() }
    val envUrl = env(KodexBackendUrlEnvironmentVariable)?.trim()?.takeIf { it.isNotEmpty() }
    val explicitToken = target?.token?.trim()?.takeIf { it.isNotEmpty() }
    val envToken = env(KodexBackendTokenEnvironmentVariable)?.trim()?.takeIf { it.isNotEmpty() }

    val envEndpoint = envUrl?.let { runCatching { parseNormalizedBackendEndpoint(it) }.getOrNull() }
    val selectedUrl = explicitUrl ?: envUrl
    val selectedEndpoint = selectedUrl?.let { parseNormalizedBackendEndpoint(parseCloudBackendUrl(it)) }
    val envCredentialMatches = envToken != null && envEndpoint != null && envEndpoint == selectedEndpoint
    val savedConfig = if (selectedEndpoint == null || (explicitToken == null && !envCredentialMatches)) {
        val configPath = resolveClientConfigPath(explicitPath = null, env = env, defaultHome = defaultHome)
        if (fileSystem.exists(configPath)) {
            ClientConfigStore.load(configPath, fileSystem)
        } else {
            null
        }
    } else {
        null
    }

    val resolvedEndpoint = selectedEndpoint
        ?: savedConfig?.backendUrl?.let { parseNormalizedBackendEndpoint(it) }
        ?: throw MissingCloudBackendConfigurationException(
            "Missing cloud backend URL: run 'kodex config login --backend-url <url>', " +
                "pass --backend-url <url>, or set $KodexBackendUrlEnvironmentVariable.",
        )
    val url = resolvedEndpoint.httpBaseUrl
    val savedEndpoint = savedConfig?.backendUrl?.let { parseNormalizedBackendEndpoint(it) }
    // With no env URL, the saved URL is the only configured scope for an implicit env token.
    val matchedEnvToken = envToken.takeIf { (if (envUrl != null) envEndpoint else savedEndpoint) == resolvedEndpoint }
    val matchedSavedToken = savedConfig?.token.takeIf { savedEndpoint == resolvedEndpoint }

    val rawToken = explicitToken
        ?: matchedEnvToken
        ?: matchedSavedToken
        ?: throw MissingCloudBackendConfigurationException(
            "Missing cloud backend token for $url: run 'kodex config login --backend-url <url>', " +
                "pass --token <token>, or set $KodexBackendTokenEnvironmentVariable.",
        )
    val token = validateBackendTokenValue(rawToken)
    return CloudBackendConfig(backendUrl = url, token = token)
}

internal fun normalizeCloudBackendUrl(value: String): String {
    val trimmed = value.trim()
    require(trimmed.startsWith("https://", ignoreCase = true) || trimmed.startsWith("http://", ignoreCase = true)) {
        "Cloud backend URL must use https:// or http:// (e.g. https://kodex.example.com)."
    }
    return parseNormalizedBackendEndpoint(trimmed).httpBaseUrl
}

internal fun cloudBackendDisplayLabel(backendUrl: String): String =
    parseNormalizedBackendEndpoint(backendUrl).authority

private class CloudTerminalRejection(message: String) : IllegalStateException(message)

internal fun terminalRejectionMessageForStatus(statusCode: Int): String? =
    when (classifyHttpUpgradeStatus(statusCode)) {
        HttpUpgradeRejection.Unauthorized -> "Cloud backend rejected authentication (HTTP 401). Check your device token."
        HttpUpgradeRejection.Forbidden -> "Cloud backend refused access (HTTP 403)."
        HttpUpgradeRejection.UpgradeRequired -> "Cloud backend protocol mismatch (HTTP 426). Expected protocol $BackendBusinessProtocol."
        null -> null
    }

/** HTTP foundation entry for the coordinated cutover; no legacy WS preflight or reconnect owner. */
internal suspend fun <R> withCloudNativeBusinessClient(
    backendUrl: String,
    token: String,
    multiplexSubscriptions: Boolean = false,
    block: suspend CoroutineScope.(BusinessHttpClient) -> R,
): R = withBearerBusinessHttpClient(
    normalizeCloudBackendUrl(backendUrl),
    validateBackendTokenValue(token),
    ::createPlatformHttpClient,
    multiplexSubscriptions = multiplexSubscriptions,
    block = block,
)

/**
 * Verifies authentication and the business protocol via `GET <backendUrl>/api/v1/auth/session`.
 */
internal suspend fun preflightCloudBackendSession(
    backendUrl: String,
    token: String,
) {
    val endpoint = parseNormalizedBackendEndpoint(normalizeCloudBackendUrl(backendUrl))
    val validatedToken = validateBackendTokenValue(token)
    val http = HttpClient {
        followRedirects = false
        install(HttpTimeout) {
            connectTimeoutMillis = 10_000
            requestTimeoutMillis = 15_000
        }
    }
    try {
        val response = withContext(Dispatchers.Default) {
            try {
                http.get("${endpoint.httpBaseUrl}/api/v1/auth/session") {
                    header(HttpHeaders.Authorization, "Bearer $validatedToken")
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                throw IllegalStateException("Could not reach cloud backend at ${endpoint.httpBaseUrl}.", failure)
            }
        }
        checkCloudBackendSessionResponse(response.status.value) { response.bodyAsText() }
    } finally {
        withContext(NonCancellable) {
            http.close()
            http.coroutineContext[Job]?.join()
            val engineJob = http.engine.coroutineContext[Job]
            if (engineJob != null && (engineJob.isCancelled || engineJob.isCompleted)) {
                engineJob.join()
            }
        }
    }
}

internal suspend fun checkCloudBackendSessionResponse(statusCode: Int, readBody: suspend () -> String) {
    if (statusCode == 401) {
        throw CloudBackendAuthenticationRequiredException("Cloud backend rejected authentication (HTTP 401). Check your device token.")
    }
    if (statusCode == 426) throw BackendPreflightProtocolMismatch(checkNotNull(terminalRejectionMessageForStatus(statusCode)))
    terminalRejectionMessageForStatus(statusCode)?.let { throw CloudTerminalRejection(it) }
    check(statusCode in 200..299) { "Cloud backend session preflight failed (HTTP $statusCode)." }
    val body = readBody()
    val root = (runCatching { Json.parseToJsonElement(body) }.getOrNull() as? JsonObject)
        ?: error("Cloud backend returned an invalid session payload.")
    val authenticated = (root["authenticated"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
        ?: error("Cloud backend returned an invalid session payload.")
    if (!authenticated) {
        throw CloudBackendAuthenticationRequiredException("Cloud backend rejected authentication. Check your device token.")
    }
    val protocol = (root["business_protocol"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
    if (protocol != BackendBusinessProtocol) {
        throw BackendPreflightProtocolMismatch(
            "Cloud backend business protocol is missing or incompatible with this client ($BackendBusinessProtocol).",
        )
    }
}
