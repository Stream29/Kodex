package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.backend.http.BusinessProtocolHeader
import io.github.stream29.kodex.backend.http.businessProtocolVersion
import io.github.stream29.kodex.clientagent.ClientAgentConfigStore
import io.github.stream29.kodex.env.protocol.AllowInsecureLoopbackEnvironmentVariable
import io.github.stream29.kodex.env.protocol.BackendPreflightProtocolMismatch
import io.github.stream29.kodex.env.protocol.parseNormalizedBackendEndpoint
import io.github.stream29.kodex.env.protocol.validateBackendEndpoint
import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import io.github.stream29.kodex.rpc.client.http.withBearerBusinessHttpClient
import io.github.stream29.kodex.utils.ktorclientext.createPlatformHttpClient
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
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
    data object Argument : CloudCredentialSource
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
    val configPath = resolveClientConfigPath(env = env, defaultHome = defaultHome)
    val savedPath = if (selectedEndpoint == null || (explicitToken == null && !envCredentialMatches)) {
        if (fileSystem.exists(configPath)) {
            ClientAgentConfigStore.resolveAuthPath(configPath, fileSystem)
        } else {
            null
        }
    } else {
        null
    }
    val savedConfig = savedPath?.let { ClientConfigStore.load(it, fileSystem) }

    val resolvedEndpoint = selectedEndpoint
        ?: savedConfig?.backendUrl?.let { parseNormalizedBackendEndpoint(it) }
        ?: throw MissingCloudBackendConfigurationException(
            "Missing cloud backend URL: run 'kodex config login --backend-url <url>', " +
                "pass --backend-url <url>, or set $KodexBackendUrlEnvironmentVariable.",
        )
    val url = validateBackendEndpoint(resolvedEndpoint.httpBaseUrl, allowCliLoopback(env)).httpBaseUrl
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
    val source = when {
        explicitToken != null -> CloudCredentialSource.Argument
        matchedEnvToken != null -> CloudCredentialSource.Environment
        else -> CloudCredentialSource.File(checkNotNull(savedPath))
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
        protocolVersion = businessProtocolVersion(GeneratedKodexApplicationVersion),
        createClient = ::createPlatformHttpClient,
        allowInsecureLoopback = allowCliLoopback(),
        block = block,
    )
}

/**
 * Verifies authentication and the business protocol via `GET <backendUrl>/api/v1/auth/session`.
 */
internal suspend fun preflightCloudBackendSession(
    backendUrl: String,
    token: String,
) {
    val endpoint = validateBackendEndpoint(backendUrl, allowCliLoopback())
    val validatedToken = validateBackendTokenValue(token)
    val http = createPlatformHttpClient {
        followRedirects = false
        install(HttpTimeout) {
            connectTimeoutMillis = 15_000
            requestTimeoutMillis = 25_000
        }
    }
    try {
        withContext(Dispatchers.Default) {
            checkCloudBackendSession(
                http,
                endpoint.httpBaseUrl,
                validatedToken,
                businessProtocolVersion(GeneratedKodexApplicationVersion),
            )
        }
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

private const val CloudSessionPath = "/api/v1/auth/session"

internal suspend fun checkCloudBackendSession(http: HttpClient, backendUrl: String, token: String, protocolVersion: String) {
    var receivedHeaders = false
    try {
        http.prepareGet(backendUrl + CloudSessionPath) {
            expectSuccess = false
            header(HttpHeaders.Authorization, "Bearer $token")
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
internal suspend fun checkCloudBackendSessionResponse(
    statusCode: Int,
    protocolVersion: String,
    credential: String? = null,
    requestId: String? = null,
    readBody: suspend () -> String,
) {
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
    val parsed = try {
        SessionDiagnosticJson.parseToJsonElement(body)
    } catch (failure: JsonDecodingException) {
        // A parser message may quote an unlabelled credential from the auth payload.
        val location = if (failure.offset >= 0) " at offset ${failure.offset}" else ""
        val reason = when {
            failure.shortMessage.startsWith("Unexpected end") || failure.shortMessage == "EOF" -> "unexpected end of JSON"
            failure.shortMessage.startsWith("Expected") -> "unexpected JSON token"
            failure.shortMessage.startsWith("Failed to parse") -> "invalid JSON literal"
            else -> "invalid JSON syntax"
        }
        throw IllegalStateException(
            "$summary could not decode the session payload.",
            IllegalArgumentException("JsonDecodingException$location: $reason"),
        )
    }
    val root = parsed as? JsonObject ?: error("$summary expected a JSON object for the session payload.")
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
}

private val SessionErrorFields = setOf("error", "message", "detail", "details", "cause", "requestId", "request_id")
