package io.github.stream29.kodex.env.protocol

/** External cwd syntax only. The path is opaque until interpreted by the target daemon. */
public data class QualifiedCwd(public val environmentName: String, public val path: String)

/** Splits at the first colon, rejecting blank fields without trimming either field. */
public expect fun parseQualifiedCwd(text: String): QualifiedCwd?

/** A registered name can be represented as the first field of a qualified cwd. */
public expect fun isCwdEnvironmentName(name: String): Boolean

/** Display the bound environment independently of connectivity. Never use this label for routing. */
public expect fun resolveAgentCwdPrefix(environments: List<EnvironmentDescriptor>, environmentId: String): String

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

/** Revoked records whose display name has been scrubbed back to their internal environment ID. */
public expect fun isTombstoneEnvironment(descriptor: EnvironmentDescriptor): Boolean

public sealed interface EnvironmentNameMatch {
    public data class Unique(public val environment: EnvironmentDescriptor) : EnvironmentNameMatch
    public data object Unknown : EnvironmentNameMatch
    public data object Ambiguous : EnvironmentNameMatch
    public data object Revoked : EnvironmentNameMatch
}

/**
 * Exact case-sensitive match against active environment display names, distinguishing preserved revoked names.
 * Never trims input or falls back to environment IDs, hostnames, or tombstones.
 */
public expect fun Iterable<EnvironmentDescriptor>.matchEnvironmentName(name: String): EnvironmentNameMatch
