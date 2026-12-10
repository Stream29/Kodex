package io.github.stream29.kodex.app.workingdirectory

import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerViewModel
import io.github.stream29.kodex.app.workingdirectory.contract.WorkspaceDirectoryDraft
import io.github.stream29.kodex.app.workingdirectory.contract.WorkspaceDirectoryViewModel
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

public actual fun createWorkspaceDirectoryViewModel(
    initialEnvironmentId: String,
    initialDirectory: String,
    environments: StateFlow<List<EnvironmentDescriptor>>,
    canChangeEnvironment: Boolean,
    createPicker: (path: String, environmentId: String) -> DirectoryPickerViewModel,
    onSelect: suspend (environmentId: String, directory: String) -> Unit,
): WorkspaceDirectoryViewModel = DefaultWorkspaceDirectoryViewModel(
    initialEnvironmentId, initialDirectory, environments, canChangeEnvironment, createPicker, onSelect,
)

private class DefaultWorkspaceDirectoryViewModel(
    initialEnvironmentId: String,
    initialDirectory: String,
    override val environments: StateFlow<List<EnvironmentDescriptor>>,
    override val canChangeEnvironment: Boolean,
    private val createPicker: (String, String) -> DirectoryPickerViewModel,
    private val onSelect: suspend (String, String) -> Unit,
) : WorkspaceDirectoryViewModel {
    private val mutableDraft = MutableStateFlow(
        WorkspaceDirectoryDraft(initialEnvironmentId, createPicker(initialDirectory, initialEnvironmentId)),
    )
    override val draft: StateFlow<WorkspaceDirectoryDraft> = mutableDraft.asStateFlow()
    override val picker: DirectoryPickerViewModel get() = draft.value.picker
    override var isActive: Boolean = true
        private set

    private fun isOnline(id: String): Boolean =
        environments.value.any { it.environmentId.value == id && it.status == EnvironmentStatus.Online }

    override fun chooseEnvironment(environmentId: String) {
        val previous = draft.value
        if (!isActive || !canChangeEnvironment || previous.submitting ||
            previous.environmentId == environmentId || !isOnline(environmentId)
        ) return
        // Resolve the new daemon's home on that daemon. Never pass it the old host's path.
        val next = try {
            createPicker("~", environmentId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            mutableDraft.value = previous.copy(error = failure.message ?: "Could not browse this environment.")
            return
        }
        mutableDraft.value = WorkspaceDirectoryDraft(environmentId, next)
        previous.picker.close()
    }

    override suspend fun select(directory: String) {
        check(isActive) { "Working-directory popup is closed." }
        select(picker, directory)
    }

    override suspend fun select(expectedPicker: DirectoryPickerViewModel, directory: String): Boolean {
        val previous = draft.value
        if (!isActive || previous.submitting || previous.picker !== expectedPicker) return false
        // Some non-cloud callers have no environment inventory. A switch always needs one.
        if (canChangeEnvironment && (previous.environmentId.isNotEmpty() || environments.value.isNotEmpty()) &&
            !isOnline(previous.environmentId)
        ) {
            mutableDraft.value = previous.copy(error = "The selected environment is not online.")
            return false
        }
        mutableDraft.value = previous.copy(submitting = true, error = null)
        try {
            onSelect(previous.environmentId, directory)
            if (!isActive) return false
            close()
            return true
        } catch (cancelled: CancellationException) {
            if (isActive) mutableDraft.value = previous.copy(error = null)
            throw cancelled
        } catch (failure: Exception) {
            if (isActive) {
                val safeMessage = failure.message?.trim()?.takeIf(String::isNotEmpty)
                    ?: "Could not change the working directory."
                mutableDraft.value = previous.copy(error = safeMessage)
            }
            return false
        }
    }

    override fun close() {
        if (!isActive) return
        isActive = false
        picker.close()
    }
}
