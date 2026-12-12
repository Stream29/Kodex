@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.settings.contract

import io.github.stream29.kodex.openai.ModelCatalogStatus
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiSubscriptionPlan
import io.github.stream29.kodex.openai.ProviderModelOverrideRule
import io.github.stream29.kodex.openai.applyModelOverrides
import io.github.stream29.kodex.openai.resolveModelInfo
import io.github.stream29.kodex.openai.validateExtraModelIds
import io.github.stream29.kodex.openai.validateModelOverrideRules
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Instant

/** Upstream authentication & wire protocol supported by `cloud_providers`. */
@Serializable
public enum class ProviderProtocol {
    @SerialName("chatgpt_oauth") ChatGptOAuth,
    @SerialName("codex_api") CodexApi,
}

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
    }

/** Compaction strategy cohesive to one provider's `llm` capability. */
@Serializable
public sealed interface ProviderCompactionStrategy {
    @Serializable
    @SerialName("remote_v2")
    public data object RemoteV2 : ProviderCompactionStrategy

    @Serializable
    @SerialName("local_summary")
    public data class LocalSummary(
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
    public val generation: Long = 0L,
    public val updatedAt: Instant,
) {
    init {
        require(id.isNotBlank()) { "Provider id must not be blank." }
        require(label.isNotBlank()) { "Provider label must not be blank." }
        require(capabilities.isNotEmpty()) { "Provider must enable at least one capability." }
        require(capabilities.all { it in protocol.maxCapabilities() }) {
            "Capabilities $capabilities exceed protocol $protocol upper bound ${protocol.maxCapabilities()}."
        }
        require(baseUrl == null || baseUrl.isNotBlank()) { "Provider baseUrl must be null or non-blank." }
        require(imageModel == null || imageModel.isNotBlank()) { "Provider imageModel must be null or non-blank." }
        require(accountId == null || accountId.isNotBlank()) { "Provider accountId must be null or non-blank." }
        require(email == null || email.isNotBlank()) { "Provider email must be null or non-blank." }
        require(generation >= 0L) { "Provider generation must be non-negative." }
        validateExtraModelIds(extraModelIds)
        validateModelOverrideRules(modelOverrides)
    }
}

/**
 * Per-provider isolated model catalog snapshot carrying base models on the wire.
 * Effective published models are derived via [ProviderCatalogEntry.models].
 */
@Serializable
public data class ProviderCatalogEntry(
    public val provider: ProviderSummary,
    public val baseModels: List<ModelInfo>,
    public val catalogStatus: ModelCatalogStatus,
)

/** Effective published models derived by applying [ProviderSummary.modelOverrides] to [ProviderCatalogEntry.baseModels]. */
public val ProviderCatalogEntry.models: List<ModelInfo>
    get() = baseModels.map { applyModelOverrides(provider.modelOverrides, it) }

/** Resolves [model] against [ProviderCatalogEntry.baseModels] and applies [ProviderSummary.modelOverrides] to the requested slug. */
public fun ProviderCatalogEntry.resolveModel(model: OpenAiModelId): ModelInfo =
    resolveModelInfo(baseModels, model, provider.modelOverrides)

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

/** Request to create or update a `CodexApi` relay provider. */
@Serializable
public data class UpsertCodexApiProviderRequest(
    public val id: String? = null,
    /** Required when updating an existing provider (`id != null`) for optimistic CAS concurrency. */
    public val expectedGeneration: Long? = null,
    public val label: String,
    public val baseUrl: String,
    /** Required when creating; optional (null/omitted) when updating to keep existing API key. */
    public val apiKey: String? = null,
    public val capabilities: Set<ProviderCapability> = setOf(ProviderCapability.Llm),
    public val compactionStrategy: ProviderCompactionStrategy = ProviderCompactionStrategy.LocalSummary(),
    public val imageModel: String? = null,
    public val extraModelIds: List<OpenAiModelId> = emptyList(),
    public val modelOverrides: List<ProviderModelOverrideRule> = emptyList(),
) {
    init {
        require(id == null || id.isNotBlank()) { "Provider id must be null or non-blank." }
        require(expectedGeneration == null || expectedGeneration >= 0L) {
            "Provider expectedGeneration must be non-negative."
        }
        require(id == null || expectedGeneration != null) {
            "Updating an existing CodexApi provider requires expectedGeneration."
        }
        require(label.isNotBlank()) { "Provider label must not be blank." }
        require(baseUrl.isNotBlank()) { "Provider baseUrl must not be blank." }
        require(capabilities.isNotEmpty()) { "Provider must enable at least one capability." }
        require(capabilities.all { it in ProviderProtocol.CodexApi.maxCapabilities() }) {
            "CodexApi provider capabilities must be a subset of ${ProviderProtocol.CodexApi.maxCapabilities()}."
        }
        validateExtraModelIds(extraModelIds)
        validateModelOverrideRules(modelOverrides)
    }
}

/** Request to update mutable configuration of an existing provider (OAuth or CodexApi) with CAS. */
@Serializable
public data class UpdateProviderRequest(
    public val id: String,
    public val expectedGeneration: Long,
    public val label: String? = null,
    public val baseUrl: String? = null,
    public val apiKey: String? = null,
    public val capabilities: Set<ProviderCapability>? = null,
    public val compactionStrategy: ProviderCompactionStrategy? = null,
    public val imageModel: ProviderImageModelPatch? = null,
    public val extraModelIds: List<OpenAiModelId>? = null,
    public val modelOverrides: List<ProviderModelOverrideRule>? = null,
) {
    init {
        require(id.isNotBlank()) { "Provider id must not be blank." }
        require(expectedGeneration >= 0L) { "Provider expectedGeneration must be non-negative." }
        require(label == null || label.isNotBlank()) { "Provider label must be null or non-blank." }
        require(baseUrl == null || baseUrl.isNotBlank()) { "Provider baseUrl must be null or non-blank." }
        require(capabilities == null || capabilities.isNotEmpty()) { "Provider capabilities must not be empty." }
        extraModelIds?.let(::validateExtraModelIds)
        modelOverrides?.let(::validateModelOverrideRules)
    }
}

/** Result of testing a provider's `/models` endpoint connectivity. */
@Serializable
public data class TestProviderConnectionResult(
    public val ok: Boolean,
    public val modelCount: Int = 0,
    public val latencyMs: Long = 0L,
    public val message: String? = null,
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
