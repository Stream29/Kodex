package io.github.stream29.kodex.rpc.models

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.app.settings.contract.LlmAdmission
import io.github.stream29.kodex.app.settings.contract.LlmBlockReason
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.admitLegacyResponses
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.rpc.models.SettingChoice.Default
import io.github.stream29.kodex.rpc.models.SettingChoice.Set
import io.github.stream29.kodex.rpc.models.SettingChoice.Unset
import org.kotlincrypto.hash.sha2.SHA256

public actual infix fun <T> SettingChoice<T>.overrideOr(fallback: SettingChoice<T>): SettingChoice<T> =
    if (this == Default) fallback else this

public actual fun <T> evalSettingChoice(
    user: SettingChoice<T>,
    tenant: SettingChoice<T>,
    systemDefault: SettingChoice<T>,
): SettingChoice<T> = user overrideOr tenant overrideOr systemDefault

public actual fun <T> bindSettingChoice(choice: SettingChoice<T>, isCompatible: (T) -> Boolean): BoundSetting<T> =
    when (choice) {
        Default, Unset -> BoundSetting.Unset
        is Set -> if (isCompatible(choice.value)) BoundSetting.Resolved(choice.value)
                  else BoundSetting.MissingOrIncompatible(choice.value)
    }

public actual val LegacyServiceTier.specialTier: ServiceTier?
    get() = when (this) {
        LegacyServiceTier.Default -> null
        LegacyServiceTier.Fast -> ServiceTier.Fast
        LegacyServiceTier.Flex -> ServiceTier.Flex
        LegacyServiceTier.Ultrafast -> ServiceTier.Ultrafast
    }

public actual fun LegacyRunnerRef.admit(entry: ProviderCatalogEntry): LlmAdmission<LlmConfig.Responses> =
    admitLegacy(providerId, model, reasoningEffort, serviceTier, forTitle = false, entry::admitLegacyResponses)

public actual fun LegacyRunnerRef.admit(catalogs: List<ProviderCatalogEntry>): LlmAdmission<LlmConfig.Responses> =
    admitLegacy(providerId, model, reasoningEffort, serviceTier, forTitle = false, catalogs::admitLegacyResponses)

public actual fun LegacyTitleRef.admit(entry: ProviderCatalogEntry): LlmAdmission<LlmConfig.Responses> =
    admitLegacy(providerId, model, reasoningEffort, Default, forTitle = true, entry::admitLegacyResponses)

public actual fun LegacyTitleRef.admit(catalogs: List<ProviderCatalogEntry>): LlmAdmission<LlmConfig.Responses> =
    admitLegacy(providerId, model, reasoningEffort, Default, forTitle = true, catalogs::admitLegacyResponses)

public actual fun LegacyRunnerRef.resolve(entry: ProviderCatalogEntry): LlmConfig.Responses? =
    (admit(entry) as? LlmAdmission.Ready)?.config

public actual fun LegacyTitleRef.resolve(entry: ProviderCatalogEntry): LlmConfig.Responses? =
    (admit(entry) as? LlmAdmission.Ready)?.config

private inline fun admitLegacy(
    providerId: String,
    model: OpenAiModelId,
    reasoningEffort: SettingChoice<ReasoningEffort>,
    serviceTier: SettingChoice<LegacyServiceTier>,
    forTitle: Boolean,
    evaluate: (String, OpenAiModelId, ReasoningEffort?, ServiceTier?, Boolean) -> LlmAdmission<LlmConfig.Responses>,
): LlmAdmission<LlmConfig.Responses> {
    val effort = when (reasoningEffort) {
        Default -> null
        Unset -> return LlmAdmission.Blocked(LlmBlockReason.LegacyFieldUnset)
        is Set -> reasoningEffort.value
    }
    val tier = when (serviceTier) {
        Default -> null
        Unset -> return LlmAdmission.Blocked(LlmBlockReason.LegacyFieldUnset)
        is Set -> serviceTier.value.specialTier
    }
    return evaluate(providerId, model, effort, tier, forTitle)
}

