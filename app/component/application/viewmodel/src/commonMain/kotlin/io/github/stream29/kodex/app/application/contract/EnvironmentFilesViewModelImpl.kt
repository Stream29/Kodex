package io.github.stream29.kodex.app.application.contract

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

private fun isStrictDescendantPath(
    root: EnvironmentFilesRootKey,
    parentNormalized: String,
    candidateNormalized: String,
): Boolean {
    val parsedParent = EnvironmentPath.parse(parentNormalized)
    val parsedCandidate = EnvironmentPath.parse(candidateNormalized)
    if (parsedParent != null && parsedCandidate != null) {
        return parsedCandidate in parsedParent && parsedCandidate.segments.size > parsedParent.segments.size
    }
    val windows = EnvironmentPath.parse(root.rootDirectory)?.windows == true
    val parent = if (windows) parentNormalized.lowercase() else parentNormalized
    val candidate = if (windows) candidateNormalized.lowercase() else candidateNormalized
    if (candidate == parent) return false
    val prefixForward = if (parent.endsWith('/')) parent else "$parent/"
    val prefixBack = if (parent.endsWith('\\')) parent else "$parent\\"
    return candidate.startsWith(prefixForward) || candidate.startsWith(prefixBack)
}

internal class EnvironmentFilesViewModelImpl(
    private val scope: CoroutineScope,
    private val port: EnvironmentFilesPort,
    initialExpandedByRoot: Map<EnvironmentFilesRootKey, List<String>> = emptyMap(),
) : EnvironmentFilesViewModel {
    private data class Root(val environmentId: String, val directory: String)
    private data class Request(val job: Job)

    private val mutableState = MutableStateFlow(EnvironmentFilesState())
    override val state = mutableState.asStateFlow()
    private val mutableLocalExpandedPersistence = MutableStateFlow<Map<EnvironmentFilesRootKey, List<String>>?>(null)
    override val localExpandedPersistence = mutableLocalExpandedPersistence.asStateFlow()
    private val trees = mutableMapOf<Root, EnvironmentFilesState>()
    private val requests = mutableMapOf<String, Request>()
    private val restoreRequests = mutableMapOf<String, Request>()
    private val pendingRestoreCandidates = mutableMapOf<EnvironmentFilesRootKey, LinkedHashMap<String, String>>()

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
        cancelAllRequests()
        val next = trees.remove(newRoot)?.copy(location = location) ?: EnvironmentFilesState(location)
        mutableState.value = next
        if (next.directories[location.rootDirectory] == null) {
            read(location, location.rootDirectory)
        } else {
            ensureExpandedChildrenLoaded(location, location.rootDirectory)
            verifyPendingRestoreSubtree(location, location.rootDirectory)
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
        mutableState.value = nextState
        cancelledRestoreRequests.forEach { it.job.cancel() }
        if (expanding) {
            if (current.directories[path] == null) read(location, path)
            else ensureExpandedChildrenLoaded(location, path)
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
            verifyPendingRestoreSubtree(location, location.rootDirectory)
        }
    }

    override fun refreshDirectory(path: String) {
        if (!scope.isActive) return
        val current = state.value
        val location = current.location ?: return
        if (path != location.rootDirectory && path !in current.expanded) return
        val targets = current.visibleExpandedSubtree(path)
        val targetSet = targets.toSet()
        val evict = if (path == location.rootDirectory) {
            current.directories.keys - targetSet
        } else {
            current.cachedSubtree(path) - targetSet
        }
        if (evict.isNotEmpty()) {
            evict.forEach {
                requests.remove(it)?.job?.cancel()
                restoreRequests.remove(it)?.job?.cancel()
            }
            mutableState.value = current.copy(directories = current.directories - evict)
        }
        targets.forEach { read(location, it) }
    }

    private fun stageRestoreCandidates(
        byRoot: Map<EnvironmentFilesRootKey, List<String>>,
        onlyIfUntouched: Boolean,
    ): Set<EnvironmentFilesRootKey> {
        val staged = linkedSetOf<EnvironmentFilesRootKey>()
        for ((rawRoot, rawPaths) in byRoot) {
            val rootKey = normalizeEnvironmentFilesRootKey(rawRoot.environmentId, rawRoot.rootDirectory) ?: continue
            if (onlyIfUntouched && isRootTouched(rootKey)) continue
            val map = linkedMapOf<String, String>()
            for (rawPath in rawPaths) {
                if (map.size >= MaxPersistedEnvironmentFileExpandedPaths) break
                val normalizedPath = normalizeEnvironmentFileExpandedPath(rootKey, rawPath) ?: continue
                val key = pathMatchKey(rootKey, normalizedPath)
                if (key !in map) {
                    map[key] = normalizedPath
                }
            }
            if (map.isEmpty()) {
                pendingRestoreCandidates.remove(rootKey)
            } else {
                pendingRestoreCandidates[rootKey] = map
                staged += rootKey
            }
        }
        return staged
    }

    private fun cancelAllRequests() {
        val cancelled = requests.values.toList()
        requests.clear()
        cancelled.forEach { it.job.cancel() }
        detachRestoreRequests().forEach { it.job.cancel() }
    }

    private fun detachRestoreRequests(): List<Request> {
        val cancelled = restoreRequests.values.toList()
        restoreRequests.clear()
        return cancelled
    }

    private fun read(location: EnvironmentFilesLocation, path: String) {
        requests.remove(path)?.job?.cancel()
        publish(path, EnvironmentDirectoryState.Loading)
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val result = try {
                EnvironmentDirectoryState.Loaded(port.listEntries(location.environmentId, path))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                EnvironmentDirectoryState.Failed(describeFrontendFailure(failure))
            }
            if (isActive && requests[path]?.job === coroutineContext[Job]) {
                requests.remove(path)
                publish(path, result)
                if (result is EnvironmentDirectoryState.Loaded) {
                    ensureExpandedChildrenLoaded(location, path)
                    verifyPendingRestoreSubtree(location, path)
                }
            }
        }
        requests[path] = Request(job)
        job.start()
    }

    private fun verifyPendingRestoreSubtree(location: EnvironmentFilesLocation, root: String) {
        val rootKey = location.normalizedRootKey() ?: return
        if (isRootTouched(rootKey)) {
            pendingRestoreCandidates.remove(rootKey)
            return
        }
        val candidates = pendingRestoreCandidates[rootKey] ?: return
        if (candidates.isEmpty()) {
            pendingRestoreCandidates.remove(rootKey)
            return
        }
        val visited = mutableSetOf<String>()
        fun visit(parentPath: String) {
            if (!visited.add(parentPath)) return
            val current = state.value
            if (current.location?.normalizedRootKey() != rootKey || isRootTouched(rootKey)) return
            if (pendingRestoreCandidates[rootKey] !== candidates) return
            val loaded = current.directories[parentPath] as? EnvironmentDirectoryState.Loaded ?: return
            val parentNormalized = if (parentPath == location.rootDirectory) {
                rootKey.rootDirectory
            } else {
                normalizeEnvironmentFileExpandedPath(rootKey, parentPath) ?: rootKey.rootDirectory
            }
            val reachableReadableDirs = mutableListOf<String>()
            for (entry in loaded.page.entries) {
                if (state.value.location?.normalizedRootKey() != rootKey || isRootTouched(rootKey)) return
                if (pendingRestoreCandidates[rootKey] !== candidates) return
                val normalizedEntry = normalizeEnvironmentFileExpandedPath(rootKey, entry.path) ?: continue
                val matchKey = pathMatchKey(rootKey, normalizedEntry)
                val inCandidates = matchKey in candidates
                val isExpanded = entry.path in state.value.expanded
                if (!inCandidates && !isExpanded) continue
                if (entry.kind != EnvironmentEntryKind.Directory || !entry.readable) {
                    if (inCandidates) candidates.remove(matchKey)
                    pruneDescendantCandidates(rootKey, candidates, normalizedEntry)
                    continue
                }
                if (isExpanded) {
                    reachableReadableDirs += normalizedEntry
                    if (inCandidates) candidates.remove(matchKey)
                    visit(entry.path)
                    continue
                }
                when (state.value.directories[entry.path]) {
                    is EnvironmentDirectoryState.Loaded -> {
                        candidates.remove(matchKey)
                        admitRestoredDirectory(rootKey, entry.path, loadedPage = null)
                        if (entry.path in state.value.expanded) {
                            reachableReadableDirs += normalizedEntry
                            visit(entry.path)
                        }
                    }
                    is EnvironmentDirectoryState.Failed -> {
                        candidates.remove(matchKey)
                        pruneDescendantCandidates(rootKey, candidates, normalizedEntry)
                    }
                    EnvironmentDirectoryState.Loading -> {
                        reachableReadableDirs += normalizedEntry
                    }
                    null -> {
                        reachableReadableDirs += normalizedEntry
                        if (entry.path !in restoreRequests && entry.path !in requests) {
                            readForRestore(location, rootKey, entry.path, normalizedEntry, matchKey)
                        }
                    }
                }
            }
            // Prune any candidates under this parent that do not exist or whose intermediate
            // directory is not explicitly recorded and readable (e.g. deleted on disk).
            if (!loaded.page.truncated && pendingRestoreCandidates[rootKey] === candidates && candidates.isNotEmpty()) {
                val missingKeys = candidates.entries.filter { (_, candidateNormalized) ->
                    isStrictDescendantPath(rootKey, parentNormalized, candidateNormalized) &&
                        reachableReadableDirs.none { dir ->
                            pathMatchKey(rootKey, dir) == pathMatchKey(rootKey, candidateNormalized) ||
                                isStrictDescendantPath(rootKey, dir, candidateNormalized)
                        }
                }.map { it.key }
                missingKeys.forEach { candidates.remove(it) }
            }
        }
        visit(root)
        if (candidates.isEmpty() && pendingRestoreCandidates[rootKey] === candidates) {
            pendingRestoreCandidates.remove(rootKey)
        }
    }

    private fun readForRestore(
        location: EnvironmentFilesLocation,
        rootKey: EnvironmentFilesRootKey,
        entryPath: String,
        normalizedEntry: String,
        matchKey: String,
    ) {
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val loaded = try {
                port.listEntries(location.environmentId, entryPath)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            if (!isActive || restoreRequests[entryPath]?.job !== coroutineContext[Job]) return@launch
            restoreRequests.remove(entryPath)
            if (state.value.location?.normalizedRootKey() != rootKey || isRootTouched(rootKey)) {
                return@launch
            }
            val candidates = pendingRestoreCandidates[rootKey] ?: return@launch
            if (candidates.remove(matchKey) == null) return@launch
            if (loaded != null) {
                admitRestoredDirectory(rootKey, entryPath, EnvironmentDirectoryState.Loaded(loaded))
                if (entryPath in state.value.expanded) {
                    verifyPendingRestoreSubtree(location, entryPath)
                } else if (candidates.isEmpty() && pendingRestoreCandidates[rootKey] === candidates) {
                    pendingRestoreCandidates.remove(rootKey)
                }
            } else {
                // Missing or inaccessible directory on re-check: silently skip it and its descendants.
                pruneDescendantCandidates(rootKey, candidates, normalizedEntry)
                if (candidates.isEmpty() && pendingRestoreCandidates[rootKey] === candidates) {
                    pendingRestoreCandidates.remove(rootKey)
                }
            }
        }
        restoreRequests[entryPath] = Request(job)
        job.start()
    }

    private fun admitRestoredDirectory(
        rootKey: EnvironmentFilesRootKey,
        path: String,
        loadedPage: EnvironmentDirectoryState.Loaded?,
    ) {
        val current = state.value
        if (current.location?.normalizedRootKey() != rootKey || isRootTouched(rootKey)) return
        val nextDirectories = if (loadedPage != null) current.directories + (path to loadedPage) else current.directories
        val nextExpanded = if (path in current.expanded || current.expanded.size >= MaxPersistedEnvironmentFileExpandedPaths) {
            current.expanded
        } else {
            current.expanded + path
        }
        mutableState.value = current.copy(expanded = nextExpanded, directories = nextDirectories)
    }

    private fun pruneDescendantCandidates(
        rootKey: EnvironmentFilesRootKey,
        candidates: MutableMap<String, String>,
        parentNormalized: String,
    ) {
        val keysToRemove = candidates.entries
            .filter { (_, candidateNormalized) -> isStrictDescendantPath(rootKey, parentNormalized, candidateNormalized) }
            .map { it.key }
        keysToRemove.forEach { candidates.remove(it) }
    }

    private fun ensureExpandedChildrenLoaded(location: EnvironmentFilesLocation, root: String) {
        val visited = mutableSetOf<String>()
        fun visit(path: String) {
            if (!visited.add(path)) return
            val current = state.value
            val loaded = current.directories[path] as? EnvironmentDirectoryState.Loaded ?: return
            for (entry in loaded.page.entries) {
                if (entry.kind == EnvironmentEntryKind.Directory && entry.readable && entry.path in current.expanded) {
                    if (state.value.directories[entry.path] == null) {
                        read(location, entry.path)
                    } else {
                        visit(entry.path)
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

    private fun EnvironmentFilesLocation.key(): Root {
        val normalized = normalizedRootKey()
        return if (normalized != null) Root(normalized.environmentId, normalized.rootDirectory)
        else Root(environmentId, rootDirectory)
    }
}
