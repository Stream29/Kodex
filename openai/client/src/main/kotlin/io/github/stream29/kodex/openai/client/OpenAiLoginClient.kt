package io.github.stream29.kodex.openai.client

import io.github.stream29.kodex.openai.OpenAiAuthorizationCodeExchange
import io.github.stream29.kodex.openai.OpenAiDeviceCodeAuthorization
import io.github.stream29.kodex.openai.OpenAiDeviceCodeChallenge
import io.github.stream29.kodex.openai.OpenAiDeviceCodePoll
import io.github.stream29.kodex.openai.OpenAiLoginAuthorization
import io.github.stream29.kodex.openai.OpenAiLoginError
import io.github.stream29.kodex.openai.OpenAiLoginResult
import io.github.stream29.kodex.openai.OpenAiResult
import io.github.stream29.kodex.openai.OpenAiSubscriptionTokenRefresh
import io.github.stream29.kodex.openai.OpenAiSubscriptionTokens
import io.github.stream29.kodex.openai.client.contract.OpenAiLoginClient as OpenAiLoginClientContract
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.utils.ktorclientext.createPlatformHttpClient
import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.call.body
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.HttpRequestRetry
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.forms.FormDataContent
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.URLBuilder
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.http.takeFrom
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNames
import kotlinx.serialization.json.JsonPrimitive

/** Creates an OpenAI OAuth client using the configured Codex-compatible defaults. */
public fun OpenAiLoginClient(): OpenAiLoginClientContract {
    val clientId = configuredOpenAiLoginClientId()
    val issuer = configuredOpenAiAuthIssuer()
    val refreshTokenEndpoint = configuredOpenAiRefreshTokenEndpoint(issuer)
    return OpenAiLoginClientImpl(
        clientId = clientId,
        issuer = issuer,
        refreshTokenEndpoint = refreshTokenEndpoint,
        httpClient = createOpenAiLoginHttpClient(refreshTokenEndpoint),
    )
}

internal fun OpenAiLoginClient(
    engine: HttpClientEngine,
    issuer: String = DefaultOpenAiAuthIssuer,
): OpenAiLoginClientContract {
    val normalizedIssuer = issuer.trimEnd('/')
    val tokenEndpoint = "$normalizedIssuer/oauth/token"
    return OpenAiLoginClientImpl(
        clientId = DefaultOpenAiLoginClientId,
        issuer = normalizedIssuer,
        refreshTokenEndpoint = tokenEndpoint,
        httpClient = HttpClient(engine) {
            configureOpenAiLoginClient(tokenEndpoint)
        },
    )
}

private class OpenAiLoginClientImpl(
    private val clientId: String,
    private val issuer: String,
    private val refreshTokenEndpoint: String,
    private val httpClient: HttpClient,
) : OpenAiLoginClientContract {
    private val authorizationEndpoint: String = "$issuer/oauth/authorize"
    private val tokenEndpoint: String = "$issuer/oauth/token"
    private val deviceCodeUserCodeEndpoint: String = "$issuer/api/accounts/deviceauth/usercode"
    private val deviceCodeTokenEndpoint: String = "$issuer/api/accounts/deviceauth/token"
    private val deviceCodeVerificationUrl: String = "$issuer/codex/device"
    private val deviceCodeRedirectUri: String = "$issuer/deviceauth/callback"

    override fun authorizationUrl(request: OpenAiLoginAuthorization): String =
        URLBuilder().apply {
            takeFrom(authorizationEndpoint)
            parameters.append("response_type", "code")
            parameters.append("client_id", clientId)
            parameters.append("redirect_uri", request.redirectUri)
            parameters.append("scope", OpenAiLoginScopes.joinToString(separator = " "))
            parameters.append("code_challenge", request.codeChallenge)
            parameters.append("code_challenge_method", "S256")
            parameters.append("id_token_add_organizations", "true")
            parameters.append("codex_cli_simplified_flow", "true")
            parameters.append("state", request.state)
            parameters.append("originator", DefaultOpenAiLoginOriginator)
        }.buildString()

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
        val response = httpClient.post(deviceCodeTokenEndpoint) {
            contentType(ContentType.Application.Json)
            setBody(
                OpenAiDeviceTokenPollRequest(
                    deviceAuthId = challenge.deviceAuthId,
                    userCode = challenge.userCode,
                ),
            )
        }
        if (response.status.isSuccess()) {
            val codeResp: OpenAiDeviceCodeSuccessResponse = response.body()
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
        return httpClient.post(refreshTokenEndpoint) {
            contentType(ContentType.Application.Json)
            setBody(
                OpenAiTokenRefreshRequest(
                    clientId = clientId,
                    refreshToken = refreshToken,
                ),
            )
        }.decodeLoginResponse()
    }

    override fun close() {
        httpClient.close()
    }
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

private fun createOpenAiLoginHttpClient(refreshTokenEndpoint: String): HttpClient = createPlatformHttpClient {
    configureOpenAiLoginClient(refreshTokenEndpoint)
}

private fun HttpClientConfig<*>.configureOpenAiLoginClient(refreshTokenEndpoint: String) {
    install(HttpTimeout) {
        connectTimeoutMillis = 15_000
        requestTimeoutMillis = 30_000
        socketTimeoutMillis = 30_000
    }
    install(HttpRequestRetry) {
        maxRetries = 3
        retryIf { request, response ->
            request.url.toString() == refreshTokenEndpoint &&
                (response.status.value == 408 ||
                    response.status.value == 429 ||
                    response.status.value in 500..599)
        }
        retryOnExceptionIf { request, cause ->
            request.url.buildString() == refreshTokenEndpoint &&
                cause !is CancellationException
        }
        exponentialDelay()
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

private val OpenAiLoginScopes: List<String> = listOf(
    "openid",
    "profile",
    "email",
    "offline_access",
    "api.connectors.read",
    "api.connectors.invoke",
)

private const val DefaultOpenAiAuthIssuer: String = "https://auth.openai.com"
private const val DefaultDeviceCodePollIntervalSeconds: Long = 5L
private const val DefaultOpenAiLoginClientId: String = "app_EMoamEEZ73f0CkXaXp7hrann"
private const val DefaultOpenAiLoginOriginator: String = "codex_cli_rs"
private const val CodexAuthIssuerOverrideEnvironmentVariable: String = "CODEX_AUTH_ISSUER_OVERRIDE"
private const val CodexRefreshTokenUrlOverrideEnvironmentVariable: String =
    "CODEX_REFRESH_TOKEN_URL_OVERRIDE"
private const val CodexLoginClientIdEnvironmentVariable: String =
    "CODEX_APP_SERVER_LOGIN_CLIENT_ID"
