package io.github.stream29.kodex.openai

/** Explicit wire protocol. Only ChatGPT OAuth supports a WebSocket session. */
public enum class OpenAiResponsesProtocol {
    ChatGptOAuth,
    CodexApi,
    DeepSeekResponses,
    Unknown,
}

/**
 * Per-request upstream target describing the endpoint base URL and bearer
 * credentials used by an OpenAI transport client.
 *
 * Contains a secret [bearerToken] and must not be exposed through
 * frontend-facing contracts or diagnostic logs.
 *
 * @property baseUrl Base URL for `/models`, `/responses`, `/images`, and
 * `/alpha/search` requests.
 * @property bearerToken Bearer token sent in the `Authorization` header.
 * @property chatGptAccountId Nullable because API-key and relay providers do
 * not belong to a ChatGPT subscription account; `null` means omit the
 * `ChatGPT-Account-Id` header and Codex-specific `client_version` query
 * parameter.
 * @property accountBaseUrl Nullable because only ChatGPT OAuth providers use
 * separate `wham/` account endpoints; `null` means fall back to the client's
 * configured default account base URL.
 */
public data class ProviderTarget(
    public val baseUrl: String,
    public val bearerToken: String,
    public val chatGptAccountId: String? = null,
    public val accountBaseUrl: String? = null,
    public val protocol: OpenAiResponsesProtocol = OpenAiResponsesProtocol.Unknown,
) {
    override fun toString(): String = "ProviderTarget(protocol=$protocol)"

    init {
        require(baseUrl.isNotBlank()) { "ProviderTarget baseUrl must not be blank." }
        require(bearerToken.isNotBlank()) { "ProviderTarget bearerToken must not be blank." }
    }
}
