package io.github.stream29.kodex.openai.client.contract

import io.github.stream29.kodex.openai.OpenAiAuthorizationCodeExchange
import io.github.stream29.kodex.openai.OpenAiDeviceCodeChallenge
import io.github.stream29.kodex.openai.OpenAiDeviceCodePoll
import io.github.stream29.kodex.openai.OpenAiLoginResult
import io.github.stream29.kodex.openai.OpenAiSubscriptionTokenRefresh
import io.github.stream29.kodex.openai.OpenAiSubscriptionTokens
import kotlinx.coroutines.CancellationException
import kotlinx.io.IOException
import kotlinx.serialization.SerializationException

/** OAuth transport for signing in to an OpenAI ChatGPT subscription. */
public interface OpenAiLoginClient : AutoCloseable {
    /** Requests a fresh OAuth 2.0 Device Code challenge from OpenAI's deviceauth endpoint. */
    public suspend fun requestDeviceCode(): OpenAiLoginResult<OpenAiDeviceCodeChallenge> =
        throw UnsupportedOperationException("Device code login is not implemented.")

    /**
     * Polls OpenAI's deviceauth token endpoint once for user completion.
     * HTTP 403/404 maps to [OpenAiDeviceCodePoll.Pending]; HTTP 408/429/5xx and explicit
     * transient transport failures map to [OpenAiDeviceCodePoll.TransientFailure] (carrying any
     * valid `Retry-After` directive); other non-2xx responses return [OpenAiLoginResult.Failure];
     * HTTP 2xx decodes [OpenAiDeviceCodePoll.Authorized] for [exchangeAuthorizationCode].
     * Coroutine cancellation and 2xx decoding failures propagate as exceptions.
     */
    public suspend fun pollDeviceCodeAuthorization(
        challenge: OpenAiDeviceCodeChallenge,
    ): OpenAiLoginResult<OpenAiDeviceCodePoll> =
        throw UnsupportedOperationException("Device code polling is not implemented.")

    /**
     * Exchanges an authorization code and its PKCE verifier for complete
     * subscription tokens. A non-successful HTTP response is returned as
     * [OpenAiLoginResult.Failure] so callers do not need to catch a provider
     * exception.
     *
     * @throws IllegalArgumentException if a field in [request] is blank.
     * @throws IOException if the request cannot obtain an HTTP response.
     * @throws SerializationException if a successful response cannot be
     * decoded as [OpenAiSubscriptionTokens].
     * @throws CancellationException if the caller's coroutine is cancelled.
     */
    public suspend fun exchangeAuthorizationCode(
        request: OpenAiAuthorizationCodeExchange,
    ): OpenAiLoginResult<OpenAiSubscriptionTokens>

    /**
     * Refreshes a subscription token set and returns only the rotated fields.
     * A non-successful HTTP response is returned as
     * [OpenAiLoginResult.Failure] so callers do not need to catch a provider
     * exception.
     *
     * @throws IllegalArgumentException if [refreshToken] is blank.
     * @throws IOException if the request cannot obtain an HTTP response.
     * @throws SerializationException if a successful response cannot be
     * decoded as [OpenAiSubscriptionTokenRefresh].
     * @throws CancellationException if the caller's coroutine is cancelled.
     */
    public suspend fun refreshSubscriptionTokens(
        refreshToken: String,
    ): OpenAiLoginResult<OpenAiSubscriptionTokenRefresh>

    /** Releases transport resources owned by this client, if any. */
    override fun close(): Unit = Unit
}
