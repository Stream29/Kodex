package io.github.stream29.kodex.openai

private val standardReasoningLevels: List<ReasoningEffortPreset> = listOf(
    ReasoningEffortPreset(ReasoningEffort.Low, "Fast responses with lighter reasoning"),
    ReasoningEffortPreset(ReasoningEffort.Medium, "Balances speed and reasoning depth for everyday tasks"),
    ReasoningEffortPreset(ReasoningEffort.High, "Greater reasoning depth for complex problems"),
    ReasoningEffortPreset(ReasoningEffort.XHigh, "Extra high reasoning depth for complex problems"),
)

private val maxReasoningLevels: List<ReasoningEffortPreset> = standardReasoningLevels +
    ReasoningEffortPreset(ReasoningEffort.Max, "Maximum reasoning depth for the hardest problems")

private val autoReasoningLevels: List<ReasoningEffortPreset> = maxReasoningLevels +
    ReasoningEffortPreset(ReasoningEffort.Auto, "Keep working on long-running tasks")

private val fastServiceTier: List<ModelServiceTier> = listOf(
    ModelServiceTier(
        id = ServiceTier.Fast.requestValue,
        name = "Fast",
        description = "1.5x speed",
    ),
)

private val fastIncreasedUsageServiceTier: List<ModelServiceTier> = listOf(
    ModelServiceTier(
        id = ServiceTier.Fast.requestValue,
        name = "Fast",
        description = "1.5x speed, increased usage",
    ),
)

private val fastTwoXServiceTier: List<ModelServiceTier> = listOf(
    ModelServiceTier(
        id = ServiceTier.Fast.requestValue,
        name = "Fast",
        description = "2x speed, increased usage",
    ),
)

private val ultrafastServiceTier: ModelServiceTier = ModelServiceTier(
    id = ServiceTier.Ultrafast.requestValue,
    name = "Ultrafast",
    description = "Higher usage; account access and model support required",
)

private val deepSeekCatalog = listOf(
    "deepseek-flash" to "DeepSeek-V4.1-Flash",
    "deepseek-v4-pro" to "DeepSeek-V4-Pro",
).map { (id, name) ->
    ModelInfo(
        slug = OpenAiModelId(id),
        displayName = name,
        defaultReasoningLevel = ReasoningEffort.High,
        supportedReasoningLevels = maxReasoningLevels.filter {
            it.effort in setOf(ReasoningEffort.Low, ReasoningEffort.High, ReasoningEffort.Max)
        },
        contextWindow = 1_048_576L,
        maxOutputTokens = 393_216L,
    )
}

public actual val OpenAiResponsesProtocol.builtInCatalog: List<ModelInfo>
    get() = when (this) {
        OpenAiResponsesProtocol.DeepSeekResponses -> deepSeekCatalog
        OpenAiResponsesProtocol.ChatGptOAuth, OpenAiResponsesProtocol.CodexApi -> BuiltInModelCatalog
        OpenAiResponsesProtocol.Unknown -> emptyList()
    }

public actual val geminiInteractionModels: Map<OpenAiModelId, ModelInfo> = run {
    val common = listOf(ReasoningEffort.Low, ReasoningEffort.Medium, ReasoningEffort.High)
    val extended = common + ReasoningEffort.XHigh
    fun row(
        id: String,
        label: String,
        efforts: List<ReasoningEffort.Known>,
        default: ReasoningEffort.Known = ReasoningEffort.High,
        hasLimits: Boolean = true,
    ) = ModelInfo(
        slug = OpenAiModelId(id),
        displayName = label,
        defaultReasoningLevel = default,
        supportedReasoningLevels = efforts.map { ReasoningEffortPreset(it, it.wireName) },
        contextWindow = if (hasLimits) 1_048_576L else null,
        maxOutputTokens = if (hasLimits) 65_536L else null,
    )
    listOf(
        row("gemini-4-hydrogen", "Gemini 4 Hydrogen", extended),
        row("gemini-4-neon", "Gemini 4 Neon", extended),
        row("gemini-helium", "Gemini Helium", listOf(ReasoningEffort.Minimal) + extended),
        row("gemini-4-carbon", "Gemini 4 Carbon", common, ReasoningEffort.Medium),
        row("gemini-3.8-flash", "Gemini 3.8 Flash", common, ReasoningEffort.Medium, hasLimits = false),
    ).associateBy { it.slug }
}

