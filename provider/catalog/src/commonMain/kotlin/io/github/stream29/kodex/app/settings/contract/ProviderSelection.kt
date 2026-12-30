package io.github.stream29.kodex.app.settings.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.FixedLegacyResponses
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Recorded
import io.github.stream29.kodex.cli.sessiontitle.DefaultSessionTitleModel
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.openai.CatalogModelRow
import io.github.stream29.kodex.openai.EffectiveModelProjection
import io.github.stream29.kodex.openai.ModelCatalogRowSource
import io.github.stream29.kodex.openai.ModelCatalogSource
import io.github.stream29.kodex.openai.ModelFieldSource
import io.github.stream29.kodex.openai.ModelOverrideClearableField
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import io.github.stream29.kodex.openai.ProviderModelOverrideRule
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.openai.normalizeEffort
import io.github.stream29.kodex.openai.projectCatalogModelRow
import io.github.stream29.kodex.openai.validateExtraModelIds
import io.github.stream29.kodex.openai.validateGeminiExtraModelIds
import io.github.stream29.kodex.openai.validateModelOverrideRulesForProtocol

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

private val OpenAiResponsesProtocol.isCodex: Boolean
    get() = this == OpenAiResponsesProtocol.ChatGptOAuth || this == OpenAiResponsesProtocol.CodexApi

private fun List<ProviderCatalogEntry>.findAdmissionEntry(providerId: String): ProviderCatalogEntry? =
    llmProviderFor(providerId) ?: firstOrNull { it.provider.id == providerId }

private fun ProviderCatalogEntry.discoveryOutcome(): LlmAdmission<Nothing> {
    val platformRedacted = provider.owner == ResourceOwner.Platform && provider.readOnly
    return if (catalogStatus.refreshing || (!platformRedacted && catalogStatus.lastAttempt == null)) {
        LlmAdmission.Pending
    } else {
        LlmAdmission.Unknown
    }
}

private fun ProviderCatalogEntry.missingOrParameterOutcome(reason: LlmBlockReason): LlmAdmission<Nothing> =
    if (catalogStatus.source == ModelCatalogSource.BuiltIn) discoveryOutcome() else LlmAdmission.Blocked(reason)

private fun ProviderCatalogEntry.hasBaseRow(model: OpenAiModelId): Boolean =
    remoteModels.any { it.slug == model } || effectiveExtraModelIds?.contains(model) == true

private fun ProviderCatalogEntry.missingOrDisabledOutcome(model: OpenAiModelId): LlmAdmission<Nothing> =
    if (hasBaseRow(model)) LlmAdmission.Blocked(LlmBlockReason.RowIneligible)
    else missingOrParameterOutcome(LlmBlockReason.ModelMissing)

private fun CatalogModelRow.resolvedProjection(protocol: OpenAiResponsesProtocol?): EffectiveModelProjection =
    projection ?: projectCatalogModelRow(model, source, protocol, emptyList())

private fun ProviderCatalogEntry.admitProviderHeader(providerId: String): LlmAdmission.Blocked? = when {
    provider.id != providerId -> LlmAdmission.Blocked(LlmBlockReason.ProviderUnavailable)
    ProviderCapability.Llm !in provider.capabilities -> LlmAdmission.Blocked(LlmBlockReason.LlmDisabled)
    !isLlmCatalogConnected -> LlmAdmission.Blocked(LlmBlockReason.CatalogDisconnected)
    else -> null
}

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
    validateModelOverrideRulesForProtocol(modelOverrides, responsesProtocol)
}

public actual fun ProviderCatalogEntry.availableReasoningEfforts(model: OpenAiModelId): List<ReasoningEffort.Known> {
    if (!isLlmCatalogConnected) return emptyList()
    val row = exactCatalogRow(model) ?: return emptyList()
    val proj = row.resolvedProjection(provider.protocol.responsesProtocol)
    if (row.disabled || proj.disabled) return emptyList()
    return if (provider.protocol == ProviderProtocol.GeminiInteractions) {
        proj.efforts
    } else {
        if (!proj.responsesEligible) emptyList() else proj.efforts
    }
}

