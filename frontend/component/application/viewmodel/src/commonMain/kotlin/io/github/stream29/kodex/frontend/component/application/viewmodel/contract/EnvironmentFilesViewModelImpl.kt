package io.github.stream29.kodex.frontend.component.application.viewmodel.contract

import io.github.stream29.kodex.frontend.component.sessioncatalog.viewmodel.contract.describeFrontendFailure

import io.github.stream29.kodex.rpc.models.EnvironmentEntryKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private fun EnvironmentPath.canonicalNormalizedString(): String {
    val normalizedAnchor = if (windows && anchor.length == 3 && anchor[1] == ':') {
        anchor[0].uppercaseChar() + anchor.substring(1)
    } else {
        anchor
    }
    return if (segments.isEmpty()) normalizedAnchor else normalizedAnchor + segments.joinToString(if (windows) "\\" else "/")
}

private fun normalizeOpaquePath(raw: String): String? {
    if (raw.isBlank() || '\u0000' in raw || raw.any(Char::isISOControl)) return null
    var current = raw
    while (true) {
        val trimmed = current.trim()
        if (trimmed.isEmpty()) return null
        var end = trimmed.length
        while (end > 1 && (trimmed[end - 1] == '/' || trimmed[end - 1] == '\\')) {
            end--
        }
        val next = trimmed.substring(0, end)
        if (next == current) return current
        current = next
    }
}

private fun normalizeRootDirectory(rootDirectory: String): String? {
    if (rootDirectory.isBlank() || '\u0000' in rootDirectory || rootDirectory.any(Char::isISOControl)) return null
    EnvironmentPath.parse(rootDirectory)?.canonicalNormalizedString()?.let { return it }
    val opaque = normalizeOpaquePath(rootDirectory) ?: return null
    return EnvironmentPath.parse(opaque)?.canonicalNormalizedString() ?: opaque
}

public actual fun normalizeEnvironmentFilesRootKey(
    environmentId: String,
    rootDirectory: String,
): EnvironmentFilesRootKey? {
    val envId = environmentId.trim()
    if (envId.isEmpty()) return null
    val normalizedRoot = normalizeRootDirectory(rootDirectory) ?: return null
    return EnvironmentFilesRootKey(envId, normalizedRoot)
}

public actual fun normalizeEnvironmentFileExpandedPath(
    root: EnvironmentFilesRootKey,
    path: String,
): String? {
    if (path.isBlank() || '\u0000' in path || path.any(Char::isISOControl)) return null
    val normalizedRoot = normalizeRootDirectory(root.rootDirectory) ?: return null
    val parsedRoot = EnvironmentPath.parse(normalizedRoot)
    if (parsedRoot != null) {
        val parsedPath = EnvironmentPath.parse(path)
        if (parsedPath != null) {
            return parsedPath.takeIf { it in parsedRoot && it.segments.size > parsedRoot.segments.size }
                ?.canonicalNormalizedString()
        }
    }
    val opaquePath = normalizeOpaquePath(path) ?: return null
    if (parsedRoot != null) {
        val parsedOpaque = EnvironmentPath.parse(opaquePath)
        if (parsedOpaque != null) {
            return parsedOpaque.takeIf { it in parsedRoot && it.segments.size > parsedRoot.segments.size }
                ?.canonicalNormalizedString()
        }
        if (parsedRoot.windows || '\\' !in opaquePath) return null
    }
    if (opaquePath == normalizedRoot) return null
    val prefixForward = if (normalizedRoot.endsWith('/')) normalizedRoot else "$normalizedRoot/"
    val prefixBack = if (normalizedRoot.endsWith('\\')) normalizedRoot else "$normalizedRoot\\"
    if (!opaquePath.startsWith(prefixForward) && !opaquePath.startsWith(prefixBack)) return null
    return opaquePath
}

private fun pathMatchKey(root: EnvironmentFilesRootKey, normalizedPath: String): String {
    val windows = EnvironmentPath.parse(root.rootDirectory)?.windows == true
    return if (windows) normalizedPath.lowercase() else normalizedPath
}

