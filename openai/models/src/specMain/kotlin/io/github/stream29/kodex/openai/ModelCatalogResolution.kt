package io.github.stream29.kodex.openai

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Inclusive bounds for the usable fraction of a model's context window, in percent. */
public const val MinEffectiveContextWindowPercent: Long = 1L
public const val MaxEffectiveContextWindowPercent: Long = 100L

/** Bundled reference data. Never grants membership, routing tiers or search access. */
public expect val BuiltInModelCatalog: List<ModelInfo>

/** Protocol-local supplements, matched only by exact slug. */
public expect val OpenAiResponsesProtocol.builtInCatalog: List<ModelInfo>

public expect val geminiInteractionModels: Map<OpenAiModelId, ModelInfo>

/**
 * Sparse online reference facts for a catalog model, never the provider's own values, local
 * defaults or overrides.
 *
 * [effortBlocked] is an optional negation flag for effective configured rows whose upstream
 * metadata explicitly disables reasoning efforts (such as Google `thinking=false`). It defaults
 * to `false` (omitted when serialized), cannot coexist with non-empty [supportedReasoningLevels],
 * and must be recomputed from the current raw table rather than cached as an online contribution.
 */
@Serializable
public data class ExtraModelMetadata(
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val contextWindow: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val maxOutputTokens: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val supportedReasoningLevels: List<ReasoningEffort> = emptyList(),
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val effortBlocked: Boolean = false,
) {
    init {
        require(!effortBlocked || supportedReasoningLevels.isEmpty()) {
            "ExtraModelMetadata cannot set effortBlocked=true together with non-empty supportedReasoningLevels."
        }
    }

    /** True when at least one online reference field is present (ignoring [effortBlocked]). */
    public val hasOnlineFields: Boolean
        get() = contextWindow != null || maxOutputTokens != null || supportedReasoningLevels.isNotEmpty()
}

/** An unoverridden member row and exactly the online fields used to construct it. */
public data class CatalogModelProjection(
    public val model: ModelInfo,
    public val contribution: ExtraModelMetadata?,
)

/** Decodes a reference effort in the specified protocol (null denotes Gemini), ignoring unsupported values. */
public expect fun catalogReferenceEffort(protocol: OpenAiResponsesProtocol?, value: String): ReasoningEffort.Known?

/**
 * True when [this] model may receive online or built-in reasoning effort enrichment under
 * [enrichableEffort] and optional [reference]. Any explicit preset list on [this] or
 * [ExtraModelMetadata.effortBlocked] suppresses effort filling (including built-in defaults).
 */
public expect fun ModelInfo.canEnrichReasoningEfforts(
    enrichableEffort: Boolean,
    reference: ExtraModelMetadata? = null,
): Boolean

/**
 * Fill gaps in an already admitted [model]. [protocol] is null for Gemini.
 * [enrichableEffort] means the upstream omitted the list and did not disable thinking.
 * An explicit list, even empty, or [ExtraModelMetadata.effortBlocked] blocks both online and
 * built-in effort filling. The reference never supplies membership, defaults, tiers, modalities,
 * or API support. [CatalogModelProjection.contribution] reports only adopted online fields
 * (`effortBlocked` is always `false`).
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

/** Provenance of an effective catalog row derived for one provider snapshot. */
public enum class ModelCatalogRowSource {
    Remote,
    Configured,
}

/** One effective catalog row paired with the source that granted membership in this snapshot. */
public data class CatalogModelRow(
    public val model: ModelInfo,
    public val source: ModelCatalogRowSource,
    public val disabled: Boolean = false,
    public val projection: EffectiveModelProjection? = null,
)

/** Configured OpenAI rows also permit Medium; configured DeepSeek rows permit all six encodable levels. */
public expect fun ModelInfo.availableReasoningEfforts(
    protocol: OpenAiResponsesProtocol,
    source: ModelCatalogRowSource,
): List<ReasoningEffort.Known>

/** Only remote Codex rows can advertise special routing. */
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

/** Member-level override action on an exact model selector. */
@Serializable
public enum class ModelOverrideMemberAction(public val wireName: String) {
    @SerialName("disable")
    Disable("disable"),

    @SerialName("allow")
    Allow("allow"),
}