public actual fun OpenAiResponsesProtocol.normalizeEffort(effort: ReasoningEffort): ReasoningEffort {
    if (this != OpenAiResponsesProtocol.ChatGptOAuth && this != OpenAiResponsesProtocol.CodexApi) return effort
    return when (effort.wireName) {
        "ultra" -> ReasoningEffort.Max
        "persistent" -> ReasoningEffort.Auto
        else -> effort
    }
}

public actual fun ModelInfo.availableReasoningEfforts(protocol: OpenAiResponsesProtocol): List<ReasoningEffort.Known> =
    when (protocol) {
        OpenAiResponsesProtocol.ChatGptOAuth, OpenAiResponsesProtocol.CodexApi -> {
            if (supportedReasoningLevels.isEmpty()) {
                listOfNotNull(protocol.normalizeEffort(defaultReasoningLevel ?: ReasoningEffort.Medium) as? ReasoningEffort.Known)
            } else {
                supportedReasoningLevels.mapNotNull { protocol.normalizeEffort(it.effort) as? ReasoningEffort.Known }.distinct()
            }
        }
        OpenAiResponsesProtocol.DeepSeekResponses ->
            availableReasoningEfforts().filterNot { it == ReasoningEffort.None || it == ReasoningEffort.Auto }
        OpenAiResponsesProtocol.Unknown -> availableReasoningEfforts()
    }

public actual fun ModelInfo.availableServiceTiers(protocol: OpenAiResponsesProtocol): List<ServiceTier> =
    if (protocol == OpenAiResponsesProtocol.DeepSeekResponses) listOf(ServiceTier.Default) else availableServiceTiers()

public actual fun exactModelOrNull(
    baseModels: List<ModelInfo>,
    model: OpenAiModelId,
    rules: List<ProviderModelOverrideRule>,
): ModelInfo? = baseModels.firstOrNull { it.slug == model }?.let { applyModelOverrides(rules, it) }

private val DeepSeekConfiguredReasoningEfforts: List<ReasoningEffort.Known> = listOf(
    ReasoningEffort.Minimal,
    ReasoningEffort.Low,
    ReasoningEffort.Medium,
    ReasoningEffort.High,
    ReasoningEffort.XHigh,
    ReasoningEffort.Max,
)

public actual fun ModelInfo.availableReasoningEfforts(
    protocol: OpenAiResponsesProtocol,
    source: ModelCatalogRowSource,
): List<ReasoningEffort.Known> = when (source) {
    ModelCatalogRowSource.Remote -> availableReasoningEfforts(protocol)
    ModelCatalogRowSource.Configured -> when (protocol) {
        OpenAiResponsesProtocol.ChatGptOAuth, OpenAiResponsesProtocol.CodexApi ->
            (listOf(ReasoningEffort.Medium) + availableReasoningEfforts()).distinct()
        OpenAiResponsesProtocol.DeepSeekResponses -> DeepSeekConfiguredReasoningEfforts
        OpenAiResponsesProtocol.Unknown -> emptyList()
    }
}

public actual fun ModelInfo.availableServiceTiers(
    protocol: OpenAiResponsesProtocol,
    source: ModelCatalogRowSource,
): List<ServiceTier> = when (source) {
    ModelCatalogRowSource.Remote -> availableServiceTiers(protocol)
    ModelCatalogRowSource.Configured -> listOf(ServiceTier.Default)
}

public actual fun ModelInfo.isApiSupported(
    protocol: OpenAiResponsesProtocol,
    source: ModelCatalogRowSource,
): Boolean = !(protocol == OpenAiResponsesProtocol.CodexApi &&
    source == ModelCatalogRowSource.Remote &&
    supportedInApi == false)

public actual fun ModelInfo.supportsInputModality(
    modality: String,
    source: ModelCatalogRowSource,
): Boolean = when (source) {
    ModelCatalogRowSource.Configured -> true
    ModelCatalogRowSource.Remote -> inputModalities?.contains(modality) ?: true
}

public actual fun ModelInfo.supportsTextInput(source: ModelCatalogRowSource): Boolean =
    supportsInputModality("text", source)

public actual fun ModelInfo.supportsImageInput(source: ModelCatalogRowSource): Boolean =
    supportsInputModality("image", source)

