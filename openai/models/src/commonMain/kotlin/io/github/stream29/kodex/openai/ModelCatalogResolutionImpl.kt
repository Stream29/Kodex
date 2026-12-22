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

public actual val OpenAiResponsesProtocol.enrichesCatalogWithBuiltIn: Boolean
    get() = when (this) {
        OpenAiResponsesProtocol.ChatGptOAuth, OpenAiResponsesProtocol.CodexApi -> true
        OpenAiResponsesProtocol.DeepSeekResponses, OpenAiResponsesProtocol.Unknown -> false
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

public actual fun validateModelOverrideRules(rules: List<ProviderModelOverrideRule>) {
    val seen = hashSetOf<String>()
    for (rule in rules) {
        require(seen.add(rule.pattern)) {
            "Duplicate model override rule pattern: '${rule.pattern}'."
        }
    }
}

public actual fun enrichModelCatalog(
    models: List<ModelInfo>,
    extraModelIds: List<OpenAiModelId>,
    enrichWithBuiltIn: Boolean,
): List<ModelInfo> {
    val merged = linkedMapOf<OpenAiModelId, ModelInfo>()
    for (model in models) {
        if (model.slug !in merged) {
            merged[model.slug] = if (enrichWithBuiltIn) model.overlayBuiltInMetadata() else model
        }
    }
    for (extraId in extraModelIds) {
        if (extraId !in merged) {
            val base = ModelInfo(slug = extraId, displayName = extraId.value)
            merged[extraId] = if (enrichWithBuiltIn) base.overlayBuiltInMetadata() else base
        }
    }
    return merged.values.toList()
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

public actual fun resolveModelInfo(
    baseModels: List<ModelInfo>,
    model: OpenAiModelId,
    rules: List<ProviderModelOverrideRule>,
): ModelInfo {
    val baseMatch = baseModels.matchCatalogModel(model.value)
    val baseResolved = baseMatch?.copy(slug = model) ?: fallbackModelInfo(model)
    return applyModelOverrides(rules, baseResolved)
}

public actual fun projectEffectiveModel(
    baseModel: ModelInfo,
    rules: List<ProviderModelOverrideRule>,
    sessionAutoCompactionLimit: Long?,
    builtInCatalog: List<ModelInfo>,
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
        val resolvedAuto = effective.resolvedAutoCompactionTokenLimit(sessionAutoCompactionLimit)
        val threshold = effective.compactionThreshold(sessionAutoCompactionLimit)

        val warnings = linkedSetOf<ModelOverrideWarning>()
        val baselineWindow = baseModel.resolvedContextWindow()
            ?: builtInCatalog.matchCatalogModel(baseModel.slug.value)?.resolvedContextWindow()
        if (contextWindowRuleIndex >= 0 && resolvedWindow != null && baselineWindow != null && resolvedWindow > baselineWindow) {
            warnings += ModelOverrideWarning.RaisedAboveCatalog
        }
        val requestedAuto = sessionAutoCompactionLimit ?: effective.autoCompactionTokenLimit
        val ninetyPercentCap = resolvedWindow?.let { it * 9L / 10L }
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
            compactionThreshold = threshold,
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

private fun ModelInfo.overlayBuiltInMetadata(): ModelInfo {
    val builtIn = BuiltInModelCatalog.matchCatalogModel(slug.value) ?: return this
    val resolvedContextWindow = contextWindow ?: builtIn.contextWindow
    val resolvedMaxContextWindow = maxContextWindow ?: if (contextWindow == null) builtIn.maxContextWindow else null
    val resolvedDefaultReasoning = defaultReasoningLevel ?: builtIn.defaultReasoningLevel
    val resolvedSupportedReasoning = supportedReasoningLevels.ifEmpty { builtIn.supportedReasoningLevels }
    if (
        resolvedContextWindow == contextWindow &&
        resolvedMaxContextWindow == maxContextWindow &&
        resolvedDefaultReasoning == defaultReasoningLevel &&
        resolvedSupportedReasoning == supportedReasoningLevels
    ) {
        return this
    }
    return copy(
        contextWindow = resolvedContextWindow,
        maxContextWindow = resolvedMaxContextWindow,
        defaultReasoningLevel = resolvedDefaultReasoning,
        supportedReasoningLevels = resolvedSupportedReasoning,
    )
}

private fun List<ModelInfo>.matchCatalogModel(requestedSlug: String): ModelInfo? {
    if (isEmpty()) return null
    var bestDirect: ModelInfo? = null
    var bestDirectLength = -1
    var bestFallback: ModelInfo? = null
    var bestFallbackLength = -1
    var fallbackResolved = false
    var fallbackSlug: String? = null

    for (candidate in this) {
        val candidateSlug = candidate.slug.value
        if (candidateSlug.length > bestDirectLength && requestedSlug.startsWith(candidateSlug)) {
            if (candidateSlug.length == requestedSlug.length) {
                return candidate
            }
            bestDirect = candidate
            bestDirectLength = candidateSlug.length
            continue
        }
        if (bestDirect != null) continue
        if (!fallbackResolved) {
            fallbackSlug = requestedSlug.singleNamespaceSuffix()
            fallbackResolved = true
        }
        val activeFallbackSlug = fallbackSlug ?: continue
        if (candidateSlug.length > bestFallbackLength && activeFallbackSlug.startsWith(candidateSlug)) {
            bestFallback = candidate
            bestFallbackLength = candidateSlug.length
        }
    }

    return bestDirect ?: bestFallback
}

private fun String.singleNamespaceSuffix(): String? {
    val slashIndex = indexOf('/')
    if (slashIndex <= 0 || slashIndex == lastIndex || indexOf('/', slashIndex + 1) >= 0) {
        return null
    }
    val namespace = substring(0, slashIndex)
    if (namespace.any { character -> !character.isAsciiProviderNamespaceCharacter() }) {
        return null
    }
    return substring(slashIndex + 1)
}

private fun Char.isAsciiProviderNamespaceCharacter(): Boolean =
    isAsciiLetterOrDigit() || this == '_' || this == '-'

private fun Char.isAsciiLetterOrDigit(): Boolean =
    this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9'

private fun fallbackModelInfo(model: OpenAiModelId): ModelInfo =
    ModelInfo(
        slug = model,
        displayName = model.value,
        contextWindow = FallbackContextWindow,
        maxContextWindow = FallbackContextWindow,
        effectiveContextWindowPercent = DefaultEffectiveContextWindowPercent,
    )
