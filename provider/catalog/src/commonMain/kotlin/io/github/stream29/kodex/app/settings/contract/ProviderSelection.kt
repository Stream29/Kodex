package io.github.stream29.kodex.app.settings.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.FixedLegacyResponses
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.cli.sessiontitle.DefaultSessionTitleModel
import io.github.stream29.kodex.openai.CatalogModelRow
import io.github.stream29.kodex.openai.ModelCatalogRowSource
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ProviderModelOverrideRule
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.openai.availableReasoningEfforts
import io.github.stream29.kodex.openai.availableServiceTiers
import io.github.stream29.kodex.openai.isResponsesEligible
import io.github.stream29.kodex.openai.normalizeEffort
import io.github.stream29.kodex.openai.validateExtraModelIds
import io.github.stream29.kodex.openai.validateGeminiExtraModelIds
import io.github.stream29.kodex.openai.validateModelOverrideRules

private data class ResponsesRecommendationDefaults(
    val model: OpenAiModelId,
    val effort: ReasoningEffort.Known,
)

private val NewSessionResponsesDefaults = ResponsesRecommendationDefaults(
    model = OpenAiModelId("gpt-6.2-sol"),
    effort = ReasoningEffort.Medium,
)

private val SessionTitleResponsesDefaults = ResponsesRecommendationDefaults(
    model = DefaultSessionTitleModel,
    effort = ReasoningEffort.Low,
)

private val DeepSeekRecommendedModel = OpenAiModelId("deepseek-flash")

private val ProviderProtocol.isCodex: Boolean
    get() = this == ProviderProtocol.ChatGptOAuth || this == ProviderProtocol.CodexApi

private fun responsesDefaults(forTitle: Boolean): ResponsesRecommendationDefaults =
    if (forTitle) SessionTitleResponsesDefaults else NewSessionResponsesDefaults

public actual fun ProviderProtocol.validateConfiguration(
    capabilities: Set<ProviderCapability>,
    strategy: ProviderCompactionStrategy,
    imageModel: String?,
    extraModelIds: List<OpenAiModelId>,
    modelOverrides: List<ProviderModelOverrideRule>,
) {
    val allowed = maxCapabilities()
    require(capabilities.isNotEmpty() && allowed.containsAll(capabilities)) {
        "Provider capabilities must be a non-empty subset of $allowed for $this."
    }
    require(imageModel == null || (ProviderCapability.Image in allowed && imageModel.isNotBlank())) {
        "Invalid image model for $this."
    }
    require(this != ProviderProtocol.DeepSeekResponses || strategy != ProviderCompactionStrategy.RemoteV2) {
        "DeepSeek Responses does not support remote compaction."
    }
    if (this == ProviderProtocol.GeminiInteractions) {
        require(strategy == ProviderCompactionStrategy.Disabled) { "Gemini Interactions does not support provider compaction." }
        validateGeminiExtraModelIds(extraModelIds)
    } else {
        validateExtraModelIds(extraModelIds)
    }
    if (strategy is ProviderCompactionStrategy.LocalSummary) {
        require(strategy.summaryModel?.value?.isBlank() != true) { "Legacy summary model must not be blank." }
    }
    validateModelOverrideRules(modelOverrides)
}

public actual fun ProviderCatalogEntry.availableReasoningEfforts(model: OpenAiModelId): List<ReasoningEffort.Known> {
    if (!isLlmCatalogConnected) return emptyList()
    val row = exactCatalogRow(model) ?: return emptyList()
    return if (provider.protocol == ProviderProtocol.GeminiInteractions) {
        row.model.availableReasoningEfforts()
    } else {
        provider.protocol.responsesProtocol?.let { protocol ->
            if (!row.model.isResponsesEligible(protocol, row.source)) emptyList()
            else row.model.availableReasoningEfforts(protocol, row.source)
        }.orEmpty()
    }
}

public actual fun ProviderCatalogEntry.availableServiceTiers(model: OpenAiModelId): List<ServiceTier> {
    if (!isLlmCatalogConnected) return emptyList()
    val protocol = provider.protocol.responsesProtocol ?: return emptyList()
    val row = exactCatalogRow(model) ?: return emptyList()
    if (!row.model.isResponsesEligible(protocol, row.source)) return emptyList()
    return row.model.availableServiceTiers(protocol, row.source)
}

public actual fun ProviderCatalogEntry.modelPickerRows(): List<ProviderModelPickerRow> =
    baseCatalogRows.map { provider.pickerRow(it) }

private fun ProviderSummary.pickerRow(row: CatalogModelRow): ProviderModelPickerRow {
    if (protocol == ProviderProtocol.GeminiInteractions) {
        return ProviderModelPickerRow(this, row, row.model.availableReasoningEfforts(), emptyList())
    }
    val responses = checkNotNull(protocol.responsesProtocol)
    if (!row.model.isResponsesEligible(responses, row.source)) {
        return ProviderModelPickerRow(this, row, emptyList(), emptyList())
    }
    return ProviderModelPickerRow(
        this, row,
        row.model.availableReasoningEfforts(responses, row.source),
        row.model.availableServiceTiers(responses, row.source),
    )
}

