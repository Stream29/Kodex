package io.github.stream29.kodex.app.pathpicker.contract

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.updateAndGet

public actual fun isValidRecentDirectoryPath(path: String): Boolean =
    path.isNotBlank() &&
        '\u0000' !in path &&
        path.none(Char::isISOControl) &&
        path != "~" &&
        path != "." &&
        path != ".."

public actual fun boundRecentDirectories(
    directories: Iterable<String>,
    maxEntries: Int,
): List<String> {
    require(maxEntries > 0) { "Recent directories maxEntries must be positive." }
    return directories.asSequence()
        .filter(::isValidRecentDirectoryPath)
        .distinct()
        .take(maxEntries)
        .toList()
}

public actual fun createRecentDirectoriesRegistry(
    initialByEnvironment: Map<String, List<String>>,
    maxPerEnvironment: Int,
): RecentDirectoriesRegistry {
    require(maxPerEnvironment > 0) { "Recent directories maxPerEnvironment must be positive." }
    return DefaultRecentDirectoriesRegistry(initialByEnvironment, maxPerEnvironment)
}

private class DefaultRecentDirectoriesRegistry(
    initialByEnvironment: Map<String, List<String>>,
    private val maxPerEnvironment: Int,
) : RecentDirectoriesRegistry {
    private val mutableState = MutableStateFlow(sanitizeMap(initialByEnvironment))
    override val state: StateFlow<Map<String, List<String>>> = mutableState.asStateFlow()

    // Only keys between confirmation and write-back takeover; interruptions keep their gap.
    private val pending = linkedSetOf<String>()
    private val mutableLocalPersistenceState = MutableStateFlow<Map<String, List<String>>?>(null)
    override val localPersistenceState: StateFlow<Map<String, List<String>>?> =
        mutableLocalPersistenceState.asStateFlow()

    private val publishedKeys get() = mutableLocalPersistenceState.value.orEmpty().keys

    private fun isTouched(id: String) = id in publishedKeys || id in pending

    override fun recentFor(environmentId: String): List<String> {
        val envId = environmentId.trim()
        if (envId.isEmpty()) return emptyList()
        return mutableState.value[envId].orEmpty()
    }

    override fun recordConfirmed(environmentId: String, canonicalDirectory: String) {
        val envId = environmentId.trim()
        if (envId.isEmpty() || !isValidRecentDirectoryPath(canonicalDirectory)) return
        if (envId !in publishedKeys) pending += envId
        val updated = mutableState.updateAndGet { current ->
            val existing = current[envId].orEmpty()
            if (existing.firstOrNull() == canonicalDirectory) return@updateAndGet current
            val nextList = boundRecentDirectories(listOf(canonicalDirectory) + existing, maxPerEnvironment)
            current + (envId to nextList)
        }
        val keys = publishedKeys
        val snapshot = buildMap {
            for (id in keys) put(id, updated[id].orEmpty())
            for (id in pending) if (id !in keys) put(id, updated[id].orEmpty())
        }
        try {
            mutableLocalPersistenceState.value = snapshot
        } finally {
            pending.removeAll { it in publishedKeys }
        }
    }

    override fun restoreForEnvironment(
        environmentId: String,
        directories: List<String>,
        onlyIfUntouched: Boolean,
    ) {
        val envId = environmentId.trim()
        if (envId.isEmpty()) return
        if (onlyIfUntouched && isTouched(envId)) return
        val bounded = boundRecentDirectories(directories, maxPerEnvironment)
        mutableState.updateAndGet { current ->
            if (bounded.isEmpty()) current - envId else current + (envId to bounded)
        }
    }

    override fun restoreAll(
        byEnvironment: Map<String, List<String>>,
        onlyIfUntouched: Boolean,
    ) {
        val sanitized = sanitizeMap(byEnvironment)
        if (sanitized.isEmpty()) return
        mutableState.updateAndGet { current ->
            val next = LinkedHashMap(current)
            for ((envId, dirs) in sanitized) {
                if (onlyIfUntouched && isTouched(envId)) continue
                next[envId] = dirs
            }
            next
        }
    }

    private fun sanitizeMap(raw: Map<String, List<String>>): Map<String, List<String>> = buildMap {
        for ((envIdRaw, dirs) in raw) {
            val envId = envIdRaw.trim()
            if (envId.isEmpty()) continue
            val bounded = boundRecentDirectories(dirs, maxPerEnvironment)
            if (bounded.isNotEmpty()) {
                put(envId, bounded)
            }
        }
    }
}
