package io.github.stream29.kodex.env.workspace

public actual fun parseQualifiedCwd(text: String): QualifiedCwd? {
    val separator = text.indexOf(':')
    if (separator < 0) return null
    val name = text.substring(0, separator)
    val path = text.substring(separator + 1)
    return if (isCwdEnvironmentName(name) && path.isNotBlank()) QualifiedCwd(name, path) else null
}

public actual fun isCwdEnvironmentName(name: String): Boolean = name.isNotBlank() && ':' !in name

public actual fun <T> Iterable<T>.matchCwdEnvironment(
    name: String,
    displayName: (T) -> String,
): CwdEnvironmentMatch<T> {
    if (!isCwdEnvironmentName(name)) return CwdEnvironmentMatch.Unknown
    var match: CwdEnvironmentMatch.Unique<T>? = null
    for (environment in this) {
        if (displayName(environment) != name) continue
        if (match != null) return CwdEnvironmentMatch.Ambiguous
        match = CwdEnvironmentMatch.Unique(environment)
    }
    return match ?: CwdEnvironmentMatch.Unknown
}

public actual fun qualifiedCwdOrNull(environmentName: String?, path: String): String? =
    environmentName?.takeIf(::isCwdEnvironmentName)?.takeIf { path.isNotBlank() }?.let { "$it:$path" }