/** Fields that may be explicitly cleared by [ProviderModelOverrideRule.clear]. */
@Serializable
public enum class ModelOverrideClearableField(public val wireName: String) {
    @SerialName("contextWindow")
    ContextWindow("contextWindow"),

    @SerialName("effectiveContextWindowPercent")
    EffectiveContextWindowPercent("effectiveContextWindowPercent"),

    @SerialName("autoCompactionTokenLimit")
    AutoCompactionTokenLimit("autoCompactionTokenLimit"),

    @SerialName("maxOutputTokens")
    MaxOutputTokens("maxOutputTokens"),

    @SerialName("defaultEffort")
    DefaultEffort("defaultEffort"),

    @SerialName("inputModalities")
    InputModalities("inputModalities"),

    @SerialName("supportedInApi")
    SupportedInApi("supportedInApi"),
}

private val CanonicalEffortWireNames: Set<String> = setOf(
    ReasoningEffort.None.wireName,
    ReasoningEffort.Minimal.wireName,
    ReasoningEffort.Low.wireName,
    ReasoningEffort.Medium.wireName,
    ReasoningEffort.High.wireName,
    ReasoningEffort.XHigh.wireName,
    ReasoningEffort.Max.wireName,
    ReasoningEffort.Auto.wireName,
)

private val CanonicalServiceTierWireNames: Set<String> =
    ServiceTier.entries.mapTo(linkedSetOf()) { it.requestValue }

private val CanonicalInputModalities: Set<String> = setOf("text", "image")

/**
 * Provider-scoped override rule matched against model slugs using a case-sensitive,
 * full-string anchored selector (pure `*` glob across `/` when [literal] is false,
 * exact full-string match when [literal] is true).
 *
 * Uniqueness is keyed by `(pattern, literal)`. Default values of new fields are omitted
 * from serialized JSON; legacy nullable fields keep their original encoding behavior.
 *
 * @property contextWindow Window in tokens, or null to leave unchanged.
 * @property effectiveContextWindowPercent Usable percentage (1..100), or null to leave unchanged.
 * @property autoCompactionTokenLimit Compaction limit in tokens, or null to leave unchanged.
 * @property literal When true, [pattern] must contain `*` and matches literally without wildcards.
 * @property maxOutputTokens Output token metadata in tokens, or null to leave unchanged.
 * @property efforts Ordered canonical effort wire names replacing the list wholesale (empty allowed).
 * @property defaultEffort Single canonical effort wire name replacing the declared default.
 * @property tiers Ordered canonical service tier wire names replacing special tiers wholesale (empty allowed).
 * @property inputModalities Ordered input modalities (`text`/`image`) replacing modalities wholesale (empty allowed).
 * @property supportedInApi Explicit API support flag override (CodexApi only).
 * @property member Member-level action (`disable`, or `allow` on Gemini only); requires an exact selector.
 * @property clear Non-empty, duplicate-free list of clearable fields; cannot assign and clear the same field.
 */
