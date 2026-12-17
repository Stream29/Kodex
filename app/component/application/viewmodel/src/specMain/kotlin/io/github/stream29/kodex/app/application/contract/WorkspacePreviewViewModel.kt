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

/** A loaded file's identity and conditional-write address, independent of its display context. */
public data class FileIdentity(val environmentId: String, val canonicalPath: String)

public enum class DocumentPreviewMode { Render, Raw }

public data class WorkspaceEditSession(
    val draftText: String,
    val draftRevision: Long,
    val isDirty: Boolean,
    val saveState: WorkspaceSaveState = WorkspaceSaveState.Idle,
    val notice: String? = null,
    val isReconciling: Boolean = false,
)

public sealed interface WorkspaceSaveFailureKind {
    public data object NotSent : WorkspaceSaveFailureKind
    public data object NotApplied : WorkspaceSaveFailureKind
    public data object ConflictNotFound : WorkspaceSaveFailureKind
    public data class ConflictRevisionMismatch(val actualStat: WorkspaceFileStat?) : WorkspaceSaveFailureKind
}

public sealed interface WorkspaceSaveState {
    public data object Idle : WorkspaceSaveState
    public data class Saving(
        val baseSha256: String,
        val submittedText: String,
        val submittedSha256: String,
        val submittedRevision: Long,
    ) : WorkspaceSaveState

    public data class Failed(val kind: WorkspaceSaveFailureKind, val message: String) : WorkspaceSaveState {
        public val isConflict: Boolean
            get() = kind == WorkspaceSaveFailureKind.ConflictNotFound ||
                kind is WorkspaceSaveFailureKind.ConflictRevisionMismatch
    }

    public data class OutcomeUnknown(
        val baseSha256: String,
        val submittedText: String,
        val submittedSha256: String,
        val message: String,
    ) : WorkspaceSaveState
}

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
        val editSession: WorkspaceEditSession? = null,
        val canEdit: Boolean = false,
        val readOnlyReason: String? = null,
    ) : WorkspacePreviewState {
        public val identity: FileIdentity?
            get() = (loadState as? WorkspaceFileLoadState.Loaded)?.payload?.let {
                FileIdentity(target.environmentId, it.canonicalPath)
            }
    }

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
 * content cancels local preview waits, without undoing a device open already dispatched. A
 * conditional save blocks replacement while in flight. Only the current request may update the slot.
 *
 * Calls are confined to the application's interaction dispatcher. The renderer borrows the
 * ViewModel and may unmount without clearing the slot or cancelling its work.
 */
public interface WorkspacePreviewViewModel {
    public val state: StateFlow<WorkspacePreviewState>

    /**
     * Advances for accepted opens, including same-file activation and attempts that need draft
     * confirmation. Observe at the app surface to select Preview, not to toggle it.
     */
    public val activationRequests: StateFlow<Long>

    /** Observed at the application surface, even when the Preview pane is not mounted. */
    public val pendingReplacement: StateFlow<Boolean>

    public fun openFile(environmentId: String, environmentName: String?, rootDirectory: String, path: String)

    public fun openFile(target: WorkspaceFileTarget): Unit =
        openFile(target.environmentId, target.environmentName, target.rootDirectory, target.path)

    /** Reads a current workspace image without replacing the preview slot or its draft. */
    public suspend fun readInlineImage(target: WorkspaceFileTarget, ifVersion: String?): WorkspaceInlineImage?

    /** Replaces the slot with the supplied recorded turn, not the currently selected session. */
    public fun openReview(
        sourceAgentId: AgentId,
        sourceTitle: String,
        environmentName: String?,
        turnLabel: String,
        patches: List<WorkspaceReviewPatch>,
    )

    /** Opens the Review with the requested patch selected, including after draft confirmation. */
    public fun openReview(
        sourceAgentId: AgentId,
        sourceTitle: String,
        environmentName: String?,
        turnLabel: String,
        patches: List<WorkspaceReviewPatch>,
        selectedIndex: Int,
    ) {
        openReview(sourceAgentId, sourceTitle, environmentName, turnLabel, patches)
        selectReviewPatch(selectedIndex)
    }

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

    public fun beginEdit()
    public fun updateDraft(identity: FileIdentity, text: String)

    /** Captures the current editor value and queues its conditional write as one interaction. */
    public fun saveText(identity: FileIdentity, text: String)

    public fun exitEdit()
    public fun resolveReplacement(discard: Boolean)

    /** Rereads an unconfirmed save without resending it. */
    public fun reconcileSave()

    /** Replaces the draft from disk after the caller explicitly confirms the reload. */
    public fun reloadDiskVersion()
}