public actual fun ModelInfo.isResponsesEligible(
    protocol: OpenAiResponsesProtocol,
    source: ModelCatalogRowSource,
    requireImage: Boolean,
): Boolean = when (protocol) {
    OpenAiResponsesProtocol.ChatGptOAuth, OpenAiResponsesProtocol.CodexApi ->
        isApiSupported(protocol, source) &&
            supportsTextInput(source) &&
            (!requireImage || supportsImageInput(source))
    OpenAiResponsesProtocol.DeepSeekResponses -> true
    OpenAiResponsesProtocol.Unknown -> false
}

public actual fun exactCatalogModelOrNull(
    remoteModels: List<ModelInfo>,
    effectiveExtraModelIds: List<OpenAiModelId>?,
    model: OpenAiModelId,
    protocol: OpenAiResponsesProtocol?,
    extraModelMetadata: Map<OpenAiModelId, ExtraModelMetadata>,
    rules: List<ProviderModelOverrideRule>,
): CatalogModelRow? {
    val remote = remoteModels.firstOrNull { it.slug == model }
    if (remote != null) {
        return CatalogModelRow(applyModelOverrides(rules, remote), ModelCatalogRowSource.Remote)
    }
    if (effectiveExtraModelIds != null && model in effectiveExtraModelIds) {
        return configuredRow(model, protocol, extraModelMetadata[model], rules)
    }
    return null
}

public actual fun enumerateCatalogModels(
    remoteModels: List<ModelInfo>,
    effectiveExtraModelIds: List<OpenAiModelId>?,
    protocol: OpenAiResponsesProtocol?,
    extraModelMetadata: Map<OpenAiModelId, ExtraModelMetadata>,
    rules: List<ProviderModelOverrideRule>,
): List<CatalogModelRow> {
    if (remoteModels.isEmpty() && effectiveExtraModelIds.isNullOrEmpty()) return emptyList()
    val seen = hashSetOf<OpenAiModelId>()
    val rows = ArrayList<CatalogModelRow>(remoteModels.size + (effectiveExtraModelIds?.size ?: 0))
    for (model in remoteModels) {
        if (seen.add(model.slug)) {
            rows += CatalogModelRow(applyModelOverrides(rules, model), ModelCatalogRowSource.Remote)
        }
    }
    if (effectiveExtraModelIds != null) {
        for (id in effectiveExtraModelIds) {
            if (seen.add(id)) {
                rows += configuredRow(id, protocol, extraModelMetadata[id], rules)
            }
        }
    }
    return rows
}

