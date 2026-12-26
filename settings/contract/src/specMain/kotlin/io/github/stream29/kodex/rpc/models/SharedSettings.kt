package io.github.stream29.kodex.rpc.models

import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ServiceTier
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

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

/** One atomic choice; nested defaults belong to the selected provider, not the tenant's runner. */
@Serializable
public sealed interface SharedRunnerDefault {
    @Serializable
    @SerialName("responses")
    public data class Responses(
        public val providerId: String,
        public val model: OpenAiModelId,
        public val reasoningEffort: SettingChoice<ReasoningEffort> = SettingChoice.Default,
        public val serviceTier: SettingChoice<ServiceTier> = SettingChoice.Default,
    ) : SharedRunnerDefault

    @Serializable
    @SerialName("acp")
    public data class Acp(
        public val clientConfigId: String,
        public val opts: Map<String, String> = emptyMap(),
    ) : SharedRunnerDefault
}

@Serializable
public data class SharedSessionTitleDefault(
    public val providerId: String,
    public val model: OpenAiModelId,
    public val reasoningEffort: SettingChoice<ReasoningEffort> = SettingChoice.Default,
)

/** A complete per-scope value. Missing keys mean Default, not Unset. */
@Serializable
public data class SharedSettingsPatch(
    public val newLineKey: SettingChoice<NewLineKey> = SettingChoice.Default,
    public val defaultEnvironment: SettingChoice<String> = SettingChoice.Default,
    public val defaultRunner: SettingChoice<SharedRunnerDefault> = SettingChoice.Default,
    public val sessionTitle: SettingChoice<SharedSessionTitleDefault> = SettingChoice.Default,
    public val webSearchProvider: SettingChoice<String> = SettingChoice.Default,
    public val imageProvider: SettingChoice<String> = SettingChoice.Default,
    public val environmentAgentsHome: SettingChoice<Boolean> = SettingChoice.Default,
    public val gitRoot: SettingChoice<Boolean> = SettingChoice.Default,
)

/** Result of Eval, before runtime binding against the acting user's visible resources. */
@Serializable
public data class EffectiveSharedSettings(
    public val newLineKey: SettingChoice<NewLineKey>,
    public val defaultEnvironment: SettingChoice<String>,
    public val defaultRunner: SettingChoice<SharedRunnerDefault>,
    public val sessionTitle: SettingChoice<SharedSessionTitleDefault>,
    public val webSearchProvider: SettingChoice<String>,
    public val imageProvider: SettingChoice<String>,
    public val environmentAgentsHome: SettingChoice<Boolean>,
    public val gitRoot: SettingChoice<Boolean>,
)

public expect fun evalSharedSettings(user: SharedSettingsPatch, tenant: SharedSettingsPatch): EffectiveSharedSettings

/**
 * Two independently versioned layers. Construction and copy require all three lists to contain
 * server-normalized [normalizeContextPath] keys, each deduplicated in first-occurrence order.
 * Treat all inputs as immutable after publication. Directory projections compare keys exactly.
 *
 * [rejectedTenantContextDirs] is the caller's complete rejection list, including paths no longer
 * in [tenantContextDirs]. Preserve it on unrelated user edits. Only inherited-directory display
 * and [SharedSettingsSnapshot.effectiveContextDirs] apply rejections to the current tenant list.
 */
@Serializable
public data class SharedSettingsSnapshot(
    public val userPatch: SharedSettingsPatch,
    public val tenantPatch: SharedSettingsPatch,
    public val tenantContextDirs: List<String>,
    public val rejectedTenantContextDirs: List<String>,
    public val userCustomContextDirs: List<String>,
    public val userRevision: Long,
    public val tenantRevision: Long,
)

/** Scalar choices before resource binding. Does not traverse the directory lists. */
public inline val SharedSettingsSnapshot.effective: EffectiveSharedSettings
    get() = evalSharedSettings(userPatch, tenantPatch)

/**
 * Accepted tenant keys followed by custom keys, keeping the first occurrence. Construction and
 * copy must supply three server-normalized, deduplicated lists. Unlike the three-argument
 * `effectiveContextDirs` function, this compares exact strings without validation, normalization
 * or platform-dependent whitespace handling.
 */
public expect val SharedSettingsSnapshot.effectiveContextDirs: List<String>

/**
 * Idempotent lexical key: trim whitespace, collapse repeated `/`, then strip the entire
 * trailing run of whitespace and `/`. Preserve `/` and explicit ASCII drive roots (`C:/`),
 * but never turn a bare `C:` into a root. The host resolves the resulting path.
 * @throws IllegalArgumentException if the path is blank or contains NUL.
 */
public expect fun normalizeContextPath(raw: String): String

/**
 * Ordered union of accepted tenant paths followed by custom paths, normalizing all three raw inputs.
 * Rejections never suppress a custom path.
 * @throws IllegalArgumentException if any path is blank or contains NUL.
 */
public expect fun effectiveContextDirs(
    tenantDirs: Iterable<String>,
    rejectedTenantDirs: Iterable<String>,
    customDirs: Iterable<String>,
): List<String>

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
