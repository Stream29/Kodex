package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.backend.http.BusinessProtocolHeader
import io.github.stream29.kodex.clientagent.ClientAgentConfigStore
import io.github.stream29.kodex.env.protocol.AllowInsecureLoopbackEnvironmentVariable
import io.github.stream29.kodex.env.protocol.BackendPreflightProtocolMismatch
import io.github.stream29.kodex.env.protocol.parseNormalizedBackendEndpoint
import io.github.stream29.kodex.env.protocol.validateBackendEndpoint
import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import io.github.stream29.kodex.rpc.client.http.withBearerBusinessHttpClient
import io.github.stream29.kodex.rpc.models.AuthSession
import io.github.stream29.kodex.utils.ktorclientext.createPlatformHttpClient
import io.github.stream29.kodex.utils.ktorclientext.useOwned
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineFileSystem
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonDecodingException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

internal data class CloudBackendConfig(
    val backendUrl: String,
    val token: String,
    val credentialSource: CloudCredentialSource = CloudCredentialSource.Unsaved,
) {
    override fun toString(): String = "CloudBackendConfig(backendUrl=$backendUrl, token=<redacted>)"
}

internal sealed interface CloudCredentialSource {
    data class File(val path: Path) : CloudCredentialSource
    data object Environment : CloudCredentialSource
    data object Unsaved : CloudCredentialSource
}

internal class MissingCloudBackendConfigurationException(message: String) : IllegalStateException(message)
internal class CloudBackendAuthenticationRequiredException(
    message: String,
    cause: Exception? = null,
    credential: String? = null,
) : CliCredentialFailure(message, cause, credential)

internal class TemporaryCloudPreflightFailure(message: String, cause: Exception?, credential: String?) :
    CliCredentialFailure(message, cause, credential)

internal fun allowCliLoopback(env: (String) -> String? = ::environmentVariable): Boolean =
    env(AllowInsecureLoopbackEnvironmentVariable) == "1"

internal suspend fun resolveCloudBackendConfig(
    env: (String) -> String? = ::environmentVariable,
    defaultHome: () -> Path = { KodexHome },
    fileSystem: CoroutineFileSystem = SystemCoroutineFileSystem,
): CloudBackendConfig {
    val envUrl = env(KodexBackendUrlEnvironmentVariable)?.trim()?.takeIf(String::isNotEmpty)
    val envToken = env(KodexBackendTokenEnvironmentVariable)?.trim()?.takeIf(String::isNotEmpty)
    val selectedEndpoint = envUrl?.let { parseNormalizedBackendEndpoint(parseCloudBackendUrl(it)) }
    val configPath = resolveClientConfigPath(env = env, defaultHome = defaultHome)
    val savedConfig = if (selectedEndpoint == null || envToken == null) ClientConfigStore.load(configPath, fileSystem) else null
    val resolvedEndpoint = selectedEndpoint
        ?: savedConfig?.backendUrl?.let { parseNormalizedBackendEndpoint(it) }
        ?: throw MissingCloudBackendConfigurationException(
            "Missing cloud backend URL: run 'kodex config login --backend-url <url>', " +
                "or set $KodexBackendUrlEnvironmentVariable.",
        )
    val url = validateBackendEndpoint(resolvedEndpoint.httpBaseUrl, allowCliLoopback(env)).httpBaseUrl
    val savedEndpoint = savedConfig?.backendUrl?.let { parseNormalizedBackendEndpoint(it) }
    // With no env URL, the saved URL is the only configured scope for an implicit env token.
    val matchedEnvToken = envToken.takeIf { (if (envUrl != null) selectedEndpoint else savedEndpoint) == resolvedEndpoint }
    val matchedSavedToken = savedConfig?.token.takeIf { savedEndpoint == resolvedEndpoint }

    val rawToken = matchedEnvToken
        ?: matchedSavedToken
        ?: throw MissingCloudBackendConfigurationException(
            "Missing cloud backend token for $url: run 'kodex config login --backend-url <url>', " +
                "or set $KodexBackendTokenEnvironmentVariable.",
        )
    val token = validateBackendTokenValue(rawToken)
    val source = when {
        matchedEnvToken != null -> CloudCredentialSource.Environment
        else -> CloudCredentialSource.File(ClientAgentConfigStore.resolveAuthPath(configPath, fileSystem))
    }
    return CloudBackendConfig(backendUrl = url, token = token, credentialSource = source)
}

internal fun normalizeCloudBackendUrl(value: String): String {
    val trimmed = value.trim()
    require(trimmed.startsWith("https://", ignoreCase = true) || trimmed.startsWith("http://", ignoreCase = true)) {
        "Cloud backend URL must use https:// or http:// (e.g. https://kodex.example.com)."
    }
    return parseNormalizedBackendEndpoint(trimmed).httpBaseUrl
}

