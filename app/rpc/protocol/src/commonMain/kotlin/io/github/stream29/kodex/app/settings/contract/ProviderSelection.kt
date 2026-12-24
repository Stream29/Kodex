package io.github.stream29.kodex.app.settings.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ProviderModelOverrideRule
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ReasoningEffortPreset
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.openai.availableReasoningEfforts
import io.github.stream29.kodex.openai.availableServiceTiers
import io.github.stream29.kodex.openai.builtInCatalog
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
    if (this == ProviderProtocol.GeminiInteractions) {
        require(strategy == ProviderCompactionStrategy.Disabled) { "Gemini Interactions does not support provider compaction." }
        require(extraModelIds.isEmpty()) { "Additional Gemini models are not supported by this catalog." }
    }
    if (strategy is ProviderCompactionStrategy.LocalSummary) {
        require(strategy.summaryModel?.value?.isBlank() != true) { "Legacy summary model must not be blank." }
    }
    validateExtraModelIds(extraModelIds)
    validateModelOverrideRules(modelOverrides)
}

public actual val geminiInteractionModels: Map<OpenAiModelId, ModelInfo> = run {
    val common = listOf(ReasoningEffort.Low, ReasoningEffort.Medium, ReasoningEffort.High)
    val extended = common + ReasoningEffort.XHigh
    fun row(
        id: OpenAiModelId,
        label: String,
        efforts: List<ReasoningEffort.Known>,
        default: ReasoningEffort.Known = ReasoningEffort.High,
    ) = ModelInfo(
        slug = id,
        displayName = label,
        defaultReasoningLevel = default,
        supportedReasoningLevels = efforts.map { ReasoningEffortPreset(it, it.wireName) },
        contextWindow = 1_048_576L,
        maxContextWindow = 1_048_576L,
        maxOutputTokens = 65_536L,
    )
    listOf(
        row(GeminiDefaultModel, "Gemini 4 Hydrogen", extended),
        row(OpenAiModelId("gemini-4-neon"), "Gemini 4 Neon", extended),
        row(OpenAiModelId("gemini-helium"), "Gemini Helium", listOf(ReasoningEffort.Minimal) + extended),
        row(OpenAiModelId("gemini-4-carbon"), "Gemini 4 Carbon", common, ReasoningEffort.Medium),
        ModelInfo(
            slug = OpenAiModelId("gemini-3.8-flash"),
            displayName = "Gemini 3.8 Flash",
            defaultReasoningLevel = ReasoningEffort.Medium,
            supportedReasoningLevels = common.map { ReasoningEffortPreset(it, it.wireName) },
        ),
    ).associateBy { it.slug }
}

public actual fun ProviderProtocol.builtInModels(): List<ModelInfo> = when (this) {
    ProviderProtocol.GeminiInteractions -> listOf(geminiInteractionModels.getValue(GeminiDefaultModel))
    else -> checkNotNull(responsesProtocol).builtInCatalog
}

public actual fun ProviderCatalogEntry.chooseGemini(
    model: OpenAiModelId?,
    reasoningEffort: ReasoningEffort?,
): AgentProviderConfig.Gemini? {
    val row = geminiRow(model ?: GeminiDefaultModel) ?: return null
    if (reasoningEffort != null && row.availableReasoningEfforts().none { it == reasoningEffort }) return null
    return AgentProviderConfig.Gemini(provider.id, row.slug, reasoningEffort)
}

private fun ProviderCatalogEntry.geminiRow(model: OpenAiModelId): ModelInfo? {
    if (provider.protocol != ProviderProtocol.GeminiInteractions || ProviderCapability.Llm !in provider.capabilities) return null
    // Only a live Gemini catalog publishes rows, including the initial Hydrogen fallback.
    return exactModelOrNull(baseModels, model)
}

public actual fun ProviderCatalogEntry.availableReasoningEfforts(model: OpenAiModelId): List<ReasoningEffort.Known> =
    if (provider.protocol == ProviderProtocol.GeminiInteractions) {
        geminiRow(model)?.availableReasoningEfforts().orEmpty()
    } else provider.protocol.responsesProtocol?.let { protocol ->
        exactModelOrNull(baseModels, model)?.availableReasoningEfforts(protocol)
    }.orEmpty()

public actual fun ProviderCatalogEntry.availableServiceTiers(model: OpenAiModelId): List<ServiceTier> =
    provider.protocol.responsesProtocol?.let { protocol ->
        exactModelOrNull(baseModels, model)?.availableServiceTiers(protocol)
    }.orEmpty()

public actual fun ProviderCatalogEntry.chooseResponses(
    old: AgentProviderSelection.Responses?,
    model: OpenAiModelId?,
    reasoningEffort: ReasoningEffort?,
    serviceTier: ServiceTier?,
    forTitle: Boolean,
): AgentProviderSelection.Responses? {
    if (ProviderCapability.Llm !in provider.capabilities) return null
    val protocol = provider.protocol.responsesProtocol ?: return null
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
        val fallbackDefault = if (deepSeek) null else efforts.singleOrNull()
        val effort = (reasoningEffort ?: previous?.reasoningEffort ?: productDefault ?: row.defaultReasoningLevel
            ?: fallbackDefault)?.let(protocol::normalizeEffort) ?: return null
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