public actual fun evalSharedSettings(user: SharedSettingsPatch, tenant: SharedSettingsPatch): EffectiveSharedSettings =
    EffectiveSharedSettings(
        newLineKey = evalSettingChoice(user.newLineKey, tenant.newLineKey, Set(NewLineKey.ShiftEnter)),
        defaultWorkspace = evalSettingChoice(user.defaultWorkspace, tenant.defaultWorkspace, Unset),
        defaultRunner = evalSettingChoice(user.defaultRunner, tenant.defaultRunner, Unset),
        sessionTitle = evalSettingChoice(user.sessionTitle, tenant.sessionTitle, Unset),
        webSearchProvider = evalSettingChoice(user.webSearchProvider, tenant.webSearchProvider, Unset),
        imageProvider = evalSettingChoice(user.imageProvider, tenant.imageProvider, Unset),
        environmentAgentsHome = evalSettingChoice(user.environmentAgentsHome, tenant.environmentAgentsHome, Set(true)),
        gitRoot = evalSettingChoice(user.gitRoot, tenant.gitRoot, Set(true)),
    )

public actual fun requireSettingsDirectory(value: AgentCwd): AgentCwd {
    require(value.environmentId.isNotBlank() && '\u0000' !in value.environmentId) {
        "Settings directory environmentId must be non-blank and must not contain NUL."
    }
    val path = value.path
    require(path.isNotBlank() && '\u0000' !in path) {
        "Settings directory path must be non-blank and must not contain NUL."
    }
    require(isLogicalAbsoluteOrHome(path)) {
        "Settings directory path must be an absolute path or explicit ~ home path."
    }
    return value
}

private fun isLogicalAbsoluteOrHome(path: String): Boolean =
    path.startsWith('/') ||
        isUncPath(path) ||
        path == "~" ||
        path.startsWith("~/") ||
        path.startsWith("~\\") ||
        (path.length >= 3 && path[0].isAsciiLetter() && path[1] == ':' && (path[2] == '/' || path[2] == '\\'))

// Matches UNC_PREFIX_RE (^\\\\[^\\/]+[\\/][^\\/]+) in scripts/maintenance/migrate-shared-settings-workspaces.py.
private fun isUncPath(path: String): Boolean {
    if (!path.startsWith("\\\\")) return false
    var index = 2
    while (index < path.length && path[index] != '\\' && path[index] != '/') {
        index++
    }
    val shareStart = index + 1
    return index > 2 && shareStart < path.length && path[shareStart] != '\\' && path[shareStart] != '/'
}

private fun Char.isAsciiLetter(): Boolean = this in 'A'..'Z' || this in 'a'..'z'

private val repeatedSlashes = Regex("/{2,}")

public actual fun normalizeContextPath(raw: String): String {
    val path = raw.trim()
    require(path.isNotEmpty() && '\u0000' !in path)
    val collapsed = path.replace(repeatedSlashes, "/")
    val body = collapsed.trimEnd { it == '/' || it.isWhitespace() }
    if (body.isEmpty()) return "/"
    val driveRoot = body.length == 2 && body[1] == ':' && (body[0] in 'A'..'Z' || body[0] in 'a'..'z') &&
        collapsed.getOrNull(2) == '/'
    return if (driveRoot) "$body/" else body
}

public actual fun effectiveContextDirs(
    tenantDirs: Iterable<AgentCwd>,
    rejectedTenantDirs: Iterable<AgentCwd>,
    customDirs: Iterable<AgentCwd>,
): List<AgentCwd> = composeContextDirs(tenantDirs, rejectedTenantDirs, customDirs, ::requireSettingsDirectory)

public actual val SharedSettingsSnapshot.effectiveContextDirs: List<AgentCwd>
    get() = composeContextDirs(tenantContextDirs, rejectedTenantContextDirs, userCustomContextDirs) { it }

private inline fun composeContextDirs(
    tenantDirs: Iterable<AgentCwd>,
    rejectedTenantDirs: Iterable<AgentCwd>,
    customDirs: Iterable<AgentCwd>,
    key: (AgentCwd) -> AgentCwd,
): List<AgentCwd> {
    val result = tenantDirs.mapTo(linkedSetOf(), key)
    for (dir in rejectedTenantDirs) result.remove(key(dir))
    return customDirs.mapTo(result, key).toList()
}

public actual fun UserNotificationHook.contentSha256(): String {
    val canonical = buildString {
        append(name.length).append(':').append(name)
        append(environmentId.length).append(':').append(environmentId)
        append(command.length).append(':').append(command)
        append(if (enabled) '1' else '0')
    }
    return SHA256().digest(canonical.encodeToByteArray(throwOnInvalidSequence = true)).toHexString()
}
