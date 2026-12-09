package io.github.stream29.kodex.openai

import kotlinx.serialization.Serializable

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
) {
    init {
        require(baseUrl.isNotBlank()) { "ProviderTarget baseUrl must not be blank." }
        require(bearerToken.isNotBlank()) { "ProviderTarget bearerToken must not be blank." }
    }
}

/**
 * User-configured custom model specification for a provider, optionally
 * supplying or overriding context-window metadata.
 *
 * @property id Model identifier exposed by or requested from the provider.
 * @property contextWindowTokens Nullable because a custom model may rely on
 * built-in or remote metadata for its nominal context window; `null` means do
 * not override the resolved context window.
 * @property effectiveContextWindowPercent Nullable because a custom model may
 * use the default or catalog-provided usable window fraction; `null` means do
 * not override the effective context window percentage.
 */
@Serializable
public data class CustomModelSpec(
    public val id: String,
    public val contextWindowTokens: Long? = null,
    public val effectiveContextWindowPercent: Long? = null,
) {
    init {
        require(id.isNotBlank()) { "CustomModelSpec id must not be blank." }
        require(contextWindowTokens == null || contextWindowTokens > 0L) {
            "CustomModelSpec contextWindowTokens must be positive."
        }
        require(effectiveContextWindowPercent == null || effectiveContextWindowPercent in 1L..100L) {
            "CustomModelSpec effectiveContextWindowPercent must be within 1..100."
        }
    }
}
