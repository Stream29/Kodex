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
    when (protocol) {
        OpenAiResponsesProtocol.ChatGptOAuth, OpenAiResponsesProtocol.CodexApi -> availableServiceTiers()
        OpenAiResponsesProtocol.DeepSeekResponses, OpenAiResponsesProtocol.Unknown -> emptyList()
    }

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
    ModelCatalogRowSource.Configured -> emptyList()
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
        val row = projectCatalogRowInternal(remote, ModelCatalogRowSource.Remote, protocol, rules)
        return row.takeUnless { it.disabled }
    }
    if (effectiveExtraModelIds != null && model in effectiveExtraModelIds) {
        val row = configuredRow(model, protocol, extraModelMetadata[model], rules)
        return row.takeUnless { it.disabled }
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
            rows += projectCatalogRowInternal(model, ModelCatalogRowSource.Remote, protocol, rules)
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

public actual fun matchesModelPattern(pattern: String, modelId: String, literal: Boolean): Boolean {
    if (literal) return pattern == modelId
    var p = 0
    var s = 0
    var starIndex = -1
    var matchIndex = 0
    while (s < modelId.length) {
        when {
            p < pattern.length && pattern[p] == '*' -> {
                starIndex = p
                matchIndex = s
                p++
            }
            p < pattern.length && pattern[p] == modelId[s] -> {
                p++
                s++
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

private fun requireGeminiSingleSegmentModelName(raw: String, label: String) {
    require(!raw.startsWith("models/") && '/' !in raw) {
        "$label must be a single-segment exact model slug without 'models/' or '/': '$raw'."
    }
    require(raw.none { it.isWhitespace() || it.isISOControl() }) {
        "$label must not contain whitespace or control characters: '$raw'."
    }
}

public actual fun validateGeminiExtraModelIds(extraModelIds: List<OpenAiModelId>) {
    validateExtraModelIds(extraModelIds)
    for (id in extraModelIds) {
        requireGeminiSingleSegmentModelName(id.value, "Gemini extra model ID")
    }
}

public actual fun validateModelOverrideRules(rules: List<ProviderModelOverrideRule>) {
    val seen = hashSetOf<Pair<String, Boolean>>()
    for (rule in rules) {
        val key = rule.pattern to rule.literal
        require(seen.add(key)) {
            "Duplicate model override rule selector: ('${rule.pattern}', literal=${rule.literal})."
        }
    }
}

private val GeminiCanonicalEfforts: Set<ReasoningEffort.Known> = setOf(
    ReasoningEffort.Minimal,
    ReasoningEffort.Low,
    ReasoningEffort.Medium,
    ReasoningEffort.High,
    ReasoningEffort.XHigh,
)

private val CodexCanonicalEfforts: Set<ReasoningEffort.Known> =
    (DeepSeekConfiguredReasoningEfforts + ReasoningEffort.None + ReasoningEffort.Auto).toSet()

private val serviceTiersByWireName: Map<String, ServiceTier> =
    ServiceTier.entries.associateBy { it.requestValue }

private fun allowedEffortsFor(protocol: OpenAiResponsesProtocol?): Set<ReasoningEffort.Known> = when (protocol) {
    OpenAiResponsesProtocol.ChatGptOAuth, OpenAiResponsesProtocol.CodexApi -> CodexCanonicalEfforts
    OpenAiResponsesProtocol.DeepSeekResponses -> DeepSeekConfiguredReasoningEfforts.toSet()
    null -> GeminiCanonicalEfforts
    OpenAiResponsesProtocol.Unknown -> emptySet()
}

private fun decodeCanonicalEffort(value: String): ReasoningEffort.Known =
    checkNotNull(knownEfforts[value]) { "Unknown canonical reasoning effort '$value'." }

private fun decodeCanonicalServiceTier(value: String): ServiceTier =
    checkNotNull(serviceTiersByWireName[value]) { "Unknown canonical service tier '$value'." }

public actual fun validateModelOverrideRulesForProtocol(
    rules: List<ProviderModelOverrideRule>,
    protocol: OpenAiResponsesProtocol?,
) {
    validateModelOverrideRules(rules)
    val allowedEfforts = allowedEffortsFor(protocol)
    val isCodex = protocol == OpenAiResponsesProtocol.ChatGptOAuth || protocol == OpenAiResponsesProtocol.CodexApi
    val isCodexApi = protocol == OpenAiResponsesProtocol.CodexApi
    val isGemini = protocol == null
    for (rule in rules) {
        rule.efforts?.let { list ->
            require(allowedEfforts.isNotEmpty()) {
                "Reasoning effort overrides are not supported for protocol $protocol."
            }
            for (raw in list) {
                val effort = decodeCanonicalEffort(raw)
                require(effort in allowedEfforts) {
                    "Reasoning effort '$raw' is not supported for protocol $protocol."
                }
            }
        }
        rule.defaultEffort?.let { raw ->
            require(allowedEfforts.isNotEmpty()) {
                "Default effort overrides are not supported for protocol $protocol."
            }
            val effort = decodeCanonicalEffort(raw)
            require(effort in allowedEfforts) {
                "Default reasoning effort '$raw' is not supported for protocol $protocol."
            }
        }
        require(rule.tiers == null || isCodex) {
            "Service tier overrides are only supported for ChatGPT OAuth and Codex API."
        }
        require(rule.inputModalities == null || isCodex) {
            "Input modality overrides are only supported for ChatGPT OAuth and Codex API."
        }
        require(rule.supportedInApi == null || isCodexApi) {
            "supportedInApi overrides are only supported for Codex API."
        }
        if (rule.member != null) {
            require(rule.member != ModelOverrideMemberAction.Allow || isGemini) {
                "Member allow overrides are only supported for Gemini Interactions."
            }
            if (isGemini) {
                requireGeminiSingleSegmentModelName(rule.pattern, "Gemini member override pattern")
            }
        }
        rule.clear?.let { fields ->
            for (field in fields) {
                when (field) {
                    ModelOverrideClearableField.ContextWindow,
                    ModelOverrideClearableField.EffectiveContextWindowPercent,
                    ModelOverrideClearableField.AutoCompactionTokenLimit,
                    ModelOverrideClearableField.MaxOutputTokens,
                    -> Unit
                    ModelOverrideClearableField.DefaultEffort ->
                        require(allowedEfforts.isNotEmpty()) {
                            "Clearing defaultEffort is not supported for protocol $protocol."
                        }
                    ModelOverrideClearableField.InputModalities ->
                        require(isCodex) {
                            "Clearing inputModalities is only supported for ChatGPT OAuth and Codex API."
                        }
                    ModelOverrideClearableField.SupportedInApi ->
                        require(isCodexApi) {
                            "Clearing supportedInApi is only supported for Codex API."
                        }
                }
            }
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

public actual fun ModelInfo.canEnrichReasoningEfforts(
    enrichableEffort: Boolean,
    reference: ExtraModelMetadata?,
): Boolean = enrichableEffort && supportedReasoningLevels.isEmpty() && reference?.effortBlocked != true

public actual fun projectCatalogModel(
    model: ModelInfo,
    protocol: OpenAiResponsesProtocol?,
    enrichableEffort: Boolean,
    reference: ExtraModelMetadata?,
): CatalogModelProjection {
    val builtin = if (protocol == null) geminiInteractionModels[model.slug]
    else protocol.builtInCatalog.firstOrNull { it.slug == model.slug }
    val missingWindow = model.resolvedContextWindow() == null
    val canFillLevels = model.canEnrichReasoningEfforts(enrichableEffort, reference)
    val online = reference?.let {
        ExtraModelMetadata(
            contextWindow = it.contextWindow.takeIf { missingWindow },
            maxOutputTokens = it.maxOutputTokens.takeIf { model.maxOutputTokens == null },
            supportedReasoningLevels = if (canFillLevels) it.supportedReasoningLevels.mapNotNull { level ->
                catalogReferenceEffort(protocol, level.wireName)
            }.distinct() else emptyList(),
        ).takeIf { fields -> fields.hasOnlineFields }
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

private fun projectCatalogRowInternal(
    baseModel: ModelInfo,
    source: ModelCatalogRowSource,
    protocol: OpenAiResponsesProtocol?,
    rules: List<ProviderModelOverrideRule>,
    effortBlocked: Boolean = false,
): CatalogModelRow {
    val projection = projectEffectiveModelInternal(
        baseModel = baseModel,
        source = source,
        protocol = protocol,
        rules = rules,
        useProtocolPolicy = true,
        effortBlocked = effortBlocked,
    )
    return CatalogModelRow(
        model = projection.effective,
        source = source,
        disabled = projection.disabled,
        projection = projection,
    )
}

private fun configuredRow(
    id: OpenAiModelId,
    protocol: OpenAiResponsesProtocol?,
    reference: ExtraModelMetadata?,
    rules: List<ProviderModelOverrideRule>,
): CatalogModelRow {
    val model = ModelInfo(id, id.value)
    val blocked = reference?.effortBlocked == true
    val projected = projectCatalogModel(
        model = model,
        protocol = protocol,
        enrichableEffort = model.canEnrichReasoningEfforts(enrichableEffort = true, reference = reference),
        reference = reference,
    )
    // Omission for configured models is a request policy, not an advertised default.
    val base = projected.model.copy(defaultReasoningLevel = null)
    return projectCatalogRowInternal(
        baseModel = base,
        source = ModelCatalogRowSource.Configured,
        protocol = protocol,
        rules = rules,
        effortBlocked = blocked,
    )
}

private fun ModelInfo.policyEfforts(
    protocol: OpenAiResponsesProtocol?,
    source: ModelCatalogRowSource,
    useProtocolPolicy: Boolean,
): List<ReasoningEffort.Known> = when {
    !useProtocolPolicy -> availableReasoningEfforts()
    protocol == null -> availableReasoningEfforts()
    else -> availableReasoningEfforts(protocol, source)
}

private fun ModelInfo.policyTiers(
    protocol: OpenAiResponsesProtocol?,
    source: ModelCatalogRowSource,
    useProtocolPolicy: Boolean,
): List<ServiceTier> = when {
    !useProtocolPolicy -> availableServiceTiers()
    protocol == null -> emptyList()
    else -> availableServiceTiers(protocol, source)
}

private fun ModelInfo.policyDefaultEffort(
    protocol: OpenAiResponsesProtocol?,
    useProtocolPolicy: Boolean,
): ReasoningEffort.Known? {
    val raw = defaultReasoningLevel ?: return null
    val normalized = if (useProtocolPolicy && protocol != null) protocol.normalizeEffort(raw) else raw
    return normalized as? ReasoningEffort.Known
}

private fun fieldSource(index: Int): ModelFieldSource =
    if (index >= 0) ModelFieldSource.Rule(index) else ModelFieldSource.Base

private fun projectEffectiveModelInternal(
    baseModel: ModelInfo,
    source: ModelCatalogRowSource,
    protocol: OpenAiResponsesProtocol?,
    rules: List<ProviderModelOverrideRule>,
    useProtocolPolicy: Boolean,
    effortBlocked: Boolean = false,
): EffectiveModelProjection {
    val baseEfforts = baseModel.policyEfforts(protocol, source, useProtocolPolicy)
    val baseDefaultEffort = baseModel.policyDefaultEffort(protocol, useProtocolPolicy)
    val baseTiers = baseModel.policyTiers(protocol, source, useProtocolPolicy)
    val baseInputModalities = baseModel.inputModalities
    val baseSupportedInApi = baseModel.supportedInApi

    var contextWindow = baseModel.contextWindow
    var maxContextWindow = baseModel.maxContextWindow
    var contextWindowRuleIndex = -1
    var contextWindowCleared = false

    var effectivePercent = baseModel.effectiveContextWindowPercent
    var percentRuleIndex = -1
    var percentCleared = false

    var autoLimit = baseModel.autoCompactionTokenLimit
    var autoLimitRuleIndex = -1
    var autoLimitCleared = false

    var maxOutputTokens = baseModel.maxOutputTokens
    var maxOutputTokensRuleIndex = -1
    var maxOutputTokensCleared = false

    var efforts = baseEfforts
    var effortsRuleIndex = -1

    var defaultEffortRaw = baseModel.defaultReasoningLevel
    var declaredDefaultEffort = baseDefaultEffort
    var defaultEffortRuleIndex = -1
    var defaultEffortCleared = false

    var tiers = baseTiers
    var tiersRuleIndex = -1

    var inputModalities = baseInputModalities
    var inputModalitiesRuleIndex = -1
    var inputModalitiesCleared = false

    var supportedInApi = baseSupportedInApi
    var supportedInApiRuleIndex = -1
    var supportedInApiCleared = false

    var memberAction: ModelOverrideMemberAction? = null
    var memberRuleIndex = -1

    val matchedRuleIndices = if (rules.isEmpty()) null else mutableListOf<Int>()
    var matched = false
    for (index in rules.indices) {
        val rule = rules[index]
        if (!matchesModelPattern(rule.pattern, baseModel.slug.value, rule.literal)) continue
        matched = true
        matchedRuleIndices?.add(index)
        rule.contextWindow?.let {
            contextWindow = it
            maxContextWindow = baseModel.maxContextWindow
            contextWindowRuleIndex = index
            contextWindowCleared = false
        }
        rule.effectiveContextWindowPercent?.let {
            effectivePercent = it
            percentRuleIndex = index
            percentCleared = false
        }
        rule.autoCompactionTokenLimit?.let {
            autoLimit = it
            autoLimitRuleIndex = index
            autoLimitCleared = false
        }
        rule.maxOutputTokens?.let {
            maxOutputTokens = it
            maxOutputTokensRuleIndex = index
            maxOutputTokensCleared = false
        }
        rule.efforts?.let { list ->
            efforts = list.map(::decodeCanonicalEffort)
            effortsRuleIndex = index
        }
        rule.defaultEffort?.let { raw ->
            val known = decodeCanonicalEffort(raw)
            defaultEffortRaw = known
            declaredDefaultEffort = known
            defaultEffortRuleIndex = index
            defaultEffortCleared = false
        }
        rule.tiers?.let { list ->
            tiers = list.map(::decodeCanonicalServiceTier)
            tiersRuleIndex = index
        }
        rule.inputModalities?.let { list ->
            inputModalities = list
            inputModalitiesRuleIndex = index
            inputModalitiesCleared = false
        }
        rule.supportedInApi?.let { flag ->
            supportedInApi = flag
            supportedInApiRuleIndex = index
            supportedInApiCleared = false
        }
        rule.member?.let { action ->
            memberAction = action
            memberRuleIndex = index
        }
        rule.clear?.let { fields ->
            for (field in fields) {
                when (field) {
                    ModelOverrideClearableField.ContextWindow -> {
                        contextWindow = null
                        maxContextWindow = null
                        contextWindowRuleIndex = index
                        contextWindowCleared = true
                    }
                    ModelOverrideClearableField.EffectiveContextWindowPercent -> {
                        effectivePercent = DefaultEffectiveContextWindowPercent
                        percentRuleIndex = index
                        percentCleared = true
                    }
                    ModelOverrideClearableField.AutoCompactionTokenLimit -> {
                        autoLimit = null
                        autoLimitRuleIndex = index
                        autoLimitCleared = true
                    }
                    ModelOverrideClearableField.MaxOutputTokens -> {
                        maxOutputTokens = null
                        maxOutputTokensRuleIndex = index
                        maxOutputTokensCleared = true
                    }
                    ModelOverrideClearableField.DefaultEffort -> {
                        defaultEffortRaw = null
                        declaredDefaultEffort = null
                        defaultEffortRuleIndex = index
                        defaultEffortCleared = true
                    }
                    ModelOverrideClearableField.InputModalities -> {
                        inputModalities = null
                        inputModalitiesRuleIndex = index
                        inputModalitiesCleared = true
                    }
                    ModelOverrideClearableField.SupportedInApi -> {
                        supportedInApi = null
                        supportedInApiRuleIndex = index
                        supportedInApiCleared = true
                    }
                }
            }
        }
    }

    val effective = if (!matched) {
        baseModel
    } else {
        val effectivePresets = if (effortsRuleIndex >= 0) {
            efforts.map { ReasoningEffortPreset(it, it.wireName) }
        } else {
            baseModel.supportedReasoningLevels
        }
        val effectiveServiceTiers = if (tiersRuleIndex >= 0) {
            tiers.map { tier ->
                baseModel.serviceTiers.firstOrNull { it.id == tier.requestValue }
                    ?: ModelServiceTier(tier.requestValue, tier.requestValue, tier.requestValue)
            }
        } else {
            baseModel.serviceTiers
        }
        baseModel.copy(
            defaultReasoningLevel = defaultEffortRaw,
            supportedReasoningLevels = effectivePresets,
            serviceTiers = effectiveServiceTiers,
            contextWindow = contextWindow,
            maxContextWindow = maxContextWindow,
            autoCompactionTokenLimit = autoLimit,
            effectiveContextWindowPercent = effectivePercent,
            maxOutputTokens = maxOutputTokens,
            inputModalities = inputModalities,
            supportedInApi = supportedInApi,
        )
    }

    val contextWindowSource = fieldSource(contextWindowRuleIndex)
    val percentSource = fieldSource(percentRuleIndex)
    val autoLimitSource = fieldSource(autoLimitRuleIndex)
    val maxOutputTokensSource = fieldSource(maxOutputTokensRuleIndex)
    val effortsSource = fieldSource(effortsRuleIndex)
    val defaultEffortSource = fieldSource(defaultEffortRuleIndex)
    val tiersSource = fieldSource(tiersRuleIndex)
    val inputModalitiesSource = fieldSource(inputModalitiesRuleIndex)
    val supportedInApiSource = fieldSource(supportedInApiRuleIndex)
    val memberSource = fieldSource(memberRuleIndex)

    val clearedFields = buildSet {
        if (contextWindowCleared) add(ModelOverrideClearableField.ContextWindow)
        if (percentCleared) add(ModelOverrideClearableField.EffectiveContextWindowPercent)
        if (autoLimitCleared) add(ModelOverrideClearableField.AutoCompactionTokenLimit)
        if (maxOutputTokensCleared) add(ModelOverrideClearableField.MaxOutputTokens)
        if (defaultEffortCleared) add(ModelOverrideClearableField.DefaultEffort)
        if (inputModalitiesCleared) add(ModelOverrideClearableField.InputModalities)
        if (supportedInApiCleared) add(ModelOverrideClearableField.SupportedInApi)
    }

    val resolvedWindow = effective.resolvedContextWindow()
    val usableWindow = effective.effectiveContextWindow()
    val ninetyPercentCap = effective.compactionContextCap()
    val requestedAuto = effective.autoCompactionTokenLimit
    val resolvedAuto = effective.resolvedAutoCompactionTokenLimit()
    val compactionSource = when {
        requestedAuto != null && autoLimitSource is ModelFieldSource.Rule -> autoLimitSource
        requestedAuto != null -> CompactionRequestSource.Model
        ninetyPercentCap != null -> CompactionRequestSource.Window
        else -> CompactionRequestSource.Unknown
    }
    val threshold = effective.compactionThreshold()
    val constraints = buildSet {
        if (threshold != null) {
            if (requestedAuto == threshold) add(CompactionConstraint.RequestedLimit)
            if (ninetyPercentCap == threshold) add(CompactionConstraint.NinetyPercentOfContext)
            if (usableWindow == threshold) add(CompactionConstraint.EffectiveWindow)
        }
    }

    val warnings = linkedSetOf<ModelOverrideWarning>()
    val baselineWindow = baseModel.resolvedContextWindow()
    if (contextWindowRuleIndex >= 0 && !contextWindowCleared &&
        resolvedWindow != null && baselineWindow != null && resolvedWindow > baselineWindow
    ) {
        warnings += ModelOverrideWarning.RaisedAboveCatalog
    }
    if (requestedAuto != null && ninetyPercentCap != null && requestedAuto > ninetyPercentCap) {
        warnings += ModelOverrideWarning.AutoLimitCappedAtNinetyPercent
    }
    if (usableWindow != null && resolvedAuto != null && usableWindow < resolvedAuto) {
        warnings += ModelOverrideWarning.UsableWindowBelowAutoLimit
    }
    val defaultEffort = declaredDefaultEffort?.takeIf { it in efforts }
    if (declaredDefaultEffort != null && declaredDefaultEffort !in efforts) {
        warnings += ModelOverrideWarning.DefaultEffortOutOfRange
    }

    val disabled = memberAction == ModelOverrideMemberAction.Disable
    val apiSupported = when {
        useProtocolPolicy && protocol == OpenAiResponsesProtocol.CodexApi -> supportedInApi != false
        !useProtocolPolicy -> supportedInApi != false
        else -> true
    }
    val supportsText = when {
        inputModalitiesRuleIndex >= 0 -> inputModalities?.contains("text") ?: true
        useProtocolPolicy && source == ModelCatalogRowSource.Configured -> true
        else -> inputModalities?.contains("text") ?: true
    }
    val supportsImage = when {
        inputModalitiesRuleIndex >= 0 -> inputModalities?.contains("image") ?: true
        useProtocolPolicy && source == ModelCatalogRowSource.Configured -> true
        else -> inputModalities?.contains("image") ?: true
    }
    val responsesEligible = when {
        disabled -> false
        !useProtocolPolicy -> apiSupported && supportsText
        protocol == null -> true
        protocol == OpenAiResponsesProtocol.ChatGptOAuth || protocol == OpenAiResponsesProtocol.CodexApi ->
            apiSupported && supportsText
        protocol == OpenAiResponsesProtocol.DeepSeekResponses -> true
        else -> false
    }

    return EffectiveModelProjection(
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
        compaction = CompactionBudget(compactionSource, requestedAuto, threshold, constraints),
        warnings = warnings,
        source = source,
        maxOutputTokens = maxOutputTokens,
        maxOutputTokensSource = maxOutputTokensSource,
        efforts = efforts,
        effortsSource = effortsSource,
        defaultEffort = defaultEffort,
        declaredDefaultEffort = declaredDefaultEffort,
        defaultEffortSource = defaultEffortSource,
        tiers = tiers,
        tiersSource = tiersSource,
        inputModalities = inputModalities,
        inputModalitiesSource = inputModalitiesSource,
        supportedInApi = supportedInApi,
        supportedInApiSource = supportedInApiSource,
        memberAction = memberAction,
        memberSource = memberSource,
        disabled = disabled,
        apiSupported = apiSupported,
        supportsTextInput = supportsText,
        supportsImageInput = supportsImage,
        responsesEligible = responsesEligible,
        clearedFields = clearedFields,
        effortBlocked = effortBlocked,
        baseEfforts = baseEfforts,
        baseDefaultEffort = baseDefaultEffort,
        baseTiers = baseTiers,
        baseInputModalities = baseInputModalities,
        baseSupportedInApi = baseSupportedInApi,
    )
}

public actual fun projectEffectiveModel(
    baseModel: ModelInfo,
    rules: List<ProviderModelOverrideRule>,
): EffectiveModelProjection = projectEffectiveModelInternal(
    baseModel = baseModel,
    source = ModelCatalogRowSource.Remote,
    protocol = null,
    rules = rules,
    useProtocolPolicy = false,
)

public actual fun projectCatalogModelRow(
    baseModel: ModelInfo,
    source: ModelCatalogRowSource,
    protocol: OpenAiResponsesProtocol?,
    rules: List<ProviderModelOverrideRule>,
    effortBlocked: Boolean,
): EffectiveModelProjection = projectEffectiveModelInternal(
    baseModel = baseModel,
    source = source,
    protocol = protocol,
    rules = rules,
    useProtocolPolicy = true,
    effortBlocked = effortBlocked,
)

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
