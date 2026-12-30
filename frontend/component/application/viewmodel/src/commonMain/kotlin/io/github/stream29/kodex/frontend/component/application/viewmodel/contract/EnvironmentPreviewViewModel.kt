package io.github.stream29.kodex.frontend.component.application.viewmodel.contract

import io.github.stream29.kodex.frontend.component.sessioncatalog.viewmodel.contract.describeFrontendFailure

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.backend.http.EnvironmentTextMaxBytes
import io.github.stream29.kodex.rpc.models.EnvironmentEntryKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.minutes

internal class EnvironmentPreviewViewModelImpl(
    private val scope: CoroutineScope,
    private val port: EnvironmentFilesPort,
) : EnvironmentPreviewViewModel {
    private val mutableState = MutableStateFlow<EnvironmentPreviewState>(EnvironmentPreviewState.Empty)
    override val state = mutableState.asStateFlow()
    private val mutableActivationRequests = MutableStateFlow(0L)
    override val activationRequests = mutableActivationRequests.asStateFlow()
    private val mutablePendingReplacement = MutableStateFlow(false)
    override val pendingReplacement = mutablePendingReplacement.asStateFlow()
    private val mutableDefaultDocumentMode = MutableStateFlow(DocumentPreviewMode.Render)
    override val defaultDocumentMode = mutableDefaultDocumentMode.asStateFlow()
    private val mutableLocalDocumentModePersistence = MutableSharedFlow<DocumentPreviewMode>(
        replay = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val localDocumentModePersistence = mutableLocalDocumentModePersistence.asSharedFlow()
    private var replacement: Replacement? = null
    private var textSnapshot: LoadedTextSnapshot? = null
    private var draftRevision = 0L
    private var generation = 0L
    private var contentJob: Job? = null
    private var localOpenJob: Job? = null

    private sealed interface Replacement {
        data class OpenFile(val location: EnvironmentFileLocation, val htmlBundleRoot: String?) : Replacement
        data class OpenReview(val review: EnvironmentPreviewState.Review) : Replacement
        data object ExitEdit : Replacement
    }

    override fun openFile(location: EnvironmentFileLocation, htmlBundleRoot: String?) {
        if (!scope.isActive || replacement != null) return
        val current = currentFile()
        if (current != null && current.matchesAddress(location.environmentId, location.path)) {
            val rootChanged = current.htmlBundleRoot != htmlBundleRoot
            val payload = current.loadedPayload
            if (!rootChanged || payload?.kind != EnvironmentFileKind.Html) {
                if (rootChanged && payload == null) {
                    mutableState.value = current.copy(htmlBundleRoot = htmlBundleRoot)
                }
                mutableActivationRequests.value++
                return
            }
        }
        if (editIsBusy()) return
        requestReplacement(Replacement.OpenFile(location, htmlBundleRoot))
    }

    override fun retryFile() {
        if (!acceptsInteraction()) return
        val file = currentFile() ?: return
        if (file.editSession == null) readFile(file.location, file.htmlBundleRoot)
    }

    override fun beginEdit() {
        if (!acceptsInteraction()) return
        val file = currentFile() ?: return
        val base = textSnapshot ?: return
        if (file.editSession != null) return
        publishSession(file, EnvironmentEditSession(base.baseText, ++draftRevision, isDirty = false))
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
        if (session.saveState is EnvironmentSaveState.OutcomeUnknown || session.saveState.isConflict()) return
        val draft = updateDraft(session, base, text)
        if (!draft.isDirty) {
            publishSession(file, draft.copy(saveState = EnvironmentSaveState.Idle))
            return
        }
        fun reject(message: String) = publishSession(
            file, draft.copy(saveState = EnvironmentSaveState.Failed(EnvironmentSaveFailureKind.NotSent, message)),
        )
        if ('\u0000' in text) return reject("Text containing NUL cannot be saved.")
        if ('\r' in text) return reject("Editor text must use LF line endings.")
        if (text.length > EnvironmentTextMaxBytes) return reject(EnvironmentTextLimitMessage)
        val raw = base.format.rawText(text)
        val bytes = try {
            raw.encodeToByteArray(throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            return reject("Text contains an invalid Unicode surrogate and cannot be saved.")
        }
        if (bytes.size > EnvironmentTextMaxBytes) return reject(EnvironmentTextLimitMessage)

        val saving = EnvironmentSaveState.Saving(base.baseSha256, text, bytes.environmentSha256())
        val request = generation
        publishSession(file, draft.copy(saveState = saving, notice = null))
        scope.launch {
            val result = withTimeoutOrNull(FileOperationDeadline) {
                try {
                    port.writeText(identity.environmentId, identity.canonicalPath, saving.baseSha256, bytes)
                } catch (failure: Exception) {
                    // Owner cancellation is not an observable save result. A timed-out or broken
                    // port call whose owner is still alive cannot establish that nothing was written.
                    ensureActive()
                    EnvironmentFileWriteResult.OutcomeUnknown(describeFrontendFailure(failure))
                }
            } ?: EnvironmentFileWriteResult.OutcomeUnknown("Save timed out before a receipt arrived.")
            if (!isActive) return@launch
            val current = currentFile(request)?.takeIf { it.identity == identity } ?: return@launch
            val editing = current.editSession?.takeIf { it.saveState === saving } ?: return@launch
            val bytesWritten = bytes.size.toLong()
            when (result) {
                is EnvironmentFileWriteResult.Written -> {
                    if (result.canonicalPath == identity.canonicalPath &&
                        result.contentSha256 == saving.submittedSha256 && result.bytesWritten == bytesWritten
                    ) {
                        acceptSave(current, editing, base, text, raw, result.contentSha256, result.bytesWritten)
                    } else {
                        publishUnknown(current, editing, saving, "Incorrect environment file save receipt.")
                    }
                }
                is EnvironmentFileWriteResult.Conflict -> {
                    val actual = result.actualStat
                    if (result.reason == EnvironmentFileConflictReason.RevisionMismatch &&
                        actual?.exists == true && actual.kind == EnvironmentEntryKind.File &&
                        actual.canonicalPath == identity.canonicalPath &&
                        actual.sha256 == saving.submittedSha256
                    ) {
                        acceptSave(current, editing, base, text, raw, saving.submittedSha256, bytesWritten,
                            "Disk content already matches this submission.")
                    } else {
                        val actualPath = actual?.canonicalPath
                        val details = if (actualPath != null && actualPath != identity.canonicalPath) {
                            PathChangedMessage
                        } else null
                        publishSession(current, editing.copy(saveState = conflict(result.reason, actual, details)))
                    }
                }
                is EnvironmentFileWriteResult.NotApplied -> publishSession(
                    current, editing.copy(saveState = EnvironmentSaveState.Failed(EnvironmentSaveFailureKind.NotApplied, result.message)),
                )
                is EnvironmentFileWriteResult.OutcomeUnknown -> publishUnknown(current, editing, saving, result.message)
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
        val unknown = session.saveState as? EnvironmentSaveState.OutcomeUnknown ?: return
        rereadDisk(file, session) { current, editing, result ->
            when (result) {
                is DiskRead.Failed -> publishSession(current, editing.copy(notice = result.message))
                is DiskRead.Changed -> publishSession(current, editing.copy(saveState = result.conflict))
                is DiskRead.Loaded -> {
                    val reread = result.admission
                    when {
                        reread is EnvironmentTextAdmission.ReadOnly -> {
                            if (!reread.verified) publishSession(current, editing.copy(notice = reread.reason))
                            else publishSession(current, editing.copy(saveState = conflict(
                                EnvironmentFileConflictReason.RevisionMismatch, result.payload.asFileStat(), reread.reason,
                            )))
                        }
                        result.payload.contentSha256 == unknown.submittedSha256 -> {
                            val base = checkNotNull(textSnapshot)
                            acceptSave(current, editing, base, unknown.submittedText, checkNotNull(result.payload.textContent),
                                unknown.submittedSha256, result.payload.sizeBytes,
                                "Confirmed on disk: the file matches this submission.")
                        }
                        result.payload.contentSha256 == unknown.baseSha256 -> publishSession(
                            current, editing.copy(saveState = EnvironmentSaveState.Idle,
                                notice = "Disk still shows the original version. The save has not been observed; you can try Save again."),
                        )
                        else -> publishSession(current, editing.copy(saveState = conflict(
                            EnvironmentFileConflictReason.RevisionMismatch, result.payload.asFileStat(),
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
                    if (admission is EnvironmentTextAdmission.ReadOnly && !admission.verified) {
                        publishSession(current, editing.copy(notice = admission.reason))
                    } else {
                        val updated = installPayload(current, result.payload, admission)
                        val base = textSnapshot
                        if (base == null) mutableState.value = updated // The disk version is now read-only.
                        else publishSession(updated, EnvironmentEditSession(base.baseText, ++draftRevision, isDirty = false))
                        bundleIfNeeded()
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
        patches: List<EnvironmentReviewPatch>,
    ) = openReview(sourceAgentId, sourceTitle, environmentName, turnLabel, patches, selectedIndex = 0)

    override fun openReview(
        sourceAgentId: AgentId,
        sourceTitle: String,
        environmentName: String?,
        turnLabel: String,
        patches: List<EnvironmentReviewPatch>,
        selectedIndex: Int,
    ) {
        if (!acceptsInteraction() || patches.isEmpty()) return
        requestReplacement(Replacement.OpenReview(EnvironmentPreviewState.Review(
            sourceAgentId, sourceTitle, environmentName, turnLabel,
            patches.map { file ->
                file.copy(changes = file.changes.map { change -> change.copy(hunks = change.hunks.toList()) })
            },
            selectedIndex = selectedIndex.takeIf { it in patches.indices } ?: 0,
        )))
    }

    override fun selectReviewPatch(index: Int) {
        if (!acceptsInteraction()) return
        val review = state.value as? EnvironmentPreviewState.Review ?: return
        if (index in review.patches.indices) mutableState.value = review.copy(selectedIndex = index)
    }

    override fun restoreDefaultDocumentMode(mode: DocumentPreviewMode, onlyIfUntouched: Boolean) {
        if (!scope.isActive) return
        if (onlyIfUntouched && mutableLocalDocumentModePersistence.replayCache.isNotEmpty()) return
        mutableDefaultDocumentMode.value = mode
        if (replacement == null && !editIsBusy()) {
            applyDocumentModeToLoadedFile(mode)
        }
    }

    override fun setMode(mode: DocumentPreviewMode) {
        if (!acceptsInteraction()) return
        if (currentFile()?.switchableDocumentPayload == null) return
        setDefaultDocumentMode(mode)
    }

    override fun setDefaultDocumentMode(mode: DocumentPreviewMode) {
        if (!scope.isActive) return
        mutableLocalDocumentModePersistence.tryEmit(mode)
        mutableDefaultDocumentMode.value = mode
        if (replacement == null && !editIsBusy()) applyDocumentModeToLoadedFile(mode)
    }

    private fun applyDocumentModeToLoadedFile(mode: DocumentPreviewMode) {
        val file = currentFile() ?: return
        if (file.switchableDocumentPayload == null) return
        if (file.documentMode == mode) return
        val changed = file.copy(
            documentMode = mode,
            expandedInApp = file.expandedInApp && mode == DocumentPreviewMode.Render,
        )
        mutableState.value = changed
        bundleIfNeeded()
    }

    override fun toggleExpanded() {
        if (!acceptsInteraction()) return
        val file = currentFile() ?: return
        if (file.documentMode == DocumentPreviewMode.Render && file.htmlBundleState is EnvironmentHtmlBundleState.Loaded) {
            mutableState.value = file.copy(expandedInApp = !file.expandedInApp)
        }
    }

    override fun openFileLocally(location: EnvironmentFileLocation) {
        if (!acceptsInteraction()) return
        val file = currentFile() ?: return
        if (file.location != location || file.openLocalState == EnvironmentOpenLocalState.Opening) return
        val request = generation
        mutableState.value = file.copy(openLocalState = EnvironmentOpenLocalState.Opening)
        localOpenJob = scope.launch(start = CoroutineStart.LAZY) {
            val opened = try {
                EnvironmentOpenLocalState.Finished(port.openLocally(location.environmentId, location.path))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                EnvironmentOpenLocalState.Failed(describeFrontendFailure(failure))
            }
            if (isActive) currentFile(request)?.let { mutableState.value = it.copy(openLocalState = opened) }
        }
        localOpenJob?.start()
    }

    private fun acceptsInteraction(): Boolean = scope.isActive && replacement == null && !editIsBusy()

    private fun editIsBusy(): Boolean = currentFile()?.editSession?.isBusy == true

    private fun requestReplacement(requested: Replacement) {
        val session = currentFile()?.editSession
        if (session != null && (session.isDirty || session.saveState is EnvironmentSaveState.OutcomeUnknown)) {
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
            is Replacement.OpenFile -> readFile(requested.location, requested.htmlBundleRoot)
            is Replacement.OpenReview -> {
                replaceContent()
                mutableState.value = requested.review
            }
            Replacement.ExitEdit -> {
                val file = currentFile() ?: return
                if (file.editSession?.saveState is EnvironmentSaveState.OutcomeUnknown) {
                    replaceContent()
                    mutableState.value = EnvironmentPreviewState.Empty
                } else {
                    publishSession(file, null)
                }
            }
        }
    }

    private fun updateDraft(session: EnvironmentEditSession, base: LoadedTextSnapshot, text: String): EnvironmentEditSession {
        if (session.draftText == text) return session
        val previous = session.saveState
        return session.copy(
            draftText = text,
            draftRevision = ++draftRevision,
            isDirty = text != base.baseText,
            saveState = if (previous is EnvironmentSaveState.Failed && !previous.isConflict) EnvironmentSaveState.Idle else previous,
            notice = null,
        )
    }

    private fun publishSession(file: EnvironmentPreviewState.File, session: EnvironmentEditSession?) {
        mutableState.value = file.copy(editSession = session)
    }

    private fun publishUnknown(
        file: EnvironmentPreviewState.File,
        editing: EnvironmentEditSession,
        saving: EnvironmentSaveState.Saving,
        message: String,
    ) = publishSession(file, editing.copy(saveState = EnvironmentSaveState.OutcomeUnknown(
        saving.baseSha256, saving.submittedText, saving.submittedSha256, message,
    )))

    private fun acceptSave(
        file: EnvironmentPreviewState.File,
        editing: EnvironmentEditSession,
        oldBase: LoadedTextSnapshot,
        submittedText: String,
        rawText: String,
        digest: String,
        sizeBytes: Long,
        notice: String? = null,
    ) {
        textSnapshot = oldBase.copy(baseText = submittedText, baseSha256 = digest)
        val payload = checkNotNull(file.loadedPayload).copy(textContent = rawText, contentSha256 = digest, sizeBytes = sizeBytes)
        publishSession(file.copy(loadState = EnvironmentFileLoadState.Loaded(payload)), editing.copy(
            isDirty = editing.draftText != submittedText, saveState = EnvironmentSaveState.Idle, notice = notice,
        ))
    }

    private sealed interface DiskRead {
        data class Loaded(val payload: EnvironmentFilePayload, val admission: EnvironmentTextAdmission) : DiskRead
        data class Changed(val conflict: EnvironmentSaveState.Failed) : DiskRead
        data class Failed(val message: String) : DiskRead
    }

    private fun rereadDisk(
        file: EnvironmentPreviewState.File,
        session: EnvironmentEditSession,
        consume: (EnvironmentPreviewState.File, EnvironmentEditSession, DiskRead) -> Unit,
    ) {
        val identity = checkNotNull(file.identity)
        val request = generation
        publishSession(file, session.copy(isReconciling = true, notice = null))
        scope.launch {
            val read = withTimeoutOrNull(FileOperationDeadline) {
                try {
                    // A normal full preview carries the verified digest; no alias/root projection is sent.
                    val payload = port.readFile(EnvironmentFileLocation(identity.environmentId, identity.canonicalPath))
                    if (payload.canonicalPath == identity.canonicalPath) {
                        DiskRead.Loaded(payload, payload.textAdmission())
                    } else {
                        // The payload proves the resolved target, kind and size, not a verified digest.
                        DiskRead.Changed(conflict(
                            EnvironmentFileConflictReason.RevisionMismatch,
                            payload.asFileStat(sha256 = null),
                            PathChangedMessage,
                        ))
                    }
                } catch (unavailable: EnvironmentFileUnavailableException) {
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
        reason: EnvironmentFileConflictReason,
        actual: EnvironmentFileStat? = null,
        details: String? = null,
    ): EnvironmentSaveState.Failed = when {
        reason == EnvironmentFileConflictReason.NotFound || actual?.exists == false ->
            EnvironmentSaveState.Failed(EnvironmentSaveFailureKind.ConflictNotFound, "The file no longer exists on disk.")
        else -> EnvironmentSaveState.Failed(
            EnvironmentSaveFailureKind.ConflictRevisionMismatch(actual),
            when (actual?.kind) {
                EnvironmentEntryKind.Directory -> "The file path is now a directory."
                EnvironmentEntryKind.Other -> "The path no longer refers to a regular file."
                else -> details ?: "The file has changed on disk."
            },
        )
    }

    private fun EnvironmentSaveState.isConflict() = this is EnvironmentSaveState.Failed && isConflict

    private fun EnvironmentFilePayload.asFileStat(
        sha256: String? = contentSha256,
    ) = EnvironmentFileStat(
        exists = true,
        kind = EnvironmentEntryKind.File,
        sizeBytes = sizeBytes,
        sha256 = sha256,
        canonicalPath = canonicalPath,
    )

    private fun readFile(location: EnvironmentFileLocation, htmlBundleRoot: String?) {
        val request = replaceContent()
        startContent(EnvironmentPreviewState.File(location, htmlBundleRoot)) {
            val loaded = try {
                EnvironmentFileLoadState.Loaded(port.readFile(location))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                EnvironmentFileLoadState.Failed(describeFrontendFailure(failure))
            }
            if (!isActive) return@startContent
            val current = currentFile(request) ?: return@startContent
            val payload = (loaded as? EnvironmentFileLoadState.Loaded)?.payload
            if (payload == null) {
                mutableState.value = current.copy(loadState = loaded)
                return@startContent
            }
            val file = if (payload.kind != EnvironmentFileKind.Html && current.htmlBundleRoot != htmlBundleRoot) {
                current.copy(htmlBundleRoot = htmlBundleRoot)
            } else current
            val updated = installPayload(file, payload, payload.textAdmission())
            mutableState.value = updated
            bundleIfNeeded()
        }
    }

    private fun installPayload(
        file: EnvironmentPreviewState.File,
        payload: EnvironmentFilePayload,
        admission: EnvironmentTextAdmission,
    ): EnvironmentPreviewState.File {
        textSnapshot = (admission as? EnvironmentTextAdmission.Editable)?.snapshot
        return file.copy(
            loadState = EnvironmentFileLoadState.Loaded(payload),
            documentMode = if (payload.kind.isDocument) mutableDefaultDocumentMode.value
            else DocumentPreviewMode.Render,
            editSession = null,
            canEdit = textSnapshot != null,
            readOnlyReason = (admission as? EnvironmentTextAdmission.ReadOnly)?.reason,
        )
    }

    private fun startContent(loading: EnvironmentPreviewState.File, block: suspend CoroutineScope.() -> Unit) {
        val job = scope.launch(start = CoroutineStart.LAZY, block = block)
        contentJob = job
        mutableState.value = loading
        job.start()
    }

    private fun bundleIfNeeded() {
        val file = currentFile() ?: return
        val payload = file.loadedPayload ?: return
        if (payload.kind != EnvironmentFileKind.Html || file.documentMode != DocumentPreviewMode.Render ||
            file.htmlBundleState != EnvironmentHtmlBundleState.Idle
        ) return
        val text = payload.textContent
        if (text == null) {
            mutableState.value = file.copy(htmlBundleState = EnvironmentHtmlBundleState.Failed("HTML source is unavailable."))
            return
        }
        val request = generation
        val location = file.location
        val htmlBundleRoot = file.htmlBundleRoot
        startContent(file.copy(htmlBundleState = EnvironmentHtmlBundleState.Loading)) {
            val bundled = try {
                EnvironmentHtmlBundleState.Loaded(
                    HtmlPreviewBundler.bundle(location.environmentId, htmlBundleRoot, payload.canonicalPath, text, port),
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                EnvironmentHtmlBundleState.Failed(describeFrontendFailure(failure))
            }
            if (isActive) currentFile(request)?.let { mutableState.value = it.copy(htmlBundleState = bundled) }
        }
    }

    private fun replaceContent(): Long {
        generation++
        textSnapshot = null
        contentJob?.cancel()
        localOpenJob?.cancel()
        contentJob = null
        localOpenJob = null
        return generation
    }

    private fun currentFile() = state.value as? EnvironmentPreviewState.File
    private fun currentFile(request: Long) = if (request == generation) currentFile() else null

    private companion object {
        // Bound local waiting independently of the receiver; timeout is not proof of non-application.
        val FileOperationDeadline = 5.minutes
        const val PathChangedMessage = "The path now resolves to a different file."
    }
}
