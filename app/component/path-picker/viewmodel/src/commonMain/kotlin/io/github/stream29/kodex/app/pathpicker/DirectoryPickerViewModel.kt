package io.github.stream29.kodex.app.pathpicker

import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerBrowser
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerDependencies
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerEffect
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerFailure
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerLoadState
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerState
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerViewModel
import io.github.stream29.kodex.app.pathpicker.contract.RecentDirectoriesRegistry
import io.github.stream29.kodex.app.pathpicker.contract.parentDirectory
import io.github.stream29.kodex.app.workingdirectory.directoryDiagnostic
import io.github.stream29.kodex.rpc.models.EnvironmentDirectoryPage
import io.github.stream29.kodex.rpc.models.DirectoryQueryFailure
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private data class DirectoryPickerRequestStamp(
    val environmentId: String,
    val revision: Long,
    val owner: DirectoryPickerViewModelImpl,
)

internal class DirectoryPickerViewModelImpl(
    initialDirectory: String,
    private val dependencies: DirectoryPickerDependencies,
    parentScope: CoroutineScope,
    override val environmentId: String = "",
    override val environmentLabel: String? = null,
    private val recentDirectories: RecentDirectoriesRegistry? = null,
) : DirectoryPickerViewModel {
    private val browser: DirectoryPickerBrowser = dependencies.browser
    private val scope = parentScope.supervisorChildScope()
    private val mutableState = MutableStateFlow(
        DirectoryPickerState(
            loadState = DirectoryPickerLoadState.Loading(
                requestId = InitialRequestId,
                requestedDirectory = initialDirectory,
            ),
            recentDirectories = recentDirectories?.recentFor(environmentId).orEmpty(),
        ),
    )
    private val effectChannel = Channel<DirectoryPickerEffect>(Channel.BUFFERED)
    private val confirmingRequestStamp = MutableStateFlow<DirectoryPickerRequestStamp?>(null)

    override val state: StateFlow<DirectoryPickerState> = mutableState.asStateFlow()
    override val effects: Flow<DirectoryPickerEffect> = effectChannel.receiveAsFlow()

    init {
        if (recentDirectories != null && environmentId.isNotBlank()) {
            val normalizedEnvId = environmentId.trim()
            scope.launch {
                recentDirectories.state.collect { byEnv ->
                    val latest = byEnv[normalizedEnvId].orEmpty()
                    mutableState.update { current ->
                        if (current.recentDirectories == latest) current else current.copy(recentDirectories = latest)
                    }
                }
            }
        }
        launchLoad(checkNotNull(mutableState.value.loadState as? DirectoryPickerLoadState.Loading))
    }

    private fun stampFor(revision: Long): DirectoryPickerRequestStamp =
        DirectoryPickerRequestStamp(environmentId = environmentId, revision = revision, owner = this)

    override fun navigateTo(directory: String) {
        request(
            directory = directory,
            expectedRequestId = null,
            clearFilter = true,
        )
    }

    override fun navigateUp() {
        val current = mutableState.value
        if (current.loadState is DirectoryPickerLoadState.Loading) return
        val parent = current.parentDirectory ?: return
        request(
            directory = parent,
            expectedRequestId = current.loadState.requestId,
            clearFilter = true,
        )
    }

    override fun updateFilter(query: String) {
        if (!scope.isActive) return
        mutableState.update { current ->
            if (current.filterQuery == query) current else current.copy(filterQuery = query)
        }
    }

    override fun clearFilter() {
        updateFilter("")
    }

    override fun retry() {
        val failed = mutableState.value.loadState as? DirectoryPickerLoadState.Failed ?: return
        request(
            directory = failed.requestedDirectory,
            expectedRequestId = failed.requestId,
            clearFilter = false,
        )
    }

    override fun confirm() {
        if (!scope.isActive) return
        val current = mutableState.value.loadState
        val stamp = stampFor(current.requestId)
        while (scope.isActive) {
            val confirming = confirmingRequestStamp.value
            if (confirming == stamp) return
            if (confirmingRequestStamp.compareAndSet(confirming, stamp)) break
        }
        if (!scope.isActive) return
        scope.launch {
            try {
                when (val validated = browser.validate(current.requestedDirectory)) {
                    is DirectoryValidationResult.Directory -> {
                        if (!validated.path.isRepresentablePath()) {
                            publish(stamp, current.failed(unsupportedPathSpelling))
                        } else if (scope.isActive && stampFor(mutableState.value.loadState.requestId) == stamp) {
                            if (recentDirectories != null) {
                                recentDirectories.recordConfirmed(environmentId, validated.path)
                                val latestRecent = recentDirectories.recentFor(environmentId)
                                mutableState.update { state ->
                                    if (state.recentDirectories == latestRecent) state
                                    else state.copy(recentDirectories = latestRecent)
                                }
                            }
                            effectChannel.trySend(
                                DirectoryPickerEffect.DirectorySelected(validated.path),
                            )
                        }
                    }

                    is DirectoryValidationResult.Failure ->
                        publish(stamp, current.failed(validated.reason, validated.parentDirectory))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                publish(stamp, current.failed(directoryCallFailure(failure)))
            } finally {
                confirmingRequestStamp.compareAndSet(stamp, null)
            }
        }
    }

    override fun close() {
        effectChannel.close()
        scope.cancel()
    }

    private fun request(
        directory: String,
        expectedRequestId: Long?,
        clearFilter: Boolean,
    ) {
        while (scope.isActive) {
            val current = mutableState.value
            if (expectedRequestId != null && current.loadState.requestId != expectedRequestId) return
            check(current.loadState.requestId < Long.MAX_VALUE) {
                "Directory-picker request ids are exhausted."
            }
            val loading = DirectoryPickerLoadState.Loading(
                requestId = current.loadState.requestId + 1,
                requestedDirectory = directory,
            )
            val updated = current.copy(
                filterQuery = if (clearFilter) "" else current.filterQuery,
                loadState = loading,
            )
            if (mutableState.compareAndSet(current, updated)) {
                launchLoad(loading)
                return
            }
        }
    }

    private fun launchLoad(request: DirectoryPickerLoadState.Loading) {
        val stamp = stampFor(request.requestId)
        scope.launch {
            val completed = try {
                when (val result = browser.load(request.requestedDirectory)) {
                    is EnvironmentDirectoryPage ->
                        if (result.truncated) request.failed(DirectoryQueryFailure.LimitExceeded, result.parentPath)
                        else if (!result.directory.isRepresentablePath() ||
                            result.parentPath?.isRepresentablePath() == false ||
                            result.entries.any { !it.path.isRepresentablePath() }
                        ) request.failed(unsupportedPathSpelling)
                        else DirectoryPickerLoadState.Ready(
                            requestId = request.requestId,
                            requestedDirectory = request.requestedDirectory,
                            directory = result.directory,
                            children = result.entries.map { it.path },
                            parentDirectory = result.parentPath,
                            childNames = result.entries.associate { it.path to it.name },
                        )

                    is DirectoryValidationResult.Failure -> request.failed(result.reason, result.parentDirectory)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                request.failed(directoryCallFailure(failure))
            }
            publish(stamp, completed)
        }
    }

    private fun publish(stamp: DirectoryPickerRequestStamp, completed: DirectoryPickerLoadState) {
        mutableState.update { current ->
            if (scope.isActive && stampFor(current.loadState.requestId) == stamp) {
                current.copy(loadState = completed)
            } else {
                current
            }
        }
    }

    private fun directoryCallFailure(failure: Exception): DirectoryPickerFailure {
        val target = environmentId.takeIf(String::isNotBlank)?.let { " on $it" }.orEmpty()
        return DirectoryPickerFailure.FileSystem("Directory service request failed$target: ${failure.directoryDiagnostic()}")
    }

    private companion object {
        const val InitialRequestId: Long = 1
    }
}

private val unsupportedPathSpelling =
    DirectoryPickerFailure.FileSystem("Backend path spelling cannot be represented by this frontend.")
private fun String.isRepresentablePath(): Boolean = isNotEmpty() && '\u0000' !in this

private fun DirectoryPickerLoadState.failed(
    reason: DirectoryQueryFailure,
    parentDirectory: String?,
): DirectoryPickerLoadState.Failed =
    if (parentDirectory?.isRepresentablePath() == false) failed(unsupportedPathSpelling)
    else failed(
        when (reason) {
            DirectoryQueryFailure.HomeDirectoryUnavailable -> DirectoryPickerFailure.HomeDirectoryUnavailable
            DirectoryQueryFailure.NotDirectory -> DirectoryPickerFailure.NotDirectory(requestedDirectory)
            DirectoryQueryFailure.InvalidPath -> DirectoryPickerFailure.FileSystem("Invalid directory path.")
            DirectoryQueryFailure.InvalidLaunchBase -> DirectoryPickerFailure.FileSystem("Invalid launch directory.")
            DirectoryQueryFailure.FileSystem -> DirectoryPickerFailure.FileSystem("Daemon filesystem query failed.")
            DirectoryQueryFailure.LimitExceeded -> DirectoryPickerFailure.FileSystem("Directory query limit exceeded.")
            DirectoryQueryFailure.EnvironmentRequired -> DirectoryPickerFailure.FileSystem("Select an online kodex daemon first.")
            DirectoryQueryFailure.UnknownEnvironment -> DirectoryPickerFailure.FileSystem("The selected daemon is not registered.")
            DirectoryQueryFailure.EnvironmentOffline -> DirectoryPickerFailure.FileSystem("The selected daemon is offline.")
            DirectoryQueryFailure.EnvironmentRevoked -> DirectoryPickerFailure.FileSystem("The selected daemon has been revoked.")
        },
        parentDirectory,
    )

private fun DirectoryPickerLoadState.failed(
    failure: DirectoryPickerFailure,
    parentDirectory: String? = null,
): DirectoryPickerLoadState.Failed =
    DirectoryPickerLoadState.Failed(requestId, requestedDirectory, failure, parentDirectory)

public actual fun createDirectoryPickerViewModel(
    initialDirectory: String,
    dependencies: DirectoryPickerDependencies,
    ownerScope: CoroutineScope,
    environmentId: String,
    environmentLabel: String?,
    recentDirectories: RecentDirectoriesRegistry?,
): DirectoryPickerViewModel =
    DirectoryPickerViewModelImpl(
        initialDirectory,
        dependencies,
        ownerScope,
        environmentId,
        environmentLabel,
        recentDirectories,
    )
