@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.rpc.models

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Recorded
import io.github.stream29.kodex.app.settings.contract.LlmAdmission
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ServiceTier
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/** Only Default inherits. Unset explicitly disables even a configured parent. */
@Serializable
public sealed interface SettingChoice<out T> {
    @Serializable
    @SerialName("default")
    public data object Default : SettingChoice<Nothing>

    @Serializable
    @SerialName("unset")
    public data object Unset : SettingChoice<Nothing>

    @Serializable
    @SerialName("set")
    public data class Set<T>(public val value: T) : SettingChoice<T>
}

public expect infix fun <T> SettingChoice<T>.overrideOr(fallback: SettingChoice<T>): SettingChoice<T>

public expect fun <T> evalSettingChoice(
    user: SettingChoice<T>,
    tenant: SettingChoice<T>,
    systemDefault: SettingChoice<T>,
): SettingChoice<T>

/** Runtime projection of one evaluated reference, never another lookup in the inheritance chain. */
public sealed interface BoundSetting<out T> {
    public data class MissingOrIncompatible<T>(public val ref: T) : BoundSetting<T>
    public data class Resolved<T>(public val value: T) : BoundSetting<T>
    public data object Unset : BoundSetting<Nothing>
}

/** Bind only the selected value. An unresolved Default is unavailable, like Unset. */
public expect fun <T> bindSettingChoice(choice: SettingChoice<T>, isCompatible: (T) -> Boolean): BoundSetting<T>

/** Legacy tier wire values retained strictly for reading and unchanged passthrough of stored defaults. */
@Serializable
public enum class LegacyServiceTier {
    @SerialName("default") Default,
    @SerialName("priority") Fast,
    @SerialName("flex") Flex,
    @SerialName("ultrafast") Ultrafast,
}

/** Standard legacy routing maps to null; special tiers remain explicit for exact row validation. */
public expect val LegacyServiceTier.specialTier: ServiceTier?

/** Read-only legacy Responses runner default preserving nested three-state semantics. */
@Serializable
public data class LegacyRunnerRef(
    public val providerId: String,
    public val model: OpenAiModelId,
    public val reasoningEffort: SettingChoice<ReasoningEffort> = SettingChoice.Default,
    public val serviceTier: SettingChoice<LegacyServiceTier> = SettingChoice.Default,
) {
    init {
        require(providerId.isNotBlank()) { "providerId must not be blank." }
    }
}

/** Read-only legacy automatic session title reference preserving effort three-state semantics. */
@Serializable
public data class LegacyTitleRef(
    public val providerId: String,
    public val model: OpenAiModelId,
    public val reasoningEffort: SettingChoice<ReasoningEffort> = SettingChoice.Default,
) {
    init {
        require(providerId.isNotBlank()) { "providerId must not be blank." }
    }
}

public typealias RecordedRunnerSetting = Recorded<LlmConfig, LegacyRunnerRef>
public typealias RecordedTitleSetting = Recorded<LlmConfig.Structured, LegacyTitleRef>

/**
 * Evaluates static admission after layer selection; nested `Unset` returns `LegacyFieldUnset`.
 * Standard legacy tier maps to `null`; special tiers remain explicit for exact row validation.
 */
public expect fun LegacyRunnerRef.admit(entry: ProviderCatalogEntry): LlmAdmission<LlmConfig.Responses>

/**
 * Evaluates static admission after layer selection against a caller-visible catalog snapshot.
 * Nested `Unset` is rejected before provider lookup.
 */
public expect fun LegacyRunnerRef.admit(catalogs: List<ProviderCatalogEntry>): LlmAdmission<LlmConfig.Responses>

/**
 * Evaluates static admission after layer selection using title defaults and never reading
 * session service tiers; nested `Unset` returns `LegacyFieldUnset`.
 */
public expect fun LegacyTitleRef.admit(entry: ProviderCatalogEntry): LlmAdmission<LlmConfig.Responses>

/**
 * Evaluates static admission after layer selection against a caller-visible catalog snapshot
 * using title defaults and never reading session service tiers. Nested `Unset` is rejected first.
 */
public expect fun LegacyTitleRef.admit(catalogs: List<ProviderCatalogEntry>): LlmAdmission<LlmConfig.Responses>

