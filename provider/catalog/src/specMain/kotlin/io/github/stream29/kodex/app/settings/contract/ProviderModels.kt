@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.settings.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.FixedLegacyResponses
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Recorded
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.openai.CatalogModelRow
import io.github.stream29.kodex.openai.ExtraModelMetadata
import io.github.stream29.kodex.openai.ModelCatalogFailureReason
import io.github.stream29.kodex.openai.ModelCatalogRefreshOutcome
import io.github.stream29.kodex.openai.ModelCatalogSource
import io.github.stream29.kodex.openai.ModelCatalogStatus
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import io.github.stream29.kodex.openai.OpenAiSubscriptionPlan
import io.github.stream29.kodex.openai.ProviderModelOverrideRule
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.openai.enumerateCatalogModels
import io.github.stream29.kodex.openai.exactCatalogModelOrNull
import io.github.stream29.kodex.openai.validateExtraModelIds
import io.github.stream29.kodex.openai.validateModelOverrideRules
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Instant

/** Upstream authentication & wire protocol supported by `cloud_providers`. */
@Serializable
public enum class ProviderProtocol {
    @SerialName("chatgpt_oauth") ChatGptOAuth,
    @SerialName("codex_api") CodexApi,
    @SerialName("deepseek_responses") DeepSeekResponses,
    @SerialName("gemini_interactions") GeminiInteractions,
    ;

    public val isApiKey: Boolean get() = this != ChatGptOAuth
    public val defaultBaseUrl: String?
        get() = when (this) {
            DeepSeekResponses -> "https://api.deepseek.com"
            GeminiInteractions -> "https://generativelanguage.googleapis.com/v1beta"
            else -> null
        }
    public val responsesProtocol: OpenAiResponsesProtocol?
        get() = when (this) {
            ChatGptOAuth -> OpenAiResponsesProtocol.ChatGptOAuth
            CodexApi -> OpenAiResponsesProtocol.CodexApi
            DeepSeekResponses -> OpenAiResponsesProtocol.DeepSeekResponses
            GeminiInteractions -> null
        }
}

public fun ProviderProtocol.displayLabel(): String = when (this) {
    ProviderProtocol.ChatGptOAuth -> "ChatGPT OAuth"
    ProviderProtocol.CodexApi -> "Codex API"
    ProviderProtocol.DeepSeekResponses -> "DeepSeek Responses"
    ProviderProtocol.GeminiInteractions -> "Gemini Interactions"
}

public const val GeminiStorageDisclosure: String =
    "Gemini Interactions sends requests and context to Google even when storage is off. " +
        "Storage is on by default: Google retains interactions for 1 day on the free tier " +
        "and 55 days by default on paid tiers (configurable to 7, 14, 28 or 55 days). " +
        "Turning storage off uses local history instead of a remote interaction ID."

public val GeminiDefaultModel: OpenAiModelId = OpenAiModelId("gemini-4-hydrogen")

/** Capabilities that may be enabled on a provider within its protocol upper bound. */
@Serializable
public enum class ProviderCapability {
    @SerialName("llm") Llm,
    @SerialName("web_search") WebSearch,
    @SerialName("image") Image,
}

/** Allowed capability upper bound per protocol (`CodexApi` excludes `WebSearch`). */
public fun ProviderProtocol.maxCapabilities(): Set<ProviderCapability> =
    when (this) {
        ProviderProtocol.ChatGptOAuth -> setOf(
            ProviderCapability.Llm,
            ProviderCapability.WebSearch,
            ProviderCapability.Image,
        )
        ProviderProtocol.CodexApi -> setOf(
            ProviderCapability.Llm,
            ProviderCapability.Image,
        )
        ProviderProtocol.DeepSeekResponses -> setOf(ProviderCapability.Llm, ProviderCapability.WebSearch)
        ProviderProtocol.GeminiInteractions -> setOf(ProviderCapability.Llm)
    }

/** Validates a complete configuration, including a patch merged with its stored row. */
public expect fun ProviderProtocol.validateConfiguration(
    capabilities: Set<ProviderCapability>,
    strategy: ProviderCompactionStrategy,
    imageModel: String?,
    extraModelIds: List<OpenAiModelId>,
    modelOverrides: List<ProviderModelOverrideRule>,
)

