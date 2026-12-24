package io.github.stream29.kodex.env.protocol

public actual fun parseQualifiedCwd(text: String): QualifiedCwd? {
    val separator = text.indexOf(':')
    if (separator < 0) return null
    val name = text.substring(0, separator)
    val path = text.substring(separator + 1)
    return if (isCwdEnvironmentName(name) && path.isNotBlank()) QualifiedCwd(name, path) else null
}

public actual fun isCwdEnvironmentName(name: String): Boolean = name.isNotBlank() && ':' !in name

public actual fun resolveAgentCwdPrefix(environments: List<EnvironmentDescriptor>, environmentId: String): String =
    environments.singleOrNull { it.environmentId.value == environmentId && !isTombstoneEnvironment(it) }
        ?.displayName?.takeIf(::isCwdEnvironmentName)
        ?: "<unavailable environment>"

public actual fun <T> Iterable<T>.matchCwdEnvironment(
    name: String,
    displayName: (T) -> String,
): CwdEnvironmentMatch<T> = if (isCwdEnvironmentName(name)) {
    matchEnvironment(name, displayName = displayName)
} else CwdEnvironmentMatch.Unknown

public actual fun <T> Iterable<T>.matchEnvironment(
    name: String,
    id: ((T) -> String)?,
    ignoreCase: Boolean,
    displayName: (T) -> String?,
): CwdEnvironmentMatch<T> {
    var match: CwdEnvironmentMatch<T> = CwdEnvironmentMatch.Unknown
    for (environment in this) {
        if (id?.invoke(environment) == name) return CwdEnvironmentMatch.Unique(environment)
        if (match == CwdEnvironmentMatch.Ambiguous || !name.equals(displayName(environment), ignoreCase)) continue
        match = if (match == CwdEnvironmentMatch.Unknown) CwdEnvironmentMatch.Unique(environment)
        else CwdEnvironmentMatch.Ambiguous
    }
    return match
}

public actual fun qualifiedCwdOrNull(environmentName: String?, path: String): String? =
    environmentName?.takeIf(::isCwdEnvironmentName)?.takeIf { path.isNotBlank() }?.let { "$it:$path" }

public actual fun isTombstoneEnvironment(descriptor: EnvironmentDescriptor): Boolean =
    descriptor.status == EnvironmentStatus.Revoked && descriptor.displayName == descriptor.environmentId.value

public actual fun Iterable<EnvironmentDescriptor>.matchEnvironmentName(name: String): EnvironmentNameMatch {
    if (name.isBlank()) return EnvironmentNameMatch.Unknown
    val active = filter { it.status != EnvironmentStatus.Revoked && !isTombstoneEnvironment(it) }
    return when (val match = active.matchEnvironment(name, id = null, ignoreCase = false) { it.displayName }) {
        is CwdEnvironmentMatch.Unique -> EnvironmentNameMatch.Unique(match.environment)
        CwdEnvironmentMatch.Ambiguous -> EnvironmentNameMatch.Ambiguous
        CwdEnvironmentMatch.Unknown -> if (any {
                it.status == EnvironmentStatus.Revoked && !isTombstoneEnvironment(it) && it.displayName == name
            }
        ) EnvironmentNameMatch.Revoked else EnvironmentNameMatch.Unknown
    }
}
