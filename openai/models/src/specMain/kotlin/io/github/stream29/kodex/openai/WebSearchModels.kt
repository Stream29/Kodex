package io.github.stream29.kodex.openai

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * @property reasoning Defaults to an explicit effort. Pass null to omit the key for standalone OAuth search.
 * @property commands Nullable because callers may use settings-only requests;
 * `null` means no command group is sent.
 * @property settings Nullable because hosted search settings are optional;
 * `null` means use backend defaults.
 * @property maxOutputTokens Nullable because output budget is optional; `null`
 * means use the backend default.
 */
@Serializable
public data class SearchRequest(
    public val id: String,
    public val model: OpenAiModelId,
    @EncodeDefault(EncodeDefault.Mode.ALWAYS)
    public val reasoning: Reasoning? = Reasoning(),
    public val commands: SearchCommands? = null,
    public val settings: SearchSettings? = null,
    @SerialName("max_output_tokens")
    public val maxOutputTokens: Long? = null,
)

/**
 * @property searchQuery Nullable because the search command group is optional;
 * `null` means no text searches are requested.
 * @property open Nullable because open operations are optional; `null` means no
 * pages are opened.
 * @property find Nullable because find operations are optional; `null` means no
 * in-page search is requested.
 * @property responseLength Nullable because response length is optional; `null`
 * means use the backend default.
 */
@Serializable
public data class SearchCommands(
    @SerialName("search_query")
    public val searchQuery: List<SearchQuery>? = null,
    public val open: List<OpenOperation>? = null,
    public val find: List<FindOperation>? = null,
    @SerialName("response_length")
    public val responseLength: SearchResponseLength? = null,
)

/**
 * @property recency Nullable because recency filtering is optional; `null`
 * means no recency filter is applied.
 * @property domains Nullable because domain filtering is optional; `null` means
 * no domain filter is applied.
 */
@Serializable
public data class SearchQuery(
    public val q: String,
    public val recency: Long? = null,
    public val domains: List<String>? = null,
)

/**
 * @property lineno Nullable because opening a ref can omit a target line; `null`
 * means the backend chooses the default or most relevant position.
 */
@Serializable
public data class OpenOperation(
    @SerialName("ref_id")
    public val refId: String,
    public val lineno: Long? = null,
)

@Serializable
public data class FindOperation(
    @SerialName("ref_id")
    public val refId: String,
    public val pattern: String,
)

@Serializable
public enum class SearchResponseLength {
    @SerialName("short")
    Short,

    @SerialName("medium")
    Medium,

    @SerialName("long")
    Long,
}

/**
 * @property externalWebAccess Nullable because live-web control is optional;
 * `null` means use the backend default.
 */
@Serializable
public data class SearchSettings(
    @SerialName("external_web_access")
    public val externalWebAccess: Boolean? = null,
)

/**
 * @property encryptedOutput Nullable because not every response carries encrypted
 * side-channel state; `null` means there is no encrypted payload to preserve.
 */
@Serializable
public data class SearchResponse(
    @SerialName("encrypted_output")
    public val encryptedOutput: String? = null,
    public val output: String,
)