/** Compaction strategy cohesive to one provider's `llm` capability. */
@Serializable
public sealed interface ProviderCompactionStrategy {
    @Serializable
    @SerialName("remote_v2")
    public data object RemoteV2 : ProviderCompactionStrategy

    @Serializable
    @SerialName("local_summary")
    public data class LocalSummary(
        /** Legacy wire data only. Local Handoff never selects or calls a summary model. */
        public val summaryModel: OpenAiModelId? = null,
    ) : ProviderCompactionStrategy

    @Serializable
    @SerialName("disabled")
    public data object Disabled : ProviderCompactionStrategy
}

/** Health state projected for a provider (never exposes raw secrets or refresh tokens). */
@Serializable
public enum class ProviderHealth {
    @SerialName("active") Active,
    @SerialName("refresh_failed") RefreshFailed,
}

/** Public masked projection of one Postgres-managed provider in `cloud_providers`. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
public data class ProviderSummary(
    public val id: String,
    public val label: String,
    public val protocol: ProviderProtocol,
    public val capabilities: Set<ProviderCapability>,
    public val compactionStrategy: ProviderCompactionStrategy,
    public val baseUrl: String? = null,
    public val apiKeyMasked: String? = null,
    public val imageModel: String? = null,
    public val extraModelIds: List<OpenAiModelId> = emptyList(),
    public val modelOverrides: List<ProviderModelOverrideRule> = emptyList(),
    public val accountId: String? = null,
    public val email: String? = null,
    public val planType: OpenAiSubscriptionPlan? = null,
    public val health: ProviderHealth = ProviderHealth.Active,
    public val lastError: String? = null,
    public val lastRefreshAt: Instant? = null,
    public val updatedAt: Instant,
    public val geminiStore: Boolean? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) public val owner: ResourceOwner? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) public val readOnly: Boolean = false,
) {
    init {
        require(id.isNotBlank()) { "Provider id must not be blank." }
        require(label.isNotBlank()) { "Provider label must not be blank." }
        protocol.validateConfiguration(capabilities, compactionStrategy, imageModel, extraModelIds, modelOverrides)
        require(baseUrl == null || baseUrl.isNotBlank()) { "Provider baseUrl must be null or non-blank." }
        require(imageModel == null || imageModel.isNotBlank()) { "Provider imageModel must be null or non-blank." }
        require(accountId == null || accountId.isNotBlank()) { "Provider accountId must be null or non-blank." }
        require(email == null || email.isNotBlank()) { "Provider email must be null or non-blank." }
    }
}

/**
 * Per-provider snapshot. [baseModels] contains only remote members, enriched but not overridden.
 * Gemini base rows are selectable candidates, not proof of tool support.
 * [effectiveExtraModelIds] is non-null only when this provider has a live LLM catalog connection
 * and lists configured extra IDs not suppressed by remote rows (or filtered-out Google names).
 * Effective published models are derived via [ProviderCatalogEntry.models] and [ProviderCatalogEntry.catalogRows].
 * Search-only connections expose the remote row count in [catalogStatus] but no [baseModels].
 */
@Serializable
public data class ProviderCatalogEntry(
    public val provider: ProviderSummary,
    public val baseModels: List<ModelInfo>,
    public val catalogStatus: ModelCatalogStatus,
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val effectiveExtraModelIds: List<OpenAiModelId>? = null,
    /** Candidate from the current remote catalog, not proof of search access. */
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val webSearchModel: OpenAiModelId? = null,
    /** Online fields used for active extra IDs only. The keys never establish membership. */
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val extraModelMetadata: Map<OpenAiModelId, ExtraModelMetadata> = emptyMap(),
)

/** Explains the absence of a search candidate without treating a failed refresh as an empty list. */
public fun ModelCatalogStatus.webSearchUnavailableReason(): String {
    val attempt = lastAttempt
    return when {
        attempt?.failureReason == ModelCatalogFailureReason.AuthUnavailable -> "Provider credentials are unavailable."
        source == ModelCatalogSource.Remote && modelCount == 0 -> "The remote model list is empty."
        source == ModelCatalogSource.Remote -> "No compatible Web search model in the remote catalog."
        refreshing -> "Loading the remote model list."
        attempt != null && !attempt.succeeded -> {
            val reason = attempt.httpStatus?.let { "HTTP $it" } ?: attempt.failureReason?.name ?: "unknown error"
            "Initial model list refresh failed ($reason)."
        }
        else -> "The remote model list has not been fetched."
    }
}