/** HTTP foundation entry for the coordinated cutover; no legacy WS preflight or reconnect owner. */
internal suspend fun <R> withCloudNativeBusinessClient(
    backendUrl: String,
    token: String,
    block: suspend CoroutineScope.(BusinessHttpClient) -> R,
): R = withCliCredentialDiagnostics("Cloud backend session failed at $backendUrl.", token) {
    withBearerBusinessHttpClient(
        normalizeCloudBackendUrl(backendUrl),
        validateBackendTokenValue(token),
        protocolVersion = GeneratedKodexApplicationVersion,
        createClient = ::createPlatformHttpClient,
        allowInsecureLoopback = allowCliLoopback(),
        block = block,
    )
}

/**
 * Opens a short-lived native business HTTP client for one CLI command without pre-wrapping
 * [BusinessCallException] or [CliStdinUsageException] before [CliBusinessDriver] classifies them.
 */
internal suspend fun <R> withCliBusinessHttpClient(
    config: CloudBackendConfig,
    protocolVersion: String = GeneratedKodexApplicationVersion,
    allowInsecureLoopback: Boolean = allowCliLoopback(),
    block: suspend CoroutineScope.(BusinessHttpClient) -> R,
): R = withBearerBusinessHttpClient(
    normalizeCloudBackendUrl(config.backendUrl),
    validateBackendTokenValue(config.token),
    protocolVersion = protocolVersion,
    createClient = ::createPlatformHttpClient,
    allowInsecureLoopback = allowInsecureLoopback,
    block = block,
)

private suspend fun <T> withPreflightHttpClient(block: suspend (HttpClient) -> T): T {
    return createPlatformHttpClient {
        followRedirects = false
        install(HttpTimeout) {
            connectTimeoutMillis = 15_000
            requestTimeoutMillis = 25_000
        }
    }.useOwned { http ->
        withContext(Dispatchers.Default) {
            block(http)
        }
    }
}

/**
 * Verifies authentication and the business protocol via `GET <backendUrl>/api/v1/auth/session`.
 */
internal suspend fun preflightCloudBackendSession(
    backendUrl: String,
    token: String,
): AuthSession {
    val endpoint = validateBackendEndpoint(backendUrl, allowCliLoopback())
    val validatedToken = validateBackendTokenValue(token)
    return withPreflightHttpClient { http ->
        checkCloudBackendSession(
            http,
            endpoint.httpBaseUrl,
            validatedToken,
            GeneratedKodexApplicationVersion,
        )
    }
}

private const val CloudSessionPath = "/api/v1/auth/session"
private const val CloudHealthPath = "/healthz"

/**
 * Verifies backend business protocol compatibility anonymously via `GET <backendUrl>/healthz`
 * before starting interactive sign-in.
 */
internal suspend fun preflightCloudBackendProtocol(
    backendUrl: String,
    allowInsecureLoopback: Boolean = allowCliLoopback(),
) {
    val endpoint = validateBackendEndpoint(backendUrl, allowInsecureLoopback)
    withPreflightHttpClient { http ->
        checkCloudBackendHealth(http, endpoint.httpBaseUrl, GeneratedKodexApplicationVersion)
    }
}

