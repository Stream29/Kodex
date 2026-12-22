package io.github.stream29.kodex.openai

import kotlinx.serialization.Serializable

/** Conservative fallback context window used for unrecognized models (272k tokens). */
public const val FallbackContextWindow: Long = 272_000L

/** Inclusive bounds for the usable fraction of a model's context window, in percent. */
public const val MinEffectiveContextWindowPercent: Long = 1L
public const val MaxEffectiveContextWindowPercent: Long = 100L

/**
 * Bundled reference catalog mirrored from Codex's `models.json` and supplemented
 * with verified live metadata. Serves as fallback when a provider has not yet
 * completed a remote `/models` fetch, and as built-in metadata enrichment source.
 */
public expect val BuiltInModelCatalog: List<ModelInfo>

/** Cold-start metadata, never merged into a successful DeepSeek catalog. */
public expect val OpenAiResponsesProtocol.builtInCatalog: List<ModelInfo>

/** Whether remote and extra models may inherit missing metadata from [BuiltInModelCatalog]. */
public expect val OpenAiResponsesProtocol.enrichesCatalogWithBuiltIn: Boolean

/** Resolve legacy aliases only at a known OpenAI protocol boundary. */
public expect fun OpenAiResponsesProtocol.normalizeEffort(effort: ReasoningEffort): ReasoningEffort

/**
 * Selectable efforts in catalog order after protocol normalization. With no presets,
 * ChatGPT OAuth and Codex API allow only the declared default, or Medium if absent.
 * Unknown defaults or presets never trigger a fallback. DeepSeek and unknown protocols
 * require advertised presets; DeepSeek also excludes None and Auto.
 */
public expect fun ModelInfo.availableReasoningEfforts(protocol: OpenAiResponsesProtocol): List<ReasoningEffort.Known>

public expect fun ModelInfo.availableServiceTiers(protocol: OpenAiResponsesProtocol): List<ServiceTier>

/** Exact identity for capability checks. Prefix matching is reserved for budgets. */
public expect fun exactModelOrNull(
    baseModels: List<ModelInfo>,
    model: OpenAiModelId,
    rules: List<ProviderModelOverrideRule> = emptyList(),
): ModelInfo?

/**
 * Provider-scoped metadata override rule matched against model slugs using a
 * case-sensitive, full-string anchored pure `*` wildcard glob.
 *
 * Rules transform metadata only and never insert models into a catalog.
 *
 * @property contextWindow Window in tokens, or null to leave it unchanged.
 * @property effectiveContextWindowPercent Usable percentage, or null to leave it unchanged.
 * @property autoCompactionTokenLimit Compaction limit in tokens, or null to leave it unchanged.
 */
@Serializable
public data class ProviderModelOverrideRule(
    public val pattern: String,
    public val contextWindow: Long? = null,
    public val effectiveContextWindowPercent: Long? = null,
    public val autoCompactionTokenLimit: Long? = null,
) {
    init {
        require(pattern.isNotBlank() && pattern == pattern.trim()) {
            "ProviderModelOverrideRule pattern must not be blank or have leading/trailing whitespace."
        }
        require(
            contextWindow != null ||
                effectiveContextWindowPercent != null ||
                autoCompactionTokenLimit != null,
        ) {
            "ProviderModelOverrideRule must override at least one field."
        }
        require(contextWindow == null || contextWindow > 0L) {
            "ProviderModelOverrideRule contextWindow must be positive."
        }
        require(
            effectiveContextWindowPercent == null ||
                effectiveContextWindowPercent in MinEffectiveContextWindowPercent..MaxEffectiveContextWindowPercent,
        ) {
            "ProviderModelOverrideRule effectiveContextWindowPercent must be within " +
                "$MinEffectiveContextWindowPercent..$MaxEffectiveContextWindowPercent."
        }
        require(autoCompactionTokenLimit == null || autoCompactionTokenLimit > 0L) {
            "ProviderModelOverrideRule autoCompactionTokenLimit must be positive."
        }
    }
}

/** Provenance of an individual resolved model metadata field. */
public sealed interface ModelFieldSource {
    /** Overridden by the rule at zero-based [index] in the provider's override rule list. */
    public data class Rule(public val index: Int) : ModelFieldSource

    /** Inherited from base model metadata or default calculations without a field override rule. */
    public data object Base : ModelFieldSource
}

/** Non-blocking diagnostic warnings for an effective model configuration. */
public enum class ModelOverrideWarning {
    /** The overridden context window exceeds the upstream/built-in baseline window. */
    RaisedAboveCatalog,

    /** The requested auto-compaction limit exceeds 90% of the resolved context window and is capped. */
    AutoLimitCappedAtNinetyPercent,