public fun List<ProviderCatalogEntry>.llmProviderFor(providerId: String): ProviderCatalogEntry? =
    firstOrNull { it.provider.id == providerId && ProviderCapability.Llm in it.provider.capabilities }

public fun List<ProviderCatalogEntry>.responsesProviderFor(providerId: String): ProviderCatalogEntry? =
    llmProviderFor(providerId)?.takeIf { it.provider.protocol.responsesProtocol != null }

/** True when this snapshot represents a connected LLM provider with an active catalog store. */
public val ProviderCatalogEntry.isLlmCatalogConnected: Boolean
    get() = effectiveExtraModelIds != null && ProviderCapability.Llm in provider.capabilities

/** Search-only providers can explicitly load their catalog without becoming LLM providers. */
public val ProviderCatalogEntry.canRefreshCatalog: Boolean
    get() = if (ProviderCapability.Llm in provider.capabilities) isLlmCatalogConnected
    else ProviderCapability.WebSearch in provider.capabilities && provider.health == ProviderHealth.Active &&
        (!provider.protocol.isApiKey || (provider.apiKeyMasked != null && provider.baseUrl != null))

/** Pure remote models eligible for this connected LLM snapshot (empty until a complete remote fetch succeeds). */
public val ProviderCatalogEntry.remoteModels: List<ModelInfo>
    get() = if (isLlmCatalogConnected && catalogStatus.source == ModelCatalogSource.Remote) baseModels else emptyList()

/** Effective base catalog rows paired with provenance (remote first, then effective extra IDs), without overrides. */
public val ProviderCatalogEntry.baseCatalogRows: List<CatalogModelRow>
    get() = if (!isLlmCatalogConnected) emptyList()
    else enumerateCatalogModels(remoteModels, effectiveExtraModelIds, provider.protocol.responsesProtocol, extraModelMetadata)

/** Effective published catalog rows paired with provenance and [ProviderSummary.modelOverrides] applied once. */
public val ProviderCatalogEntry.catalogRows: List<CatalogModelRow>
    get() = if (!isLlmCatalogConnected) emptyList()
    else enumerateCatalogModels(
        remoteModels, effectiveExtraModelIds, provider.protocol.responsesProtocol, extraModelMetadata, provider.modelOverrides,
    )

/** Effective published models derived from [catalogRows] with [ProviderSummary.modelOverrides] applied once. */
public val ProviderCatalogEntry.models: List<ModelInfo>
    get() = catalogRows.map { it.model }

/** Exact effective non-disabled row lookup (remote first, then effective extra IDs) with [ProviderSummary.modelOverrides] applied once. */
public fun ProviderCatalogEntry.exactCatalogRow(
    model: OpenAiModelId,
): CatalogModelRow? {
    if (!isLlmCatalogConnected) return null
    return exactCatalogModelOrNull(
        remoteModels,
        effectiveExtraModelIds,
        model,
        provider.protocol.responsesProtocol,
        extraModelMetadata,
        provider.modelOverrides,
    )
}

/** Resolves [model] strictly against exact effective rows (never fabricating 272k or prefix matches for admission). */
public fun ProviderCatalogEntry.resolveModel(model: OpenAiModelId): ModelInfo =
    exactCatalogRow(model)?.model ?: ModelInfo(model, model.value)

/** Returns the exact effective model with overrides applied, or `null` if [model] is not eligible in this snapshot. */
public fun ProviderCatalogEntry.effectiveModelOrNull(model: OpenAiModelId): ModelInfo? =
    exactCatalogRow(model)?.model

public expect fun ProviderCatalogEntry.availableReasoningEfforts(model: OpenAiModelId): List<ReasoningEffort.Known>
public expect fun ProviderCatalogEntry.availableServiceTiers(model: OpenAiModelId): List<ServiceTier>

/**
 * One exact effective row and its protocol capabilities. Gemini always permits server-default
 * thinking unless the row is disabled. [serverDefaultHint] preserves the unoverridden Gemini
 * remote metadata default without being rewritten by user defaults or clears.
 */
