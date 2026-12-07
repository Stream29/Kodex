package io.github.stream29.kodex.app.workingdirectory

import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerViewModel
import io.github.stream29.kodex.app.pathpicker.contract.currentDirectory
import io.github.stream29.kodex.app.workingdirectory.contract.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

public actual fun createTargetDirectoryViewModel(
    initialTarget: WorkspaceTarget,
    initialDirectory: String,
    targets: StateFlow<List<WorkspaceTargetOption>>,
    createPicker: (path: String, environmentId: String) -> DirectoryPickerViewModel,
    onSelect: suspend (target: WorkspaceTarget, directory: String) -> Unit,
): TargetDirectoryViewModel =
    TargetDirectory(initialTarget, initialDirectory, targets, createPicker, onSelect)

private class TargetDirectory(
    initialTarget: WorkspaceTarget,
    initialDirectory: String,
    override val targets: StateFlow<List<WorkspaceTargetOption>>,
    private val createPicker: (String, String) -> DirectoryPickerViewModel,
    private val onSelect: suspend (WorkspaceTarget, String) -> Unit,
) : TargetDirectoryViewModel {
    private val model = MutableStateFlow(
        TargetDirectoryDraft(initialTarget, createPicker(initialDirectory, initialTarget.environmentId)),
    )
    override val draft = model.asStateFlow()
    override val picker get() = model.value.picker
    override var isActive = true
        private set

    private fun online(target: WorkspaceTarget) =
        targets.value.any { it.target == target && it.online } ||
            (targets.value.isEmpty() && target == WorkspaceTarget.BuiltIn(""))

    override fun chooseTarget(target: WorkspaceTarget) {
        val current = model.value
        if (!isActive || current.submitting || current.selectedTarget == target || !online(target)) return
        val sameEnvironment = current.selectedTarget.environmentId == target.environmentId
        val browser = current.picker.state.value
        // A replaced browser cannot deliver a validation started for the old target.
        val next = createPicker(if (sameEnvironment) browser.currentDirectory else "~", target.environmentId)
        if (sameEnvironment) next.updateFilter(browser.filterQuery)
        model.value = TargetDirectoryDraft(target, next)
        current.picker.close()
    }

    override suspend fun select(directory: String) {
        check(isActive) { "Working-directory popup is closed." }
        select(model.value, directory)
    }

    override suspend fun select(expected: TargetDirectoryDraft, directory: String): Boolean {
        if (!isActive || expected !== model.value || expected.submitting) return false
        if (!online(expected.selectedTarget)) {
            model.value = expected.copy(error = "The selected workspace is not online.")
            return false
        }
        model.value = expected.copy(submitting = true, error = null)
        try {
            onSelect(expected.selectedTarget, directory)
            if (!isActive) return false
            close()
            return true
        } catch (cancelled: CancellationException) {
            if (isActive) model.value = expected
            throw cancelled
        } catch (failure: Exception) {
            if (isActive) model.value = expected.copy(error = failure.message ?: "Could not change the working directory.")
            return false
        }
    }

    override fun close() {
        if (!isActive) return
        isActive = false
        picker.close()
    }
}
