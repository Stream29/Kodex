package io.github.stream29.kodex.openai.client

import io.github.stream29.kodex.openai.OpenAiAuthorizationCodeExchange
import io.github.stream29.kodex.openai.OpenAiDeviceCodeAuthorization
import io.github.stream29.kodex.openai.OpenAiDeviceCodeChallenge
import io.github.stream29.kodex.openai.OpenAiDeviceCodePoll
import io.github.stream29.kodex.openai.OpenAiLoginError
import io.github.stream29.kodex.openai.OpenAiLoginResult
import io.github.stream29.kodex.openai.OpenAiResult
import io.github.stream29.kodex.openai.OpenAiSubscriptionTokenRefresh
import io.github.stream29.kodex.openai.OpenAiSubscriptionTokens
import io.github.stream29.kodex.openai.client.contract.OpenAiLoginClient as OpenAiLoginClientContract
import io.github.stream29.kodex.openai.client.contract.OpenAiRetryAfter
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.utils.ktorclientext.createPlatformHttpClient
import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.call.NoTransformationFoundException
import io.ktor.client.call.body
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.forms.FormDataContent
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.serialization.ContentConvertException
import io.ktor.serialization.kotlinx.json.json
import io.ktor.utils.io.InternalAPI
import io.ktor.utils.io.cancel
import java.nio.channels.UnresolvedAddressException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.io.IOException
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonNames
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.Interceptor
import okhttp3.OkHttpClient

/**
 * Transport failure during a single-shot OAuth refresh request, distinguishing
 * provably pre-send failures ([requestSent] == `false`) from post-send failures
 * where upstream token rotation outcome is unknown ([requestSent] == `true`).
 */
public class OpenAiRefreshTransportException(
    public val requestSent: Boolean,
    message: String,
    cause: Throwable,
) : IOException(message, cause)

/** Creates an OpenAI OAuth client using the configured Codex-compatible defaults. */
public fun OpenAiLoginClient(): OpenAiLoginClientContract {
    val clientId = configuredOpenAiLoginClientId()
    val issuer = configuredOpenAiAuthIssuer()
    val refreshTokenEndpoint = configuredOpenAiRefreshTokenEndpoint(issuer)
    val refreshTracker = RefreshAttemptTracker()
    return OpenAiLoginClientImpl(
        clientId = clientId,
        issuer = issuer,
        refreshTokenEndpoint = refreshTokenEndpoint,
        httpClient = createOpenAiLoginHttpClient(),
        refreshHttpClient = createOpenAiRefreshHttpClient(refreshTracker),
        refreshAttemptTracker = refreshTracker,
    )
}

internal fun OpenAiLoginClient(
    engine: HttpClientEngine,
    issuer: String = DefaultOpenAiAuthIssuer,
): OpenAiLoginClientContract {
    val normalizedIssuer = issuer.trimEnd('/')
    val tokenEndpoint = "$normalizedIssuer/oauth/token"
    val sharedClient = HttpClient(engine) {
        configureOpenAiLoginClient()
    }
    return OpenAiLoginClientImpl(
        clientId = DefaultOpenAiLoginClientId,
        issuer = normalizedIssuer,
        refreshTokenEndpoint = tokenEndpoint,
        httpClient = sharedClient,
        refreshHttpClient = sharedClient,
        refreshAttemptTracker = null,
    )
}

private class RefreshAttemptTracker {
    private val attempts = ConcurrentHashMap<String, AtomicBoolean>()

    fun register(attemptId: String, requestSent: AtomicBoolean) {
        attempts[attemptId] = requestSent
    }

    fun lookup(attemptId: String): AtomicBoolean? = attempts[attemptId]

    fun remove(attemptId: String) {
        attempts.remove(attemptId)
    }
}