public class ProviderModelPickerRow internal constructor(
    internal val provider: ProviderSummary,
    public val row: CatalogModelRow,
    public val efforts: List<ReasoningEffort.Known>,
    public val tiers: List<ServiceTier>,
    public val serverDefaultHint: ReasoningEffort? = null,
) {
    public val selectable: Boolean
        get() = !row.disabled && (provider.protocol == ProviderProtocol.GeminiInteractions || efforts.isNotEmpty())
}

/** Preserves [catalogRows] order, including disabled or unselectable rows needed for runtime labels. */
public expect fun ProviderCatalogEntry.modelPickerRows(): List<ProviderModelPickerRow>

/**
 * Runtime hint: the effective new-session Responses default effort, or Gemini's effective
 * default effort (rule override when in range, or remote base default when unoverridden).
 * Never grants effort candidates; see [ProviderModelPickerRow.serverDefaultHint] for the
 * unoverridden Gemini remote default.
 */
public expect val ProviderModelPickerRow.defaultEffort: ReasoningEffort?

/**
 * Static reason why a cloud LLM selection is blocked on the current visible catalog snapshot.
 * Missing and invisible provider IDs collapse to [ProviderUnavailable] to avoid leaking hidden resources.
 */
public enum class LlmBlockReason {
    ProviderUnavailable,
    LlmDisabled,
    CatalogDisconnected,
    ProtocolMismatch,
    LegacyFieldUnset,
    ModelMissing,
    RowIneligible,
    ParameterUnsupported,
}

/**
 * Non-wire static admission result for one cloud LLM selection against a caller-visible snapshot.
 * [Ready] certifies static configuration and catalog eligibility only, never upstream reachability
 * or command acceptance.
 */
public sealed interface LlmAdmission<out C : LlmConfig.Structured> {
    public data class Ready<out C : LlmConfig.Structured>(
        public val config: C,
        public val row: CatalogModelRow,
    ) : LlmAdmission<C>

    public data object Pending : LlmAdmission<Nothing>

    public data object Unknown : LlmAdmission<Nothing>

    public data class Blocked(public val reason: LlmBlockReason) : LlmAdmission<Nothing>
}

/** Non-wire failure reason for validating one Responses selection against an already resolved row. */
public enum class ResponsesRowFailure {
    RowIneligible,
    ProtocolMismatch,
    LegacyEffortInvalid,
    LegacyTierUnsupported,
    ParameterUnsupported,
}

/** Non-wire outcome of validating one Responses selection against an exact [CatalogModelRow]. */
public sealed interface ResponsesRowResult {
    public data class Admitted(public val config: LlmConfig.Responses) : ResponsesRowResult

    public data class Rejected(public val reason: ResponsesRowFailure) : ResponsesRowResult
}

/** Non-wire failure reason for validating one Gemini selection against an already resolved row. */
public enum class GeminiRowFailure {
    ThinkingLevelUnsupported,
}

/** Non-wire outcome of validating one Gemini selection against an exact [CatalogModelRow]. */
public sealed interface GeminiRowResult {
    public data class Admitted(public val config: LlmConfig.Gemini) : GeminiRowResult

    public data class Rejected(public val reason: GeminiRowFailure) : GeminiRowResult
}

/**
 * Validates a Responses selection against an exact already-effective [row] and [protocol]
 * without re-applying overrides. Checks API, text, and required image support before mapping
 * protocol family, normalized effort, and service tier.
 */
public expect fun admitResponsesRow(
    recorded: Recorded<LlmConfig.Responses, FixedLegacyResponses>,
    protocol: OpenAiResponsesProtocol,
    row: CatalogModelRow,
    requireImage: Boolean = false,
): ResponsesRowResult

/** Validates a Gemini selection against an exact already-effective [row] without re-applying overrides. */
public expect fun admitGeminiRow(
    config: LlmConfig.Gemini,
    row: CatalogModelRow,
): GeminiRowResult

/**
 * Evaluates static admission for [config] against this snapshot using `exactCatalogRow`.
 * ACP selections are not cloud catalog members and return [LlmBlockReason.ProtocolMismatch].
 */
public expect fun ProviderCatalogEntry.admit(config: LlmConfig): LlmAdmission<LlmConfig.Structured>

/**
 * Evaluates static admission for [config] against a caller-visible catalog snapshot.
 * Missing and invisible provider IDs return [LlmBlockReason.ProviderUnavailable];
 * visible non-LLM providers return [LlmBlockReason.LlmDisabled].
 */