/**
 * Resolve after layer selection; Unset and incompatible values return null without fallback.
 *
 * @return Resolved config when [admit] is [LlmAdmission.Ready]; `null` otherwise.
 */
public expect fun LegacyRunnerRef.resolve(entry: ProviderCatalogEntry): LlmConfig.Responses?

/**
 * Resolve after layer selection using title defaults and never reading session service tiers.
 *
 * @return Resolved config when [admit] is [LlmAdmission.Ready]; `null` otherwise.
 */
public expect fun LegacyTitleRef.resolve(entry: ProviderCatalogEntry): LlmConfig.Responses?

/** Raw setting-layer codec without a Recorded wrapper. Legacy values are read/passthrough only. */
public expect object RecordedRunnerSettingSerializer : KSerializer<RecordedRunnerSetting> {
    public override val descriptor: SerialDescriptor
    public override fun serialize(encoder: Encoder, value: RecordedRunnerSetting)
    public override fun deserialize(decoder: Decoder): RecordedRunnerSetting
}

/** Raw title-setting codec without a Recorded wrapper. Legacy values are read/passthrough only. */
public expect object RecordedTitleSettingSerializer : KSerializer<RecordedTitleSetting> {
    public override val descriptor: SerialDescriptor
    public override fun serialize(encoder: Encoder, value: RecordedTitleSetting)
    public override fun deserialize(decoder: Decoder): RecordedTitleSetting
}

internal expect object RecordedRunnerChoiceSerializer : KSerializer<SettingChoice<RecordedRunnerSetting>> {
    override val descriptor: SerialDescriptor
    override fun serialize(encoder: Encoder, value: SettingChoice<RecordedRunnerSetting>)
    override fun deserialize(decoder: Decoder): SettingChoice<RecordedRunnerSetting>
}

internal expect object RecordedTitleChoiceSerializer : KSerializer<SettingChoice<RecordedTitleSetting>> {
    override val descriptor: SerialDescriptor
    override fun serialize(encoder: Encoder, value: SettingChoice<RecordedTitleSetting>)
    override fun deserialize(decoder: Decoder): SettingChoice<RecordedTitleSetting>
}

/** A complete per-scope value. Missing keys mean Default, not Unset. */
@Serializable
public data class SharedSettingsPatch(
    public val newLineKey: SettingChoice<NewLineKey> = SettingChoice.Default,
    public val defaultWorkspace: SettingChoice<AgentCwd> = SettingChoice.Default,
    @Serializable(with = RecordedRunnerChoiceSerializer::class)
    public val defaultRunner: SettingChoice<RecordedRunnerSetting> = SettingChoice.Default,
    @Serializable(with = RecordedTitleChoiceSerializer::class)
    public val sessionTitle: SettingChoice<RecordedTitleSetting> = SettingChoice.Default,
    public val webSearchProvider: SettingChoice<String> = SettingChoice.Default,
    public val imageProvider: SettingChoice<String> = SettingChoice.Default,
    public val environmentAgentsHome: SettingChoice<Boolean> = SettingChoice.Default,
    public val gitRoot: SettingChoice<Boolean> = SettingChoice.Default,
)

/** Result of Eval, before runtime binding against the acting user's visible resources. */
@Serializable
public data class EffectiveSharedSettings(
    public val newLineKey: SettingChoice<NewLineKey>,
    public val defaultWorkspace: SettingChoice<AgentCwd>,
    @Serializable(with = RecordedRunnerChoiceSerializer::class)
    public val defaultRunner: SettingChoice<RecordedRunnerSetting>,
    @Serializable(with = RecordedTitleChoiceSerializer::class)
    public val sessionTitle: SettingChoice<RecordedTitleSetting>,
    public val webSearchProvider: SettingChoice<String>,
    public val imageProvider: SettingChoice<String>,
    public val environmentAgentsHome: SettingChoice<Boolean>,
    public val gitRoot: SettingChoice<Boolean>,
)

public expect fun evalSharedSettings(user: SharedSettingsPatch, tenant: SharedSettingsPatch): EffectiveSharedSettings