public actual val BuiltInModelCatalog: List<ModelInfo> = listOf(
    ModelInfo(
        slug = OpenAiModelId("gpt-6.3-astra"),
        displayName = "GPT-6.3-Astra",
        defaultReasoningLevel = ReasoningEffort.Low,
        supportedReasoningLevels = autoReasoningLevels,
        serviceTiers = fastTwoXServiceTier,
        contextWindow = 272_000L,
        maxContextWindow = 872_000L,
    ),
    ModelInfo(
        slug = OpenAiModelId("gpt-6.2-sol"),
        displayName = "GPT-6.2-Sol",
        defaultReasoningLevel = ReasoningEffort.Low,
        supportedReasoningLevels = maxReasoningLevels,
        serviceTiers = fastTwoXServiceTier + ultrafastServiceTier,
        contextWindow = 500_000L,
        maxContextWindow = 872_000L,
    ),
    ModelInfo(
        slug = OpenAiModelId("gpt-6.2-astra"),
        displayName = "GPT-6.2-Astra",
        defaultReasoningLevel = ReasoningEffort.Low,
        supportedReasoningLevels = maxReasoningLevels,
        serviceTiers = fastTwoXServiceTier + ultrafastServiceTier,
        contextWindow = 272_000L,
        maxContextWindow = 872_000L,
    ),
    ModelInfo(
        slug = OpenAiModelId("gpt-6.1-terra"),
        displayName = "GPT-6.1 Terra",
        defaultReasoningLevel = ReasoningEffort.Low,
        supportedReasoningLevels = maxReasoningLevels,
        serviceTiers = fastServiceTier,
        contextWindow = 500_000L,
        maxContextWindow = 872_000L,
    ),
    ModelInfo(
        slug = OpenAiModelId("gpt-6-astra"),
        displayName = "GPT-6-Astra",
        defaultReasoningLevel = ReasoningEffort.Low,
        supportedReasoningLevels = maxReasoningLevels,
        serviceTiers = fastTwoXServiceTier + ultrafastServiceTier,
        contextWindow = 272_000L,
        maxContextWindow = 872_000L,
    ),
    ModelInfo(
        slug = OpenAiModelId("gpt-6.1-sol"),
        displayName = "GPT-6.1-Sol",
        defaultReasoningLevel = ReasoningEffort.Low,
        supportedReasoningLevels = maxReasoningLevels,
        serviceTiers = fastTwoXServiceTier + ultrafastServiceTier,
        contextWindow = 500_000L,
        maxContextWindow = 872_000L,
    ),
    ModelInfo(
        slug = OpenAiModelId("gpt-6-sol"),
        displayName = "GPT-6-Sol",
        defaultReasoningLevel = ReasoningEffort.Medium,
        supportedReasoningLevels = maxReasoningLevels,
        serviceTiers = fastServiceTier,
        contextWindow = 272_000L,
        maxContextWindow = 872_000L,
    ),
    ModelInfo(
        slug = OpenAiModelId("gpt-6-luna"),
        displayName = "GPT-6-Luna",
        defaultReasoningLevel = ReasoningEffort.Medium,
        supportedReasoningLevels = maxReasoningLevels,
        serviceTiers = fastServiceTier,
        contextWindow = 272_000L,
        maxContextWindow = 872_000L,
    ),
    ModelInfo(
        slug = OpenAiModelId("gpt-5.6-sol"),
        displayName = "GPT-5.6-Sol",
        defaultReasoningLevel = ReasoningEffort.Low,
        supportedReasoningLevels = maxReasoningLevels,
        serviceTiers = fastIncreasedUsageServiceTier,
        contextWindow = 272_000L,
        maxContextWindow = 872_000L,
    ),
    ModelInfo(
        slug = OpenAiModelId("gpt-5.6-terra"),
        displayName = "GPT-5.6-Terra",
        defaultReasoningLevel = ReasoningEffort.Medium,
        supportedReasoningLevels = maxReasoningLevels,
        serviceTiers = fastIncreasedUsageServiceTier,
        contextWindow = 272_000L,
        maxContextWindow = 872_000L,
    ),
    ModelInfo(
        slug = OpenAiModelId("gpt-5.6-luna"),
        displayName = "GPT-5.6-Luna",
        defaultReasoningLevel = ReasoningEffort.Medium,
        supportedReasoningLevels = maxReasoningLevels,
        serviceTiers = fastIncreasedUsageServiceTier,
        contextWindow = 272_000L,
        maxContextWindow = 872_000L,
    ),
    ModelInfo(
        slug = OpenAiModelId("gpt-5.5"),
        displayName = "GPT-5.5",
        defaultReasoningLevel = ReasoningEffort.Medium,
        supportedReasoningLevels = standardReasoningLevels,
        serviceTiers = fastIncreasedUsageServiceTier,
        contextWindow = 272_000L,
        maxContextWindow = 272_000L,
    ),
    ModelInfo(
        slug = OpenAiModelId("codex-auto-review"),
        displayName = "Codex Auto Review",
        defaultReasoningLevel = ReasoningEffort.Medium,
        supportedReasoningLevels = maxReasoningLevels,
        serviceTiers = fastIncreasedUsageServiceTier,
        contextWindow = 272_000L,
        maxContextWindow = 872_000L,
    ),
)

public actual fun matchesModelPattern(pattern: String, modelId: String): Boolean {
    var p = 0
    var s = 0
    var starIndex = -1
    var matchIndex = 0
    while (s < modelId.length) {
        when {
            p < pattern.length && pattern[p] == modelId[s] -> {
                p++
                s++
            }
            p < pattern.length && pattern[p] == '*' -> {
                starIndex = p
                matchIndex = s
                p++
            }
            starIndex != -1 -> {
                p = starIndex + 1
                matchIndex++
                s = matchIndex
            }
            else -> return false
        }
    }
    while (p < pattern.length && pattern[p] == '*') {
        p++
    }
    return p == pattern.length
}