internal class EnvironmentFilesViewModelImpl(
    private val scope: CoroutineScope,
    private val port: EnvironmentFilesPort,
    initialExpandedByRoot: Map<EnvironmentFilesRootKey, List<String>> = emptyMap(),
) : EnvironmentFilesViewModel {
    private data class Root(val environmentId: String, val directory: String)
    private data class Request(val job: Job)
    private data class RestoreKey(val rootKey: EnvironmentFilesRootKey, val matchKey: String)

    private val mutableState = MutableStateFlow(EnvironmentFilesState())
    override val state = mutableState.asStateFlow()
    private val mutableLocalExpandedPersistence = MutableStateFlow<Map<EnvironmentFilesRootKey, List<String>>?>(null)
    override val localExpandedPersistence = mutableLocalExpandedPersistence.asStateFlow()
    private val trees = mutableMapOf<Root, EnvironmentFilesState>()
    private val requests = mutableMapOf<String, Request>()
    private val restoreRequests = mutableMapOf<RestoreKey, Request>()
    private val pendingRestoreCandidates = mutableMapOf<EnvironmentFilesRootKey, LinkedHashSet<String>>()

    private fun isRootTouched(rootKey: EnvironmentFilesRootKey): Boolean =
        mutableLocalExpandedPersistence.value?.containsKey(rootKey) == true

    init {
        stageRestoreCandidates(initialExpandedByRoot, onlyIfUntouched = false)
    }

    internal fun selectLocation(location: EnvironmentFilesLocation) {
        if (!scope.isActive) return
        val previous = state.value
        val newRoot = location.key()
        if (previous.location?.key() == newRoot) {
            mutableState.value = previous.copy(location = location)
            return
        }
        previous.location?.let {
            trees[it.key()] = previous.copy(directories = previous.directories.filterValues { value ->
                value != EnvironmentDirectoryState.Loading
            })
        }
        val detached = requests.values.toList() + detachRestoreRequests()
        requests.clear()
        val next = trees.remove(newRoot)?.copy(location = location) ?: EnvironmentFilesState(location)
        mutableState.value = next
        detached.forEach { it.job.cancel() }
        val current = state.value
        if (current.location?.key() != newRoot) return
        if (current.directories[location.rootDirectory] == null) {
            read(location, location.rootDirectory)
        } else {
            ensureExpandedChildrenLoaded(location, location.rootDirectory)
            verifyPendingRestoreSubtree(location)
        }
    }

    override fun toggleDirectory(path: String) {
        if (!scope.isActive) return
        val current = state.value
        val location = current.location ?: return
        if (path == location.rootDirectory) return
        val nextState = if (path in current.expanded) {
            current.copy(expanded = current.expanded - path)
        } else if (current.directories.values.any { directory ->
            directory is EnvironmentDirectoryState.Loaded && directory.page.entries.any {
                it.path == path && it.kind == EnvironmentEntryKind.Directory && it.readable
            }
        }) {
            current.copy(expanded = current.expanded + path)
        } else {
            return
        }
        val expanding = path !in current.expanded
        val rootKey = location.normalizedRootKey()
        val cancelledRestoreRequests = if (rootKey != null) {
            val bounded = nextState.visibleExpandedSubtree(location.rootDirectory)
                .drop(1)
                .asSequence()
                .mapNotNull { normalizeEnvironmentFileExpandedPath(rootKey, it) }
                .distinct()
                .take(MaxPersistedEnvironmentFileExpandedPaths)
                .toList()
            pendingRestoreCandidates.remove(rootKey)
            val detached = detachRestoreRequests()
            mutableLocalExpandedPersistence.value =
                mutableLocalExpandedPersistence.value.orEmpty() + (rootKey to bounded)
            detached
        } else {
            emptyList()
        }
        if (state.value === current) mutableState.value = nextState
        cancelledRestoreRequests.forEach { it.job.cancel() }
        val latest = state.value
        if (expanding && latest.location?.key() == location.key() && path in latest.expanded) {
            when (latest.directories[path]) {
                null -> read(location, path)
                EnvironmentDirectoryState.Loading -> if (path !in requests) read(location, path)
                else -> ensureExpandedChildrenLoaded(location, path)
            }
        }
    }

    override fun restoreExpandedDirectories(
        byRoot: Map<EnvironmentFilesRootKey, List<String>>,
        onlyIfUntouched: Boolean,
    ) {
        if (!scope.isActive || byRoot.isEmpty()) return
        val stagedRoots = stageRestoreCandidates(byRoot, onlyIfUntouched)
        val location = state.value.location ?: return
        val activeRootKey = location.normalizedRootKey() ?: return
        if (activeRootKey in stagedRoots && (!onlyIfUntouched || !isRootTouched(activeRootKey))) {
            verifyPendingRestoreSubtree(location)
        }
    }

    override fun refreshDirectory(path: String) {
        if (!scope.isActive) return
        val current = state.value
        val location = current.location ?: return
        if (path != location.rootDirectory && path !in current.expanded) return
        val targets = current.visibleExpandedSubtree(path)
        val targetSet = targets.toSet()
        val visibleExpanded = if (path == location.rootDirectory) {
            targetSet
        } else {
            current.visibleExpandedSubtree(location.rootDirectory).toSet()
        }
        val stale = if (path == location.rootDirectory) {
            current.directories.keys
        } else {
            current.cachedSubtree(path)
        }
        val evict = stale - targetSet - visibleExpanded
        val detached = mutableListOf<Request>()
        for (invalidatedPath in targetSet + evict) {
            requests.remove(invalidatedPath)?.let { detached += it }
        }
        val invalidatedDirectories = buildMap {
            for ((directoryPath, directoryState) in current.directories) {
                when {
                    directoryPath in targetSet -> put(directoryPath, EnvironmentDirectoryState.Loading)
                    directoryPath in evict -> Unit
                    else -> put(directoryPath, directoryState)
                }
            }
            for (target in targets) {
                put(target, EnvironmentDirectoryState.Loading)
            }
        }
        mutableState.value = current.copy(directories = invalidatedDirectories)
        detached.forEach { it.job.cancel() }
        for (target in targets) {
            val latest = state.value
            val latestLocation = latest.location ?: return
            if (latestLocation.key() != location.key()) return
            if (target != latestLocation.rootDirectory && target !in latest.expanded) continue
            if (latest.directories[target] != EnvironmentDirectoryState.Loading) continue
            if (target in requests) continue
            read(latestLocation, target)
        }
    }

    private fun stageRestoreCandidates(
        byRoot: Map<EnvironmentFilesRootKey, List<String>>,
        onlyIfUntouched: Boolean,
    ): Set<EnvironmentFilesRootKey> {
        val staged = linkedSetOf<EnvironmentFilesRootKey>()
        val detached = mutableListOf<Request>()
        for ((rawRoot, rawPaths) in byRoot) {
            val rootKey = normalizeEnvironmentFilesRootKey(rawRoot.environmentId, rawRoot.rootDirectory) ?: continue
            if (onlyIfUntouched && isRootTouched(rootKey)) continue
            val keys = linkedSetOf<String>()
            for (rawPath in rawPaths) {
                if (keys.size >= MaxPersistedEnvironmentFileExpandedPaths) break
                val normalizedPath = normalizeEnvironmentFileExpandedPath(rootKey, rawPath) ?: continue
                keys += pathMatchKey(rootKey, normalizedPath)
            }
            if (keys.isEmpty()) {
                pendingRestoreCandidates.remove(rootKey)
            } else {
                pendingRestoreCandidates[rootKey] = keys
                staged += rootKey
            }
            val withdrawnKeys = restoreRequests.keys.filter { restoreKey ->
                restoreKey.rootKey == rootKey && (keys.isEmpty() || restoreKey.matchKey !in keys)
            }
            for (withdrawnKey in withdrawnKeys) {
                restoreRequests.remove(withdrawnKey)?.let { detached += it }
            }
        }
        detached.forEach { it.job.cancel() }
        return staged
    }

    private fun detachRestoreRequests(): List<Request> {
        val cancelled = restoreRequests.values.toList()
        restoreRequests.clear()
        return cancelled
    }

    private fun read(location: EnvironmentFilesLocation, path: String) {
        if (path in requests) return
        val next = registerRead(location, path)
        // A collector can change roots or refresh synchronously on seeing Loading.
        if (state.value.directories[path] != EnvironmentDirectoryState.Loading) {
            publish(path, EnvironmentDirectoryState.Loading)
        }
        if (requests[path] !== next) return
        val current = state.value
        if (current.location?.key() != location.key() ||
            current.directories[path] != EnvironmentDirectoryState.Loading ||
            (path != location.rootDirectory && path !in current.expanded)
        ) {
            requests.remove(path)
            next.job.cancel()
            return
        }
        next.job.start()
    }

    private fun registerRead(location: EnvironmentFilesLocation, path: String): Request {
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val result = try {
                EnvironmentDirectoryState.Loaded(port.listEntries(location.environmentId, path))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                EnvironmentDirectoryState.Failed(describeFrontendFailure(failure))
            }
            val currentJob = coroutineContext[Job]
            if (!isActive || requests[path]?.job !== currentJob) return@launch
            requests.remove(path)
            if (state.value.location?.key() != location.key()) return@launch
            publish(path, result)
            if (state.value.location?.key() != location.key()) return@launch
            verifyPendingRestoreSubtree(location)
            if (result is EnvironmentDirectoryState.Loaded &&
                state.value.location?.key() == location.key()
            ) {
                ensureExpandedChildrenLoaded(location, path)
            }
        }
        return Request(job).also { requests[path] = it }
    }

    private fun verifyPendingRestoreSubtree(location: EnvironmentFilesLocation) {
        val rootKey = location.normalizedRootKey() ?: return
        if (isRootTouched(rootKey)) {
            pendingRestoreCandidates.remove(rootKey)
            val detached = restoreRequests.keys
                .filter { it.rootKey == rootKey }
                .mapNotNull { restoreRequests.remove(it) }
            detached.forEach { it.job.cancel() }
            return
        }
        val candidates = pendingRestoreCandidates[rootKey] ?: return
        if (candidates.isEmpty()) {
            if (pendingRestoreCandidates[rootKey] === candidates) pendingRestoreCandidates.remove(rootKey)
            return
        }
        val snapshot = state.value
        if (snapshot.location?.key() != location.key() ||
            snapshot.location.normalizedRootKey() != rootKey
        ) return

        val rootPath = location.rootDirectory
        val visited = mutableSetOf<String>()
        val readablePaths = mutableSetOf<String>()
        val readableByKey = mutableMapOf<String, MutableList<String>>()
        val invalidKeys = mutableSetOf<String>()
        val admittedKeys = mutableSetOf<String>()
        val expandedSim = snapshot.expanded.toMutableSet()
        var unknownPage = false
        var truncated = false

        fun visit(path: String) {
            if (!visited.add(path)) return
            val loaded = snapshot.directories[path] as? EnvironmentDirectoryState.Loaded ?: return
            if (loaded.page.truncated) truncated = true
            for (entry in loaded.page.entries) {
                val normalizedEntry = normalizeEnvironmentFileExpandedPath(rootKey, entry.path)
                val matchKey = normalizedEntry?.let { pathMatchKey(rootKey, it) }
                if (entry.kind != EnvironmentEntryKind.Directory || !entry.readable) {
                    if (matchKey != null && matchKey in candidates) invalidKeys += matchKey
                    continue
                }
                if (matchKey != null && matchKey in candidates && readablePaths.add(entry.path)) {
                    readableByKey.getOrPut(matchKey) { mutableListOf() }.add(entry.path)
                }
                if (entry.path in expandedSim) {
                    if (snapshot.directories[entry.path] is EnvironmentDirectoryState.Loaded) {
                        visit(entry.path)
                    } else {
                        unknownPage = true
                    }
                } else if (matchKey != null && matchKey in candidates) {
                    val status = snapshot.directories[entry.path]
                    if (status is EnvironmentDirectoryState.Loaded &&
                        matchKey !in admittedKeys &&
                        expandedSim.size < MaxPersistedEnvironmentFileExpandedPaths
                    ) {
                        admittedKeys += matchKey
                        expandedSim += entry.path
                        visit(entry.path)
                    }
                }
            }
        }

        when (snapshot.directories[rootPath]) {
            is EnvironmentDirectoryState.Loaded -> visit(rootPath)
            else -> unknownPage = true
        }

        val toConsume = linkedSetOf<String>()
        val plannedRestores = linkedMapOf<String, String>()
        var pendingReadable = false

        for (key in candidates) {
            val paths = readableByKey[key] ?: continue
            var resolved = false
            var waiting = false
            var missingPath: String? = null
            for (path in paths) {
                val status = snapshot.directories[path]
                if (path in expandedSim || status is EnvironmentDirectoryState.Loaded) {
                    resolved = true
                    break
                }
                if (status is EnvironmentDirectoryState.Loading || path in requests) {
                    waiting = true
                } else if (status == null && missingPath == null) {
                    missingPath = path
                }
            }
            if (resolved) {
                toConsume += key
                continue
            }
            if (waiting || RestoreKey(rootKey, key) in restoreRequests) {
                pendingReadable = true
                continue
            }
            if (missingPath != null) {
                plannedRestores[key] = missingPath
                pendingReadable = true
                continue
            }
            toConsume += key
        }

        val hasPendingEvidence = unknownPage || pendingReadable
        for (key in candidates) {
            if (key in toConsume || readableByKey.containsKey(key)) continue
            if (key in invalidKeys) {
                if (!hasPendingEvidence) toConsume += key
            } else if (!hasPendingEvidence && !truncated) {
                toConsume += key
            }
        }

        val current = state.value
        if (pendingRestoreCandidates[rootKey] !== candidates ||
            current.location?.key() != location.key() ||
            current.location.normalizedRootKey() != rootKey ||
            isRootTouched(rootKey)
        ) return

        // Consume and detach before publication or cancellation can re-enter with a new candidate set.
        val detachedRestores = mutableListOf<Request>()
        for (key in toConsume) {
            if (candidates.remove(key)) {
                restoreRequests.remove(RestoreKey(rootKey, key))?.let { detachedRestores += it }
            }
        }
        if (candidates.isEmpty()) pendingRestoreCandidates.remove(rootKey)
        if (admittedKeys.isNotEmpty()) {
            mutableState.value = current.copy(expanded = expandedSim)
        }
        detachedRestores.forEach { it.job.cancel() }

        if (admittedKeys.isNotEmpty() && state.value.location?.key() == location.key()) {
            ensureExpandedChildrenLoaded(location, rootPath)
        }

        for ((key, entryPath) in plannedRestores) {
            if (pendingRestoreCandidates[rootKey] !== candidates) return
            val latest = state.value
            if (latest.location?.key() != location.key() || isRootTouched(rootKey)) return
            if (key !in candidates) continue
            if (latest.directories[entryPath] != null || entryPath in requests) continue
            val restoreKey = RestoreKey(rootKey, key)
            if (restoreKey in restoreRequests) continue
            if (!isReachableReadableEntry(location, rootKey, entryPath, key)) continue
            readForRestore(location, rootKey, entryPath, key)
        }
    }

    private fun isReachableReadableEntry(
        location: EnvironmentFilesLocation,
        rootKey: EnvironmentFilesRootKey,
        entryPath: String,
        matchKey: String,
    ): Boolean {
        val current = state.value
        if (current.location?.key() != location.key() ||
            current.location.normalizedRootKey() != rootKey ||
            isRootTouched(rootKey)
        ) return false
        val visited = mutableSetOf<String>()
        fun visit(path: String): Boolean {
            if (!visited.add(path)) return false
            val loaded = current.directories[path] as? EnvironmentDirectoryState.Loaded ?: return false
            for (entry in loaded.page.entries) {
                if (entry.kind != EnvironmentEntryKind.Directory || !entry.readable) continue
                if (entry.path == entryPath) {
                    val normalized = normalizeEnvironmentFileExpandedPath(rootKey, entry.path) ?: continue
                    if (pathMatchKey(rootKey, normalized) == matchKey) return true
                }
                if (entry.path in current.expanded && visit(entry.path)) return true
            }
            return false
        }
        return visit(location.rootDirectory)
    }

    private fun readForRestore(
        location: EnvironmentFilesLocation,
        rootKey: EnvironmentFilesRootKey,
        entryPath: String,
        matchKey: String,
    ) {
        val restoreKey = RestoreKey(rootKey, matchKey)
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val loaded = try {
                port.listEntries(location.environmentId, entryPath)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            val currentJob = coroutineContext[Job]
            if (!isActive || restoreRequests[restoreKey]?.job !== currentJob) return@launch
            restoreRequests.remove(restoreKey)
            val current = state.value
            if (current.location?.key() != location.key() ||
                current.location.normalizedRootKey() != rootKey ||
                isRootTouched(rootKey)
            ) return@launch
            val candidates = pendingRestoreCandidates[rootKey]
            if (candidates == null || matchKey !in candidates) {
                verifyPendingRestoreSubtree(location)
                return@launch
            }
            if (!isReachableReadableEntry(location, rootKey, entryPath, matchKey)) {
                verifyPendingRestoreSubtree(location)
                return@launch
            }
            val currentCandidates = pendingRestoreCandidates[rootKey] ?: return@launch
            if (!currentCandidates.remove(matchKey)) return@launch
            if (pendingRestoreCandidates[rootKey] === currentCandidates && currentCandidates.isEmpty()) {
                pendingRestoreCandidates.remove(rootKey)
            }
            if (loaded != null) {
                admitRestoredDirectory(rootKey, entryPath, EnvironmentDirectoryState.Loaded(loaded))
                if (state.value.location?.key() == location.key()) {
                    ensureExpandedChildrenLoaded(location, location.rootDirectory)
                }
            }
            verifyPendingRestoreSubtree(location)
        }
        restoreRequests[restoreKey] = Request(job)
        job.start()
    }

    private fun admitRestoredDirectory(
        rootKey: EnvironmentFilesRootKey,
        path: String,
        loadedPage: EnvironmentDirectoryState.Loaded,
    ) {
        val current = state.value
        if (current.location?.normalizedRootKey() != rootKey || isRootTouched(rootKey)) return
        val nextDirectories = current.directories + (path to loadedPage)
        val nextExpanded = if (path in current.expanded || current.expanded.size >= MaxPersistedEnvironmentFileExpandedPaths) {
            current.expanded
        } else {
            current.expanded + path
        }
        mutableState.value = current.copy(expanded = nextExpanded, directories = nextDirectories)
    }

    private fun ensureExpandedChildrenLoaded(location: EnvironmentFilesLocation, root: String) {
        val locationKey = location.key()
        val visited = mutableSetOf<String>()
        fun visit(path: String) {
            if (!visited.add(path)) return
            val current = state.value
            val currentLocation = current.location ?: return
            if (currentLocation.key() != locationKey) return
            if (path != currentLocation.rootDirectory && path !in current.expanded) return
            val loaded = current.directories[path] as? EnvironmentDirectoryState.Loaded ?: return
            for (entry in loaded.page.entries) {
                val latest = state.value
                val latestLocation = latest.location ?: return
                if (latestLocation.key() != locationKey) return
                if (latest.directories[path] !== loaded) return
                if (path != latestLocation.rootDirectory && path !in latest.expanded) return
                if (entry.kind == EnvironmentEntryKind.Directory && entry.readable && entry.path in latest.expanded) {
                    when (latest.directories[entry.path]) {
                        null -> read(location, entry.path)
                        EnvironmentDirectoryState.Loading -> if (entry.path !in requests) read(location, entry.path)
                        else -> visit(entry.path)
                    }
                }
            }
        }
        visit(root)
    }

    private fun EnvironmentFilesState.visibleExpandedSubtree(root: String): List<String> = buildList {
        val visited = mutableSetOf<String>()
        fun visit(path: String) {
            if (!visited.add(path)) return
            add(path)
            val loaded = directories[path] as? EnvironmentDirectoryState.Loaded ?: return
            for (entry in loaded.page.entries) {
                if (entry.kind == EnvironmentEntryKind.Directory && entry.readable && entry.path in expanded) {
                    visit(entry.path)
                }
            }
        }
        visit(root)
    }

    private fun EnvironmentFilesState.cachedSubtree(root: String): Set<String> = buildSet {
        fun visit(path: String) {
            if (!add(path)) return
            val loaded = directories[path] as? EnvironmentDirectoryState.Loaded ?: return
            for (entry in loaded.page.entries) {
                if (entry.kind == EnvironmentEntryKind.Directory) visit(entry.path)
            }
        }
        visit(root)
    }

    private fun publish(path: String, status: EnvironmentDirectoryState) {
        val current = state.value
        mutableState.value = current.copy(directories = current.directories + (path to status))
    }

    private fun EnvironmentFilesLocation.normalizedRootKey(): EnvironmentFilesRootKey? =
        normalizeEnvironmentFilesRootKey(environmentId, rootDirectory)

    private fun EnvironmentFilesLocation.key() = Root(environmentId, rootDirectory)
}
