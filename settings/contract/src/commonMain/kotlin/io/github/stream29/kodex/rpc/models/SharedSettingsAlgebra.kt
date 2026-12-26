package io.github.stream29.kodex.rpc.models

import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.rpc.models.SettingChoice.Default
import io.github.stream29.kodex.rpc.models.SettingChoice.Set
import io.github.stream29.kodex.rpc.models.SettingChoice.Unset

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

public actual fun evalSharedSettings(user: SharedSettingsPatch, tenant: SharedSettingsPatch): EffectiveSharedSettings =
    EffectiveSharedSettings(
        newLineKey = evalSettingChoice(user.newLineKey, tenant.newLineKey, Set(NewLineKey.ShiftEnter)),
        defaultEnvironment = evalSettingChoice(user.defaultEnvironment, tenant.defaultEnvironment, Unset),
        defaultRunner = evalSettingChoice(user.defaultRunner, tenant.defaultRunner, Unset),
        sessionTitle = evalSettingChoice(user.sessionTitle, tenant.sessionTitle, Unset),
        webSearchProvider = evalSettingChoice(user.webSearchProvider, tenant.webSearchProvider, Unset),
        imageProvider = evalSettingChoice(user.imageProvider, tenant.imageProvider, Unset),
        environmentAgentsHome = evalSettingChoice(user.environmentAgentsHome, tenant.environmentAgentsHome, Set(true)),
        gitRoot = evalSettingChoice(user.gitRoot, tenant.gitRoot, Set(true)),
    )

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
    tenantDirs: Iterable<String>,
    rejectedTenantDirs: Iterable<String>,
    customDirs: Iterable<String>,
): List<String> = composeContextDirs(tenantDirs, rejectedTenantDirs, customDirs, ::normalizeContextPath)

public actual val SharedSettingsSnapshot.effectiveContextDirs: List<String>
    get() = composeContextDirs(tenantContextDirs, rejectedTenantContextDirs, userCustomContextDirs) { it }

private inline fun composeContextDirs(
    tenantDirs: Iterable<String>,
    rejectedTenantDirs: Iterable<String>,
    customDirs: Iterable<String>,
    key: (String) -> String,
): List<String> {
    val result = tenantDirs.mapTo(linkedSetOf(), key)
    for (path in rejectedTenantDirs) result.remove(key(path))
    return customDirs.mapTo(result, key).toList()
}