public actual fun ProviderCatalogEntry.availableServiceTiers(model: OpenAiModelId): List<ServiceTier> {
    if (!isLlmCatalogConnected) return emptyList()
    val protocol = provider.protocol.responsesProtocol ?: return emptyList()
    val row = exactCatalogRow(model) ?: return emptyList()
    val proj = row.resolvedProjection(protocol)
    if (row.disabled || proj.disabled || !proj.responsesEligible) return emptyList()
    return proj.tiers
}

public actual fun ProviderCatalogEntry.modelPickerRows(): List<ProviderModelPickerRow> =
    catalogRows.map { provider.pickerRow(it) }

private fun ProviderSummary.pickerRow(row: CatalogModelRow): ProviderModelPickerRow {
    val proj = row.resolvedProjection(protocol.responsesProtocol)
    if (protocol == ProviderProtocol.GeminiInteractions) {
        val efforts = if (row.disabled || proj.disabled) emptyList() else proj.efforts
        val serverDefaultHint = if (row.source == ModelCatalogRowSource.Remote) {
            proj.base.defaultReasoningLevel
        } else null
        return ProviderModelPickerRow(this, row, efforts, emptyList(), serverDefaultHint)
    }
    if (row.disabled || proj.disabled || !proj.responsesEligible) {
        return ProviderModelPickerRow(this, row, emptyList(), emptyList())
    }
    return ProviderModelPickerRow(this, row, proj.efforts, proj.tiers)
}

private fun ProviderModelPickerRow.explicitUserDefaultEffort(): ReasoningEffort.Known? {
    val proj = row.resolvedProjection(provider.protocol.responsesProtocol)
    if (row.disabled || proj.disabled) return null
    if (proj.defaultEffortSource !is ModelFieldSource.Rule) return null
    if (ModelOverrideClearableField.DefaultEffort in proj.clearedFields) return null
    return proj.defaultEffort
}

public actual val ProviderModelPickerRow.defaultEffort: ReasoningEffort?
    get() = if (provider.protocol == ProviderProtocol.GeminiInteractions) {
        val proj = row.resolvedProjection(null)
        when {
            row.disabled || proj.disabled -> null
            proj.defaultEffortSource is ModelFieldSource.Rule -> proj.defaultEffort
            row.source == ModelCatalogRowSource.Remote -> proj.defaultEffort
            else -> null
        }
    } else {
        defaultResponsesEffort(forTitle = false)
    }

