package io.github.stream29.kodex.app.webrenderersmoke

import io.github.stream29.kodex.app.application.contract.FileIdentity
import io.github.stream29.kodex.app.application.contract.WorkspacePreviewViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

internal abstract class WorkspacePreviewFixture : WorkspacePreviewViewModel {
    override val pendingReplacement: StateFlow<Boolean> get() = noPendingReplacement
    override fun beginEdit(): Unit = error("Unexpected Edit")
    override fun updateDraft(identity: FileIdentity, text: String): Unit = error("Unexpected draft update")
    override fun saveText(identity: FileIdentity, text: String): Unit = error("Unexpected save")
    override fun exitEdit(): Unit = error("Unexpected exit from Edit")
    override fun resolveReplacement(discard: Boolean): Unit = error("Unexpected replacement decision")
    override fun reconcileSave(): Unit = error("Unexpected reconciliation")
    override fun reloadDiskVersion(): Unit = error("Unexpected reload from disk")
}

private val noPendingReplacement: StateFlow<Boolean> = MutableStateFlow(false)