public actual val ProviderModelPickerRow.defaultEffort: ReasoningEffort?
    get() = if (provider.protocol == ProviderProtocol.GeminiInteractions) {
        if (row.source == ModelCatalogRowSource.Remote) row.model.defaultReasoningLevel else null
    } else {
        defaultResponsesEffort(forTitle = false)
    }

private fun ProviderModelPickerRow.defaultResponsesEffort(forTitle: Boolean): ReasoningEffort.Known? {
    val protocol = provider.protocol.responsesProtocol ?: return null
    val deepSeek = provider.protocol == ProviderProtocol.DeepSeekResponses
    val defaults = responsesDefaults(forTitle)
    val requested = when (row.source) {
        ModelCatalogRowSource.Configured -> if (deepSeek) null else ReasoningEffort.Medium
        ModelCatalogRowSource.Remote -> {
            val productDefault = defaults.effort.takeIf {
                !deepSeek && row.model.slug == defaults.model && it in efforts
            }
            productDefault ?: row.model.defaultReasoningLevel ?: if (deepSeek) null else efforts.singleOrNull()
        }
    }
    return requested?.let(protocol::normalizeEffort)
        ?.let { it as? ReasoningEffort.Known }
        ?.takeIf { it in efforts }
}

private fun ProviderModelPickerRow.buildResponsesConfig(
    effort: ReasoningEffort.Known,
    tier: ServiceTier?,
): LlmConfig.Responses? {
    if (effort !in efforts) return null
    return when (provider.protocol) {
        ProviderProtocol.ChatGptOAuth, ProviderProtocol.CodexApi -> {
            if (tier != null && tier !in tiers) return null
            LlmConfig.Codex(provider.id, row.model.slug, effort, tier)
        }
        ProviderProtocol.DeepSeekResponses -> {
            if (tier != null) return null
            LlmConfig.DeepSeek(provider.id, row.model.slug, effort)
        }
        ProviderProtocol.GeminiInteractions -> null
    }
}

public actual fun ProviderCatalogEntry.accepts(config: LlmConfig): Boolean {
    if (!isLlmCatalogConnected) return false
    return when (config) {
        is LlmConfig.Acp -> false
        is LlmConfig.Gemini -> {
            if (config.providerId != provider.id || provider.protocol != ProviderProtocol.GeminiInteractions) return false
            val row = exactCatalogRow(config.model) ?: return false
            config.thinkingLevel == null || config.thinkingLevel in row.model.availableReasoningEfforts()
        }
        is LlmConfig.Codex -> {
            if (config.providerId != provider.id || !provider.protocol.isCodex) return false
            val row = exactCatalogRow(config.model) ?: return false
            provider.pickerRow(row).buildResponsesConfig(config.effort, config.tier) != null
        }
        is LlmConfig.DeepSeek -> {
            if (config.providerId != provider.id || provider.protocol != ProviderProtocol.DeepSeekResponses) return false
            val row = exactCatalogRow(config.model) ?: return false
            provider.pickerRow(row).buildResponsesConfig(config.effort, tier = null) != null
        }
    }
}

public actual fun ProviderCatalogEntry.recommend(forTitle: Boolean): LlmConfig.Structured? {
    if (!isLlmCatalogConnected) return null
    if (provider.protocol == ProviderProtocol.GeminiInteractions) {
        // Automatic Gemini recommendation accepts remote Hydrogen only; configured Hydrogen never satisfies it.
        val row = remoteModels.firstOrNull { it.slug == GeminiDefaultModel } ?: return null
        return LlmConfig.Gemini(provider.id, row.slug, thinkingLevel = null)
    }
    val preferred = if (provider.protocol == ProviderProtocol.DeepSeekResponses) {
        DeepSeekRecommendedModel
    } else {
        responsesDefaults(forTitle).model
    }
    fun selectRemote(model: ModelInfo): LlmConfig.Responses? {
        val picker = provider.pickerRow(CatalogModelRow(model, ModelCatalogRowSource.Remote))
        val effort = picker.defaultResponsesEffort(forTitle) ?: return null
        return picker.buildResponsesConfig(effort, tier = null)
    }
    val remote = remoteModels.distinctBy { it.slug }
    remote.firstOrNull { it.slug == preferred }
        ?.let { selectRemote(it) }
        ?.let { return it }
    return remote.firstNotNullOfOrNull { selectRemote(it) }
}

public actual fun ProviderCatalogEntry.resolveLegacyResponses(
    providerId: String,
    model: OpenAiModelId,
    effort: ReasoningEffort?,
    tier: ServiceTier?,
    forTitle: Boolean,
): LlmConfig.Responses? {
    if (!isLlmCatalogConnected || provider.id != providerId) return null
    val protocol = provider.protocol.responsesProtocol ?: return null
    val row = exactCatalogRow(model) ?: return null
    val picker = provider.pickerRow(row)
    val resolvedEffort = if (effort == null) {
        picker.defaultResponsesEffort(forTitle) ?: return null
    } else {
        protocol.normalizeEffort(effort) as? ReasoningEffort.Known ?: return null
    }
    return picker.buildResponsesConfig(resolvedEffort, tier)
}

public actual fun ProviderCatalogEntry.resolveLegacyResponses(legacy: FixedLegacyResponses): LlmConfig.Responses? =
    resolveLegacyResponses(
        providerId = legacy.providerId,
        model = legacy.model,
        effort = legacy.effort,
        tier = legacy.tier,
        forTitle = false,
    )
