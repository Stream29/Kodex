package io.github.stream29.kodex.app.application.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatch
import io.github.stream29.kodex.rpc.models.EnvironmentFileOpenLocalResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

private val defaultDocumentPreviewModeFlow: StateFlow<DocumentPreviewMode> =
    MutableStateFlow(DocumentPreviewMode.Render)
private val defaultDocumentPreviewModePersistenceFlow: StateFlow<DocumentPreviewMode?> =
    MutableStateFlow(null)

public data class EnvironmentFileTarget(
    val environmentId: String,
    val environmentName: String?,
    /** Local base for resolving HTML preview assets; not sent with file requests. */
    val rootDirectory: String,
    val path: String,
)

/** A loaded file's identity and conditional-write address, independent of its display context. */
public data class FileIdentity(val environmentId: String, val canonicalPath: String)

public enum class DocumentPreviewMode { Render, Raw }

public data class EnvironmentEditSession(
    val draftText: String,
    val draftRevision: Long,
    val isDirty: Boolean,
    val saveState: EnvironmentSaveState = EnvironmentSaveState.Idle,
    val notice: String? = null,
    val isReconciling: Boolean = false,
)

public sealed interface EnvironmentSaveFailureKind {
    public data object NotSent : EnvironmentSaveFailureKind
    public data object NotApplied : EnvironmentSaveFailureKind
    public data object ConflictNotFound : EnvironmentSaveFailureKind
    public data class ConflictRevisionMismatch(val actualStat: EnvironmentFileStat?) : EnvironmentSaveFailureKind
}

public sealed interface EnvironmentSaveState {
    public data object Idle : EnvironmentSaveState
    public data class Saving(
        val baseSha256: String,
        val submittedText: String,
        val submittedSha256: String,
        val submittedRevision: Long,
    ) : EnvironmentSaveState

    public data class Failed(val kind: EnvironmentSaveFailureKind, val message: String) : EnvironmentSaveState {
        public val isConflict: Boolean
            get() = kind == EnvironmentSaveFailureKind.ConflictNotFound ||
                kind is EnvironmentSaveFailureKind.ConflictRevisionMismatch
    }

    public data class OutcomeUnknown(
        val baseSha256: String,
        val submittedText: String,
        val submittedSha256: String,
        val message: String,
    ) : EnvironmentSaveState
}

public sealed interface EnvironmentFileLoadState {
    public data object Loading : EnvironmentFileLoadState
    public data class Loaded(val payload: EnvironmentFilePayload) : EnvironmentFileLoadState
    public data class Failed(val message: String) : EnvironmentFileLoadState
}

public sealed interface EnvironmentHtmlBundleState {
    public data object Idle : EnvironmentHtmlBundleState
    public data object Loading : EnvironmentHtmlBundleState
    public data class Loaded(val bundle: HtmlPreviewBundle) : EnvironmentHtmlBundleState
    public data class Failed(val message: String) : EnvironmentHtmlBundleState
}

public sealed interface EnvironmentOpenLocalState {
    public data object Idle : EnvironmentOpenLocalState
    public data object Opening : EnvironmentOpenLocalState
    public data class Finished(val result: EnvironmentFileOpenLocalResult) : EnvironmentOpenLocalState
    public data class Failed(val message: String) : EnvironmentOpenLocalState
}

/** All recorded patch events that affect this file, in turn order. */
public data class EnvironmentReviewPatch(val path: String, val patches: List<StablePatch>)

public sealed interface EnvironmentPreviewState {
    public data object Empty : EnvironmentPreviewState

    public data class File(
        val target: EnvironmentFileTarget,
        val documentMode: DocumentPreviewMode = DocumentPreviewMode.Render,
        val loadState: EnvironmentFileLoadState = EnvironmentFileLoadState.Loading,
        val htmlBundleState: EnvironmentHtmlBundleState = EnvironmentHtmlBundleState.Idle,
        val expandedInApp: Boolean = false,
        val openLocalState: EnvironmentOpenLocalState = EnvironmentOpenLocalState.Idle,
        val editSession: EnvironmentEditSession? = null,
        val canEdit: Boolean = false,
        val readOnlyReason: String? = null,
    ) : EnvironmentPreviewState {
        public val identity: FileIdentity?
            get() = (loadState as? EnvironmentFileLoadState.Loaded)?.payload?.let {
                FileIdentity(target.environmentId, it.canonicalPath)
            }
    }

