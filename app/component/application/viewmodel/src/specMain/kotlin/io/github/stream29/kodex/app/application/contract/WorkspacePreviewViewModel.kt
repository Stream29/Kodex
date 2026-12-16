package io.github.stream29.kodex.app.application.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatch
import kotlinx.coroutines.flow.StateFlow

public data class WorkspaceFileTarget(
    val environmentId: String,
    val environmentName: String?,
    /** Local base for resolving HTML preview assets; not sent with file requests. */
    val rootDirectory: String,
    val path: String,
)

public enum class DocumentPreviewMode { Render, Raw }

public sealed interface WorkspaceFileLoadState {
    public data object Loading : WorkspaceFileLoadState
    public data class Loaded(val payload: WorkspaceFilePayload) : WorkspaceFileLoadState
    public data class Failed(val message: String) : WorkspaceFileLoadState
}

public sealed interface WorkspaceHtmlBundleState {
    public data object Idle : WorkspaceHtmlBundleState
    public data object Loading : WorkspaceHtmlBundleState
    public data class Loaded(val bundle: HtmlPreviewBundle) : WorkspaceHtmlBundleState
    public data class Failed(val message: String) : WorkspaceHtmlBundleState
}

public sealed interface WorkspaceOpenLocalState {
    public data object Idle : WorkspaceOpenLocalState
    public data object Opening : WorkspaceOpenLocalState
    public data class Finished(val result: WorkspaceOpenLocalResult) : WorkspaceOpenLocalState
    public data class Failed(val message: String) : WorkspaceOpenLocalState
}

/** All recorded patch events that affect this file, in turn order. */
public data class WorkspaceReviewPatch(val path: String, val patches: List<StablePatch>)

public sealed interface WorkspacePreviewState {
    public data object Empty : WorkspacePreviewState

    public data class File(
        val target: WorkspaceFileTarget,
        val documentMode: DocumentPreviewMode = DocumentPreviewMode.Render,
        val loadState: WorkspaceFileLoadState = WorkspaceFileLoadState.Loading,
        val htmlBundleState: WorkspaceHtmlBundleState = WorkspaceHtmlBundleState.Idle,
        val expandedInApp: Boolean = false,
        val openLocalState: WorkspaceOpenLocalState = WorkspaceOpenLocalState.Idle,
    ) : WorkspacePreviewState

    public data class Review(
        val sourceAgentId: AgentId,
        val sourceTitle: String,
        val environmentName: String?,
        val turnLabel: String,
        val patches: List<WorkspaceReviewPatch>,
        val selectedIndex: Int,
    ) : WorkspacePreviewState
}

/**
 * One temporary application slot, separate from the Files tree and session selection. Changing
 * content cancels local waits for the prior content, without undoing a device open already
 * dispatched. Only results from the current request may update the slot.
 *
 * Calls are confined to the application's interaction dispatcher. The renderer borrows the
 * ViewModel and may unmount without clearing the slot or cancelling its work.
 */
public interface WorkspacePreviewViewModel {
    public val state: StateFlow<WorkspacePreviewState>

    /**
     * Zero until the first open, then advances for each file or Review open. Observe at the app
     * surface to select Preview and prefer its side on narrow layouts, not to toggle it.
     */
    public val activationRequests: StateFlow<Long>

    public fun openFile(environmentId: String, environmentName: String?, rootDirectory: String, path: String)

    public fun openFile(target: WorkspaceFileTarget): Unit =
        openFile(target.environmentId, target.environmentName, target.rootDirectory, target.path)

    /** Replaces the slot with the supplied recorded turn, not the currently selected session. */
    public fun openReview(
        sourceAgentId: AgentId,
        sourceTitle: String,
        environmentName: String?,
        turnLabel: String,
        patches: List<WorkspaceReviewPatch>,
    )

    /** Ignores an out-of-range index or a slot that no longer holds a Review. */
    public fun selectReviewPatch(index: Int)

    /** Applies only to a loaded Markdown/HTML document; persists by device and canonical path. */
    public fun setMode(mode: DocumentPreviewMode)

    /** Changes only the layout of a rendered, bundled HTML document. */
    public fun toggleExpanded()

    /** Sends exactly the displayed HTML target. Duplicate clicks while awaiting a result are ignored. */
    public fun openHtmlLocally()

    /** Explicitly rereads the current file without reactivating the pane or replaying device open. */
    public fun retryFile()

    /** Saves only the preview that was opened for editing. A rejection leaves the original intact. */
    public suspend fun saveText(original: WorkspaceFilePayload, text: String)
}