public actual fun validateExtraModelIds(extraModelIds: List<OpenAiModelId>) {
    val seen = hashSetOf<String>()
    for (id in extraModelIds) {
        val raw = id.value
        require(raw.isNotBlank() && raw == raw.trim()) {
            "Extra model ID must not be blank or have leading/trailing whitespace: '$raw'."
        }
        require('*' !in raw) {
            "Extra model ID must not contain wildcard '*': '$raw'."
        }
        require(seen.add(raw)) {
            "Duplicate extra model ID: '$raw'."
        }
    }
}

public actual fun validateGeminiExtraModelIds(extraModelIds: List<OpenAiModelId>) {
    validateExtraModelIds(extraModelIds)
    for (id in extraModelIds) {
        val raw = id.value
        require(!raw.startsWith("models/") && '/' !in raw) {
            "Gemini extra model ID must be a single-segment exact model slug without 'models/' or '/': '$raw'."
        }
        require(raw.none { it.isWhitespace() || it.isISOControl() }) {
            "Gemini extra model ID must not contain whitespace or control characters: '$raw'."
        }
    }
}

public actual fun validateModelOverrideRules(rules: List<ProviderModelOverrideRule>) {
    val seen = hashSetOf<String>()
    for (rule in rules) {
        require(seen.add(rule.pattern)) {
            "Duplicate model override rule pattern: '${rule.pattern}'."
        }
    }
}

private val knownEfforts = (DeepSeekConfiguredReasoningEfforts + ReasoningEffort.None + ReasoningEffort.Auto)
    .associateBy { it.wireName }

public actual fun catalogReferenceEffort(protocol: OpenAiResponsesProtocol?, value: String): ReasoningEffort.Known? {
    val known = knownEfforts[value]
    return when (protocol) {
        OpenAiResponsesProtocol.ChatGptOAuth, OpenAiResponsesProtocol.CodexApi ->
            known ?: protocol.normalizeEffort(ReasoningEffort.Custom(value)) as? ReasoningEffort.Known
        OpenAiResponsesProtocol.DeepSeekResponses -> known?.takeIf { it in DeepSeekConfiguredReasoningEfforts }
        null -> known?.takeIf { it in DeepSeekConfiguredReasoningEfforts && it != ReasoningEffort.Max }
        OpenAiResponsesProtocol.Unknown -> null
    }
}

public actual fun projectCatalogModel(
    model: ModelInfo,
    protocol: OpenAiResponsesProtocol?,
    enrichableEffort: Boolean,
    reference: ExtraModelMetadata?,
): CatalogModelProjection {
    val builtin = if (protocol == null) geminiInteractionModels[model.slug]
    else protocol.builtInCatalog.firstOrNull { it.slug == model.slug }
    val missingWindow = model.resolvedContextWindow() == null
    val canFillLevels = enrichableEffort && model.supportedReasoningLevels.isEmpty()
    val online = reference?.let {
        ExtraModelMetadata(
            contextWindow = it.contextWindow.takeIf { missingWindow },
            maxOutputTokens = it.maxOutputTokens.takeIf { model.maxOutputTokens == null },
            supportedReasoningLevels = if (canFillLevels) it.supportedReasoningLevels.mapNotNull { level ->
                catalogReferenceEffort(protocol, level.wireName)
            }.distinct() else emptyList(),
        ).takeUnless { fields ->
            fields.contextWindow == null && fields.maxOutputTokens == null && fields.supportedReasoningLevels.isEmpty()
        }
    }
    val window = if (missingWindow) online?.contextWindow ?: builtin?.resolvedContextWindow() else model.contextWindow
    var levels = model.supportedReasoningLevels
    var default = model.defaultReasoningLevel?.let { protocol?.normalizeEffort(it) ?: it }
    if (canFillLevels) {
        levels = online?.supportedReasoningLevels?.map { ReasoningEffortPreset(it, it.wireName) }
            .orEmpty().ifEmpty { builtin?.supportedReasoningLevels.orEmpty() }
        if (levels.isNotEmpty()) {
            val available = levels.map { it.effort }
            val openAi = protocol == OpenAiResponsesProtocol.ChatGptOAuth || protocol == OpenAiResponsesProtocol.CodexApi
            if (default == null) {
                default = builtin?.defaultReasoningLevel?.takeIf { it in available } ?: when {
                    protocol == null -> null
                    openAi && ReasoningEffort.Medium in available -> ReasoningEffort.Medium
                    protocol == OpenAiResponsesProtocol.DeepSeekResponses && ReasoningEffort.High in available -> ReasoningEffort.High
                    else -> available.first()
                }
            } else if (openAi && default is ReasoningEffort.Known && default !in available) {
                levels = levels + ReasoningEffortPreset(default, default.wireName)
            }
        }
    }
    return CatalogModelProjection(
        model.copy(
            contextWindow = window,
            maxOutputTokens = model.maxOutputTokens ?: online?.maxOutputTokens ?: builtin?.maxOutputTokens,
            supportedReasoningLevels = levels,
            defaultReasoningLevel = default,
        ),
        online,
    )
}

