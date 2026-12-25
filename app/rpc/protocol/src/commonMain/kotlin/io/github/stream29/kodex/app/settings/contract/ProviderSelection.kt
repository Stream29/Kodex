package io.github.stream29.kodex.app.settings.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.openai.CatalogModelRow
import io.github.stream29.kodex.openai.ModelCatalogRowSource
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

public actual fun ProviderCatalogEntry.chooseGemini(
    model: OpenAiModelId?,
    reasoningEffort: ReasoningEffort?,
): AgentProviderConfig.Gemini? {
    if (provider.protocol != ProviderProtocol.GeminiInteractions || !isLlmCatalogConnected) return null
    val row = if (model == null) {
        // Automatic Gemini recommendation accepts remote Hydrogen only; configured Hydrogen never satisfies it.
        remoteModels.firstOrNull { it.slug == GeminiDefaultModel }
            ?.let { CatalogModelRow(it, ModelCatalogRowSource.Remote) }
    } else {
        exactCatalogRow(model)
    } ?: return null
    if (reasoningEffort != null && reasoningEffort !in row.model.availableReasoningEfforts()) return null
    return AgentProviderConfig.Gemini(provider.id, row.model.slug, reasoningEffort)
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
        selectResponses(responsesDefaults(forTitle = false))?.reasoningEffort
    }

private fun responsesDefaults(forTitle: Boolean): AgentProviderSelection.Responses =
    if (forTitle) SessionTitleSettings().let {
        AgentProviderSelection.Responses(model = it.model, reasoningEffort = it.reasoningEffort)
    } else KodexNewSessionSettings().providerConfig as AgentProviderSelection.Responses

private fun ProviderModelPickerRow.selectResponses(
    defaults: AgentProviderSelection.Responses,
    previous: AgentProviderSelection.Responses? = null,
    reasoningEffort: ReasoningEffort? = null,
    serviceTier: ServiceTier? = null,
): AgentProviderSelection.Responses? {
    val protocol = provider.protocol.responsesProtocol ?: return null
    val deepSeek = provider.protocol == ProviderProtocol.DeepSeekResponses
    val tier = serviceTier ?: previous?.serviceTier ?: ServiceTier.Default
    if (tier !in tiers) return null
    val requested = reasoningEffort ?: previous?.reasoningEffort ?: when (row.source) {
        ModelCatalogRowSource.Configured -> if (deepSeek) null else ReasoningEffort.Medium
        ModelCatalogRowSource.Remote -> {
            val productDefault = defaults.reasoningEffort.takeIf {
                !deepSeek && row.model.slug == defaults.model && it in efforts
            }
            productDefault ?: row.model.defaultReasoningLevel ?: if (deepSeek) null else efforts.singleOrNull()
        }
    }
    val effort = requested?.let(protocol::normalizeEffort)
    if (effort !is ReasoningEffort.Known || effort !in efforts) return null
    return AgentProviderSelection.Responses(provider.id, row.model.slug, effort, tier)
}

public actual fun ProviderCatalogEntry.chooseResponses(
    old: AgentProviderSelection.Responses?,
    model: OpenAiModelId?,
    reasoningEffort: ReasoningEffort?,
    serviceTier: ServiceTier?,
    forTitle: Boolean,
): AgentProviderSelection.Responses? {
    if (!isLlmCatalogConnected || provider.protocol.responsesProtocol == null) return null
    val defaults = responsesDefaults(forTitle)
    val inherited = old?.takeIf { it.providerId == provider.id && (model == null || model == it.model) }

    fun select(row: CatalogModelRow) = provider.pickerRow(row)
        .selectResponses(defaults, inherited, reasoningEffort, serviceTier)

    if (model != null) return exactCatalogRow(model)?.let(::select)
    if (inherited != null) {
        // Same-provider inheritance validates the inherited model strictly and never falls back to another model.
        return exactCatalogRow(inherited.model)?.let(::select)
    }
    // Unresolved model recommendation picks from eligible remote rows only, never configured extra IDs.
    val preferred = if (provider.protocol == ProviderProtocol.DeepSeekResponses) OpenAiModelId("deepseek-flash") else defaults.model
    val remote = remoteModels
    remote.firstOrNull { it.slug == preferred }
        ?.let { select(CatalogModelRow(it, ModelCatalogRowSource.Remote)) }
        ?.let { return it }
    return remote.firstNotNullOfOrNull { select(CatalogModelRow(it, ModelCatalogRowSource.Remote)) }
}
