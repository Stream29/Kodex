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

internal class EnvironmentFilesViewModelImpl(
    private val scope: CoroutineScope,
    private val port: EnvironmentFilesPort,
) : EnvironmentFilesViewModel {
    private data class Root(val environmentId: String, val directory: String)
    private data class Request(val job: Job)

    private val mutableState = MutableStateFlow(EnvironmentFilesState())
    override val state = mutableState.asStateFlow()
    private val trees = mutableMapOf<Root, EnvironmentFilesState>()
    private val requests = mutableMapOf<String, Request>()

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
        val cancelled = requests.values.toList()
        requests.clear()
        cancelled.forEach { it.job.cancel() }
        val next = trees.remove(newRoot)?.copy(location = location) ?: EnvironmentFilesState(location)
        mutableState.value = next
        if (next.directories[location.rootDirectory] == null) {
            read(location, location.rootDirectory)
        } else {
            ensureExpandedChildrenLoaded(location, location.rootDirectory)
        }
    }

    override fun toggleDirectory(path: String) {
        if (!scope.isActive) return
        val current = state.value
        val location = current.location ?: return
        if (path == location.rootDirectory) return
        if (path in current.expanded) {
            mutableState.value = current.copy(expanded = current.expanded - path)
        } else if (current.directories.values.any { directory ->
            directory is EnvironmentDirectoryState.Loaded && directory.page.entries.any {
                it.path == path && it.kind == EnvironmentEntryKind.Directory && it.readable
            }
        }) {
            mutableState.value = current.copy(expanded = current.expanded + path)
            if (current.directories[path] == null) read(location, path)
            else ensureExpandedChildrenLoaded(location, path)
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
            evict.forEach { requests.remove(it)?.job?.cancel() }
            mutableState.value = current.copy(directories = current.directories - evict)
        }
        targets.forEach { read(location, it) }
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
                }
            }
        }
        requests[path] = Request(job)
        job.start()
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

    private fun EnvironmentFilesLocation.key() = Root(environmentId, rootDirectory)
}