private fun configuredRow(
    id: OpenAiModelId,
    protocol: OpenAiResponsesProtocol?,
    reference: ExtraModelMetadata?,
    rules: List<ProviderModelOverrideRule>,
): CatalogModelRow {
    val projected = projectCatalogModel(ModelInfo(id, id.value), protocol, true, reference)
    // Omission for configured models is a request policy, not an advertised default.
    val base = projected.model.copy(defaultReasoningLevel = null)
    return CatalogModelRow(applyModelOverrides(rules, base), ModelCatalogRowSource.Configured)
}

private inline fun <R> mergeModelOverrides(
    rules: List<ProviderModelOverrideRule>,
    baseModel: ModelInfo,
    matchedRuleIndices: MutableList<Int>? = null,
    onMerged: (
        effective: ModelInfo,
        contextWindowRuleIndex: Int,
        percentRuleIndex: Int,
        autoLimitRuleIndex: Int,
    ) -> R,
): R {
    if (rules.isEmpty()) {
        return onMerged(baseModel, -1, -1, -1)
    }
    var contextWindow = baseModel.contextWindow
    var contextWindowRuleIndex = -1
    var effectivePercent = baseModel.effectiveContextWindowPercent
    var percentRuleIndex = -1
    var autoLimit = baseModel.autoCompactionTokenLimit
    var autoLimitRuleIndex = -1
    var matched = false
    for (index in rules.indices) {
        val rule = rules[index]
        if (!matchesModelPattern(rule.pattern, baseModel.slug.value)) continue
        matched = true
        matchedRuleIndices?.add(index)
        rule.contextWindow?.let {
            contextWindow = it
            contextWindowRuleIndex = index
        }
        rule.effectiveContextWindowPercent?.let {
            effectivePercent = it
            percentRuleIndex = index
        }
        rule.autoCompactionTokenLimit?.let {
            autoLimit = it
            autoLimitRuleIndex = index
        }
    }
    val effective = if (!matched) {
        baseModel
    } else {
        baseModel.copy(
            contextWindow = contextWindow,
            effectiveContextWindowPercent = effectivePercent,
            autoCompactionTokenLimit = autoLimit,
        )
    }
    return onMerged(effective, contextWindowRuleIndex, percentRuleIndex, autoLimitRuleIndex)
}

public actual fun applyModelOverrides(
    rules: List<ProviderModelOverrideRule>,
    model: ModelInfo,
): ModelInfo = mergeModelOverrides(rules, model) { effective, _, _, _ -> effective }

