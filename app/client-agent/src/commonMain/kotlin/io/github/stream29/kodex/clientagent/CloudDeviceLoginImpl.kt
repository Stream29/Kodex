package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.env.protocol.parseNormalizedBackendEndpoint
import io.github.stream29.kodex.env.protocol.validateRemoteBackendUrl
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.accept
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.utils.io.readRemaining
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.readByteArray
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

private val LoginJson = Json { ignoreUnknownKeys = true }
private const val LoginResponseLimit = 16 * 1024L
private val LoginTimeout = 5.minutes
private val UserCodePattern = Regex("[A-Z2-9]{4}-[A-Z2-9]{4}")
private val PollCodePattern = Regex("[A-Za-z0-9_-]{43}")
private val DeviceTokenPattern = Regex("kdx_[A-Za-z0-9_-]{43}")

public actual suspend fun requestCloudDeviceLogin(
    backendUrl: String,
    target: CloudDeviceLoginTarget,
    allowInsecureLoopback: Boolean,
): CloudDeviceLoginChallenge {
    val endpoint = loginEndpoint(backendUrl, allowInsecureLoopback)
    return withCloudLoginHttp { CloudDeviceLoginTransport(endpoint, it).start(target) }
}

public actual suspend fun awaitCloudDeviceLogin(challenge: CloudDeviceLoginChallenge): String =
    withCloudLoginHttp { CloudDeviceLoginTransport(challenge.backendUrl, it).awaitApproval(challenge) }

public actual suspend fun loginCloudDeviceWithPassword(
    backendUrl: String,
    username: String,
    password: String,
    target: CloudDeviceLoginTarget,
    allowInsecureLoopback: Boolean,
): String {
    val endpoint = loginEndpoint(backendUrl, allowInsecureLoopback)
    return withCloudLoginHttp { CloudDeviceLoginTransport(endpoint, it).password(username, password, target) }
}

private fun loginEndpoint(raw: String, allowInsecureLoopback: Boolean): String {
    val endpoint = parseNormalizedBackendEndpoint(raw, stripAgentConnectSuffix = true)
    // Unlike a pre-existing token, passwords must never traverse remote plain HTTP.
    validateRemoteBackendUrl(endpoint.httpBaseUrl, allowInsecureLoopback)
    return endpoint.httpBaseUrl
}

private suspend fun <T> withCloudLoginHttp(block: suspend (HttpClient) -> T): T {
    val client = createPlatformClientAgentHttpClient {
        followRedirects = false
        expectSuccess = false
        install(HttpTimeout) {
            connectTimeoutMillis = 10_000
            requestTimeoutMillis = 15_000
        }
    }
    try {
        return block(client)
    } finally {
        withContext(NonCancellable) { client.close() }
    }
}