@Serializable
public data class ProviderModelOverrideRule(
    public val pattern: String,
    public val contextWindow: Long? = null,
    public val effectiveContextWindowPercent: Long? = null,
    public val autoCompactionTokenLimit: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val literal: Boolean = false,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val maxOutputTokens: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val efforts: List<String>? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val defaultEffort: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val tiers: List<String>? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val inputModalities: List<String>? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val supportedInApi: Boolean? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val member: ModelOverrideMemberAction? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val clear: List<ModelOverrideClearableField>? = null,
) {
    /** True when this selector matches only one exact model ID string. */
    public val isExactSelector: Boolean
        get() = literal || '*' !in pattern

    /** True when this rule declares at least one assignment, member action, or clear field. */
    public val hasAction: Boolean
        get() = contextWindow != null ||
            effectiveContextWindowPercent != null ||
            autoCompactionTokenLimit != null ||
            maxOutputTokens != null ||
            efforts != null ||
            defaultEffort != null ||
            tiers != null ||
            inputModalities != null ||
            supportedInApi != null ||
            member != null ||
            clear != null

    init {
        require(pattern.isNotBlank() && pattern == pattern.trim()) {
            "ProviderModelOverrideRule pattern must not be blank or have leading/trailing whitespace."
        }
        require(!literal || '*' in pattern) {
            "ProviderModelOverrideRule literal may only be true when pattern contains '*'."
        }
        require(hasAction) {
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
        require(maxOutputTokens == null || maxOutputTokens > 0L) {
            "ProviderModelOverrideRule maxOutputTokens must be positive."
        }
        efforts?.let { list ->
            val seen = hashSetOf<String>()
            for (value in list) {
                require(value in CanonicalEffortWireNames) {
                    "ProviderModelOverrideRule contains unknown reasoning effort '$value'."
                }
                require(seen.add(value)) {
                    "ProviderModelOverrideRule efforts contains duplicate value '$value'."
                }
            }
        }
        defaultEffort?.let { value ->
            require(value in CanonicalEffortWireNames) {
                "ProviderModelOverrideRule contains unknown defaultEffort '$value'."
            }
        }
        tiers?.let { list ->
            val seen = hashSetOf<String>()
            for (value in list) {
                require(value in CanonicalServiceTierWireNames) {
                    "ProviderModelOverrideRule contains unknown service tier '$value'."
                }
                require(seen.add(value)) {
                    "ProviderModelOverrideRule tiers contains duplicate value '$value'."
                }
            }
        }
        inputModalities?.let { list ->
            val seen = hashSetOf<String>()
            for (value in list) {
                require(value in CanonicalInputModalities) {
                    "ProviderModelOverrideRule contains unknown input modality '$value'."
                }
                require(seen.add(value)) {
                    "ProviderModelOverrideRule inputModalities contains duplicate value '$value'."
                }
            }
        }
        require(member == null || isExactSelector) {
            "ProviderModelOverrideRule member requires an exact selector (no '*' or literal=true)."
        }
        clear?.let { list ->
            require(list.isNotEmpty()) {
                "ProviderModelOverrideRule clear must not be empty."
            }
            val seen = hashSetOf<ModelOverrideClearableField>()
            for (field in list) {
                require(seen.add(field)) {
                    "ProviderModelOverrideRule clear contains duplicate field '${field.wireName}'."
                }
                val assigned = when (field) {
                    ModelOverrideClearableField.ContextWindow -> contextWindow != null
                    ModelOverrideClearableField.EffectiveContextWindowPercent -> effectiveContextWindowPercent != null
                    ModelOverrideClearableField.AutoCompactionTokenLimit -> autoCompactionTokenLimit != null
                    ModelOverrideClearableField.MaxOutputTokens -> maxOutputTokens != null
                    ModelOverrideClearableField.DefaultEffort -> defaultEffort != null
                    ModelOverrideClearableField.InputModalities -> inputModalities != null
                    ModelOverrideClearableField.SupportedInApi -> supportedInApi != null
                }
                require(!assigned) {
                    "ProviderModelOverrideRule cannot both assign and clear '${field.wireName}'."
                }
            }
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

    /** The declared default reasoning effort is not present in the final candidate effort list. */
    DefaultEffortOutOfRange,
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
    public val compaction: CompactionBudget,
    public val warnings: Set<ModelOverrideWarning>,
    public val source: ModelCatalogRowSource = ModelCatalogRowSource.Remote,
    public val maxOutputTokens: Long? = effective.maxOutputTokens,
    public val maxOutputTokensSource: ModelFieldSource = ModelFieldSource.Base,
    public val efforts: List<ReasoningEffort.Known> = effective.availableReasoningEfforts(),
    public val effortsSource: ModelFieldSource = ModelFieldSource.Base,
    public val defaultEffort: ReasoningEffort.Known? =
        (effective.defaultReasoningLevel as? ReasoningEffort.Known)?.takeIf { it in efforts },
    public val declaredDefaultEffort: ReasoningEffort.Known? =
        effective.defaultReasoningLevel as? ReasoningEffort.Known,
    public val defaultEffortSource: ModelFieldSource = ModelFieldSource.Base,
    public val tiers: List<ServiceTier> = effective.availableServiceTiers(),
    public val tiersSource: ModelFieldSource = ModelFieldSource.Base,
    public val inputModalities: List<String>? = effective.inputModalities,
    public val inputModalitiesSource: ModelFieldSource = ModelFieldSource.Base,
    public val supportedInApi: Boolean? = effective.supportedInApi,
    public val supportedInApiSource: ModelFieldSource = ModelFieldSource.Base,
    public val memberAction: ModelOverrideMemberAction? = null,
    public val memberSource: ModelFieldSource = ModelFieldSource.Base,
    public val disabled: Boolean = false,
    public val apiSupported: Boolean = true,
    public val supportsTextInput: Boolean = true,
    public val supportsImageInput: Boolean = true,
    public val responsesEligible: Boolean = true,
    public val clearedFields: Set<ModelOverrideClearableField> = emptySet(),
    public val effortBlocked: Boolean = false,
    private val baseEfforts: List<ReasoningEffort.Known> = efforts,
    private val baseDefaultEffort: ReasoningEffort.Known? = declaredDefaultEffort,
    private val baseTiers: List<ServiceTier> = tiers,
    private val baseInputModalities: List<String>? = base.inputModalities,
    private val baseSupportedInApi: Boolean? = base.supportedInApi,
) {
    public val compactionThreshold: Long? get() = compaction.threshold

    /** True when at least one matching override rule changed effective metadata, thresholds, capabilities, or membership. */
    public val hasOverrideChange: Boolean
        get() = matchedRuleIndices.isNotEmpty() && (
            effective.resolvedContextWindow() != base.resolvedContextWindow() ||
                effective.effectiveContextWindowPercent != base.effectiveContextWindowPercent ||
                effective.autoCompactionTokenLimit != base.autoCompactionTokenLimit ||
                effective.effectiveContextWindow() != base.effectiveContextWindow() ||
                compactionThreshold != base.compactionThreshold() ||
                maxOutputTokens != base.maxOutputTokens ||
                efforts != baseEfforts ||
                declaredDefaultEffort != baseDefaultEffort ||
                tiers != baseTiers ||
                inputModalities != baseInputModalities ||
                supportedInApi != baseSupportedInApi ||
                disabled ||
                (memberAction == ModelOverrideMemberAction.Allow && source == ModelCatalogRowSource.Configured)
            )
}

/**
 * Matches [modelId] against a case-sensitive, full-string anchored selector.
 * When [literal] is true, [pattern] is matched verbatim; otherwise each `*` matches
 * zero or more arbitrary characters, including `/`.
 */
public expect fun matchesModelPattern(pattern: String, modelId: String, literal: Boolean = false): Boolean

/** Validates extra model IDs: rejects blank/untrimmed, duplicates, and wildcard `*`. */
public expect fun validateExtraModelIds(extraModelIds: List<OpenAiModelId>)

/** Validates Gemini Interactions extra model IDs: single-segment exact request IDs without whitespace or control chars. */
public expect fun validateGeminiExtraModelIds(extraModelIds: List<OpenAiModelId>)

/** Validates model override rules: rejects duplicate `(pattern, literal)` selectors (per-rule invariants are checked in `init`). */
public expect fun validateModelOverrideRules(rules: List<ProviderModelOverrideRule>)

/**
 * Validates model override rules against [protocol] (`null` denotes Gemini Interactions),
 * checking selector uniqueness, canonical per-protocol effort sets, capability/clear
 * restrictions, `member=allow` exclusivity, and Gemini single-segment member selectors.
 */
public expect fun validateModelOverrideRulesForProtocol(
    rules: List<ProviderModelOverrideRule>,
    protocol: OpenAiResponsesProtocol?,
)

/**
 * Projects [baseModel] with [rules] applied, returning field-level provenance and
 * configuration warnings without mutating [baseModel].
 */
public expect fun projectEffectiveModel(
    baseModel: ModelInfo,
    rules: List<ProviderModelOverrideRule>,
): EffectiveModelProjection

/**
 * Projects an unoverridden [baseModel] under [source] and [protocol] (`null` denotes Gemini)
 * by deriving baseline policy candidates first and folding [rules] once.
 */
public expect fun projectCatalogModelRow(
    baseModel: ModelInfo,
    source: ModelCatalogRowSource,
    protocol: OpenAiResponsesProtocol?,
    rules: List<ProviderModelOverrideRule>,
    effortBlocked: Boolean = false,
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
