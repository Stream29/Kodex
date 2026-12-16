@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.window.ComposeViewport
import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.application.contract.*
import io.github.stream29.kodex.app.ui.compose.WorkspaceHtmlPlacement
import io.github.stream29.kodex.app.ui.compose.WorkspacePreviewPane
import io.github.stream29.kodex.app.webrenderersmoke.WorkspacePreviewFixture
import kotlinx.browser.document
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withTimeout
import org.w3c.dom.HTMLElement
import org.w3c.dom.HTMLTextAreaElement
import org.w3c.dom.events.Event
import org.w3c.dom.events.KeyboardEvent
import kotlin.test.*

val browserWorkspaceDocumentEditorTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("DOM exposes only committed input, ignores stale draft echoes and routes plain Escape") {
        val input = document.createElement("textarea") as HTMLTextAreaElement
        val editor = WorkspaceDocumentInput()
        val changes = mutableListOf<String>()
        var backs = 0
        editor.mount(input, { changes += it; changes.size + 1L }, { { backs++ } })
        try {
            editor.project("base", 1L)
            input.dispatchEvent(workspaceEditorEvent("compositionstart"))
            input.value = "base pin"
            input.dispatchEvent(workspaceEditorEvent("input"))
            assertNull(editor.textForSave())
            assertTrue(changes.isEmpty())
            assertTrue(input.dispatchEvent(workspaceEditorKey("Escape")))
            assertEquals(0, backs)

            input.value = "base 批示"
            input.dispatchEvent(workspaceEditorEvent("compositionend"))
            assertEquals(listOf("base 批示"), changes)
            // A DOM change can be observed by the click before input/Compose callbacks.
            input.value += "\nNext line"
            input.setSelectionRange(1, 4, "backward")
            editor.project("base 批示", 2L)
            assertEquals("base 批示\nNext line", editor.textForSave())
            assertEquals(1, input.selectionStart)
            assertEquals(4, input.selectionEnd)
            assertEquals("backward", input.selectionDirection)

            editor.lock()
            assertTrue(input.readOnly)
            assertNull(editor.textForSave())
            assertTrue(input.dispatchEvent(workspaceEditorKey("Enter")))
            assertTrue(input.dispatchEvent(workspaceEditorKey("Enter", shift = true)))
            assertTrue(input.dispatchEvent(workspaceEditorKey("Escape", repeat = true)))
            assertTrue(input.dispatchEvent(workspaceEditorKey("Escape", ime = true)))
            assertTrue(input.dispatchEvent(workspaceEditorKey("Escape", shift = true)))
            assertFalse(input.dispatchEvent(workspaceEditorKey("Escape")))
            assertEquals(1, backs)
        } finally { editor.release(input) }
        input.dispatchEvent(workspaceEditorEvent("compositionstart"))
        assertFalse(editor.composing)
        assertNull(editor.textForSave())
    }

    test("full-height workspace textarea stays mounted under overlays and remounts from the draft") {
        val host = document.createElement("div") as HTMLElement
        host.style.cssText = "position:fixed;left:0;top:0;width:320px;height:420px;opacity:0;pointer-events:none"
        document.body!!.appendChild(host)
        var active by mutableStateOf(true)
        var mounted by mutableStateOf(true)
        var covered by mutableStateOf(false)
        val preview = EditingPreview()
        val selector = "textarea[data-kodex-workspace-editor]"
        try {
            ComposeViewport(host) {
                if (active) WithUiEditorSurface {
                    MaterialTheme {
                        Box(Modifier.fillMaxSize()) {
                            if (mounted) {
                                val state by preview.state.collectAsState()
                                WorkspacePreviewPane(
                                    state, preview, remember { WorkspaceHtmlPlacement() }, "Live device name",
                                    onCollapse = {}, onToggleExpanded = {}, focusExpansionButton = false,
                                    onExpansionButtonFocused = {},
                                )
                            }
                            if (covered) UiEditorOverlay { Box(Modifier.fillMaxSize()) }
                        }
                    }
                }
            }
            fun editor() = workspaceEditorElement(host, selector) as? HTMLTextAreaElement
            fun saveButton() = workspaceEditorElement(host, "[aria-label='Save document']")
            suspend fun await(condition: () -> Boolean) {
                withTimeout(12_000) { while (!condition()) delay(16) }
            }
            await { editor()?.getBoundingClientRect()?.height?.let { it > 300 } == true && saveButton() != null }
            val first = assertNotNull(editor())
            assertEquals("Plan", first.value)
            assertTrue(first.dispatchEvent(workspaceEditorKey("Enter")))
            assertTrue(first.dispatchEvent(workspaceEditorKey("Enter", shift = true)))
            first.value = "Plan\n批示"
            first.dispatchEvent(workspaceEditorEvent("input"))
            assertEquals("Plan\n批示", preview.file.editSession?.draftText)
            first.setSelectionRange(1, 3, "backward")

            covered = true
            await { first.style.visibility == "hidden" }
            assertSame(first, editor())
            assertTrue(first.disabled)
            covered = false
            await { first.style.visibility == "visible" }
            assertSame(first, editor())
            assertEquals(1, first.selectionStart)
            assertEquals(3, first.selectionEnd)

            first.dispatchEvent(workspaceEditorEvent("compositionstart"))
            first.value = "Plan\n批示 pin"
            assertNotNull(saveButton()).click()
            assertTrue(preview.saves.isEmpty())
            first.value = "Plan\n批示 已上屏"
            first.dispatchEvent(workspaceEditorEvent("compositionend"))
            // Add a final DOM change without an input event, before Compose observes the draft.
            first.value += "\nLast line"
            assertNotNull(saveButton()).click()
            assertEquals(listOf(FileIdentity("desk", "/canonical/plan.md") to first.value), preview.saves)
            assertTrue(first.readOnly)
            await { first.readOnly && saveButton()?.textContent?.contains("Saving…") == true }
            preview.acknowledgeSave()
            await { !first.readOnly }
            mounted = false
            await { editor() == null }
            mounted = true
            await { editor()?.value == "Plan\n批示 已上屏\nLast line" }
            assertNotSame(first, editor())
        } finally {
            active = false
            try { withTimeout(12_000) { while (workspaceEditorElement(host, selector) != null) delay(16) } }
            finally { host.remove() }
        }
    }
}

