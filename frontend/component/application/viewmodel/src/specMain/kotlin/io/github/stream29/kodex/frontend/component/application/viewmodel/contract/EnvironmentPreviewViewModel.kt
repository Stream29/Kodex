package io.github.stream29.kodex.frontend.component.application.viewmodel.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatch
import io.github.stream29.kodex.rpc.models.EnvironmentFileOpenLocalResult
import io.github.stream29.kodex.utils.applypatch.Hunk
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

private val defaultDocumentPreviewModeFlow: StateFlow<DocumentPreviewMode> =
    MutableStateFlow(DocumentPreviewMode.Render)

/** A loaded file's identity and conditional-write address, independent of its display context. */
public data class FileIdentity(public val environmentId: String, public val canonicalPath: String)

public enum class DocumentPreviewMode { Render, Raw }

public data class EnvironmentEditSession(
    val draftText: String,
    val draftRevision: Long,
    val isDirty: Boolean,
    val saveState: EnvironmentSaveState = EnvironmentSaveState.Idle,
    val notice: String? = null,
    val isReconciling: Boolean = false,
) {
    /**
     * Editing and replacement are blocked only while saving, checking disk or reloading.
     * An unknown save outcome or a conflict alone does not make the session busy.
     */
    public val isBusy: Boolean
        get() = saveState is EnvironmentSaveState.Saving || isReconciling
}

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

/**
 * Identity of a recorded turn, independent of the patch used to open it.
 *
 * @property sourceAgentId Agent whose recorded history supplied the turn.
 * @property generation History generation of that agent, including generation zero.
 * @property turnIndex Positive first commit index of the entire turn.
 */
public data class EnvironmentReviewTurn(
    val sourceAgentId: AgentId,
    val generation: Long,
    val turnIndex: Long,
)

/** One change per occurrence of a patch event affecting this file, in turn order. */
public data class EnvironmentReviewPatch(val path: String, val changes: List<EnvironmentReviewChange>)

/**
 * @property event The complete original patch event, not a file-specific copy.
 * @property hunks All hunks for this file in that occurrence, nonempty and in original order, including duplicates.
 */
public data class EnvironmentReviewChange(val event: StablePatch, val hunks: List<Hunk>)

public sealed interface EnvironmentPreviewState {
    public data object Empty : EnvironmentPreviewState

    public data class File(
        public val location: EnvironmentFileLocation,
        public val htmlBundleRoot: String? = null,
        public val documentMode: DocumentPreviewMode = DocumentPreviewMode.Render,
        public val loadState: EnvironmentFileLoadState = EnvironmentFileLoadState.Loading,
        public val htmlBundleState: EnvironmentHtmlBundleState = EnvironmentHtmlBundleState.Idle,
        public val expandedInApp: Boolean = false,
        public val openLocalState: EnvironmentOpenLocalState = EnvironmentOpenLocalState.Idle,
        public val editSession: EnvironmentEditSession? = null,
        public val canEdit: Boolean = false,
        public val readOnlyReason: String? = null,
    ) : EnvironmentPreviewState {
        public val identity: FileIdentity?
            get() = (loadState as? EnvironmentFileLoadState.Loaded)?.payload?.let {
                FileIdentity(location.environmentId, it.canonicalPath)
            }

        /**
         * @property switchableDocumentPayload The loaded payload when this snapshot can switch
         * between Render and Raw (a loaded Markdown or HTML document outside edit mode);
         * `null` when this snapshot cannot switch modes.
         */
        public val switchableDocumentPayload: EnvironmentFilePayload?
            get() = loadedPayload?.takeIf { editSession == null && it.kind.isDocument }
    }

    /** @property environmentName Display name of the source environment, or `null` when unavailable. */
    public data class Review(
        val turn: EnvironmentReviewTurn,
        val sourceTitle: String,
        val environmentName: String?,
        val turnLabel: String,
        val patches: List<EnvironmentReviewPatch>,
        val selectedIndex: Int,
    ) : EnvironmentPreviewState
}

/** Matches the requested or loaded canonical path in this environment, not a write identity check. */
@Suppress("NOTHING_TO_INLINE")
public inline fun EnvironmentPreviewState.File.matchesAddress(environmentId: String, path: String): Boolean =
    location.environmentId == environmentId && (location.path == path || identity?.canonicalPath == path)

