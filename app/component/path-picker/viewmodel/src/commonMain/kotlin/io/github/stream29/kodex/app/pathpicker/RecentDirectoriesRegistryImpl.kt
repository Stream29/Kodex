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

    private val touchedEnvironments = linkedSetOf<String>()
    private val mutableLocalPersistenceState = MutableStateFlow<Map<String, List<String>>?>(null)
    override val localPersistenceState: StateFlow<Map<String, List<String>>?> =
        mutableLocalPersistenceState.asStateFlow()

    override fun recentFor(environmentId: String): List<String> {
        val envId = environmentId.trim()
        if (envId.isEmpty()) return emptyList()
        return mutableState.value[envId].orEmpty()
    }

    override fun recordConfirmed(environmentId: String, canonicalDirectory: String) {
        val envId = environmentId.trim()
        if (envId.isEmpty() || !isValidRecentDirectoryPath(canonicalDirectory)) return
        touchedEnvironments += envId
        val updated = mutableState.updateAndGet { current ->
            val nextList = boundRecentDirectories(
                listOf(canonicalDirectory) + current[envId].orEmpty(),
                maxPerEnvironment,
            )
            current + (envId to nextList)
        }
        mutableLocalPersistenceState.value = buildMap {
            for (touched in touchedEnvironments) {
                put(touched, updated[touched].orEmpty())
            }
        }
    }

    override fun restoreForEnvironment(
        environmentId: String,
        directories: List<String>,
        onlyIfUntouched: Boolean,
    ) {
        val envId = environmentId.trim()
        if (envId.isEmpty()) return
        if (onlyIfUntouched && envId in touchedEnvironments) return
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
                if (onlyIfUntouched && envId in touchedEnvironments) continue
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
