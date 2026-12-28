package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.backend.http.BusinessProtocolHeader
import io.github.stream29.kodex.env.protocol.BackendPreflightProtocolMismatch
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.env.protocol.validateBackendEndpoint
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.rpc.models.CliPasswordLoginRequest
import io.github.stream29.kodex.rpc.models.parseLoginIdentity
import io.github.stream29.kodex.utils.ktorclientext.useOwned
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.request.accept
import io.ktor.client.request.header
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.utils.io.readBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.readByteArray
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

@OptIn(ExperimentalSerializationApi::class)
internal val CloudAuthJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = true
    exceptionsWithDebugInfo = false
}
private const val CloudAuthResponseLimit = 16 * 1024L
private val TransientPollHttpStatuses = setOf(500, 502, 503, 504)
private val LoginTimeout = 5.minutes
private val UserCodePattern = Regex("[A-Z2-9]{4}-[A-Z2-9]{4}")
private val PollCodePattern = Regex("[A-Za-z0-9_-]{43}")
private val DeviceTokenPattern = Regex("kdx_[A-Za-z0-9_-]{43}")

private class CloudLoginTransportFailure(
    override val message: String,
    val retryableInPoll: Boolean,
) : IllegalStateException(message)

public actual suspend fun requestCloudDeviceLogin(
    backendUrl: String,
    target: CloudDeviceLoginTarget,
    protocolVersion: String,
    allowInsecureLoopback: Boolean,
): CloudDeviceLoginChallenge {
    val endpoint = validateBackendEndpoint(backendUrl, allowInsecureLoopback, stripAgentConnectSuffix = true).httpBaseUrl
    return withCloudAuthHttp { CloudDeviceLoginTransport(endpoint, it, protocolVersion).start(target) }
}

public actual suspend fun awaitCloudDeviceLogin(challenge: CloudDeviceLoginChallenge): String =
    withCloudAuthHttp { CloudDeviceLoginTransport(challenge.backendUrl, it, challenge.protocolVersion).awaitApproval(challenge) }

public actual suspend fun loginCloudDeviceWithPassword(
    backendUrl: String,
    login: String,
    password: String,
    target: CloudDeviceLoginTarget,
    protocolVersion: String,
    allowInsecureLoopback: Boolean,
): String {
    val endpoint = validateBackendEndpoint(backendUrl, allowInsecureLoopback, stripAgentConnectSuffix = true).httpBaseUrl
    return withCloudAuthHttp { CloudDeviceLoginTransport(endpoint, it, protocolVersion).password(login, password, target) }
}

internal suspend fun <T> withCloudAuthHttp(
    httpClient: HttpClient? = null,
    block: suspend (HttpClient) -> T,
): T {
    if (httpClient != null) return block(httpClient)
    return createPlatformClientAgentHttpClient {
        followRedirects = false
        expectSuccess = false
        install(HttpTimeout) {
            connectTimeoutMillis = 10_000
            requestTimeoutMillis = 15_000
        }
    }.useOwned(block)
}

private fun validateCloudAuthProtocolVersion(protocolVersion: String): String {
    require(protocolVersion.isNotBlank() && protocolVersion.none { it <= ' ' || it == '\u007f' }) {
        "Protocol version must be non-blank and must not contain whitespace or control characters."
    }
    return protocolVersion
}

private fun protocolUpgradeRequired(
    endpoint: String,
    operation: String,
    status: Int,
    protocolVersion: String,
    requestId: String?,
    secrets: List<String>,
): BackendPreflightProtocolMismatch {
    val correlation = requestId
        ?.takeIf { it.isNotBlank() && it.length <= 128 && it.none(Char::isISOControl) }
        ?.let { "; requestId=$it" }
        .orEmpty()
    val message = "$operation at $endpoint (HTTP $status$correlation): " +
        "Backend does not accept protocol $protocolVersion. Update Kodex to match this backend and try again."
    return BackendPreflightProtocolMismatch(message.redactClientAgentCredentials(secrets))
}