/**
 * Two independently versioned layers. Construction and copy require all three lists to contain
 * values valid under [requireSettingsDirectory], each deduplicated in first-occurrence order.
 * Treat all inputs as immutable after publication. Directory projections compare full [AgentCwd]
 * values (`environmentId`, `path`) exactly without string concatenation, whitespace folding,
 * slash collapsing, or drive-letter rewriting.
 *
 * [rejectedTenantContextDirs] is the caller's complete rejection list, including entries no longer
 * in [tenantContextDirs]. Preserve it on unrelated user edits. Only inherited-directory display
 * and [SharedSettingsSnapshot.effectiveContextDirs] apply rejections to the current tenant list.
 */
@Serializable
public data class SharedSettingsSnapshot(
    public val userPatch: SharedSettingsPatch,
    public val tenantPatch: SharedSettingsPatch,
    public val tenantContextDirs: List<AgentCwd>,
    public val rejectedTenantContextDirs: List<AgentCwd>,
    public val userCustomContextDirs: List<AgentCwd>,
    public val userRevision: Long,
    public val tenantRevision: Long,
)

/** Scalar choices before resource binding. Does not traverse the directory lists. */
public inline val SharedSettingsSnapshot.effective: EffectiveSharedSettings
    get() = evalSharedSettings(userPatch, tenantPatch)

/**
 * Accepted tenant directories followed by custom directories, keeping the first occurrence.
 * Construction and copy must supply three validated, deduplicated lists. Unlike the three-argument
 * `effectiveContextDirs` function, this compares exact [AgentCwd] values without validation,
 * normalization, or platform-dependent whitespace handling.
 */
public expect val SharedSettingsSnapshot.effectiveContextDirs: List<AgentCwd>

/**
 * Validates a settings directory reference without trimming, normalizing, or rewriting it.
 * Requires non-blank [AgentCwd.environmentId] and [AgentCwd.path] with no NUL characters, and
 * requires a logical absolute path or explicit current-user home path (`~`, `~/...`, `~\...`).
 * Preserves original whitespace and returns [value] unchanged.
 * @throws IllegalArgumentException if [value] is blank, contains NUL, or is not a logical
 * absolute or explicit `~` path.
 */
public expect fun requireSettingsDirectory(value: AgentCwd): AgentCwd

/**
 * Legacy raw-string helper; no longer applied to selected [AgentCwd] settings directories.
 * Idempotent lexical key: trim whitespace, collapse repeated `/`, then strip the entire
 * trailing run of whitespace and `/`. Preserve `/` and explicit ASCII drive roots (`C:/`),
 * but never turn a bare `C:` into a root. The host resolves the resulting path.
 * @throws IllegalArgumentException if the path is blank or contains NUL.
 */
public expect fun normalizeContextPath(raw: String): String

/**
 * Ordered union of accepted tenant directories followed by custom directories, validating all
 * three raw inputs with [requireSettingsDirectory] without normalizing or trimming. Compares full
 * [AgentCwd] values; rejections never suppress a custom directory.
 * @throws IllegalArgumentException if any entry fails [requireSettingsDirectory].
 */
public expect fun effectiveContextDirs(
    tenantDirs: Iterable<AgentCwd>,
    rejectedTenantDirs: Iterable<AgentCwd>,
    customDirs: Iterable<AgentCwd>,
): List<AgentCwd>

@Serializable
public enum class UserNotificationHookKind {
    @SerialName("notification") Notification,
    @SerialName("tui_local_error") TuiLocalError,
}

/** User-owned hook. Event filtering belongs to the command. */
@Serializable
public data class UserNotificationHook(
    public val hookId: String,
    public val kind: UserNotificationHookKind,
    public val name: String,
    public val environmentId: String,
    public val command: String,
    public val enabled: Boolean,
)

/**
 * Lowercase hex SHA-256 of the hook's mutable fields (name, environmentId, command, enabled)
 * using decimal UTF-16 unit counts (`<len>:<raw>`) followed by `'1'` or `'0'`, strictly UTF-8
 * encoded without trimming. Identity fields (hookId, kind) are matched separately.
 * @throws CharacterCodingException if any field contains a lone surrogate.
 */
public expect fun UserNotificationHook.contentSha256(): String