private class OpenAiLoginClientImpl(
    private val clientId: String,
    private val issuer: String,
    private val refreshTokenEndpoint: String,
    private val httpClient: HttpClient,
    private val refreshHttpClient: HttpClient,
    private val refreshAttemptTracker: RefreshAttemptTracker?,
) : OpenAiLoginClientContract {
    private val tokenEndpoint: String = "$issuer/oauth/token"
    private val deviceCodeUserCodeEndpoint: String = "$issuer/api/accounts/deviceauth/usercode"
    private val deviceCodeTokenEndpoint: String = "$issuer/api/accounts/deviceauth/token"
    private val deviceCodeVerificationUrl: String = "$issuer/codex/device"
    private val deviceCodeRedirectUri: String = "$issuer/deviceauth/callback"

    override suspend fun requestDeviceCode(): OpenAiLoginResult<OpenAiDeviceCodeChallenge> {
        val response = httpClient.post(deviceCodeUserCodeEndpoint) {
            contentType(ContentType.Application.Json)
            setBody(OpenAiDeviceUserCodeRequest(clientId = clientId))
        }
        if (!response.status.isSuccess()) {
            val message = if (response.status == HttpStatusCode.NotFound) {
                "Device code login is not enabled for this OpenAI authentication server."
            } else {
                "Device code request failed with HTTP ${response.status.value} (${response.status.description})."
            }
            return OpenAiResult.Failure(
                OpenAiLoginError(
                    statusCode = response.status.value,
                    message = message,
                ),
            )
        }
        val decoded: OpenAiDeviceUserCodeResponse = response.body()
        val parsedInterval = decoded.interval
            ?.content
            ?.trim()
            ?.toLongOrNull()
            ?.takeIf { it >= 1L }
            ?: DefaultDeviceCodePollIntervalSeconds
        return OpenAiResult.Success(
            OpenAiDeviceCodeChallenge(
                deviceAuthId = decoded.deviceAuthId,
                userCode = decoded.userCode,
                verificationUrl = deviceCodeVerificationUrl,
                callbackRedirectUri = deviceCodeRedirectUri,
                intervalSeconds = parsedInterval,
            ),
        )
    }

    override suspend fun pollDeviceCodeAuthorization(
        challenge: OpenAiDeviceCodeChallenge,
    ): OpenAiLoginResult<OpenAiDeviceCodePoll> {
        val response = try {
            httpClient.post(deviceCodeTokenEndpoint) {
                contentType(ContentType.Application.Json)
                setBody(
                    OpenAiDeviceTokenPollRequest(
                        deviceAuthId = challenge.deviceAuthId,
                        userCode = challenge.userCode,
                    ),
                )
            }
        } catch (failure: Throwable) {
            if (failure.isTransientDeviceCodePollTransportFailure()) {
                currentCoroutineContext().ensureActive()
                return OpenAiResult.Success(OpenAiDeviceCodePoll.TransientFailure())
            }
            throw failure
        }
        if (response.status.isSuccess()) {
            val codeResp: OpenAiDeviceCodeSuccessResponse = try {
                response.body()
            } catch (failure: Throwable) {
                if (failure.isTransientDeviceCodePollTransportFailure()) {
                    currentCoroutineContext().ensureActive()
                    return OpenAiResult.Success(OpenAiDeviceCodePoll.TransientFailure())
                }
                throw failure
            }
            return OpenAiResult.Success(
                OpenAiDeviceCodePoll.Authorized(
                    OpenAiDeviceCodeAuthorization(
                        authorizationCode = codeResp.authorizationCode,
                        codeChallenge = codeResp.codeChallenge,
                        codeVerifier = codeResp.codeVerifier,
                    ),
                ),
            )
        }
        if (response.status == HttpStatusCode.Forbidden || response.status == HttpStatusCode.NotFound) {
            return OpenAiResult.Success(OpenAiDeviceCodePoll.Pending)
        }
        if (response.status.isTransientDeviceCodePollStatus()) {
            val retryAfter = parseRetryAfterHeader(response.headers[HttpHeaders.RetryAfter])
                ?.toDeviceCodePollRetryAfter()
            return OpenAiResult.Success(OpenAiDeviceCodePoll.TransientFailure(retryAfter = retryAfter))
        }
        return OpenAiResult.Failure(
            OpenAiLoginError(
                statusCode = response.status.value,
                message = "Device auth polling failed with HTTP ${response.status.value} (${response.status.description}).",
            ),
        )
    }

    override suspend fun exchangeAuthorizationCode(
        request: OpenAiAuthorizationCodeExchange,
    ): OpenAiLoginResult<OpenAiSubscriptionTokens> =
        httpClient.post(tokenEndpoint) {
            contentType(ContentType.Application.FormUrlEncoded)
            setBody(
                FormDataContent(
                    Parameters.build {
                        append("grant_type", "authorization_code")
                        append("code", request.authorizationCode)
                        append("redirect_uri", request.redirectUri)
                        append("client_id", clientId)
                        append("code_verifier", request.codeVerifier)
                    },
                ),
            )
        }.decodeLoginResponse()

    override suspend fun refreshSubscriptionTokens(
        refreshToken: String,
    ): OpenAiLoginResult<OpenAiSubscriptionTokenRefresh> {
        require(refreshToken.isNotBlank()) { "refreshToken must not be blank." }
        val tracker = refreshAttemptTracker
        val attemptId = if (tracker != null) RefreshAttemptCounter.incrementAndGet().toString() else null
        val requestSent = AtomicBoolean(false)
        if (tracker != null && attemptId != null) {
            tracker.register(attemptId, requestSent)
        }
        return try {
            refreshHttpClient.post(refreshTokenEndpoint) {
                if (attemptId != null) {
                    header(InternalRefreshAttemptMarkerHeader, attemptId)
                }
                contentType(ContentType.Application.Json)
                setBody(
                    OpenAiTokenRefreshRequest(
                        clientId = clientId,
                        refreshToken = refreshToken,
                    ),
                )
            }.decodeRefreshResponse()
        } catch (timeout: HttpRequestTimeoutException) {
            currentCoroutineContext().ensureActive()
            if (tracker != null) {
                throw OpenAiRefreshTransportException(
                    requestSent = requestSent.get(),
                    message = "OpenAI OAuth token refresh timed out.",
                    cause = timeout,
                )
            }
            throw timeout
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: IOException) {
            currentCoroutineContext().ensureActive()
            if (tracker != null) {
                throw OpenAiRefreshTransportException(
                    requestSent = requestSent.get(),
                    message = "OpenAI OAuth token refresh transport failed.",
                    cause = failure,
                )
            }
            throw failure
        } finally {
            if (tracker != null && attemptId != null) {
                tracker.remove(attemptId)
            }
        }
    }

    override fun close() {
        var firstFailure: Throwable? = null
        fun closeStep(action: () -> Unit) {
            runCatching(action).onFailure { failure ->
                if (firstFailure == null) {
                    firstFailure = failure
                } else {
                    firstFailure.addSuppressed(failure)
                }
            }
        }
        closeStep { httpClient.close() }
        if (refreshHttpClient !== httpClient) {
            closeStep { refreshHttpClient.close() }
        }
        firstFailure?.let { throw it }
    }
}

