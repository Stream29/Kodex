package io.github.stream29.kodex.app.application.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.backend.http.WorkspaceTextMaxBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.minutes

internal class WorkspacePreviewViewModelImpl(
    private val scope: CoroutineScope,
    private val port: WorkspaceFilesPort,
) : WorkspacePreviewViewModel {
    private val mutableState = MutableStateFlow<WorkspacePreviewState>(WorkspacePreviewState.Empty)
    override val state = mutableState.asStateFlow()
    private val mutableActivationRequests = MutableStateFlow(0L)
    override val activationRequests = mutableActivationRequests.asStateFlow()
    private val mutablePendingReplacement = MutableStateFlow(false)
    override val pendingReplacement = mutablePendingReplacement.asStateFlow()
    private var replacement: Replacement? = null
    private var textSnapshot: LoadedTextSnapshot? = null
    private var draftRevision = 0L
    private val modes = mutableMapOf<FileIdentity, DocumentPreviewMode>()
    private var generation = 0L
    private var loadJob: Job? = null
    private var bundleJob: Job? = null
    private var localOpenJob: Job? = null

    private sealed interface Replacement {
        data class OpenFile(val target: WorkspaceFileTarget) : Replacement
        data class OpenReview(val review: WorkspacePreviewState.Review) : Replacement
        data object ExitEdit : Replacement
    }

    override fun openFile(environmentId: String, environmentName: String?, rootDirectory: String, path: String) {
        if (!scope.isActive || replacement != null) return
        val current = currentFile()
        if (current != null && current.target.environmentId == environmentId &&
            (current.target.path == path || current.identity?.canonicalPath == path)
        ) {
            mutableActivationRequests.value++
            return
        }
        if (editIsBusy()) return
        requestReplacement(Replacement.OpenFile(WorkspaceFileTarget(environmentId, environmentName, rootDirectory, path)))
    }

    override fun retryFile() {
        if (!acceptsInteraction()) return
        val file = currentFile() ?: return
        if (file.editSession == null) readFile(file.target)
    }

    override suspend fun readInlineImage(target: WorkspaceFileTarget): WorkspaceFilePayload {
        val root = WorkspacePath.parse(target.rootDirectory)
        fun isWithinRoot(path: String): Boolean {
            val file = WorkspacePath.parse(path) ?: return false
            return root != null && file in root && file.segments.size > root.segments.size
        }
        require(isWithinRoot(target.path)) { "The image is outside the workspace directory." }
        val payload = port.readInlineImage(target.environmentId, target.path, ::isWithinRoot)
        require(payload.kind == WorkspaceFileKind.Image && payload.binaryContent != null) {
            payload.reason ?: "This file is not a supported image."
        }
        return payload
    }

    override fun beginEdit() {
        if (!acceptsInteraction()) return
        val file = currentFile() ?: return
        val base = textSnapshot?.takeIf { it.identity == file.identity } ?: return
        if (file.editSession != null) return
        publishSession(file, WorkspaceEditSession(base.baseText, ++draftRevision, isDirty = false))
    }

    override fun updateDraft(identity: FileIdentity, text: String) {
        if (!acceptsInteraction()) return
        val file = currentFile()?.takeIf { it.identity == identity } ?: return
        val session = file.editSession ?: return
        val base = textSnapshot ?: return
        publishSession(file, updateDraft(session, base, text))
    }

    override fun saveText(identity: FileIdentity, text: String) {
        if (!acceptsInteraction()) return
        val file = currentFile()?.takeIf { it.identity == identity } ?: return
        val session = file.editSession ?: return
        val base = textSnapshot ?: return
        if (session.saveState is WorkspaceSaveState.OutcomeUnknown || session.saveState.isConflict()) return
        val draft = updateDraft(session, base, text)
        if (!draft.isDirty) {
            publishSession(file, draft.copy(saveState = WorkspaceSaveState.Idle))
            return
        }
        fun reject(message: String) = publishSession(
            file, draft.copy(saveState = WorkspaceSaveState.Failed(WorkspaceSaveFailureKind.NotSent, message)),
        )
        if ('\u0000' in text) return reject("Text containing NUL cannot be saved.")
        if ('\r' in text) return reject("Editor text must use LF line endings.")
        if (text.length > WorkspaceTextMaxBytes) return reject(WorkspaceTextLimitMessage)
        val raw = base.format.rawText(text)
        val bytes = try {
            raw.encodeToByteArray(throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            return reject("Text contains an invalid Unicode surrogate and cannot be saved.")
        }
        if (bytes.size > WorkspaceTextMaxBytes) return reject(WorkspaceTextLimitMessage)

        val saving = WorkspaceSaveState.Saving(base.baseSha256, text, bytes.workspaceSha256(), draft.draftRevision)
        val request = generation
        publishSession(file, draft.copy(saveState = saving, notice = null))
        scope.launch {
            val result = withTimeoutOrNull(FileOperationDeadline) {
                try {
                    port.writeText(identity.environmentId, identity.canonicalPath, saving.baseSha256, bytes, saving.submittedSha256)
                } catch (failure: Exception) {
                    // Owner cancellation is not an observable save result. A timed-out or broken
                    // port call whose owner is still alive cannot establish that nothing was written.
                    ensureActive()
                    WorkspaceFileWriteResult.OutcomeUnknown(describeFrontendFailure(failure))
                }
            } ?: WorkspaceFileWriteResult.OutcomeUnknown("Save timed out before a receipt arrived.")
            if (!isActive) return@launch
            val current = currentFile(request)?.takeIf { it.identity == identity } ?: return@launch
            val editing = current.editSession?.takeIf { it.saveState == saving } ?: return@launch
            val bytesWritten = bytes.size.toLong()
            when (result) {
                is WorkspaceFileWriteResult.Written -> {
                    if (result.canonicalPath == identity.canonicalPath &&
                        result.contentSha256 == saving.submittedSha256 && result.bytesWritten == bytesWritten
                    ) {
                        acceptSave(current, editing, base, text, raw, result.contentSha256, result.bytesWritten)
                    } else {
                        publishUnknown(current, editing, saving, "The save receipt did not match the submitted file.")
                    }
                }
                is WorkspaceFileWriteResult.Conflict -> {
                    val actual = result.actualStat
                    if (result.reason == WorkspaceFileConflictReason.RevisionMismatch &&
                        actual?.exists == true && actual.kind == WorkspaceEntryKind.File &&
                        actual.sha256 == saving.submittedSha256
                    ) {
                        acceptSave(current, editing, base, text, raw, saving.submittedSha256, bytesWritten,
                            "Disk content already matches this submission.")
                    } else {
                        publishSession(current, editing.copy(saveState = conflict(result.reason, actual)))
                    }
                }
                is WorkspaceFileWriteResult.NotApplied -> publishSession(
                    current, editing.copy(saveState = WorkspaceSaveState.Failed(WorkspaceSaveFailureKind.NotApplied, result.message)),
                )
                is WorkspaceFileWriteResult.OutcomeUnknown -> publishUnknown(current, editing, saving, result.message)
            }
        }
    }

    override fun exitEdit() {
        if (!acceptsInteraction() || currentFile()?.editSession == null) return
        requestReplacement(Replacement.ExitEdit)
    }

    override fun resolveReplacement(discard: Boolean) {
        if (!scope.isActive || editIsBusy()) return
        val requested = replacement ?: return
        if (discard) applyReplacement(requested)
        replacement = null
        mutablePendingReplacement.value = false
    }

    override fun reconcileSave() {
        if (!acceptsInteraction()) return
        val file = currentFile() ?: return
        val session = file.editSession ?: return
        val unknown = session.saveState as? WorkspaceSaveState.OutcomeUnknown ?: return
        rereadDisk(file, session) { current, editing, result ->
            when (result) {
                is DiskRead.Failed -> publishSession(current, editing.copy(notice = result.message))
                is DiskRead.Changed -> publishSession(current, editing.copy(saveState = result.conflict))
                is DiskRead.Loaded -> {
                    val reread = result.admission
                    when {
                        reread is WorkspaceTextAdmission.ReadOnly -> {
                            if (!reread.verified) publishSession(current, editing.copy(notice = reread.reason))
                            else publishSession(current, editing.copy(saveState = conflict(
                                WorkspaceFileConflictReason.RevisionMismatch, result.payload.asFileStat(), reread.reason,
                            )))
                        }
                        result.payload.contentSha256 == unknown.submittedSha256 -> {
                            val base = checkNotNull(textSnapshot)
                            acceptSave(current, editing, base, unknown.submittedText, checkNotNull(result.payload.textContent),
                                unknown.submittedSha256, result.payload.sizeBytes,
                                "Confirmed on disk: the file matches this submission.")
                        }
                        result.payload.contentSha256 == unknown.baseSha256 -> publishSession(
                            current, editing.copy(saveState = WorkspaceSaveState.Idle,
                                notice = "Disk still shows the original version. The save has not been observed; you can try Save again."),
                        )
                        else -> publishSession(current, editing.copy(saveState = conflict(
                            WorkspaceFileConflictReason.RevisionMismatch, result.payload.asFileStat(),
                        )))
                    }
                }
            }
        }
    }

    override fun reloadDiskVersion() {
        if (!acceptsInteraction()) return
        val file = currentFile() ?: return
        val session = file.editSession?.takeIf { it.saveState.isConflict() } ?: return
        rereadDisk(file, session) { current, editing, result ->
            when (result) {
                is DiskRead.Failed -> publishSession(current, editing.copy(notice = result.message))
                is DiskRead.Changed -> publishSession(current, editing.copy(saveState = result.conflict))
                is DiskRead.Loaded -> {
                    val admission = result.admission
                    if (admission is WorkspaceTextAdmission.ReadOnly && !admission.verified) {
                        publishSession(current, editing.copy(notice = admission.reason))
                    } else {
                        val updated = installPayload(current, result.payload, admission)
                        val base = textSnapshot
                        if (base == null) mutableState.value = updated // The disk version is now read-only.
                        else publishSession(updated, WorkspaceEditSession(base.baseText, ++draftRevision, isDirty = false))
                        bundleIfNeeded(updated, result.payload, generation)
                    }
                }
            }
        }
    }

    override fun openReview(
        sourceAgentId: AgentId,
        sourceTitle: String,
        environmentName: String?,
        turnLabel: String,
        patches: List<WorkspaceReviewPatch>,
    ) = openReview(sourceAgentId, sourceTitle, environmentName, turnLabel, patches, selectedIndex = 0)

    override fun openReview(
        sourceAgentId: AgentId,
        sourceTitle: String,
        environmentName: String?,
        turnLabel: String,
        patches: List<WorkspaceReviewPatch>,
        selectedIndex: Int,
    ) {
        if (!acceptsInteraction() || patches.isEmpty()) return
        requestReplacement(Replacement.OpenReview(WorkspacePreviewState.Review(
            sourceAgentId, sourceTitle, environmentName, turnLabel,
            patches.map { it.copy(patches = it.patches.toList()) },
            selectedIndex = selectedIndex.takeIf { it in patches.indices } ?: 0,
        )))
    }

    override fun selectReviewPatch(index: Int) {
        if (!acceptsInteraction()) return
        val review = state.value as? WorkspacePreviewState.Review ?: return
        if (index in review.patches.indices) mutableState.value = review.copy(selectedIndex = index)
    }

    override fun setMode(mode: DocumentPreviewMode) {
        if (!acceptsInteraction()) return
        val file = currentFile() ?: return
        val payload = file.payload() ?: return
        if (file.editSession != null || !payload.kind.isDocument() || file.documentMode == mode) return
        val key = checkNotNull(file.identity)
        if (mode == DocumentPreviewMode.Render) modes.remove(key) else modes[key] = mode
        val changed = file.copy(
            documentMode = mode,
            expandedInApp = file.expandedInApp && mode == DocumentPreviewMode.Render,
        )
        mutableState.value = changed
        bundleIfNeeded(changed, payload, generation)
    }

    override fun toggleExpanded() {
        if (!acceptsInteraction()) return
        val file = currentFile() ?: return
        if (file.documentMode == DocumentPreviewMode.Render && file.htmlBundleState is WorkspaceHtmlBundleState.Loaded) {
            mutableState.value = file.copy(expandedInApp = !file.expandedInApp)
        }
    }

    override fun openHtmlLocally() {
        if (!acceptsInteraction()) return
        val file = currentFile() ?: return
        if (file.payload()?.kind != WorkspaceFileKind.Html || file.openLocalState == WorkspaceOpenLocalState.Opening) return
        val target = file.target
        val request = generation
        mutableState.value = file.copy(openLocalState = WorkspaceOpenLocalState.Opening)
        localOpenJob = scope.launch(start = CoroutineStart.LAZY) {
            val opened = try {
                WorkspaceOpenLocalState.Finished(port.openLocally(target.environmentId, target.path))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                WorkspaceOpenLocalState.Failed(describeFrontendFailure(failure))
            }
            if (isActive) currentFile(request)?.let { mutableState.value = it.copy(openLocalState = opened) }
        }
        localOpenJob?.start()
    }

    private fun acceptsInteraction(): Boolean = scope.isActive && replacement == null && !editIsBusy()

    private fun editIsBusy(): Boolean = currentFile()?.editSession?.let {
        it.saveState is WorkspaceSaveState.Saving || it.isReconciling
    } == true

    private fun requestReplacement(requested: Replacement) {
        if (currentFile()?.editSession?.isDirty == true) {
            replacement = requested
            mutablePendingReplacement.value = true
            mutableActivationRequests.value++
        } else {
            applyReplacement(requested)
            if (requested != Replacement.ExitEdit) mutableActivationRequests.value++
        }
    }

    private fun applyReplacement(requested: Replacement) {
        when (requested) {
            is Replacement.OpenFile -> readFile(requested.target)
            is Replacement.OpenReview -> {
                replaceContent()
                mutableState.value = requested.review
            }
            Replacement.ExitEdit -> currentFile()?.let { publishSession(it, null) }
        }
    }

    private fun updateDraft(session: WorkspaceEditSession, base: LoadedTextSnapshot, text: String): WorkspaceEditSession {
        if (session.draftText == text) return session
        val previous = session.saveState
        return session.copy(
            draftText = text,
            draftRevision = ++draftRevision,
            isDirty = text != base.baseText,
            saveState = if (previous is WorkspaceSaveState.Failed && !previous.isConflict) WorkspaceSaveState.Idle else previous,
            notice = null,
        )
    }

    private fun publishSession(file: WorkspacePreviewState.File, session: WorkspaceEditSession?) {
        mutableState.value = file.copy(editSession = session)
    }

    private fun publishUnknown(
        file: WorkspacePreviewState.File,
        editing: WorkspaceEditSession,
        saving: WorkspaceSaveState.Saving,
        message: String,
    ) = publishSession(file, editing.copy(saveState = WorkspaceSaveState.OutcomeUnknown(
        saving.baseSha256, saving.submittedText, saving.submittedSha256, message,
    )))

    private fun acceptSave(
        file: WorkspacePreviewState.File,
        editing: WorkspaceEditSession,
        oldBase: LoadedTextSnapshot,
        submittedText: String,
        rawText: String,
        digest: String,
        sizeBytes: Long,
        notice: String? = null,
    ) {
        textSnapshot = oldBase.copy(baseText = submittedText, baseSha256 = digest)
        val payload = checkNotNull(file.payload()).copy(textContent = rawText, contentSha256 = digest, sizeBytes = sizeBytes)
        publishSession(file.copy(loadState = WorkspaceFileLoadState.Loaded(payload)), editing.copy(
            isDirty = editing.draftText != submittedText, saveState = WorkspaceSaveState.Idle, notice = notice,
        ))
    }

    private sealed interface DiskRead {
        data class Loaded(val payload: WorkspaceFilePayload, val admission: WorkspaceTextAdmission) : DiskRead
        data class Changed(val conflict: WorkspaceSaveState.Failed) : DiskRead
        data class Failed(val message: String) : DiskRead
    }

    private fun rereadDisk(
        file: WorkspacePreviewState.File,
        session: WorkspaceEditSession,
        consume: (WorkspacePreviewState.File, WorkspaceEditSession, DiskRead) -> Unit,
    ) {
        val identity = checkNotNull(file.identity)
        val request = generation
        publishSession(file, session.copy(isReconciling = true, notice = null))
        scope.launch {
            val read = withTimeoutOrNull(FileOperationDeadline) {
                try {
                    // A normal full preview carries the verified digest; no alias/root projection is sent.
                    val payload = port.readFile(identity.environmentId, identity.canonicalPath)
                    if (payload.canonicalPath == identity.canonicalPath) {
                        DiskRead.Loaded(payload, payload.textAdmission(identity.environmentId))
                    } else {
                        DiskRead.Changed(conflict(WorkspaceFileConflictReason.RevisionMismatch, details =
                            "The path now resolves to a different file."))
                    }
                } catch (unavailable: WorkspaceFileUnavailableException) {
                    DiskRead.Changed(conflict(unavailable.reason, details = unavailable.message))
                } catch (failure: Exception) {
                    ensureActive()
                    DiskRead.Failed("Could not read the disk version: ${describeFrontendFailure(failure)}")
                }
            } ?: DiskRead.Failed("Reading the disk version timed out. Try again.")
            if (!isActive) return@launch
            val current = currentFile(request)?.takeIf { it.identity == identity } ?: return@launch
            val editing = current.editSession?.takeIf { it.isReconciling } ?: return@launch
            consume(current, editing.copy(isReconciling = false), read)
        }
    }

    private fun conflict(
        reason: WorkspaceFileConflictReason,
        actual: WorkspaceFileStat? = null,
        details: String? = null,
    ): WorkspaceSaveState.Failed = when {
        reason == WorkspaceFileConflictReason.NotFound || actual?.exists == false ->
            WorkspaceSaveState.Failed(WorkspaceSaveFailureKind.ConflictNotFound, "The file no longer exists on disk.")
        else -> WorkspaceSaveState.Failed(
            WorkspaceSaveFailureKind.ConflictRevisionMismatch(actual),
            when (actual?.kind) {
                WorkspaceEntryKind.Directory -> "The file path is now a directory."
                WorkspaceEntryKind.Other -> "The path no longer refers to a regular file."
                else -> details ?: "The file has changed on disk."
            },
        )
    }

    private fun WorkspaceSaveState.isConflict() = this is WorkspaceSaveState.Failed && isConflict

    private fun WorkspaceFilePayload.asFileStat() = WorkspaceFileStat(true, WorkspaceEntryKind.File, sizeBytes, contentSha256)

    private fun readFile(target: WorkspaceFileTarget) {
        val request = replaceContent()
        mutableState.value = WorkspacePreviewState.File(target)
        loadJob = scope.launch(start = CoroutineStart.LAZY) {
            val loaded = try {
                WorkspaceFileLoadState.Loaded(port.readFile(target.environmentId, target.path))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                WorkspaceFileLoadState.Failed(describeFrontendFailure(failure))
            }
            if (!isActive) return@launch
            val file = currentFile(request) ?: return@launch
            val payload = (loaded as? WorkspaceFileLoadState.Loaded)?.payload
            val updated = if (payload == null) file.copy(loadState = loaded)
            else installPayload(file, payload, payload.textAdmission(target.environmentId))
            mutableState.value = updated
            if (payload != null) bundleIfNeeded(updated, payload, request)
        }
        loadJob?.start()
    }

    private fun installPayload(
        file: WorkspacePreviewState.File,
        payload: WorkspaceFilePayload,
        admission: WorkspaceTextAdmission,
    ): WorkspacePreviewState.File {
        textSnapshot = (admission as? WorkspaceTextAdmission.Editable)?.snapshot
        val identity = FileIdentity(file.target.environmentId, payload.canonicalPath)
        return file.copy(
            loadState = WorkspaceFileLoadState.Loaded(payload),
            documentMode = if (payload.kind.isDocument()) modes[identity] ?: DocumentPreviewMode.Render
            else DocumentPreviewMode.Render,
            editSession = null,
            canEdit = textSnapshot != null,
            readOnlyReason = (admission as? WorkspaceTextAdmission.ReadOnly)?.reason,
        )
    }

    private fun bundleIfNeeded(file: WorkspacePreviewState.File, payload: WorkspaceFilePayload, request: Long) {
        if (payload.kind != WorkspaceFileKind.Html || file.documentMode != DocumentPreviewMode.Render ||
            file.htmlBundleState != WorkspaceHtmlBundleState.Idle
        ) return
        val text = payload.textContent
        if (text == null) {
            mutableState.value = file.copy(htmlBundleState = WorkspaceHtmlBundleState.Failed("HTML source is unavailable."))
            return
        }
        val target = file.target
        mutableState.value = file.copy(htmlBundleState = WorkspaceHtmlBundleState.Loading)
        bundleJob = scope.launch(start = CoroutineStart.LAZY) {
            val bundled = try {
                WorkspaceHtmlBundleState.Loaded(
                    HtmlPreviewBundler.bundle(target.environmentId, target.rootDirectory, payload.canonicalPath, text, port),
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                WorkspaceHtmlBundleState.Failed(describeFrontendFailure(failure))
            }
            if (isActive) currentFile(request)?.let { mutableState.value = it.copy(htmlBundleState = bundled) }
        }
        bundleJob?.start()
    }

    private fun replaceContent(): Long {
        generation++
        textSnapshot = null
        loadJob?.cancel()
        bundleJob?.cancel()
        localOpenJob?.cancel()
        loadJob = null
        bundleJob = null
        localOpenJob = null
        return generation
    }

    private fun currentFile() = state.value as? WorkspacePreviewState.File
    private fun currentFile(request: Long) = if (request == generation) currentFile() else null
    private fun WorkspacePreviewState.File.payload() = (loadState as? WorkspaceFileLoadState.Loaded)?.payload
    private fun WorkspaceFileKind.isDocument() = this == WorkspaceFileKind.Html || this == WorkspaceFileKind.Markdown

    private companion object {
        // Bound local waiting independently of the receiver; timeout is not proof of non-application.
        val FileOperationDeadline = 5.minutes
    }
}
