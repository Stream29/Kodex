@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.app.application.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.backend.http.WorkspaceTextMaxBytes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class WorkspaceEditTest {
    @Test
    fun textFormatRoundTripsOriginalUtf8() {
        for ((raw, editable, lineEnding) in listOf(
            Triple("", "", LineEnding.LF),
            Triple("\uFEFF", "", LineEnding.LF),
            Triple("中文\n☕", "中文\n☕", LineEnding.LF),
            Triple("\uFEFF# 原稿\r\n下一行\r\n", "# 原稿\n下一行\n", LineEnding.CRLF),
            Triple("one\r\ntwo", "one\ntwo", LineEnding.CRLF),
        )) {
            val format = assertNotNull(TextFormat.detect(raw))
            assertEquals(lineEnding, format.lineEnding)
            assertEquals(raw.startsWith('\uFEFF'), format.hasUtf8Bom)
            assertEquals(editable, format.editableText(raw))
            assertContentEquals(raw.encodeToByteArray(), format.rawText(editable).encodeToByteArray())
        }
        for (raw in listOf("a\r\nb\n", "a\nb\r\n", "a\r", "\u0000")) assertNull(TextFormat.detect(raw))
    }

    @Test
    fun admissionRejectsUneditableOrIncompletePayloadsAndValidationSendsNothing() = runTest {
        var disk = document("first\r\nsecond\r\n")
        var writes = 0
        val vm = WorkspacePreviewViewModelImpl(backgroundScope, FakeWorkspaceFilesPort(
            read = { _, _, _ -> disk },
            write = { _, path, _, bytes, digest ->
                writes++
                WorkspaceFileWriteResult.Written(path, bytes.size.toLong(), digest)
            },
        ))
        vm.open()
        runCurrent()
        vm.beginEdit()
        val identity = assertNotNull(vm.file().identity)
        assertFalse(vm.editing().isDirty)
        vm.saveText(identity, "first\nsecond\n")
        runCurrent()
        assertEquals(WorkspaceSaveState.Idle, vm.editing().saveState)
        for ((text, diagnostic) in listOf(
            "note\u0000" to "NUL",
            "\uD800" to "Unicode",
            "é".repeat(WorkspaceTextMaxBytes.toInt() / 2 + 1) to "512 KiB",
            "\n".repeat(WorkspaceTextMaxBytes.toInt() / 2 + 1) to "512 KiB",
        )) {
            vm.saveText(identity, text)
            val failure = assertIs<WorkspaceSaveState.Failed>(vm.editing().saveState)
            assertEquals(WorkspaceSaveFailureKind.NotSent, failure.kind)
            assertTrue(diagnostic in failure.message, failure.message)
            assertEquals(text, vm.editing().draftText)
        }
        runCurrent()
        assertEquals(0, writes)

        vm.exitEdit()
        vm.resolveReplacement(discard = true)
        for ((payload, diagnostic) in listOf(
            document("a\r\nb\n") to "Mixed line endings",
            document("a\u0000b") to "NUL",
            document("partial").copy(sizeBytes = 10) to "original file bytes",
            document("no checksum").copy(contentSha256 = null) to "checksum",
            document("font").copy(kind = WorkspaceFileKind.Text, binaryContent = byteArrayOf(1)) to "plain UTF-8",
            document("large").copy(kind = WorkspaceFileKind.TooLarge, sizeBytes = WorkspaceTextMaxBytes + 1) to "512 KiB",
        )) {
            disk = payload
            vm.retryFile()
            runCurrent()
            assertFalse(vm.file().canEdit)
            assertTrue(diagnostic in assertNotNull(vm.file().readOnlyReason))
            vm.beginEdit()
            assertNull(vm.file().editSession)
        }
    }

    @Test
    fun sameFileActivatesWithoutReloadAndPendingReplacementPreservesItsExactAction() = runTest {
        val reads = mutableListOf<Pair<String, String>>()
        val vm = WorkspacePreviewViewModelImpl(backgroundScope, FakeWorkspaceFilesPort(
            read = { device, path, _ -> reads += device to path; document("# Baseline") },
        ))
        vm.open(path = Alias)
        vm.open(name = "New device name", root = "/another", path = Alias)
        runCurrent()
        assertEquals(listOf(Device to Alias), reads)
        val identity = assertNotNull(vm.file().identity)
        vm.setMode(DocumentPreviewMode.Raw)
        vm.beginEdit()
        vm.updateDraft(identity, "批示")
        val editing = vm.editing()
        val activation = vm.activationRequests.value
        vm.open(name = "Renamed", root = "/another", path = Path)
        assertEquals(activation + 1, vm.activationRequests.value)
        assertFalse(vm.pendingReplacement.value)
        assertSame(editing, vm.editing())

        vm.exitEdit()
        assertTrue(vm.pendingReplacement.value)
        vm.resolveReplacement(discard = false)
        assertSame(editing, vm.editing())
        vm.open(device = "other")
        assertTrue(vm.pendingReplacement.value)
        assertEquals(activation + 3, vm.activationRequests.value)
        vm.retryFile()
        vm.updateDraft(identity, "stale callback")
        vm.saveText(identity, "stale save")
        vm.exitEdit()
        vm.reconcileSave()
        vm.reloadDiskVersion()
        vm.openReview(1)
        runCurrent()
        assertEquals(listOf(Device to Alias), reads)
        assertSame(editing, vm.editing())
        vm.resolveReplacement(discard = true)
        runCurrent()
        assertEquals(listOf(Device to Alias, "other" to Path), reads)
        assertEquals(FileIdentity("other", Path), vm.file().identity)
        assertNull(vm.file().editSession)
        assertEquals(DocumentPreviewMode.Render, vm.file().documentMode)

        vm.open()
        runCurrent()
        assertEquals(DocumentPreviewMode.Raw, vm.file().documentMode)
        vm.beginEdit()
        vm.updateDraft(identity, "second draft")
        vm.openReview(1)
        assertTrue(vm.pendingReplacement.value)
        assertEquals("second draft", vm.editing().draftText)
        vm.resolveReplacement(discard = true)
        val review = assertIs<WorkspacePreviewState.Review>(vm.state.value)
        assertEquals(1, review.selectedIndex)
        assertEquals("second", review.patches[review.selectedIndex].path)
        assertFalse(vm.pendingReplacement.value)
    }

    @Test
    fun savingCapturesDomTextPersistsOriginalFormatAndLocksEveryReplacement() = runTest {
        val reply = CompletableDeferred<WorkspaceFileWriteResult>()
        val initial = document("\uFEFF# Draft\r\n")
        var reads = 0
        var writes = 0
        val vm = WorkspacePreviewViewModelImpl(backgroundScope, FakeWorkspaceFilesPort(
            read = { _, _, _ -> reads++; initial },
            write = { device, path, expected, bytes, submitted ->
                writes++
                assertEquals(Device, device)
                assertEquals(Path, path)
                assertEquals(initial.contentSha256, expected)
                assertContentEquals("\uFEFF# Draft\r\n中文批示\r\n".encodeToByteArray(), bytes)
                assertEquals(bytes.workspaceSha256(), submitted)
                reply.await()
            },
        ))
        vm.open(path = Alias)
        runCurrent()
        vm.setMode(DocumentPreviewMode.Raw)
        vm.beginEdit()
        val identity = assertNotNull(vm.file().identity)
        vm.saveText(identity.copy(environmentId = "wrong-device"), "wrong target")
        assertEquals(WorkspaceSaveState.Idle, vm.editing().saveState)
        vm.saveText(identity, "# Draft\n中文批示\n")
        val saving = assertIs<WorkspaceSaveState.Saving>(vm.editing().saveState)
        assertEquals(saving.submittedRevision, vm.editing().draftRevision)
        vm.updateDraft(identity, "late DOM event")
        vm.saveText(identity, "duplicate submit")
        vm.exitEdit()
        vm.open(device = "other")
        vm.openReview(1)
        vm.retryFile()
        vm.setMode(DocumentPreviewMode.Render)
        vm.resolveReplacement(discard = true)
        vm.reconcileSave()
        vm.reloadDiskVersion()
        runCurrent()
        assertEquals(1, reads)
        assertEquals(1, writes)
        assertFalse(vm.pendingReplacement.value)
        assertEquals(saving.submittedText, vm.editing().draftText)
        val next = document("\uFEFF# Draft\r\n中文批示\r\n")
        reply.complete(WorkspaceFileWriteResult.Written(Path, next.sizeBytes, saving.submittedSha256))
        runCurrent()
        assertEquals(next, vm.payload())
        assertEquals(WorkspaceSaveState.Idle, vm.editing().saveState)
        assertFalse(vm.editing().isDirty)
        assertEquals(1, reads)
        vm.exitEdit()
        assertNull(vm.file().editSession)
        assertEquals(DocumentPreviewMode.Raw, vm.file().documentMode)
    }

    @Test
    fun knownConflictsPreserveDraftAndExplicitReloadReplacesIt() = runTest {
        var disk = document("original")
        var readFailure: Exception? = null
        var writes = 0
        var result: WorkspaceFileWriteResult = WorkspaceFileWriteResult.Conflict(WorkspaceFileConflictReason.NotFound, null)
        val vm = WorkspacePreviewViewModelImpl(backgroundScope, FakeWorkspaceFilesPort(
            read = { _, _, _ -> readFailure?.let { throw it }; disk },
            write = { _, _, _, _, _ -> writes++; result },
        ))
        vm.open()
        runCurrent()
        vm.beginEdit()
        val identity = assertNotNull(vm.file().identity)
        vm.saveText(identity, "my draft")
        runCurrent()
        val notFound = assertIs<WorkspaceSaveState.Failed>(vm.editing().saveState)
        assertEquals(WorkspaceSaveFailureKind.ConflictNotFound, notFound.kind)
        vm.saveText(identity, "must not overwrite")
        readFailure = IllegalStateException("offline")
        vm.reloadDiskVersion()
        runCurrent()
        assertEquals(1, writes)
        assertEquals(notFound, vm.editing().saveState)
        assertTrue("offline" in assertNotNull(vm.editing().notice))
        assertEquals("my draft", vm.editing().draftText)

        readFailure = null
        disk = document("\uFEFFexternal revision\r\n")
        vm.reloadDiskVersion()
        runCurrent()
        assertEquals("external revision\n", vm.editing().draftText)
        assertFalse(vm.editing().isDirty)
        assertEquals(disk, vm.payload())

        val directory = WorkspaceFileStat(true, WorkspaceEntryKind.Directory, null, null)
        result = WorkspaceFileWriteResult.Conflict(WorkspaceFileConflictReason.RevisionMismatch, directory)
        vm.saveText(identity, "another draft")
        runCurrent()
        val changed = assertIs<WorkspaceSaveState.Failed>(vm.editing().saveState)
        assertEquals(WorkspaceSaveFailureKind.ConflictRevisionMismatch(directory), changed.kind)
        assertTrue("directory" in changed.message)
        assertEquals("another draft", vm.editing().draftText)
    }

    @Test
    fun unknownReadbackDistinguishesSubmittedBaseAndThirdVersionWithoutReplaying() = runTest {
        for (readback in listOf("submitted", "baseline", "unrelated", "a\r\nb\n", null)) {
            var writes = 0
            val reads = mutableListOf<Triple<String, String, String?>>()
            var disk = document("baseline")
            var readFailure: Exception? = null
            val vm = WorkspacePreviewViewModelImpl(backgroundScope, FakeWorkspaceFilesPort(
                read = { device, path, cwd -> reads += Triple(device, path, cwd); readFailure?.let { throw it }; disk },
                write = { _, _, _, _, _ -> writes++; WorkspaceFileWriteResult.OutcomeUnknown("disconnected") },
            ))
            vm.open(path = Alias)
            runCurrent()
            vm.beginEdit()
            val identity = assertNotNull(vm.file().identity)
            vm.saveText(identity, "submitted")
            runCurrent()
            val unknown = assertIs<WorkspaceSaveState.OutcomeUnknown>(vm.editing().saveState)
            vm.updateDraft(identity, "new draft")
            vm.saveText(identity, "new draft")
            readFailure = IllegalStateException("network is still unavailable")
            vm.reconcileSave()
            runCurrent()
            assertEquals(unknown, vm.editing().saveState)
            assertTrue("network is still unavailable" in assertNotNull(vm.editing().notice))
            readFailure = if (readback == null) {
                WorkspaceFileUnavailableException(WorkspaceFileConflictReason.NotFound, "File no longer exists")
            } else {
                disk = document(readback)
                null
            }
            vm.reconcileSave()
            assertTrue(vm.editing().isReconciling)
            vm.retryFile()
            vm.openReview(1)
            vm.updateDraft(identity, "rejected while reading")
            runCurrent()
            assertFalse(vm.editing().isReconciling)
            assertTrue(vm.editing().isDirty)
            assertEquals("new draft", vm.editing().draftText)
            assertEquals(listOf<Triple<String, String, String?>>(Triple(Device, Alias, null), Triple(Device, Path, null), Triple(Device, Path, null)), reads)
            assertEquals(1, writes)
            when (readback) {
                "submitted" -> {
                    assertEquals(WorkspaceSaveState.Idle, vm.editing().saveState)
                    assertTrue("matches" in assertNotNull(vm.editing().notice))
                    assertEquals(disk, vm.payload())
                }
                "baseline" -> {
                    assertEquals(WorkspaceSaveState.Idle, vm.editing().saveState)
                    assertTrue("not been observed" in assertNotNull(vm.editing().notice))
                }
                null -> assertEquals(WorkspaceSaveFailureKind.ConflictNotFound,
                    assertIs<WorkspaceSaveState.Failed>(vm.editing().saveState).kind)
                else -> assertTrue(assertIs<WorkspaceSaveState.Failed>(vm.editing().saveState).isConflict)
            }
        }
    }

    @Test
    fun offlineIsNotAppliedButTimeoutRequiresReconciliationAndSameDigestConflictConverges() = runTest {
        var writes = 0
        var reads = 0
        val vm = WorkspacePreviewViewModelImpl(backgroundScope, FakeWorkspaceFilesPort(
            read = { _, _, _ -> reads++; document("baseline") },
            write = { _, path, _, bytes, digest ->
                when (++writes) {
                    1 -> WorkspaceFileWriteResult.NotApplied("device offline")
                    2 -> awaitCancellation()
                    else -> WorkspaceFileWriteResult.Conflict(
                        WorkspaceFileConflictReason.RevisionMismatch,
                        WorkspaceFileStat(true, WorkspaceEntryKind.File, bytes.size.toLong(), digest),
                    ).also { assertEquals(Path, path) }
                }
            },
        ))
        vm.open()
        runCurrent()
        vm.beginEdit()
        val identity = assertNotNull(vm.file().identity)
        vm.saveText(identity, "submitted")
        runCurrent()
        val offline = assertIs<WorkspaceSaveState.Failed>(vm.editing().saveState)
        assertEquals(WorkspaceSaveFailureKind.NotApplied, offline.kind)
        assertEquals("device offline", offline.message)
        vm.reconcileSave()
        runCurrent()
        assertEquals(1, reads)
        vm.saveText(identity, "submitted")
        runCurrent()
        advanceTimeBy(5 * 60_000L)
        runCurrent()
        assertIs<WorkspaceSaveState.OutcomeUnknown>(vm.editing().saveState)
        vm.reconcileSave()
        runCurrent()
        assertEquals(WorkspaceSaveState.Idle, vm.editing().saveState)
        assertEquals(2, writes)
        vm.saveText(identity, "submitted")
        runCurrent()
        assertEquals(3, writes)
        assertFalse(vm.editing().isDirty)
        assertEquals("submitted", vm.payload().textContent)
        assertTrue("already matches" in assertNotNull(vm.editing().notice))
        assertEquals(2, reads)
    }

    private fun document(raw: String): WorkspaceFilePayload {
        val bytes = raw.encodeToByteArray()
        return WorkspaceFilePayload(Path, "text/markdown", WorkspaceFileKind.Markdown, bytes.size.toLong(),
            textContent = raw, contentSha256 = bytes.workspaceSha256())
    }

    private fun WorkspacePreviewViewModel.open(device: String = Device, name: String = "Desk", root: String = "/work", path: String = Path) =
        openFile(device, name, root, path)

    private fun WorkspacePreviewViewModel.openReview(index: Int) = openReview(
        AgentId(1), "Review", "Desk", "Turn 4",
        listOf(WorkspaceReviewPatch("first", emptyList()), WorkspaceReviewPatch("second", emptyList())),
        selectedIndex = index,
    )

    private fun WorkspacePreviewViewModel.file() = assertIs<WorkspacePreviewState.File>(state.value)
    private fun WorkspacePreviewViewModel.payload() = assertIs<WorkspaceFileLoadState.Loaded>(file().loadState).payload
    private fun WorkspacePreviewViewModel.editing() = assertNotNull(file().editSession)

    private companion object {
        const val Device = "device"
        const val Path = "/work/plan.md"
        const val Alias = "/work/plan-link.md"
    }
}
