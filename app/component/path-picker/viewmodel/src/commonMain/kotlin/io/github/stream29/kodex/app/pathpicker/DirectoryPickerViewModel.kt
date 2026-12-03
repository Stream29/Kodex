package io.github.stream29.kodex.app.pathpicker

import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerEffect
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerBrowser
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerDependencies
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerLoadState
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerLoadResult
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerState
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerValidationResult
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerViewModel
import io.github.stream29.kodex.app.pathpicker.contract.parentDirectory
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import kotlinx.coroutines.CoroutineScope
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
    override val environmentId: String = "local",
    override val environmentLabel: String? = null,
) : DirectoryPickerViewModel {
    private val browser: DirectoryPickerBrowser = dependencies.browser
    private val scope = parentScope.supervisorChildScope()
    private val mutableState = MutableStateFlow(
        DirectoryPickerState(
            loadState = DirectoryPickerLoadState.Loading(
                requestId = InitialRequestId,
                requestedDirectory = initialDirectory,
            ),
        ),
    )
    private val effectChannel = Channel<DirectoryPickerEffect>(Channel.BUFFERED)
    private val confirmingRequestStamp = MutableStateFlow<DirectoryPickerRequestStamp?>(null)

    override val state: StateFlow<DirectoryPickerState> = mutableState.asStateFlow()
    override val effects: Flow<DirectoryPickerEffect> = effectChannel.receiveAsFlow()

    init {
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
                    is DirectoryPickerValidationResult.Success -> {
                        if (scope.isActive && stampFor(mutableState.value.loadState.requestId) == stamp) {
                            effectChannel.trySend(
                                DirectoryPickerEffect.DirectorySelected(validated.directory),
                            )
                        }
                    }

                    is DirectoryPickerValidationResult.Failure -> mutableState.update { latest ->
                        if (!scope.isActive || stampFor(latest.loadState.requestId) != stamp) latest
                        else latest.copy(
                            loadState = DirectoryPickerLoadState.Failed(
                                requestId = current.requestId,
                                requestedDirectory = current.requestedDirectory,
                                failure = validated.failure,
                                parentDirectory = validated.parentDirectory,
                            ),
                        )
                    }
                }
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
            val completed = when (val result = browser.load(request.requestedDirectory)) {
                is DirectoryPickerLoadResult.Success ->
                    DirectoryPickerLoadState.Ready(
                        requestId = request.requestId,
                        requestedDirectory = request.requestedDirectory,
                        directory = result.listing.directory,
                        children = result.listing.children,
                        parentDirectory = result.listing.parentDirectory,
                        childNames = result.listing.childNames,
                    )

                is DirectoryPickerLoadResult.Failure ->
                    DirectoryPickerLoadState.Failed(
                        requestId = request.requestId,
                        requestedDirectory = request.requestedDirectory,
                        failure = result.failure,
                        parentDirectory = result.parentDirectory,
                    )
            }
            mutableState.update { current ->
                if (scope.isActive && stampFor(current.loadState.requestId) == stamp) {
                    current.copy(loadState = completed)
                } else {
                    current
                }
            }
        }
    }

    private companion object {
        const val InitialRequestId: Long = 1
    }
}

public actual fun createDirectoryPickerViewModel(
    initialDirectory: String,
    dependencies: DirectoryPickerDependencies,
    ownerScope: CoroutineScope,
    environmentId: String,
    environmentLabel: String?,
): DirectoryPickerViewModel =
    DirectoryPickerViewModelImpl(initialDirectory, dependencies, ownerScope, environmentId, environmentLabel)