    /** The usable effective context window is smaller than the resolved auto-compaction limit. */
    UsableWindowBelowAutoLimit,
}

/**
 * Structured projection of one base model after applying provider-level override rules,
 * carrying field provenance and diagnostic warnings for preview and inspection UIs.
 */
public data class EffectiveModelProjection(
    public val base: ModelInfo,
    public val effective: ModelInfo,
    public val matchedRuleIndices: List<Int>,
    public val contextWindow: Long?,
    public val contextWindowSource: ModelFieldSource,
    public val effectiveContextWindowPercent: Long,
    public val effectiveContextWindowPercentSource: ModelFieldSource,
    public val autoCompactionTokenLimit: Long?,
    public val autoCompactionTokenLimitSource: ModelFieldSource,
    public val effectiveContextWindow: Long?,
    public val compactionThreshold: Long?,
    public val warnings: Set<ModelOverrideWarning>,
) {
    /** True when at least one matching override rule changed effective metadata or thresholds. */
    public val hasOverrideChange: Boolean
        get() = matchedRuleIndices.isNotEmpty() && (
            effective.resolvedContextWindow() != base.resolvedContextWindow() ||
                effective.effectiveContextWindowPercent != base.effectiveContextWindowPercent ||
                effective.autoCompactionTokenLimit != base.autoCompactionTokenLimit ||
                effective.effectiveContextWindow() != base.effectiveContextWindow() ||
                effective.compactionThreshold(null) != base.compactionThreshold(null)
            )
}

/**
 * Matches [modelId] against a case-sensitive, full-string anchored `*` wildcard [pattern].
 * Each `*` matches zero or more arbitrary characters, including `/`.
 */
public expect fun matchesModelPattern(pattern: String, modelId: String): Boolean

/** Validates extra model IDs: rejects blank/untrimmed, duplicates, and wildcard `*`. */
public expect fun validateExtraModelIds(extraModelIds: List<OpenAiModelId>)

/** Validates model override rules: rejects duplicate patterns (per-rule invariants are checked in `init`). */
public expect fun validateModelOverrideRules(rules: List<ProviderModelOverrideRule>)

/**
 * Constructs `BaseCatalog(p) = EnrichBuiltIn(RemoteOrFallback(p) ∪ extraModelIds)`.
 *
 * Overlays missing `contextWindow`, `maxContextWindow`, `defaultReasoningLevel`, and
 * `supportedReasoningLevels` from [BuiltInModelCatalog] when [enrichWithBuiltIn] is true,
 * without injecting account-specific `serviceTiers`. Appends [extraModelIds] not already
 * present in [models].
 */
public expect fun enrichModelCatalog(
    models: List<ModelInfo>,
    extraModelIds: List<OpenAiModelId> = emptyList(),
    enrichWithBuiltIn: Boolean = true,
): List<ModelInfo>

/**
 * Applies [rules] in order to [model]. Later matching rules override earlier rules per field.
 * Does not modify [ModelInfo.maxContextWindow].
 */
public expect fun applyModelOverrides(
    rules: List<ProviderModelOverrideRule>,
    model: ModelInfo,
): ModelInfo

/**
 * Resolves [model] against [baseModels] using exact match, longest slug prefix, or
 * single-namespace fallback (or 272k fallback when unknown), then applies [rules]
 * matched against the requested raw [model] slug.
 */
public expect fun resolveModelInfo(
    baseModels: List<ModelInfo>,
    model: OpenAiModelId,
    rules: List<ProviderModelOverrideRule> = emptyList(),
): ModelInfo

/**
 * Projects [baseModel] with [rules] applied, returning field-level provenance and
 * configuration warnings without mutating [baseModel].
 */
public expect fun projectEffectiveModel(
    baseModel: ModelInfo,
    rules: List<ProviderModelOverrideRule>,
    sessionAutoCompactionLimit: Long? = null,
    builtInCatalog: List<ModelInfo> = BuiltInModelCatalog,
): EffectiveModelProjection

/**
 * Parses a positive token count accepting plain integers (with optional `,` or `_` grouping)
 * and decimal `k`/`K` (`* 1_000`) or `m`/`M` (`* 1_000_000`) suffixes.
 * Returns `null` for non-positive, fractional-token, overflow, or malformed inputs.
 */
public expect fun parseHumanTokenCount(raw: String): Long?

/**
 * Parses ASCII digits with optional surrounding whitespace and a single optional trailing `%`.
 * Whitespace before the suffix is allowed.
 *
 * @return The integer percentage, or null for malformed input or values outside
 * [MinEffectiveContextWindowPercent] through [MaxEffectiveContextWindowPercent].
 */
public expect fun parseEffectiveContextWindowPercent(raw: String): Long?