    public data class Review(
        val sourceAgentId: AgentId,
        val sourceTitle: String,
        val environmentName: String?,
        val turnLabel: String,
        val patches: List<EnvironmentReviewPatch>,
        val selectedIndex: Int,
    ) : EnvironmentPreviewState
}

/**
 * One temporary application slot, separate from the Files tree and session selection. Changing
 * content cancels local preview waits, without undoing a device open already dispatched. A
 * conditional save blocks replacement while in flight. Only the current request may update the slot.
 *
 * Calls are confined to the application's interaction dispatcher. The renderer borrows the
 * ViewModel and may unmount without clearing the slot or cancelling its work.
 */
public interface EnvironmentPreviewViewModel {
    public val state: StateFlow<EnvironmentPreviewState>

    /**
     * Advances for accepted opens, including same-file activation and attempts that need draft
     * confirmation. Observe at the app surface to select Preview, not to toggle it.
     */
    public val activationRequests: StateFlow<Long>

    /** Observed at the application surface, even when the Preview pane is not mounted. */
    public val pendingReplacement: StateFlow<Boolean>

    public fun openFile(environmentId: String, environmentName: String?, rootDirectory: String, path: String)

    public fun openFile(target: EnvironmentFileTarget): Unit =
        openFile(target.environmentId, target.environmentName, target.rootDirectory, target.path)

    /** Reads a current environment image without replacing the preview slot or its draft. */
    public suspend fun readInlineImage(target: EnvironmentFileTarget, ifVersion: String?): EnvironmentInlineImage?

    /** Replaces the slot with the supplied recorded turn, not the currently selected session. */
    public fun openReview(
        sourceAgentId: AgentId,
        sourceTitle: String,
        environmentName: String?,
        turnLabel: String,
        patches: List<EnvironmentReviewPatch>,
    )

    /** Opens the Review with the requested patch selected, including after draft confirmation. */
    public fun openReview(
        sourceAgentId: AgentId,
        sourceTitle: String,
        environmentName: String?,
        turnLabel: String,
        patches: List<EnvironmentReviewPatch>,
        selectedIndex: Int,
    ) {
        openReview(sourceAgentId, sourceTitle, environmentName, turnLabel, patches)
        selectReviewPatch(selectedIndex)
    }

    /** Ignores an out-of-range index or a slot that no longer holds a Review. */
    public fun selectReviewPatch(index: Int)

    /**
     * Device-level default preview mode applied to Markdown/HTML documents (defaults to
     * [DocumentPreviewMode.Render]).
     */
    public val defaultDocumentMode: StateFlow<DocumentPreviewMode>
        get() = defaultDocumentPreviewModeFlow

    /**
     * Emits the latest user-committed [DocumentPreviewMode] for host-local persistence, or `null`
     * until the user explicitly changes the mode. Never emits for [restoreDefaultDocumentMode].
     */
    public val localDocumentModePersistence: StateFlow<DocumentPreviewMode?>
        get() = defaultDocumentPreviewModePersistenceFlow

    /**
     * Applies a host-local restored default [DocumentPreviewMode].
     * When [onlyIfUntouched] is `true`, ignores late restoration after the user has explicitly
     * called [setMode]. When a Markdown/HTML document is currently loaded outside edit mode,
     * updates its displayed mode to match.
     */
    public fun restoreDefaultDocumentMode(
        mode: DocumentPreviewMode,
        onlyIfUntouched: Boolean = false,
    ): Unit = Unit

    /**
     * Updates the device-level default document preview mode ([DocumentPreviewMode.Render] or
     * [DocumentPreviewMode.Raw]) and applies it to the currently loaded Markdown/HTML document.
     */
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