private fun ProviderModelPickerRow.defaultResponsesEffort(forTitle: Boolean): ReasoningEffort.Known? {
    val protocol = provider.protocol.responsesProtocol ?: return null
    val proj = row.resolvedProjection(protocol)
    if (row.disabled || proj.disabled || !proj.responsesEligible) return null
    if (proj.defaultEffortSource is ModelFieldSource.Rule) {
        return proj.defaultEffort
    }
    val deepSeek = provider.protocol == ProviderProtocol.DeepSeekResponses
    val defaults = responsesDefaults(forTitle)
    val requested = when (row.source) {
        ModelCatalogRowSource.Configured -> if (deepSeek) null else ReasoningEffort.Medium
        ModelCatalogRowSource.Remote -> {
            val productDefault = defaults.effort.takeIf {
                !deepSeek && row.model.slug == defaults.model && it in efforts
            }
            productDefault ?: proj.effective.defaultReasoningLevel ?: if (deepSeek) null else efforts.singleOrNull()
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

public actual fun admitResponsesRow(
    recorded: Recorded<LlmConfig.Responses, FixedLegacyResponses>,
    protocol: OpenAiResponsesProtocol,
    row: CatalogModelRow,
    requireImage: Boolean,
): ResponsesRowResult {
    val proj = row.resolvedProjection(protocol)
    if (row.disabled || proj.disabled || !proj.responsesEligible || (requireImage && !proj.supportsImageInput)) {
        return ResponsesRowResult.Rejected(ResponsesRowFailure.RowIneligible)
    }
    val efforts = proj.efforts
    val tiers = proj.tiers
    return when (recorded) {
        is Recorded.Current -> when (val value = recorded.value) {
            is LlmConfig.Codex -> when {
                !protocol.isCodex -> ResponsesRowResult.Rejected(ResponsesRowFailure.ProtocolMismatch)
                value.effort !in efforts || (value.tier != null && value.tier !in tiers) ->
                    ResponsesRowResult.Rejected(ResponsesRowFailure.ParameterUnsupported)
                else -> ResponsesRowResult.Admitted(value)
            }
            is LlmConfig.DeepSeek -> when {
                protocol != OpenAiResponsesProtocol.DeepSeekResponses ->
                    ResponsesRowResult.Rejected(ResponsesRowFailure.ProtocolMismatch)
                value.effort !in efforts -> ResponsesRowResult.Rejected(ResponsesRowFailure.ParameterUnsupported)
                else -> ResponsesRowResult.Admitted(value)
            }
        }
        is Recorded.Legacy -> {
            val legacy = recorded.value
            val normalized = protocol.normalizeEffort(legacy.effort) as? ReasoningEffort.Known
                ?: return ResponsesRowResult.Rejected(ResponsesRowFailure.LegacyEffortInvalid)
            when {
                protocol.isCodex -> when {
                    normalized !in efforts || (legacy.tier != null && legacy.tier !in tiers) ->
                        ResponsesRowResult.Rejected(ResponsesRowFailure.ParameterUnsupported)
                    else -> ResponsesRowResult.Admitted(
                        LlmConfig.Codex(legacy.providerId, legacy.model, normalized, legacy.tier),
                    )
                }
                protocol == OpenAiResponsesProtocol.DeepSeekResponses -> when {
                    legacy.tier != null -> ResponsesRowResult.Rejected(ResponsesRowFailure.LegacyTierUnsupported)
                    normalized !in efforts -> ResponsesRowResult.Rejected(ResponsesRowFailure.ParameterUnsupported)
                    else -> ResponsesRowResult.Admitted(
                        LlmConfig.DeepSeek(legacy.providerId, legacy.model, normalized),
                    )
                }
                else -> ResponsesRowResult.Rejected(ResponsesRowFailure.ProtocolMismatch)
            }
        }
    }
}

public actual fun admitGeminiRow(
    config: LlmConfig.Gemini,
    row: CatalogModelRow,
): GeminiRowResult {
    val proj = row.resolvedProjection(null)
    if (row.disabled || proj.disabled) {
        return GeminiRowResult.Rejected(GeminiRowFailure.ThinkingLevelUnsupported)
    }
    return if (config.thinkingLevel == null || config.thinkingLevel in proj.efforts) {
        GeminiRowResult.Admitted(config)
    } else {
        GeminiRowResult.Rejected(GeminiRowFailure.ThinkingLevelUnsupported)
    }
}

public actual fun ProviderCatalogEntry.admit(config: LlmConfig): LlmAdmission<LlmConfig.Structured> {
    val structured = config as? LlmConfig.Structured
        ?: return LlmAdmission.Blocked(LlmBlockReason.ProtocolMismatch)
    admitProviderHeader(structured.providerId)?.let { return it }
    return when (structured) {
        is LlmConfig.Gemini -> {
            if (provider.protocol != ProviderProtocol.GeminiInteractions) {
                return LlmAdmission.Blocked(LlmBlockReason.ProtocolMismatch)
            }
            val row = exactCatalogRow(structured.model)
                ?: return missingOrDisabledOutcome(structured.model)
            when (val result = admitGeminiRow(structured, row)) {
                is GeminiRowResult.Admitted -> LlmAdmission.Ready(result.config, row)
                is GeminiRowResult.Rejected -> missingOrParameterOutcome(LlmBlockReason.ParameterUnsupported)
            }
        }
        is LlmConfig.Codex -> {
            if (!provider.protocol.isCodex) {
                return LlmAdmission.Blocked(LlmBlockReason.ProtocolMismatch)
            }
            val protocol = checkNotNull(provider.protocol.responsesProtocol)
            val row = exactCatalogRow(structured.model)
                ?: return missingOrDisabledOutcome(structured.model)
            when (val result = admitResponsesRow(Recorded.Current(structured), protocol, row, requireImage = false)) {
                is ResponsesRowResult.Admitted -> LlmAdmission.Ready(result.config, row)
                is ResponsesRowResult.Rejected -> when (result.reason) {
                    ResponsesRowFailure.RowIneligible -> LlmAdmission.Blocked(LlmBlockReason.RowIneligible)
                    ResponsesRowFailure.ProtocolMismatch -> LlmAdmission.Blocked(LlmBlockReason.ProtocolMismatch)
                    ResponsesRowFailure.LegacyEffortInvalid,
                    ResponsesRowFailure.LegacyTierUnsupported,
                    -> LlmAdmission.Blocked(LlmBlockReason.ParameterUnsupported)
                    ResponsesRowFailure.ParameterUnsupported ->
                        missingOrParameterOutcome(LlmBlockReason.ParameterUnsupported)
                }
            }
        }
        is LlmConfig.DeepSeek -> {
            if (provider.protocol != ProviderProtocol.DeepSeekResponses) {
                return LlmAdmission.Blocked(LlmBlockReason.ProtocolMismatch)
            }
            if (structured.effort == ReasoningEffort.None || structured.effort == ReasoningEffort.Auto) {
                return LlmAdmission.Blocked(LlmBlockReason.ParameterUnsupported)
            }
            val row = exactCatalogRow(structured.model)
                ?: return missingOrDisabledOutcome(structured.model)
            when (
                val result = admitResponsesRow(
                    Recorded.Current(structured),
                    OpenAiResponsesProtocol.DeepSeekResponses,
                    row,
                    requireImage = false,
                )
            ) {
                is ResponsesRowResult.Admitted -> LlmAdmission.Ready(result.config, row)
                is ResponsesRowResult.Rejected -> when (result.reason) {
                    ResponsesRowFailure.RowIneligible -> LlmAdmission.Blocked(LlmBlockReason.RowIneligible)
                    ResponsesRowFailure.ProtocolMismatch -> LlmAdmission.Blocked(LlmBlockReason.ProtocolMismatch)
                    ResponsesRowFailure.LegacyEffortInvalid,
                    ResponsesRowFailure.LegacyTierUnsupported,
                    -> LlmAdmission.Blocked(LlmBlockReason.ParameterUnsupported)
                    ResponsesRowFailure.ParameterUnsupported ->
                        missingOrParameterOutcome(LlmBlockReason.ParameterUnsupported)
                }
            }
        }
    }
}

public actual fun List<ProviderCatalogEntry>.admit(config: LlmConfig): LlmAdmission<LlmConfig.Structured> {
    val structured = config as? LlmConfig.Structured
        ?: return LlmAdmission.Blocked(LlmBlockReason.ProtocolMismatch)
    val entry = findAdmissionEntry(structured.providerId)
        ?: return LlmAdmission.Blocked(LlmBlockReason.ProviderUnavailable)
    return entry.admit(structured)
}

public actual fun ProviderCatalogEntry.accepts(config: LlmConfig): Boolean =
    admit(config) is LlmAdmission.Ready

public actual fun ProviderCatalogEntry.recommend(forTitle: Boolean): LlmConfig.Structured? {
    if (!isLlmCatalogConnected) return null
    val remoteRows = modelPickerRows().filter {
        it.row.source == ModelCatalogRowSource.Remote && it.selectable
    }
    if (provider.protocol == ProviderProtocol.GeminiInteractions) {
        // Automatic Gemini recommendation accepts eligible remote Hydrogen only; configured Hydrogen never satisfies it.
        val hydrogen = remoteRows.firstOrNull { it.row.model.slug == GeminiDefaultModel } ?: return null
        return LlmConfig.Gemini(provider.id, hydrogen.row.model.slug, thinkingLevel = hydrogen.explicitUserDefaultEffort())
    }
    val preferred = if (provider.protocol == ProviderProtocol.DeepSeekResponses) {
        DeepSeekRecommendedModel
    } else {
        responsesDefaults(forTitle).model
    }
    fun selectRemote(picker: ProviderModelPickerRow): LlmConfig.Responses? {
        val effort = picker.defaultResponsesEffort(forTitle) ?: return null
        return picker.buildResponsesConfig(effort, tier = null)
    }
    remoteRows.firstOrNull { it.row.model.slug == preferred }
        ?.let(::selectRemote)
        ?.let { return it }
    return remoteRows.firstNotNullOfOrNull(::selectRemote)
}

public actual fun ProviderCatalogEntry.admitLegacyResponses(
    providerId: String,
    model: OpenAiModelId,
    effort: ReasoningEffort?,
    tier: ServiceTier?,
    forTitle: Boolean,
): LlmAdmission<LlmConfig.Responses> {
    admitProviderHeader(providerId)?.let { return it }
    val protocol = provider.protocol.responsesProtocol
        ?: return LlmAdmission.Blocked(LlmBlockReason.ProtocolMismatch)
    if (protocol == OpenAiResponsesProtocol.DeepSeekResponses && tier != null) {
        return LlmAdmission.Blocked(LlmBlockReason.ParameterUnsupported)
    }
    if (effort != null) {
        val normalized = protocol.normalizeEffort(effort) as? ReasoningEffort.Known
            ?: return LlmAdmission.Blocked(LlmBlockReason.ParameterUnsupported)
        if (protocol == OpenAiResponsesProtocol.DeepSeekResponses &&
            (normalized == ReasoningEffort.None || normalized == ReasoningEffort.Auto)
        ) {
            return LlmAdmission.Blocked(LlmBlockReason.ParameterUnsupported)
        }
    }
    val row = exactCatalogRow(model)
        ?: return missingOrDisabledOutcome(model)
    if (effort != null) {
        val legacy = FixedLegacyResponses(providerId, model, effort, tier)
        return when (val result = admitResponsesRow(Recorded.Legacy(legacy), protocol, row, requireImage = false)) {
            is ResponsesRowResult.Admitted -> LlmAdmission.Ready(result.config, row)
            is ResponsesRowResult.Rejected -> when (result.reason) {
                ResponsesRowFailure.RowIneligible -> LlmAdmission.Blocked(LlmBlockReason.RowIneligible)
                ResponsesRowFailure.ProtocolMismatch -> LlmAdmission.Blocked(LlmBlockReason.ProtocolMismatch)
                ResponsesRowFailure.LegacyEffortInvalid,
                ResponsesRowFailure.LegacyTierUnsupported,
                -> LlmAdmission.Blocked(LlmBlockReason.ParameterUnsupported)
                ResponsesRowFailure.ParameterUnsupported ->
                    missingOrParameterOutcome(LlmBlockReason.ParameterUnsupported)
            }
        }
    }
    val picker = provider.pickerRow(row)
    val proj = row.resolvedProjection(protocol)
    if (row.disabled || proj.disabled || !proj.responsesEligible) {
        return LlmAdmission.Blocked(LlmBlockReason.RowIneligible)
    }
    val resolvedEffort = picker.defaultResponsesEffort(forTitle)
        ?: return missingOrParameterOutcome(LlmBlockReason.ParameterUnsupported)
    val resolved = picker.buildResponsesConfig(resolvedEffort, tier)
        ?: return missingOrParameterOutcome(LlmBlockReason.ParameterUnsupported)
    return LlmAdmission.Ready(resolved, row)
}

public actual fun List<ProviderCatalogEntry>.admitLegacyResponses(
    providerId: String,
    model: OpenAiModelId,
    effort: ReasoningEffort?,
    tier: ServiceTier?,
    forTitle: Boolean,
): LlmAdmission<LlmConfig.Responses> {
    val entry = findAdmissionEntry(providerId)
        ?: return LlmAdmission.Blocked(LlmBlockReason.ProviderUnavailable)
    return entry.admitLegacyResponses(providerId, model, effort, tier, forTitle)
}

public actual fun ProviderCatalogEntry.admitLegacyResponses(legacy: FixedLegacyResponses): LlmAdmission<LlmConfig.Responses> =
    admitLegacyResponses(
        providerId = legacy.providerId,
        model = legacy.model,
        effort = legacy.effort,
        tier = legacy.tier,
        forTitle = false,
    )

public actual fun List<ProviderCatalogEntry>.admitLegacyResponses(legacy: FixedLegacyResponses): LlmAdmission<LlmConfig.Responses> =
    admitLegacyResponses(
        providerId = legacy.providerId,
        model = legacy.model,
        effort = legacy.effort,
        tier = legacy.tier,
        forTitle = false,
    )

public actual fun ProviderCatalogEntry.resolveLegacyResponses(
    providerId: String,
    model: OpenAiModelId,
    effort: ReasoningEffort?,
    tier: ServiceTier?,
    forTitle: Boolean,
): LlmConfig.Responses? =
    (admitLegacyResponses(providerId, model, effort, tier, forTitle) as? LlmAdmission.Ready)?.config

public actual fun ProviderCatalogEntry.resolveLegacyResponses(legacy: FixedLegacyResponses): LlmConfig.Responses? =
    (admitLegacyResponses(legacy) as? LlmAdmission.Ready)?.config
