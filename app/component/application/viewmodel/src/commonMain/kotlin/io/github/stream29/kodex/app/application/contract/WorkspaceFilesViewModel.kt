package io.github.stream29.kodex.app.application.contract

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal class WorkspaceFilesViewModelImpl(
    private val scope: CoroutineScope,
    private val port: WorkspaceFilesPort,
) : WorkspaceFilesViewModel {
    private data class Root(val environmentId: String, val directory: String)
    private data class Request(val job: Job)

    private val mutableState = MutableStateFlow(WorkspaceFilesState())
    override val state = mutableState.asStateFlow()
    private val trees = mutableMapOf<Root, WorkspaceFilesState>()
    private val requests = mutableMapOf<String, Request>()

    internal fun selectLocation(location: WorkspaceFilesLocation) {
        if (!scope.isActive) return
        val previous = state.value
        val newRoot = location.key()
        if (previous.location?.key() == newRoot) {
            mutableState.value = previous.copy(location = location)
            return
        }
        previous.location?.let {
            trees[it.key()] = previous.copy(directories = previous.directories.filterValues { value ->
                value != WorkspaceDirectoryState.Loading
            })
        }
        val cancelled = requests.values.toList()
        requests.clear()
        cancelled.forEach { it.job.cancel() }
        val next = trees.remove(newRoot)?.copy(location = location) ?: WorkspaceFilesState(location)
        mutableState.value = next
        for (path in listOf(location.rootDirectory) + next.expanded) {
            if (next.directories[path] == null) read(location, path)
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
            directory is WorkspaceDirectoryState.Loaded && directory.page.entries.any {
                it.path == path && it.kind == WorkspaceEntryKind.Directory && it.readable
            }
        }) {
            mutableState.value = current.copy(expanded = current.expanded + path)
            if (current.directories[path] == null) read(location, path)
        }
    }

    override fun refreshDirectory(path: String) {
        if (!scope.isActive) return
        val current = state.value
        val location = current.location ?: return
        if (path == location.rootDirectory || path in current.expanded) read(location, path)
    }

    private fun read(location: WorkspaceFilesLocation, path: String) {
        requests.remove(path)?.job?.cancel()
        publish(path, WorkspaceDirectoryState.Loading)
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val result = try {
                WorkspaceDirectoryState.Loaded(port.listEntries(location.environmentId, location.rootDirectory, path))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                WorkspaceDirectoryState.Failed(describeFrontendFailure(failure))
            }
            if (isActive && requests[path]?.job === coroutineContext[Job]) {
                requests.remove(path)
                publish(path, result)
            }
        }
        requests[path] = Request(job)
        job.start()
    }

    private fun publish(path: String, status: WorkspaceDirectoryState) {
        val current = state.value
        mutableState.value = current.copy(directories = current.directories + (path to status))
    }

    private fun WorkspaceFilesLocation.key() = Root(environmentId, rootDirectory)
}