public expect fun List<ProviderCatalogEntry>.admit(config: LlmConfig): LlmAdmission<LlmConfig.Structured>

/** Checks a complete selection against this exact snapshot. ACP is not a cloud catalog member. */
public expect fun ProviderCatalogEntry.accepts(config: LlmConfig): Boolean

/** Suggests a remote selection only. Never use as a fallback for an unavailable selection. */
public expect fun ProviderCatalogEntry.recommend(forTitle: Boolean = false): LlmConfig.Structured?

/**
 * Evaluates static admission for a legacy Responses settings reference against this snapshot.
 *
 * @param effort Explicit legacy effort, or `null` to resolve the purpose default lazily on the exact row.
 * @param tier Explicit special tier, or `null` for standard routing.
 */
public expect fun ProviderCatalogEntry.admitLegacyResponses(
    providerId: String,
    model: OpenAiModelId,
    effort: ReasoningEffort?,
    tier: ServiceTier?,
    forTitle: Boolean,
): LlmAdmission<LlmConfig.Responses>

/**
 * Evaluates static admission for a legacy Responses settings reference against a caller-visible snapshot.
 *
 * @param effort Explicit legacy effort, or `null` to resolve the purpose default lazily on the exact row.
 * @param tier Explicit special tier, or `null` for standard routing.
 */
public expect fun List<ProviderCatalogEntry>.admitLegacyResponses(
    providerId: String,
    model: OpenAiModelId,
    effort: ReasoningEffort?,
    tier: ServiceTier?,
    forTitle: Boolean,
): LlmAdmission<LlmConfig.Responses>

/** Evaluates static admission for fixed legacy Responses history against this snapshot. */
public expect fun ProviderCatalogEntry.admitLegacyResponses(legacy: FixedLegacyResponses): LlmAdmission<LlmConfig.Responses>

/** Evaluates static admission for fixed legacy Responses history against a caller-visible snapshot. */
public expect fun List<ProviderCatalogEntry>.admitLegacyResponses(legacy: FixedLegacyResponses): LlmAdmission<LlmConfig.Responses>

/**
 * Read a legacy settings reference after resolving its layer and rejecting unset fields.
 * Null effort requests the original purpose's default on this row; null tier means standard routing.
 *
 * @param effort Explicit legacy effort, or `null` to resolve the purpose default lazily on the exact row.
 * @param tier Explicit special tier, or `null` for standard routing.
 * @return Resolved config when [admitLegacyResponses] is [LlmAdmission.Ready]; `null` otherwise.
 */
public expect fun ProviderCatalogEntry.resolveLegacyResponses(
    providerId: String,
    model: OpenAiModelId,
    effort: ReasoningEffort?,
    tier: ServiceTier?,
    forTitle: Boolean,
): LlmConfig.Responses?

/**
 * Fixed history has no inherited fields. Only this provider's protocol can identify its family.
 *
 * @return Resolved config when [admitLegacyResponses] is [LlmAdmission.Ready]; `null` otherwise.
 */
public expect fun ProviderCatalogEntry.resolveLegacyResponses(legacy: FixedLegacyResponses): LlmConfig.Responses?

/** Global cloud tool routing configuration (`null` means disabled). */
@Serializable
public data class ToolRoutingSettings(
    public val webSearchProviderId: String? = null,
    public val imageProviderId: String? = null,
) {
    init {
        require(webSearchProviderId == null || webSearchProviderId.isNotBlank()) {
            "webSearchProviderId must be null or non-blank."
        }
        require(imageProviderId == null || imageProviderId.isNotBlank()) {
            "imageProviderId must be null or non-blank."
        }
    }
}

/** Explicit whole-value replacement for a provider's optional image model (`value = null` clears it). */
@Serializable
public data class ProviderImageModelPatch(
    public val value: String? = null,
) {
    init {
        require(value == null || value.isNotBlank()) { "Provider imageModel must be null or non-blank." }
    }
}