internal suspend fun <T : Any> HttpClient.postCloudAuthJson(
    endpoint: String,
    operation: String,
    protocolVersion: String,
    serializer: SerializationStrategy<T>,
    payload: T,
    secrets: List<String> = emptyList(),
): CloudAuthReply {
    val validatedProtocol = validateCloudAuthProtocolVersion(protocolVersion)
    val encodedBody = CloudAuthJson.encodeToString(serializer, payload)
    var status: Int? = null
    var readingTransport = true
    try {
        return preparePost(endpoint) {
            expectSuccess = false
            accept(ContentType.Application.Json)
            contentType(ContentType.Application.Json)
            header(BusinessProtocolHeader, validatedProtocol)
            setBody(encodedBody)
        }.execute { response ->
            val statusCode = response.status.value
            status = statusCode
            // Convert HTTP 426 before reading the body, decoding errors, or retrying polls.
            if (statusCode == 426) {
                throw protocolUpgradeRequired(
                    endpoint = endpoint,
                    operation = operation,
                    status = statusCode,
                    protocolVersion = validatedProtocol,
                    requestId = response.headers["X-Request-Id"],
                    secrets = secrets,
                )
            }
            val channel = response.bodyAsChannel()
            val bytes = try {
                channel.readBuffer(CloudAuthResponseLimit + 1).readByteArray()
            } finally {
                channel.cancel(null)
            }
            readingTransport = false
            check(bytes.size <= CloudAuthResponseLimit) {
                "$operation response exceeds the $CloudAuthResponseLimit-byte limit."
            }
            CloudAuthReply(
                endpoint = endpoint,
                operation = operation,
                status = statusCode,
                retryAfter = response.headers[HttpHeaders.RetryAfter]?.toIntOrNull(),
                body = bytes.decodeToString(throwOnInvalidSequence = true),
                secrets = secrets,
            )
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (upgrade: BackendPreflightProtocolMismatch) {
        throw upgrade
    } catch (failure: Exception) {
        val stage = if (status == null) "request failed" else "could not read response (HTTP $status)"
        val diagnostic = failure.safeClientAgentCause(secrets, authTransport = true)
        val currentStatus = status
        throw CloudLoginTransportFailure(
            message = "$operation $stage at $endpoint: $diagnostic",
            retryableInPoll = readingTransport && (currentStatus == null || currentStatus in TransientPollHttpStatuses),
        )
    }
}

internal class CloudDeviceLoginTransport(
    private val backendUrl: String,
    private val http: HttpClient,
    private val protocolVersion: String,
    private val sleep: suspend (Duration) -> Unit = { delay(it) },
) {
    suspend fun start(target: CloudDeviceLoginTarget): CloudDeviceLoginChallenge {
        val started = TimeSource.Monotonic.markNow()
        val validated = target.validated()
        val agent = validated.role == CloudDeviceLoginRole.Agent
        val reply = post("device/start", LoginStartRequest(
            role = validated.wireRole,
            label = validated.label,
            environmentId = validated.environmentId,
            hostname = if (agent) validated.hostname ?: defaultHostname() else null,
            osPlatform = if (agent) currentOsPlatform() else null,
            scope = validated.scope,
        ))
        if (reply.status != 200) reply.rejectLogin()
        val grant = reply.decode(LoginStartReply.serializer())
        if (!UserCodePattern.matches(grant.userCode)) reply.fail("invalid user_code format")
        if (!PollCodePattern.matches(grant.deviceCode)) reply.fail("invalid device_code format")
        if (grant.intervalSeconds !in 1..60) reply.fail("interval_seconds must be between 1 and 60")
        // The login UI is a single exact route of the backend the user selected. Never launch
        // an arbitrary URL returned from a proxy or forward the private device code to a browser.
        val hint = if (validated.scope == ResourceScope.Tenant) "&scope=tenant" else ""
        val expectedUri = "$backendUrl/auth/device?user_code=${grant.userCode}$hint"
        if (grant.verificationUri != expectedUri) {
            reply.fail("Device approval URL does not match this backend. Connect using its public backend URL.")
        }
        return CloudDeviceLoginChallenge(
            grant.userCode, expectedUri, backendUrl, protocolVersion, validated, grant.deviceCode, grant.intervalSeconds, started,
        )
    }

    suspend fun awaitApproval(challenge: CloudDeviceLoginChallenge): String {
        require(challenge.backendUrl == backendUrl) { "Device authorization belongs to another backend." }
        val remaining = LoginTimeout - challenge.started.elapsedNow()
        check(remaining.isPositive()) { ExpiredLoginMessage }
        var lastTransientFailure: String? = null
        return withTimeoutOrNull(remaining) {
            pollForToken(
                challenge = challenge,
                lastTransientFailure = { lastTransientFailure },
                updateTransientFailure = { lastTransientFailure = it },
            )
        } ?: error(
            lastTransientFailure?.let { "$ExpiredLoginMessage Last error: $it" } ?: ExpiredLoginMessage,
        )
    }

    private suspend fun pollForToken(
        challenge: CloudDeviceLoginChallenge,
        lastTransientFailure: () -> String?,
        updateTransientFailure: (String?) -> Unit,
    ): String {
        var waitSeconds = challenge.pollIntervalSeconds
        while (true) {
            sleep(waitSeconds.seconds)
            val reply = try {
                post(
                    "device/poll",
                    LoginPollRequest(challenge.pollingCode),
                    listOf(challenge.pollingCode, challenge.userCode),
                )
            } catch (failure: CloudLoginTransportFailure) {
                if (!failure.retryableInPoll) throw failure
                updateTransientFailure(failure.message)
                continue
            }
            when (reply.status) {
                200 -> return reply.issuedToken(challenge.target)
                400 -> {
                    val rejected = reply.decode(CloudAuthErrorReply.serializer())
                    when (rejected.code) {
                        "DEVICE_AUTH_PENDING" -> updateTransientFailure(null)
                        "DEVICE_AUTH_DENIED" -> reply.rejectLogin(rejected, "Device authorization was denied.")
                        "DEVICE_AUTH_EXPIRED" -> {
                            val previous = lastTransientFailure()
                            val reason = if (previous == null) {
                                ExpiredLoginMessage
                            } else {
                                "Device authorization expired or the previous poll response was lost before delivery (last error: $previous). Start sign-in again."
                            }
                            reply.rejectLogin(rejected, reason)
                        }
                        else -> reply.rejectLogin(rejected)
                    }
                }
                429 -> {
                    val rejected = reply.decode(CloudAuthErrorReply.serializer())
                    if (rejected.code != "DEVICE_AUTH_SLOW_DOWN") reply.rejectLogin(rejected)
                    updateTransientFailure(null)
                    waitSeconds = maxOf(waitSeconds + 5, reply.retryAfter ?: 0, rejected.details?.retryAfterSeconds ?: 0)
                        .coerceAtMost(300)
                }
                in TransientPollHttpStatuses -> updateTransientFailure(reply.transientDiagnostic())
                else -> reply.rejectLogin()
            }
        }
    }

    suspend fun password(login: String, password: String, target: CloudDeviceLoginTarget): String {
        val validated = target.validated()
        val parsedLogin = parseLoginIdentity(login)
            ?: throw IllegalArgumentException("Enter a valid username or email address.")
        require(password.isNotEmpty() && password.length <= 1024) { "Enter your password." }
        val reply = post(
            "cli/login/password",
            CliPasswordLoginRequest(
                login = parsedLogin.value,
                password = password,
                role = validated.wireRole,
                label = validated.label,
                environmentId = validated.environmentId,
                scope = validated.scope,
            ),
            listOf(password),
        )
        if (reply.status != 201) reply.rejectLogin()
        return reply.issuedToken(validated)
    }

    private suspend inline fun <reified T : Any> post(
        path: String,
        payload: T,
        secrets: List<String> = emptyList(),
    ): CloudAuthReply = http.postCloudAuthJson(
        endpoint = "$backendUrl/api/v1/auth/$path",
        operation = "Login",
        protocolVersion = protocolVersion,
        serializer = serializer<T>(),
        payload = payload,
        secrets = secrets,
    )
}

private const val ExpiredLoginMessage = "Device authorization expired. Start sign-in again."

private fun CloudDeviceLoginTarget.validated(): CloudDeviceLoginTarget {
    val clean = copy(label = label.trim(), environmentId = environmentId?.trim())
    require(clean.label.length in 1..128 && clean.label.none(Char::isISOControl)) { "Enter a device label (1–128 characters)." }
    when (role) {
        CloudDeviceLoginRole.Frontend -> require(clean.environmentId == null && clean.hostname == null && clean.scope == null) {
            "Frontend devices cannot specify an environment or owner."
        }
        CloudDeviceLoginRole.Agent -> {
            val id = clean.environmentId
            require(id != null && id.length in 1..128 && id.none(Char::isISOControl)) { "Enter an environment ID (1–128 characters)." }
        }
    }
    return clean
}

private val CloudDeviceLoginTarget.wireRole: String
    get() = if (role == CloudDeviceLoginRole.Frontend) "frontend" else "agent"

internal class CloudAuthReply(
    private val endpoint: String,
    private val operation: String,
    val status: Int,
    val retryAfter: Int?,
    private val body: String,
    private val secrets: List<String>,
) {
    fun fail(reason: String, cause: Throwable? = null): Nothing =
        throw IllegalStateException("$operation at $endpoint (HTTP $status): $reason", cause)

    fun <T> decode(deserializer: DeserializationStrategy<T>): T = try {
        CloudAuthJson.decodeFromString(deserializer, body)
    } catch (failure: SerializationException) {
        val cause = safeClientAgentJsonCause(failure, diagnosticFieldNames(deserializer.descriptor))
        fail("invalid ${operation.lowercase()} response: ${cause.message}", cause)
    } catch (failure: IllegalArgumentException) {
        val detail = failure.message?.redactClientAgentCredentials(secrets)
            ?.takeIf(String::isNotBlank)
            ?: "invalid value"
        val cause = IllegalArgumentException("${failure::class.simpleName ?: "IllegalArgumentException"}: $detail")
        fail("invalid ${operation.lowercase()} response: ${cause.message}", cause)
    }

    fun reject(summary: String, rejection: CloudAuthErrorReply? = null): Nothing {
        // Only the structured error fields are diagnostics. A successful or non-JSON
        // response (including one mislabelled with an error status) is never echoed.
        val error = rejection ?: try {
            decode(CloudAuthErrorReply.serializer())
        } catch (invalid: IllegalStateException) {
            fail("$summary ${invalid.cause?.message ?: "Invalid ${operation.lowercase()} error response."}", invalid.cause)
        }
        val detail = error.code.redactClientAgentCredentials(secrets)
        fail(if (detail.isBlank()) summary else "$summary $detail")
    }

    fun transientDiagnostic(): String {
        val detail = try {
            val error = CloudAuthJson.decodeFromString(CloudAuthErrorReply.serializer(), body)
            error.code.redactClientAgentCredentials(secrets)
        } catch (_: SerializationException) {
            ""
        } catch (_: IllegalArgumentException) {
            ""
        }
        return if (detail.isBlank()) {
            "$operation at $endpoint (HTTP $status): The backend returned a temporary error."
        } else {
            "$operation at $endpoint (HTTP $status): $detail"
        }
    }
}

private fun CloudAuthReply.issuedToken(target: CloudDeviceLoginTarget): String {
    val issued = decode(LoginTokenReply.serializer())
    val expected = if (target.role == CloudDeviceLoginRole.Frontend) TokenRole.FrontendClient else TokenRole.EnvironmentAgent
    if (issued.record.role != expected) fail("issued credential does not match the requested device (record.role)")
    if (issued.record.boundEnvironmentId != target.environmentId) {
        fail("issued credential does not match the requested device (record.bound_environment_id)")
    }
    if (!DeviceTokenPattern.matches(issued.token)) fail("issued credential has an invalid token format")
    return issued.token
}

private fun CloudAuthReply.rejectLogin(
    rejection: CloudAuthErrorReply? = null,
    reason: String? = null,
): Nothing = reject(
    summary = reason ?: when (status) {
        401 -> "The username, email or password was not accepted."
        403 -> "The backend refused access to the login service."
        422 -> "Invalid login target. To register a new environment, use browser approval."
        429 -> "Too many login attempts. Try again later."
        else -> "The backend rejected the login request."
    },
    rejection = rejection,
)

@Serializable
private class LoginStartRequest(
    val role: String,
    val label: String,
    @SerialName("environment_id") val environmentId: String?,
    val hostname: String?,
    @SerialName("os_platform") val osPlatform: OsPlatform?,
    val scope: ResourceScope?,
)

@Serializable
private class LoginStartReply(
    @SerialName("user_code") val userCode: String,
    @SerialName("device_code") val deviceCode: String,
    @SerialName("verification_uri") val verificationUri: String,
    @SerialName("interval_seconds") val intervalSeconds: Int,
)

@Serializable
private class LoginPollRequest(@SerialName("device_code") val deviceCode: String)

@Serializable
internal class CloudAuthErrorReply(
    val code: String,
    val details: Details? = null,
) {
    @Serializable class Details(@SerialName("retry_after_seconds") val retryAfterSeconds: Int? = null)
}

@Serializable
private class LoginTokenReply(val token: String, val record: Record) {
    @Serializable class Record(
        val role: TokenRole,
        @SerialName("bound_environment_id") val boundEnvironmentId: String? = null,
    )
}
