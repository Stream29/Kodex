package io.github.stream29.kodex.app.settings.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ProviderModelOverrideRule
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.openai.availableReasoningEfforts
import io.github.stream29.kodex.openai.availableServiceTiers
import io.github.stream29.kodex.openai.exactModelOrNull
import io.github.stream29.kodex.openai.normalizeEffort
import io.github.stream29.kodex.openai.validateExtraModelIds
import io.github.stream29.kodex.openai.validateModelOverrideRules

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
    if (strategy is ProviderCompactionStrategy.LocalSummary) {
        require(strategy.summaryModel?.value?.isBlank() != true) { "Summary model must not be blank." }
    }
    validateExtraModelIds(extraModelIds)
    validateModelOverrideRules(modelOverrides)
}

public actual fun ProviderCatalogEntry.availableReasoningEfforts(model: OpenAiModelId): List<ReasoningEffort.Known> =
    exactModelOrNull(baseModels, model, provider.modelOverrides)
        ?.availableReasoningEfforts(provider.protocol.responsesProtocol).orEmpty()

public actual fun ProviderCatalogEntry.availableServiceTiers(model: OpenAiModelId): List<ServiceTier> =
    exactModelOrNull(baseModels, model, provider.modelOverrides)
        ?.availableServiceTiers(provider.protocol.responsesProtocol).orEmpty()

public actual fun ProviderCatalogEntry.chooseResponses(
    old: AgentProviderSelection.Responses?,
    model: OpenAiModelId?,
    reasoningEffort: ReasoningEffort?,
    serviceTier: ServiceTier?,
    forTitle: Boolean,
): AgentProviderSelection.Responses? {
    if (ProviderCapability.Llm !in provider.capabilities) return null
    val protocol = provider.protocol.responsesProtocol
    val deepSeek = provider.protocol == ProviderProtocol.DeepSeekResponses
    val defaults = if (forTitle) SessionTitleSettings().let {
        AgentProviderSelection.Responses(model = it.model, reasoningEffort = it.reasoningEffort)
    } else KodexNewSessionSettings().providerConfig as AgentProviderSelection.Responses
    val preferred = if (deepSeek) OpenAiModelId("deepseek-flash") else defaults.model
    val inherited = old?.takeIf { it.providerId == provider.id && (model == null || model == it.model) }

    fun select(row: ModelInfo, previous: AgentProviderSelection.Responses?): AgentProviderSelection.Responses? {
        val efforts = row.availableReasoningEfforts(protocol)
        val tier = serviceTier ?: previous?.serviceTier ?: ServiceTier.Default
        if (tier !in row.availableServiceTiers(protocol)) return null
        val productDefault = defaults.reasoningEffort.takeIf { !deepSeek && row.slug == preferred && it in efforts }
        val effort = (reasoningEffort ?: previous?.reasoningEffort ?: productDefault ?: row.defaultReasoningLevel)
            ?.let(protocol::normalizeEffort) ?: return null
        if (effort !is ReasoningEffort.Known || effort !in efforts) return null
        return AgentProviderSelection.Responses(provider.id, row.slug, effort, tier)
    }

    if (model != null) return exactModelOrNull(baseModels, model)?.let { select(it, inherited) }
    if (inherited != null) {
        exactModelOrNull(baseModels, inherited.model)?.let { select(it, inherited) }?.let { return it }
        if (reasoningEffort != null || serviceTier != null) return null
    }
    exactModelOrNull(baseModels, preferred)?.let { select(it, null) }?.let { return it }
    return baseModels.firstNotNullOfOrNull { select(it, null) }
}
