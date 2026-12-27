package io.github.stream29.kodex.openai

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.Serializable

/** Inclusive bounds for the usable fraction of a model's context window, in percent. */
public const val MinEffectiveContextWindowPercent: Long = 1L
public const val MaxEffectiveContextWindowPercent: Long = 100L

/** Bundled reference data. Never grants membership, routing tiers or search access. */
public expect val BuiltInModelCatalog: List<ModelInfo>

/** Protocol-local supplements, matched only by exact slug. */
public expect val OpenAiResponsesProtocol.builtInCatalog: List<ModelInfo>

public expect val geminiInteractionModels: Map<OpenAiModelId, ModelInfo>

/** Sparse online facts only, never the provider's own values, local defaults or overrides. */
@Serializable
public data class ExtraModelMetadata(
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val contextWindow: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val maxOutputTokens: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val supportedReasoningLevels: List<ReasoningEffort> = emptyList(),
)

/** An unoverridden member row and exactly the online fields used to construct it. */
public data class CatalogModelProjection(
    public val model: ModelInfo,
    public val contribution: ExtraModelMetadata?,
)

/** Decodes a reference effort in the specified protocol (null denotes Gemini), ignoring unsupported values. */
public expect fun catalogReferenceEffort(protocol: OpenAiResponsesProtocol?, value: String): ReasoningEffort.Known?

/**
 * Fill gaps in an already admitted [model]. [protocol] is null for Gemini.
 * [enrichableEffort] means the upstream omitted the list and did not disable thinking.
 * An explicit list, even empty, is final. The reference never supplies membership.
 */
public expect fun projectCatalogModel(
    model: ModelInfo,
    protocol: OpenAiResponsesProtocol?,
    enrichableEffort: Boolean,
    reference: ExtraModelMetadata? = null,
): CatalogModelProjection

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

/** Exact identity for both capability and budget checks. */
public expect fun exactModelOrNull(
    baseModels: List<ModelInfo>,
    model: OpenAiModelId,
    rules: List<ProviderModelOverrideRule> = emptyList(),
): ModelInfo?

/** Provenance of an effective catalog row derived for one provider snapshot. */
public enum class ModelCatalogRowSource {
    Remote,
    Configured,
}

/** One effective catalog row paired with the source that granted membership in this snapshot. */
public data class CatalogModelRow(
    public val model: ModelInfo,
    public val source: ModelCatalogRowSource,
)

/** Configured OpenAI rows also permit Medium; configured DeepSeek rows permit all six encodable levels. */
public expect fun ModelInfo.availableReasoningEfforts(
    protocol: OpenAiResponsesProtocol,
    source: ModelCatalogRowSource,
): List<ReasoningEffort.Known>

/** Selectable service tiers taking row provenance into account (configured IDs expose Default tier only). */
public expect fun ModelInfo.availableServiceTiers(
    protocol: OpenAiResponsesProtocol,
    source: ModelCatalogRowSource,
): List<ServiceTier>

/** Whether this row is permitted for API execution on [protocol] (`supported_in_api == false` rejects Codex API remote rows only). */
public expect fun ModelInfo.isApiSupported(
    protocol: OpenAiResponsesProtocol,
    source: ModelCatalogRowSource,
): Boolean

/** Whether this row permits [modality] input (declared list must contain it; null/omitted or configured is compatible attempt). */
public expect fun ModelInfo.supportsInputModality(
    modality: String,
    source: ModelCatalogRowSource,
): Boolean

public expect fun ModelInfo.supportsTextInput(source: ModelCatalogRowSource): Boolean

public expect fun ModelInfo.supportsImageInput(source: ModelCatalogRowSource): Boolean

/** Combined API + text (and optional image) capability eligibility for ordinary Responses and titles. */
public expect fun ModelInfo.isResponsesEligible(
    protocol: OpenAiResponsesProtocol,
    source: ModelCatalogRowSource,
    requireImage: Boolean = false,
): Boolean

/**
 * Looks up an exact [model] across [remoteModels] first and then [effectiveExtraModelIds] (when non-null).
 * Returns `null` when absent or when [effectiveExtraModelIds] is `null` and not in [remoteModels].
 */
