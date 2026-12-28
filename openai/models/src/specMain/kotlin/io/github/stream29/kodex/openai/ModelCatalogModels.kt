package io.github.stream29.kodex.openai

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.EncodeDefault

@Serializable
public data class ModelsResponse(
    public val models: List<ModelInfo> = emptyList(),
)

/**
 * Model metadata returned by the Codex backend `/models` endpoint.
 *
 * @property slug Stable backend model identifier.
 * @property displayName Human-readable model name.
 * @property defaultReasoningLevel Nullable because legacy or provider-defined
 * model metadata may not advertise a default; `null` means the catalog has no
 * suggested reasoning effort.
 * @property supportedReasoningLevels Ordered reasoning efforts advertised by
 * the backend. An empty list means the backend did not expose discrete choices
 * for this model.
 * @property serviceTiers Ordered service tiers advertised by the backend. An
 * empty list advertises only standard routing. Metadata is not proof of
 * account entitlement or the tier actually used by a response.
 * @property contextWindow Nullable because older or provider-defined models may
 * omit their nominal context window; `null` means only
 * [maxContextWindow] may describe the available window.
 * @property maxContextWindow Nullable because a provider may not advertise a
 * maximum context window; `null` means [contextWindow] is the only known
 * window value.
 * @property autoCompactionTokenLimit Explicit model limit, or `null` if absent.
 * Window-derived bounds are applied by [compactionThreshold], not stored here.
 * @property effectiveContextWindowPercent Fraction of the resolved context
 * window usable for active conversation before the hard context limit.
 */
@Serializable
public data class ModelInfo(
    public val slug: OpenAiModelId,
    @SerialName("display_name")
    public val displayName: String,
    @SerialName("default_reasoning_level")
    public val defaultReasoningLevel: ReasoningEffort? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("supported_reasoning_levels")
    public val supportedReasoningLevels: List<ReasoningEffortPreset> = emptyList(),
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("service_tiers")
    public val serviceTiers: List<ModelServiceTier> = emptyList(),
    @SerialName("context_window")
    public val contextWindow: Long? = null,
    @SerialName("max_context_window")
    public val maxContextWindow: Long? = null,
    @SerialName("auto_compact_token_limit")
    public val autoCompactionTokenLimit: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("effective_context_window_percent")
    public val effectiveContextWindowPercent: Long = DefaultEffectiveContextWindowPercent,
    /** Independent output limit, not a reservation against [contextWindow]. */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("max_output_tokens")
    public val maxOutputTokens: Long? = null,
    /** Upstream-declared input modalities (e.g. `"text"`, `"image"`). Null/omitted means unknown. */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("input_modalities")
    public val inputModalities: List<String>? = null,
    /** Upstream API support flag decoded for Codex API only; null/omitted means unknown. */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("supported_in_api")
    public val supportedInApi: Boolean? = null,
)

/** One server-advertised reasoning effort and its UI-facing description. */
@Serializable
public data class ReasoningEffortPreset(
    public val effort: ReasoningEffort,
    public val description: String,
)

/** One backend-advertised service tier for a model. */
@Serializable
public data class ModelServiceTier(
    public val id: String,
    public val name: String,
    public val description: String,
)

/**
 * Returns the selectable built-in reasoning efforts advertised by this model,
 * in backend order without duplicates.
 *
 * Unknown backend effort ids remain preserved in [supportedReasoningLevels]
 * for metadata fidelity, but cannot be selected for ordinary Responses
 * requests until Kodex models their wire semantics explicitly.
 */
public fun ModelInfo.availableReasoningEfforts(): List<ReasoningEffort.Known> =
    supportedReasoningLevels
        .mapNotNull { preset -> preset.effort as? ReasoningEffort.Known }
        .distinct()

/**
 * Known special tiers advertised by exact ID, once each in enum order.
 * Standard routing needs no entry. Unknown IDs remain in [ModelInfo.serviceTiers].
 */
public fun ModelInfo.availableServiceTiers(): List<ServiceTier> =
    ServiceTier.entries.filter { tier -> serviceTiers.any { it.id == tier.requestValue } }

/** Matches Codex's default effective fraction for model context windows. */
public const val DefaultEffectiveContextWindowPercent: Long = 95L

/** Returns the model's nominal context window, preferring its explicit value. */
public fun ModelInfo.resolvedContextWindow(): Long? =
    contextWindow ?: maxContextWindow

/** Split before multiplication so the floored percentage fits even at Long.MAX_VALUE. */
private fun ModelInfo.windowPercent(percent: Long): Long? {
    val window = resolvedContextWindow() ?: return null
    if (window <= 0L || percent !in MinEffectiveContextWindowPercent..MaxEffectiveContextWindowPercent) return null
    return window / 100L * percent + window % 100L * percent / 100L
}

/** Returns the context window available to the active conversation. */
public fun ModelInfo.effectiveContextWindow(): Long? = windowPercent(effectiveContextWindowPercent)

internal fun ModelInfo.compactionContextCap(): Long? = windowPercent(90L)

private fun minKnown(first: Long?, second: Long?): Long? = when {
    first == null -> second
    second == null -> first
    else -> minOf(first, second)
}

/** Intermediate model limit capped at 90% of the nominal window. */
internal fun ModelInfo.resolvedAutoCompactionTokenLimit(): Long? =
    minKnown(autoCompactionTokenLimit, compactionContextCap())

/** Minimum known limit on the effective row, or null if no bound is known. */
public fun ModelInfo.compactionThreshold(): Long? =
    minKnown(resolvedAutoCompactionTokenLimit(), effectiveContextWindow())