internal fun HttpStatusCode.isTransientDeviceCodePollStatus(): Boolean =
    value == 408 || value == 429 || value in 500..599

internal fun OpenAiRetryAfter.toDeviceCodePollRetryAfter(): OpenAiDeviceCodePoll.TransientFailure.RetryAfter? =
    when (this) {
        is OpenAiRetryAfter.Delay -> if (duration.isNegative()) {
            null
        } else {
            OpenAiDeviceCodePoll.TransientFailure.RetryAfter.Delay(duration)
        }
        is OpenAiRetryAfter.Until -> OpenAiDeviceCodePoll.TransientFailure.RetryAfter.Until(instant)
    }

internal fun Throwable.isTransientDeviceCodePollTransportFailure(): Boolean {
    if (this is HttpRequestTimeoutException || this is UnresolvedAddressException) return true
    if (this is CancellationException) return false
    if (this is SerializationException ||
        this is ContentConvertException ||
        this is NoTransformationFoundException ||
        this is IllegalArgumentException ||
        this is IllegalStateException
    ) {
        return false
    }
    return this is IOException
}

internal fun parseRefreshErrorCode(rawBody: String): String? {
    if (rawBody.isBlank() || !rawBody.hasSafeJsonDepth()) return null
    val root = try {
        OpenAiJsonCodec.parseToJsonElement(rawBody) as? JsonObject
    } catch (_: IllegalArgumentException) {
        return null
    } ?: return null
    val errorElement = root["error"] ?: return null
    val rawCode = when (errorElement) {
        is JsonPrimitive -> errorElement.takeIf { it.isString }?.content
        is JsonObject -> {
            val code = (errorElement["code"] as? JsonPrimitive)
                ?.takeIf { it.isString }
                ?.content
                ?.takeIf(String::isNotBlank)
            code ?: (errorElement["type"] as? JsonPrimitive)
                ?.takeIf { it.isString }
                ?.content
                ?.takeIf(String::isNotBlank)
        }
        else -> null
    } ?: return null
    val normalized = rawCode.trim().lowercase()
    return normalized.takeIf(RefreshErrorCodeRegex::matches)
}