/** G90 keeps the original route and defaults omitted protocol to CodexApi. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
public data class UpsertApiKeyProviderRequest(
    public val id: String? = null,
    public val label: String,
    public val protocol: ProviderProtocol = ProviderProtocol.CodexApi,
    public val baseUrl: String? = null,
    /** Required when creating; optional (null/omitted) when updating to keep existing API key. */
    public val apiKey: String? = null,
    public val capabilities: Set<ProviderCapability> = setOf(ProviderCapability.Llm),
    public val compactionStrategy: ProviderCompactionStrategy = if (protocol == ProviderProtocol.GeminiInteractions) {
        ProviderCompactionStrategy.Disabled
    } else ProviderCompactionStrategy.LocalSummary(),
    public val imageModel: String? = null,
    public val extraModelIds: List<OpenAiModelId> = emptyList(),
    public val modelOverrides: List<ProviderModelOverrideRule> = emptyList(),
    /** Omit to default on creation; on update omission preserves the stored value. */
    public val geminiStore: Boolean? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) public val scope: ResourceScope? = null,
) {
    init {
        require(id == null || id.isNotBlank()) { "Provider id must be null or non-blank." }
        require(label.isNotBlank()) { "Provider label must not be blank." }
        require(protocol.isApiKey) { "An API key protocol is required." }
        require(!(baseUrl ?: protocol.defaultBaseUrl).isNullOrBlank()) { "Provider baseUrl must not be blank." }
        if (protocol == ProviderProtocol.GeminiInteractions) {
            require(baseUrl == null || baseUrl.trim() == protocol.defaultBaseUrl) {
                "Gemini Interactions uses a fixed Google endpoint; Vertex AI and proxies are not supported."
            }
        } else {
            require(geminiStore == null) { "Interaction storage is only configurable for Gemini Interactions." }
        }
        require(id != null || !apiKey.isNullOrBlank()) { "An API key is required on creation." }
        require(apiKey == null || apiKey.isNotBlank()) { "API key must not be blank." }
        protocol.validateConfiguration(capabilities, compactionStrategy, imageModel, extraModelIds, modelOverrides)
    }

    public val resolvedBaseUrl: String get() = requireNotNull(baseUrl ?: protocol.defaultBaseUrl).trim()
    override fun toString(): String = "UpsertApiKeyProviderRequest(id=$id, protocol=$protocol)"
}

/** G91 replaces each supplied field as a whole; null leaves the stored field unchanged. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
public data class UpdateProviderRequest(
    public val id: String,
    public val label: String? = null,
    public val baseUrl: String? = null,
    public val apiKey: String? = null,
    public val capabilities: Set<ProviderCapability>? = null,
    public val compactionStrategy: ProviderCompactionStrategy? = null,
    public val imageModel: ProviderImageModelPatch? = null,
    public val extraModelIds: List<OpenAiModelId>? = null,
    public val modelOverrides: List<ProviderModelOverrideRule>? = null,
    public val geminiStore: Boolean? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) public val scope: ResourceScope? = null,
) {
    init {
        require(id.isNotBlank()) { "Provider id must not be blank." }
        require(label == null || label.isNotBlank()) { "Provider label must be null or non-blank." }
        require(baseUrl == null || baseUrl.isNotBlank()) { "Provider baseUrl must be null or non-blank." }
        require(capabilities == null || capabilities.isNotEmpty()) { "Provider capabilities must not be empty." }
        require(apiKey == null || apiKey.isNotBlank()) { "API key must not be blank." }
        extraModelIds?.let(::validateExtraModelIds)
        modelOverrides?.let(::validateModelOverrideRules)
    }

    override fun toString(): String = "UpdateProviderRequest(id=$id)"
}

/** Result of testing a provider's `/models` endpoint connectivity. */
@Serializable
public data class TestProviderConnectionResult(
    public val ok: Boolean,
    public val modelCount: Int = 0,
    public val latencyMs: Long = 0L,
    public val message: String? = null,
    /** Only a successful Gemini refresh reports its candidate count, which may be zero. */
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val catalogOutcome: ModelCatalogRefreshOutcome? = null,
)

/** Explicit unavailability projection when a session's bound execution target was deleted or disabled. */
@Serializable
public sealed interface ExecutionUnavailableReason {
    @Serializable
    @SerialName("provider_unavailable")
    public data class ProviderUnavailable(
        public val providerId: String,
    ) : ExecutionUnavailableReason

    @Serializable
    @SerialName("acp_client_unavailable")
    public data class AcpClientUnavailable(
        public val clientConfigId: String,
    ) : ExecutionUnavailableReason
}