internal suspend fun checkCloudBackendHealth(
    http: HttpClient,
    backendUrl: String,
    protocolVersion: String,
) {
    var receivedHeaders = false
    try {
        http.prepareGet(backendUrl + CloudHealthPath) {
            expectSuccess = false
            headers.remove(BusinessProtocolHeader)
            header(BusinessProtocolHeader, protocolVersion)
        }.execute { response ->
            receivedHeaders = true
            checkCloudBackendHealthResponse(
                statusCode = response.status.value,
                protocolVersion = protocolVersion,
                requestId = response.headers["X-Request-Id"],
            ) {
                response.readCliDiagnosticBody()
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        if (receivedHeaders) throw failure
        throw TemporaryCloudPreflightFailure(
            "Could not reach cloud backend at $backendUrl (GET $backendUrl$CloudHealthPath)",
            failure,
            null,
        )
    }
}

internal suspend fun checkCloudBackendHealthResponse(
    statusCode: Int,
    protocolVersion: String,
    requestId: String? = null,
    readBody: suspend () -> String,
) {
    val correlation = requestId?.let { "; requestId=$it".redactCliDiagnostic() }.orEmpty()
    val summary = "Cloud backend protocol preflight GET $CloudHealthPath (HTTP $statusCode$correlation)"
    fun rejection(detail: String, cause: Exception? = null): IllegalStateException = when (statusCode) {
        426 -> BackendPreflightProtocolMismatch(
            "$summary rejected this client's protocol. Expected protocol $protocolVersion.$detail",
        ).apply {
            if (cause != null) addSuppressed(CliCredentialFailure("Response body read failed.", cause, null))
        }
        502, 503, 504 -> TemporaryCloudPreflightFailure("$summary failed.$detail", cause, null)
        else -> CliCredentialFailure("$summary failed.$detail", cause, null)
    }
    val body = try {
        readBody()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        throw rejection(" Could not read response body.", failure)
    }
    if (statusCode !in 200..299) {
        val detail = "".withCliResponseDetail(body, null)
        throw rejection(detail)
    }
    val root = decodePreflightJsonObject(summary, "health payload", body)
    val observed = root["business_protocol"]
    val protocol = (observed as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf(String::isNotEmpty)
        ?: error("$summary expected a non-blank string 'business_protocol' field in the health payload.")
    if (protocol != protocolVersion) {
        val received = protocol.redactCliDiagnostic()
        throw BackendPreflightProtocolMismatch(
            "$summary observed business protocol '$received'; expected '$protocolVersion'.",
        )
    }
}

internal suspend fun checkCloudBackendSession(http: HttpClient, backendUrl: String, token: String, protocolVersion: String): AuthSession {
    var receivedHeaders = false
    try {
        return http.prepareGet(backendUrl + CloudSessionPath) {
            expectSuccess = false
            header(HttpHeaders.Authorization, "Bearer $token")
            headers.remove(BusinessProtocolHeader)
            header(BusinessProtocolHeader, protocolVersion)
        }.execute { response ->
            receivedHeaders = true
            checkCloudBackendSessionResponse(response.status.value, protocolVersion, token, response.headers["X-Request-Id"]) {
                response.readCliDiagnosticBody()
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        if (receivedHeaders) throw failure
        throw TemporaryCloudPreflightFailure("Could not reach cloud backend at $backendUrl (GET $backendUrl$CloudSessionPath)", failure, token)
    }
}

@OptIn(ExperimentalSerializationApi::class)
private val SessionDiagnosticJson = Json { exceptionsWithDebugInfo = false }

@OptIn(ExperimentalSerializationApi::class)
private fun decodePreflightJsonObject(summary: String, payloadLabel: String, body: String): JsonObject {
    val parsed = try {
        SessionDiagnosticJson.parseToJsonElement(body)
    } catch (failure: JsonDecodingException) {
        // A parser message may quote an unlabelled credential from the payload.
        val location = if (failure.offset >= 0) " at offset ${failure.offset}" else ""
        val reason = when {
            failure.shortMessage.startsWith("Unexpected end") || failure.shortMessage == "EOF" -> "unexpected end of JSON"
            failure.shortMessage.startsWith("Expected") -> "unexpected JSON token"
            failure.shortMessage.startsWith("Failed to parse") -> "invalid JSON literal"
            else -> "invalid JSON syntax"
        }
        throw IllegalStateException(
            "$summary could not decode the $payloadLabel.",
            IllegalArgumentException("JsonDecodingException$location: $reason"),
        )
    }
    return parsed as? JsonObject ?: error("$summary expected a JSON object for the $payloadLabel.")
}

@OptIn(ExperimentalSerializationApi::class)
internal suspend fun checkCloudBackendSessionResponse(
    statusCode: Int,
    protocolVersion: String,
    credential: String? = null,
    requestId: String? = null,
    readBody: suspend () -> String,
): AuthSession {
    val correlation = requestId?.let { "; requestId=$it".redactCliDiagnostic(listOfNotNull(credential)) }.orEmpty()
    val summary = "Cloud backend session preflight GET $CloudSessionPath (HTTP $statusCode$correlation)"
    fun rejection(detail: String, cause: Exception? = null): IllegalStateException = when (statusCode) {
        401 -> CloudBackendAuthenticationRequiredException(
            "$summary rejected authentication. Check your device token.$detail", cause, credential,
        )
        426 -> BackendPreflightProtocolMismatch(
            "$summary rejected this client's protocol. Expected protocol $protocolVersion.$detail",
        ).apply {
            if (cause != null) addSuppressed(CliCredentialFailure("Response body read failed.", cause, credential))
        }
        403 -> CliCredentialFailure("$summary refused access.$detail", cause, credential)
        502, 503, 504 -> TemporaryCloudPreflightFailure("$summary failed.$detail", cause, credential)
        else -> CliCredentialFailure("$summary failed.$detail", cause, credential)
    }
    val body = try {
        readBody()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        throw rejection(" Could not read response body.", failure)
    }
    if (statusCode !in 200..299) {
        val detail = "".withCliResponseDetail(body, credential)
        throw rejection(detail)
    }
    val root = decodePreflightJsonObject(summary, "session payload", body)
    val authenticated = (root["authenticated"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
        ?: error("$summary expected a boolean 'authenticated' field in the session payload.")
    if (!authenticated) {
        val details = JsonObject(root.filterKeys { it in SessionErrorFields })
        val detail = if (details.isEmpty()) "" else "".withCliResponseDetail(details.toString(), credential)
        throw CloudBackendAuthenticationRequiredException(
            "$summary rejected authentication. Check your device token.$detail",
        )
    }
    val observed = root["business_protocol"]
    val protocol = (observed as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
    if (protocol != protocolVersion) {
        val received = when {
            protocol != null -> protocol.redactCliDiagnostic(listOfNotNull(credential))
            observed == null -> "<missing>"
            else -> "<not a string>"
        }
        throw BackendPreflightProtocolMismatch(
            "$summary observed business protocol '$received'; expected '$protocolVersion'.",
        )
    }
    return try {
        SessionDiagnosticJson.decodeFromJsonElement(AuthSession.serializer(), root)
    } catch (_: IllegalArgumentException) {
        error("$summary invalid authenticated session.")
    }
}

private val SessionErrorFields = setOf("error", "message", "detail", "details", "cause", "requestId", "request_id")