private suspend inline fun <reified T> HttpResponse.decodeLoginResponse(): OpenAiLoginResult<T> {
    if (!status.isSuccess()) {
        return OpenAiResult.Failure(
            OpenAiLoginError(
                statusCode = status.value,
                message = "OpenAI login request failed with HTTP ${status.value} (${status.description}).",
            ),
        )
    }
    return OpenAiResult.Success(body())
}

@OptIn(InternalAPI::class)
private suspend fun HttpResponse.decodeRefreshResponse(): OpenAiLoginResult<OpenAiSubscriptionTokenRefresh> {
    if (!status.isSuccess()) {
        val retryAfter = parseRetryAfterHeader(headers[HttpHeaders.RetryAfter])
        val retryAfterDelaySeconds = (retryAfter as? OpenAiRetryAfter.Delay)
            ?.duration
            ?.takeIf { !it.isNegative() }
            ?.inWholeSeconds
        val retryAfterUntil = (retryAfter as? OpenAiRetryAfter.Until)?.instant
        val errorCode = try {
            val content = rawContent
            val bytes = content.readBoundedErrorBody()
            if (bytes.size > MaxOpenAiErrorBodyBytes) {
                content.cancel()
                null
            } else {
                parseRefreshErrorCode(bytes.decodeToString())
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        return OpenAiResult.Failure(
            OpenAiLoginError(
                statusCode = status.value,
                message = "OpenAI login request failed with HTTP ${status.value} (${status.description}).",
                errorCode = errorCode,
                retryAfterDelaySeconds = retryAfterDelaySeconds,
                retryAfterUntil = retryAfterUntil,
            ),
        )
    }
    return OpenAiResult.Success(body())
}

private fun createOpenAiLoginHttpClient(): HttpClient = createPlatformHttpClient {
    configureOpenAiLoginClient()
}

private fun createOpenAiRefreshHttpClient(tracker: RefreshAttemptTracker): HttpClient = HttpClient(OkHttp) {
    configureOpenAiLoginClient()
    engine {
        preconfigured = OkHttpClient.Builder()
            .dispatcher(createUnboundedOkHttpDispatcher())
            .build()
        config {
            retryOnConnectionFailure(false)
            eventListenerFactory(
                EventListener.Factory { call ->
                    val attemptId = call.request().header(InternalRefreshAttemptMarkerHeader)
                    val requestSent = attemptId?.let(tracker::lookup)
                    if (requestSent == null) {
                        EventListener.NONE
                    } else {
                        object : EventListener() {
                            override fun requestHeadersStart(call: Call) {
                                requestSent.set(true)
                            }
                        }
                    }
                },
            )
            addInterceptor(
                Interceptor { chain ->
                    val original = chain.request()
                    val clean = if (original.header(InternalRefreshAttemptMarkerHeader) != null) {
                        original.newBuilder().removeHeader(InternalRefreshAttemptMarkerHeader).build()
                    } else {
                        original
                    }
                    chain.proceed(clean)
                },
            )
        }
    }
}

private fun HttpClientConfig<*>.configureOpenAiLoginClient() {
    install(HttpTimeout) {
        connectTimeoutMillis = 15_000
        requestTimeoutMillis = 30_000
        socketTimeoutMillis = 30_000
    }
    install(ContentNegotiation) {
        json(OpenAiJsonCodec)
    }
}

private fun configuredOpenAiAuthIssuer(): String =
    environmentVariable(CodexAuthIssuerOverrideEnvironmentVariable)
        ?.trim()
        ?.trimEnd('/')
        ?.takeIf(String::isNotBlank)
        ?: DefaultOpenAiAuthIssuer

private fun configuredOpenAiRefreshTokenEndpoint(issuer: String): String =
    environmentVariable(CodexRefreshTokenUrlOverrideEnvironmentVariable)
        ?.takeIf(String::isNotBlank)
        ?: "$issuer/oauth/token"

private fun configuredOpenAiLoginClientId(): String =
    environmentVariable(CodexLoginClientIdEnvironmentVariable)
        ?.takeIf(String::isNotBlank)
        ?: DefaultOpenAiLoginClientId

@Serializable
private data class OpenAiDeviceUserCodeRequest(
    @SerialName("client_id")
    val clientId: String,
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
private data class OpenAiDeviceUserCodeResponse(
    @SerialName("device_auth_id")
    val deviceAuthId: String,
    @JsonNames("user_code", "usercode")
    val userCode: String,
    @SerialName("interval")
    val interval: JsonPrimitive? = null,
)

@Serializable
private data class OpenAiDeviceTokenPollRequest(
    @SerialName("device_auth_id")
    val deviceAuthId: String,
    @SerialName("user_code")
    val userCode: String,
)

@Serializable
private data class OpenAiDeviceCodeSuccessResponse(
    @SerialName("authorization_code")
    val authorizationCode: String,
    @SerialName("code_challenge")
    val codeChallenge: String,
    @SerialName("code_verifier")
    val codeVerifier: String,
)

@Serializable
private data class OpenAiTokenRefreshRequest(
    @SerialName("client_id")
    val clientId: String,
    @SerialName("grant_type")
    val grantType: String = "refresh_token",
    @SerialName("refresh_token")
    val refreshToken: String,
)

private val RefreshAttemptCounter: AtomicLong = AtomicLong(0L)
private val RefreshErrorCodeRegex: Regex = Regex("^[a-z0-9._-]{1,64}$")
private const val InternalRefreshAttemptMarkerHeader: String = "X-Kodex-Internal-OAuth-Refresh-Attempt"
private const val DefaultOpenAiAuthIssuer: String = "https://auth.openai.com"
private const val DefaultDeviceCodePollIntervalSeconds: Long = 5L
private const val DefaultOpenAiLoginClientId: String = "app_EMoamEEZ73f0CkXaXp7hrann"
private const val CodexAuthIssuerOverrideEnvironmentVariable: String = "CODEX_AUTH_ISSUER_OVERRIDE"
private const val CodexRefreshTokenUrlOverrideEnvironmentVariable: String =
    "CODEX_REFRESH_TOKEN_URL_OVERRIDE"
private const val CodexLoginClientIdEnvironmentVariable: String =
    "CODEX_APP_SERVER_LOGIN_CLIENT_ID"