/** @property loadedPayload The loaded payload, or `null` only when loading has not succeeded. */
internal inline val EnvironmentPreviewState.File.loadedPayload: EnvironmentFilePayload?
    get() = (loadState as? EnvironmentFileLoadState.Loaded)?.payload

/** Whether this kind is a Markdown or HTML document. */
internal inline val EnvironmentFileKind.isDocument: Boolean
    get() = this == EnvironmentFileKind.Html || this == EnvironmentFileKind.Markdown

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
     * Advances for accepted opens (including same-file activation) and whenever a replacement
     * needs confirmation, including exit with an unknown save outcome. Resolving the request
     * does not change the count. Observe at the app surface to select Preview, not to toggle it.
     */
    public val activationRequests: StateFlow<Long>

    /**
     * A dirty draft or an unknown save outcome requires confirmation before replacing the file
     * or leaving edit mode, even if the draft matches the original text. While pending, edits,
     * saves, disk checks and further opens or exits are ignored. Observe at the application
     * surface even when the Preview pane is not mounted.
     */
    public val pendingReplacement: StateFlow<Boolean>

    /**
     * Reopening the same file activates it without rereading unless loaded HTML needs a different
     * root. Replacement may wait for [pendingReplacement] confirmation.
     *
     * @param htmlBundleRoot Resource root, or `null` for no root. During a read, HTML uses the
     * latest accepted root; other kinds keep the root that started the read. After a read failure,
     * reopening keeps the error and records the latest root for an explicit [retryFile].
     */
    public fun openFile(location: EnvironmentFileLocation, htmlBundleRoot: String? = null)

    /**
     * Opens the supplied recorded [turn], not the current session. Captures the files and
     * selection together for a single replacement after any [pendingReplacement] confirmation.
     * Ignores empty lists and requests while busy.
     *
     * @param environmentName Display name of the source environment, or `null` when unavailable.
     * @param selectedIndex Initial file selection; an invalid index selects the first file.
     */
    public fun openReview(
        turn: EnvironmentReviewTurn,
        sourceTitle: String,
        environmentName: String?,
        turnLabel: String,
        patches: List<EnvironmentReviewPatch>,
        selectedIndex: Int = 0,
    )

    /** Ignores an out-of-range index or a slot that no longer holds a Review. */
    public fun selectReviewPatch(index: Int)

    /**
     * Device-level default preview mode applied to Markdown/HTML documents (defaults to
     * [DocumentPreviewMode.Render]).
     */
    public val defaultDocumentMode: StateFlow<DocumentPreviewMode>
        get() = defaultDocumentPreviewModeFlow

    /**
     * Replays the latest explicit selection to the host and emits on reselection, including
     * after local data was cleared. Restoring a preference never requests a write.
     */
    public val localDocumentModePersistence: Flow<DocumentPreviewMode>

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

    /** Record an explicit device preference even when no document can be switched right now. */
    public fun setDefaultDocumentMode(mode: DocumentPreviewMode)

    /** Changes only the layout of a rendered, bundled HTML document. */
    public fun toggleExpanded()

    /**
     * Asks the environment to open the on-disk file at [location] without waiting for a preview
     * or changing the draft. Ignores stale addresses and duplicate clicks while opening.
     */
    public fun openFileLocally(location: EnvironmentFileLocation)

    /** Rereads the slot's current location with its current root without reactivating the pane or replaying device open. */
    public fun retryFile()

    public fun beginEdit()
    public fun updateDraft(identity: FileIdentity, text: String)

    /** Captures the current editor value and queues its conditional write as one interaction. */
    public fun saveText(identity: FileIdentity, text: String)

    /**
     * Requests confirmation for a dirty draft or an unknown save outcome. Normally returns to
     * reading the same file. Discarding an unchecked save on exit changes [state] from
     * [EnvironmentPreviewState.File] to [EnvironmentPreviewState.Empty] without rereading.
     */
    public fun exitEdit()

    /**
     * With [discard] false, cancels only the pending request, preserving the draft and save
     * evidence for [reconcileSave]. With it true, drops both and applies the original exit,
     * file or Review request once. Neither choice cancels, undoes or retries a write.
     * Ignored when no request is pending.
     */
    public fun resolveReplacement(discard: Boolean)

    /** Rereads an unconfirmed save without resending it. */
    public fun reconcileSave()

    /** Replaces the draft from disk after the caller explicitly confirms the reload. */
    public fun reloadDiskVersion()
}
