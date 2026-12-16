package io.github.stream29.kodex.env.workspace

/** External cwd syntax only. The path is opaque until interpreted by the target daemon. */
public data class QualifiedCwd(public val environmentName: String, public val path: String)

/** Splits at the first colon, rejecting blank fields without trimming either field. */
public expect fun parseQualifiedCwd(text: String): QualifiedCwd?

/** A registered name can be represented as the first field of a qualified cwd. */
public expect fun isCwdEnvironmentName(name: String): Boolean

public sealed interface CwdEnvironmentMatch<out T> {
    public data class Unique<T>(public val environment: T) : CwdEnvironmentMatch<T>
    public data object Unknown : CwdEnvironmentMatch<Nothing>
    public data object Ambiguous : CwdEnvironmentMatch<Nothing>
}

/** Exact IDs take priority over aliases. Ambiguous aliases never select an arbitrary row. */
public expect fun <T> Iterable<T>.matchEnvironment(
    name: String,
    id: ((T) -> String)? = null,
    ignoreCase: Boolean = false,
    displayName: (T) -> String?,
): CwdEnvironmentMatch<T>

/**
 * Match a display name exactly against the supplied catalog, before filtering by availability.
 * Never falls back to IDs, hostnames, trimmed strings, or another capitalization.
 */
public expect fun <T> Iterable<T>.matchCwdEnvironment(
    name: String,
    displayName: (T) -> String,
): CwdEnvironmentMatch<T>

/** No ID or bare-path fallback when the given name cannot be represented. */
public expect fun qualifiedCwdOrNull(environmentName: String?, path: String): String?