public expect fun exactCatalogModelOrNull(
    remoteModels: List<ModelInfo>,
    effectiveExtraModelIds: List<OpenAiModelId>?,
    model: OpenAiModelId,
    protocol: OpenAiResponsesProtocol?,
    extraModelMetadata: Map<OpenAiModelId, ExtraModelMetadata>,
    rules: List<ProviderModelOverrideRule> = emptyList(),
): CatalogModelRow?

/**
 * Enumerates effective catalog rows in order: deduplicated [remoteModels] first, followed by
 * [effectiveExtraModelIds] not already present in [remoteModels].
 */
public expect fun enumerateCatalogModels(
    remoteModels: List<ModelInfo>,
    effectiveExtraModelIds: List<OpenAiModelId>?,
    protocol: OpenAiResponsesProtocol?,
    extraModelMetadata: Map<OpenAiModelId, ExtraModelMetadata>,
    rules: List<ProviderModelOverrideRule> = emptyList(),
): List<CatalogModelRow>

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
    public data class Rule(public val index: Int) : ModelFieldSource, CompactionRequestSource

    /** Inherited from base model metadata or default calculations without a field override rule. */
    public data object Base : ModelFieldSource
}

/** Origin before applying bounds. A provider override uses [ModelFieldSource.Rule]. */
public sealed interface CompactionRequestSource {
    public data object Session : CompactionRequestSource
    public data object Model : CompactionRequestSource
    public data object Window : CompactionRequestSource
    public data object Unknown : CompactionRequestSource
}

public enum class CompactionConstraint {
    RequestedLimit,
    NinetyPercentOfContext,
    EffectiveWindow,
}

/** A null [requestedLimit] means no explicit request. All bounds tied at [threshold] are included. */
public data class CompactionBudget(
    public val source: CompactionRequestSource,
    public val requestedLimit: Long?,
    public val threshold: Long?,
    public val constraints: Set<CompactionConstraint>,
)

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
    /** Intermediate limit before the usable-window bound; not the final threshold. */
    public val autoCompactionTokenLimit: Long?,
    public val autoCompactionTokenLimitSource: ModelFieldSource,
    public val effectiveContextWindow: Long?,
    public val defaultCompaction: CompactionBudget,
    public val currentCompaction: CompactionBudget,
    public val warnings: Set<ModelOverrideWarning>,
) {
    public val compactionThreshold: Long? get() = currentCompaction.threshold

    /** True when at least one matching override rule changed effective metadata or thresholds. */
    public val hasOverrideChange: Boolean
        get() = matchedRuleIndices.isNotEmpty() && (
            effective.resolvedContextWindow() != base.resolvedContextWindow() ||
                effective.effectiveContextWindowPercent != base.effectiveContextWindowPercent ||
                effective.autoCompactionTokenLimit != base.autoCompactionTokenLimit ||
                effective.effectiveContextWindow() != base.effectiveContextWindow() ||
                defaultCompaction.threshold != base.compactionThreshold(null)
            )
}

/**
 * Matches [modelId] against a case-sensitive, full-string anchored `*` wildcard [pattern].
 * Each `*` matches zero or more arbitrary characters, including `/`.
 */
public expect fun matchesModelPattern(pattern: String, modelId: String): Boolean

/** Validates extra model IDs: rejects blank/untrimmed, duplicates, and wildcard `*`. */
public expect fun validateExtraModelIds(extraModelIds: List<OpenAiModelId>)

/** Validates Gemini Interactions extra model IDs: single-segment exact request IDs without whitespace or control chars. */
public expect fun validateGeminiExtraModelIds(extraModelIds: List<OpenAiModelId>)

/** Validates model override rules: rejects duplicate patterns (per-rule invariants are checked in `init`). */
public expect fun validateModelOverrideRules(rules: List<ProviderModelOverrideRule>)

/**
 * Applies [rules] in order to [model]. Later matching rules override earlier rules per field.
 * Does not modify [ModelInfo.maxContextWindow].
 */
public expect fun applyModelOverrides(
    rules: List<ProviderModelOverrideRule>,
    model: ModelInfo,
): ModelInfo

/**
 * Projects [baseModel] with [rules] applied, returning field-level provenance and
 * configuration warnings without mutating [baseModel].
 */
public expect fun projectEffectiveModel(
    baseModel: ModelInfo,
    rules: List<ProviderModelOverrideRule>,
    sessionAutoCompactionLimit: Long? = null,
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