internal class CloudDeviceLoginTransport(
    private val backendUrl: String,
    private val http: HttpClient,
    private val sleep: suspend (Duration) -> Unit = { delay(it) },
) {
    suspend fun start(target: CloudDeviceLoginTarget): CloudDeviceLoginChallenge {
        val started = TimeSource.Monotonic.markNow()
        val validated = target.validated()
        val reply = post("device/start", LoginStartRequest(validated.wireRole, validated.label, validated.environmentId))
        if (reply.status != 200) reply.reject()
        val grant = reply.decode<LoginStartReply>()
        check(UserCodePattern.matches(grant.userCode) && PollCodePattern.matches(grant.deviceCode) &&
            grant.intervalSeconds in 1..60
        ) { "The backend returned invalid device authorization details." }
        // The login UI is a single exact route of the backend the user selected. Never launch
        // an arbitrary URL returned from a proxy or forward the private device code to a browser.
        val expectedUri = "$backendUrl/auth/device?user_code=${grant.userCode}"
        check(grant.verificationUri == expectedUri) {
            "Device approval URL does not match this backend. Connect using its public backend URL."
        }
        return CloudDeviceLoginChallenge(
            grant.userCode, expectedUri, backendUrl, validated, grant.deviceCode, grant.intervalSeconds, started,
        )
    }

    suspend fun awaitApproval(challenge: CloudDeviceLoginChallenge): String {
        require(challenge.backendUrl == backendUrl) { "Device authorization belongs to another backend." }
        val remaining = LoginTimeout - challenge.started.elapsedNow()
        check(remaining.isPositive()) { ExpiredLoginMessage }
        return withTimeoutOrNull(remaining) { pollForToken(challenge) } ?: error(ExpiredLoginMessage)
    }

    private suspend fun pollForToken(challenge: CloudDeviceLoginChallenge): String {
        var waitSeconds = challenge.pollIntervalSeconds
        while (true) {
            sleep(waitSeconds.seconds)
            val reply = post("device/poll", LoginPollRequest(challenge.pollingCode))
            when (reply.status) {
                200 -> return reply.issuedToken(challenge.target)
                400 -> when (reply.decode<LoginErrorReply>().error) {
                    "pending" -> Unit
                    "denied" -> error("Device authorization was denied.")
                    "expired" -> error(ExpiredLoginMessage)
                    else -> reply.reject()
                }
                429 -> {
                    if (reply.decode<LoginErrorReply>().error != "slow_down") reply.reject()
                    waitSeconds = maxOf(waitSeconds + 5, reply.retryAfter ?: 0).coerceAtMost(300)
                }
                else -> reply.reject()
            }
        }
    }

    suspend fun password(username: String, password: String, target: CloudDeviceLoginTarget): String {
        val validated = target.validated()
        require(username.isNotBlank() && username.length <= 128 && username.none(Char::isISOControl)) {
            "Enter the administrator username."
        }
        require(password.isNotEmpty() && password.length <= 1024) { "Enter the administrator password." }
        val reply = post(
            "cli/login/password",
            LoginPasswordRequest(username, password, validated.wireRole, validated.label, validated.environmentId),
        )
        if (reply.status != 201) reply.reject()
        return reply.issuedToken(validated)
    }

    private suspend inline fun <reified T : Any> post(path: String, payload: T): CloudLoginReply {
        try {
            return http.preparePost("$backendUrl/api/v1/auth/$path") {
                accept(ContentType.Application.Json)
                contentType(ContentType.Application.Json)
                setBody(LoginJson.encodeToString(payload))
            }.execute { response ->
                val channel = response.bodyAsChannel()
                val bytes = try {
                    channel.readRemaining(LoginResponseLimit + 1).use { it.readByteArray() }
                } finally {
                    channel.cancel(null)
                }
                check(bytes.size <= LoginResponseLimit) { "Login response is too large." }
                CloudLoginReply(
                    response.status.value,
                    response.headers[HttpHeaders.RetryAfter]?.toIntOrNull(),
                    bytes.decodeToString(throwOnInvalidSequence = true),
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Exceptions from HTTP runtimes or proxies may include captured request/response data.
            error("Could not complete the login request. Check the backend URL and TLS connection.")
        }
    }
}

private const val ExpiredLoginMessage = "Device authorization expired. Start sign-in again."

private fun CloudDeviceLoginTarget.validated(): CloudDeviceLoginTarget {
    val clean = copy(label = label.trim(), environmentId = environmentId?.trim())
    require(clean.label.length in 1..128 && clean.label.none(Char::isISOControl)) { "Enter a device label (1–128 characters)." }
    when (role) {
        CloudDeviceLoginRole.Frontend -> require(clean.environmentId == null) { "Frontend devices do not have an environment ID." }
        CloudDeviceLoginRole.Agent -> {
            val id = clean.environmentId
            require(id != null && id.length in 1..128 && id.none(Char::isISOControl)) { "Enter an environment ID (1–128 characters)." }
        }
    }
    return clean
}

private val CloudDeviceLoginTarget.wireRole: String
    get() = if (role == CloudDeviceLoginRole.Frontend) "frontend" else "agent"

private class CloudLoginReply(val status: Int, val retryAfter: Int?, val body: String) {
    inline fun <reified T> decode(): T = try {
        LoginJson.decodeFromString(body)
    } catch (_: SerializationException) {
        error("The backend returned an invalid login response.")
    }

    fun issuedToken(target: CloudDeviceLoginTarget): String {
        val issued = decode<LoginTokenReply>()
        val expected = if (target.role == CloudDeviceLoginRole.Frontend) TokenRole.FrontendClient else TokenRole.EnvironmentAgent
        check(issued.record.role == expected && issued.record.boundEnvironmentId == target.environmentId &&
            DeviceTokenPattern.matches(issued.token)
        ) { "The backend returned a credential that does not match the requested device." }
        return issued.token
    }

    fun reject(): Nothing = error(
        when (status) {
            401 -> "The username or password was not accepted."
            403 -> "The backend refused access to the login service."
            429 -> "Too many login attempts. Try again later."
            else -> "The backend could not complete device login (HTTP $status)."
        },
    )
}

@Serializable
private class LoginStartRequest(
    val role: String,
    val label: String,
    @SerialName("environment_id") val environmentId: String?,
)

@Serializable
private class LoginPasswordRequest(
    val username: String,
    val password: String,
    val role: String,
    val label: String,
    @SerialName("environment_id") val environmentId: String?,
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
private class LoginErrorReply(val error: String)

@Serializable
private class LoginTokenReply(val token: String, val record: Record) {
    @Serializable class Record(
        val role: TokenRole,
        @SerialName("bound_environment_id") val boundEnvironmentId: String? = null,
    )
}