private class EditingPreview : WorkspacePreviewFixture() {
    override val activationRequests = MutableStateFlow(0L)
    override val state = MutableStateFlow<WorkspacePreviewState>(WorkspacePreviewState.File(
        WorkspaceFileTarget("desk", "Former name", "/root", "/root/plan.md"),
        loadState = WorkspaceFileLoadState.Loaded(WorkspaceFilePayload(
            "/canonical/plan.md", "text/markdown", WorkspaceFileKind.Markdown, 4, textContent = "Plan",
        )),
        editSession = WorkspaceEditSession("Plan", 1L, isDirty = false),
        canEdit = true,
    ))
    val file get() = state.value as WorkspacePreviewState.File
    val saves = mutableListOf<Pair<FileIdentity, String>>()

    override fun updateDraft(identity: FileIdentity, text: String) {
        assertEquals(file.identity, identity)
        val edit = checkNotNull(file.editSession)
        state.value = file.copy(editSession = edit.copy(
            draftText = text, draftRevision = edit.draftRevision + 1, isDirty = true,
        ))
    }

    override fun saveText(identity: FileIdentity, text: String) {
        saves += identity to text
        updateDraft(identity, text)
        val edit = checkNotNull(file.editSession)
        state.value = file.copy(editSession = edit.copy(saveState =
            WorkspaceSaveState.Saving("old", text, "new", edit.draftRevision),
        ))
    }

    fun acknowledgeSave() {
        val edit = checkNotNull(file.editSession)
        state.value = file.copy(editSession = edit.copy(saveState = WorkspaceSaveState.Idle, isDirty = false))
    }

    override fun openFile(environmentId: String, environmentName: String?, rootDirectory: String, path: String) =
        error("Unexpected file open")
    override fun openReview(
        sourceAgentId: AgentId, sourceTitle: String, environmentName: String?, turnLabel: String,
        patches: List<WorkspaceReviewPatch>,
    ) = error("Unexpected review")
    override fun selectReviewPatch(index: Int) = error("Unexpected review selection")
    override fun setMode(mode: DocumentPreviewMode) = error("Unexpected reading mode change")
    override fun toggleExpanded() = error("Unexpected expansion")
    override fun openHtmlLocally() = error("Unexpected HTML open")
    override fun retryFile() = error("Unexpected retry")
}

private fun workspaceEditorEvent(type: String): Event = js("new Event(type, {bubbles: true})")

private fun workspaceEditorKey(key: String, shift: Boolean = false, repeat: Boolean = false, ime: Boolean = false): KeyboardEvent =
    js("new KeyboardEvent('keydown', {key, shiftKey: shift, repeat, isComposing: ime, bubbles: true, cancelable: true})")

private fun workspaceEditorElement(host: HTMLElement, selector: String): HTMLElement? = js("""{
    function find(root) {
        const direct = root.querySelector(selector);
        if (direct) return direct;
        for (const node of root.querySelectorAll("*")) if (node.shadowRoot) {
            const found = find(node.shadowRoot);
            if (found) return found;
        }
        return null;
    }
    return find(host);
}""")
