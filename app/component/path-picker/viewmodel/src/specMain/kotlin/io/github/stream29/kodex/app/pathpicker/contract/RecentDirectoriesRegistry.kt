package io.github.stream29.kodex.app.pathpicker.contract

import kotlinx.coroutines.flow.StateFlow

/** Default upper bound on recently confirmed canonical directories retained per environment. */
public const val DefaultMaxRecentDirectoriesPerEnvironment: Int = 10

/**
 * Bounded per-environment registry of recently confirmed canonical directories.
 *
 * Only validated, explicitly confirmed canonical directories may be recorded via
 * [recordConfirmed]. Unvalidated edits, failed lookups, or in-progress filter text must never be
 * written here.
 */
public interface RecentDirectoriesRegistry {
    /** Current recent canonical directories per `environmentId` (newest first, bounded). */
    public val state: StateFlow<Map<String, List<String>>>

    /**
     * Latest user-confirmed per-environment lists for host-local persistence, containing ONLY
     * environments confirmed during the current session (or `null` until any confirmation occurs).
     * Never emits for [restoreForEnvironment] or [restoreAll].
     */
    public val localPersistenceState: StateFlow<Map<String, List<String>>?>

    /** Returns the bounded list of recent directories for [environmentId], newest first. */
    public fun recentFor(environmentId: String): List<String>

    /** Records one successfully validated & confirmed canonical directory for [environmentId]. */
    public fun recordConfirmed(environmentId: String, canonicalDirectory: String): Unit

    /**
     * Restores host-local recent directories for [environmentId].
     * When [onlyIfUntouched] is `true`, ignores late restoration if the user has already confirmed
     * a directory for [environmentId] during this session.
     */
    public fun restoreForEnvironment(
        environmentId: String,
        directories: List<String>,
        onlyIfUntouched: Boolean = false,
    ): Unit

    /**
     * Restores host-local recent directories for multiple environments.
     * When [onlyIfUntouched] is `true`, any environment already confirmed by the user in this
     * session is preserved untouched.
     */
    public fun restoreAll(
        byEnvironment: Map<String, List<String>>,
        onlyIfUntouched: Boolean = false,
    ): Unit
}

/** Returns whether [path] is a representable canonical directory candidate suitable for history. */
public expect fun isValidRecentDirectoryPath(path: String): Boolean

/** Deduplicates, validates, and bounds [directories] in newest-first order to [maxEntries]. */
public expect fun boundRecentDirectories(
    directories: Iterable<String>,
    maxEntries: Int = DefaultMaxRecentDirectoriesPerEnvironment,
): List<String>

/** Creates a bounded per-environment [RecentDirectoriesRegistry]. */
public expect fun createRecentDirectoriesRegistry(
    initialByEnvironment: Map<String, List<String>> = emptyMap(),
    maxPerEnvironment: Int = DefaultMaxRecentDirectoriesPerEnvironment,
): RecentDirectoriesRegistry