public actual fun projectEffectiveModel(
    baseModel: ModelInfo,
    rules: List<ProviderModelOverrideRule>,
    sessionAutoCompactionLimit: Long?,
): EffectiveModelProjection {
    val matchedRuleIndices = if (rules.isEmpty()) null else mutableListOf<Int>()
    return mergeModelOverrides(rules, baseModel, matchedRuleIndices) {
        effective,
        contextWindowRuleIndex,
        percentRuleIndex,
        autoLimitRuleIndex,
        ->
        val contextWindowSource =
            if (contextWindowRuleIndex >= 0) ModelFieldSource.Rule(contextWindowRuleIndex) else ModelFieldSource.Base
        val percentSource =
            if (percentRuleIndex >= 0) ModelFieldSource.Rule(percentRuleIndex) else ModelFieldSource.Base
        val autoLimitSource =
            if (autoLimitRuleIndex >= 0) ModelFieldSource.Rule(autoLimitRuleIndex) else ModelFieldSource.Base

        val resolvedWindow = effective.resolvedContextWindow()
        val usableWindow = effective.effectiveContextWindow()
        val ninetyPercentCap = effective.compactionContextCap()
        val resolvedAuto = effective.resolvedAutoCompactionTokenLimit(sessionAutoCompactionLimit)

        fun budget(sessionLimit: Long?): CompactionBudget {
            val requested = sessionLimit ?: effective.autoCompactionTokenLimit
            val source = when {
                sessionLimit != null -> CompactionRequestSource.Session
                autoLimitSource is ModelFieldSource.Rule -> autoLimitSource
                requested != null -> CompactionRequestSource.Model
                ninetyPercentCap != null -> CompactionRequestSource.Window
                else -> CompactionRequestSource.Unknown
            }
            val threshold = effective.compactionThreshold(sessionLimit)
            val constraints = buildSet {
                if (threshold != null) {
                    if (requested == threshold) add(CompactionConstraint.RequestedLimit)
                    if (ninetyPercentCap == threshold) add(CompactionConstraint.NinetyPercentOfContext)
                    if (usableWindow == threshold) add(CompactionConstraint.EffectiveWindow)
                }
            }
            return CompactionBudget(source, requested, threshold, constraints)
        }
        val defaultCompaction = budget(null)
        val currentCompaction = sessionAutoCompactionLimit?.let(::budget) ?: defaultCompaction

        val warnings = linkedSetOf<ModelOverrideWarning>()
        val baselineWindow = baseModel.resolvedContextWindow()
        if (contextWindowRuleIndex >= 0 && resolvedWindow != null && baselineWindow != null && resolvedWindow > baselineWindow) {
            warnings += ModelOverrideWarning.RaisedAboveCatalog
        }
        val requestedAuto = currentCompaction.requestedLimit
        if (requestedAuto != null && ninetyPercentCap != null && requestedAuto > ninetyPercentCap) {
            warnings += ModelOverrideWarning.AutoLimitCappedAtNinetyPercent
        }
        if (usableWindow != null && resolvedAuto != null && usableWindow < resolvedAuto) {
            warnings += ModelOverrideWarning.UsableWindowBelowAutoLimit
        }

        EffectiveModelProjection(
            base = baseModel,
            effective = effective,
            matchedRuleIndices = matchedRuleIndices ?: emptyList(),
            contextWindow = resolvedWindow,
            contextWindowSource = contextWindowSource,
            effectiveContextWindowPercent = effective.effectiveContextWindowPercent,
            effectiveContextWindowPercentSource = percentSource,
            autoCompactionTokenLimit = resolvedAuto,
            autoCompactionTokenLimitSource = autoLimitSource,
            effectiveContextWindow = usableWindow,
            defaultCompaction = defaultCompaction,
            currentCompaction = currentCompaction,
            warnings = warnings,
        )
    }
}

public actual fun parseHumanTokenCount(raw: String): Long? {
    val cleaned = raw.trim().replace(",", "").replace("_", "")
    if (cleaned.isEmpty()) return null
    val last = cleaned.last()
    val (digitsPart, multiplierDigits) = when (last) {
        'k', 'K' -> cleaned.dropLast(1).trimEnd() to 3
        'm', 'M' -> cleaned.dropLast(1).trimEnd() to 6
        else -> cleaned to 0
    }
    if (digitsPart.isEmpty()) return null
    val parts = digitsPart.split('.')
    if (parts.size > 2) return null
    val wholePart = parts[0]
    val fracPart = parts.getOrNull(1).orEmpty()
    if (wholePart.isEmpty() || !wholePart.all(Char::isDigit)) return null
    if (parts.size == 2 && (fracPart.isEmpty() || !fracPart.all(Char::isDigit))) return null
    val trimmedFrac = fracPart.trimEnd('0')
    if (trimmedFrac.length > multiplierDigits) return null
    val scaledStr = wholePart + trimmedFrac + "0".repeat(multiplierDigits - trimmedFrac.length)
    val value = scaledStr.toLongOrNull() ?: return null
    return value.takeIf { it > 0L }
}

public actual fun parseEffectiveContextWindowPercent(raw: String): Long? {
    val digits = raw.trim().removeSuffix("%").trimEnd()
    if (digits.isEmpty() || digits.any { it !in '0'..'9' }) return null
    return digits.toLongOrNull()?.takeIf { it in MinEffectiveContextWindowPercent..MaxEffectiveContextWindowPercent }
}
