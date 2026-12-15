@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class, androidx.compose.ui.ExperimentalComposeUiApi::class)

package io.github.stream29.kodex.app.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.window.ComposeViewport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.jetbrains.skiko.wasm.onWasmReady
import androidx.compose.ui.focus.FocusDirection
import org.w3c.dom.HTMLElement
import org.w3c.dom.events.KeyboardEvent
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.ui.compose.ComposeComposerCard
import io.github.stream29.kodex.app.ui.compose.ComposerCardVariant
import io.github.stream29.kodex.cli.settings.SubmitKey
import kotlinx.browser.document
import kotlinx.browser.window
import org.w3c.dom.HTMLTextAreaElement
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlin.test.*

val browserEditorTest by testSuite {
    test("Enter follows physical shortcut settings and routes soft Send in both modes") {
        val shiftEnter = EditorPolicy(
            enabled = true, readOnly = false, multiline = true, submitKey = SubmitKey.Enter, sendHint = true,
        )
        val enter = shiftEnter.copy(submitKey = SubmitKey.CtrlEnter)
        val keys = listOf(enterEditorKey(), enterEditorKey(modifier = "shift"), enterEditorKey(modifier = "ctrl"))
        assertEquals(
            listOf(EditorEnterAction.Submit, EditorEnterAction.Native, EditorEnterAction.Suppress),
            keys.map { editorEnterAction(it, shiftEnter, composing = false, enterSubmitted = false) },
        )
        assertEquals(
            listOf(EditorEnterAction.Native, EditorEnterAction.Suppress, EditorEnterAction.Submit),
            keys.map { editorEnterAction(it, enter, composing = false, enterSubmitted = false) },
        )
        val softSend = enterEditorKey(code = "")
        assertEquals(EditorEnterAction.Submit, editorEnterAction(softSend, shiftEnter, false, false))
        assertEquals(EditorEnterAction.Submit, editorEnterAction(softSend, enter, false, false))
        // Without sendHint (e.g. non-New-Session editors), codeless Enter keeps the configured mapping.
        assertEquals(EditorEnterAction.Native, editorEnterAction(softSend, enter.copy(sendHint = false), false, false))
        // Rime candidate confirmation arrives with key="Unidentified", code="", keyCode=229, isComposing=false.
        val rimeConfirm = unidentifiedImeKey()
        assertEquals(EditorEnterAction.Native, editorEnterAction(rimeConfirm, shiftEnter, false, false))
        assertEquals(EditorEnterAction.Native, editorEnterAction(rimeConfirm, enter, false, false))
    }

    test("Enter leaves IME confirmation and non-editable fields to the browser") {
        val policy = EditorPolicy(
            enabled = true, readOnly = false, multiline = true, submitKey = SubmitKey.Enter, sendHint = true,
        )
        for (submitKey in SubmitKey.entries) {
            val current = policy.copy(submitKey = submitKey)
            val modifier = if (submitKey == SubmitKey.CtrlEnter) "ctrl" else ""
            val key = enterEditorKey(modifier = modifier)
            assertEquals(EditorEnterAction.Native, editorEnterAction(key, current.copy(enabled = false), false, false))
            assertEquals(EditorEnterAction.Native, editorEnterAction(key, current.copy(readOnly = true), false, false))
            assertEquals(EditorEnterAction.Native, editorEnterAction(key, current, true, false))
            for (composition in listOf("composing", "229")) {
                val imeKey = enterEditorKey(modifier = modifier, composition = composition)
                assertEquals(EditorEnterAction.Native, editorEnterAction(imeKey, current, false, false))
            }
        }
    }

    test("only the scoped textarea hints Send and submits once per Enter key cycle") {
        softWrapInput { input ->
            var policy = EditorPolicy(
                enabled = true, readOnly = false, multiline = true, submitKey = SubmitKey.Enter, sendHint = true,
            )
            val bridge = BrowserEditorBridge()
            val callbacks = mutableListOf<Triple<String, String, Int>>()
            input.onkeydown = { event ->
                bridge.routeEnter(event, input, policy, change = { text, cursor ->
                    callbacks += Triple("change", text, cursor)
                    null
                }, submit = { text, cursor -> callbacks += Triple("submit", text, cursor) })
            }
            input.onkeyup = { if (it.key == "Enter") bridge.releaseEnter() }

            fun configure(sendHint: Boolean) = configureBrowserEditorInteraction(
                input, enabled = true, obscured = false, sendHint = sendHint,
            )
            configure(false)
            assertNull(input.getAttribute("enterkeyhint"))
            configure(true)
            assertEquals("send", input.getAttribute("enterkeyhint"))
            input.value = "Latest draft"
            input.setSelectionRange(6, 6)
            assertFalse(input.dispatchEvent(enterEditorKey(code = "")))
            assertFalse(input.dispatchEvent(enterEditorKey(code = "")))
            assertFalse(input.dispatchEvent(enterEditorKey(code = "", repeat = true)))
            assertEquals(listOf(Triple("change", "Latest draft", 6), Triple("submit", "Latest draft", 6)), callbacks)

            input.dispatchEvent(enterEditorKey(type = "keyup", code = ""))
            assertFalse(input.dispatchEvent(enterEditorKey(code = "")))
            assertEquals(2, callbacks.count { it.first == "submit" })
            input.dispatchEvent(enterEditorKey(type = "keyup", code = ""))
            policy = policy.copy(submitKey = SubmitKey.CtrlEnter)
            assertTrue(input.dispatchEvent(enterEditorKey(code = "Enter")))
            assertEquals(2, callbacks.count { it.first == "submit" })
            assertFalse(input.dispatchEvent(enterEditorKey(code = "")))
            assertEquals(3, callbacks.count { it.first == "submit" })
            input.dispatchEvent(enterEditorKey(type = "keyup", code = ""))
            assertFalse(input.dispatchEvent(enterEditorKey(modifier = "ctrl")))
            assertEquals(4, callbacks.count { it.first == "submit" })
            configure(false)
            assertNull(input.getAttribute("enterkeyhint"))
            bridge.release()
        }
    }

    test("Enter can retry in the next browser turn without keyup") {
        withContext(Dispatchers.Default) {
            softWrapInput { input ->
                val policy = EditorPolicy(
                    enabled = true, readOnly = false, multiline = true, submitKey = SubmitKey.Enter, sendHint = true,
                )
                val bridge = BrowserEditorBridge()
                var submissions = 0
                input.value = "Retry this draft"
                input.onkeydown = { event ->
                    bridge.routeEnter(event, input, policy, change = { _, _ -> null }, submit = { _, _ -> submissions++ })
                }
                try {
                    assertFalse(input.dispatchEvent(enterEditorKey(code = "")))
                    assertFalse(input.dispatchEvent(enterEditorKey(code = "")))
                    assertEquals(1, submissions)

                    suspendCoroutine<Unit> { nextTurn ->
                        window.setTimeout({
                            nextTurn.resume(Unit)
                            null
                        }, 0)
                    }

                    assertFalse(input.dispatchEvent(enterEditorKey(repeat = true)))
                    assertEquals(1, submissions)
                    assertFalse(input.dispatchEvent(enterEditorKey(code = "")))
                    assertEquals(2, submissions)
                } finally {
                    bridge.release()
                }
            }
        }
    }

    test("initial mount focus handle focuses native feedback without autoFocus") {
        withContext(Dispatchers.Default) {
            val ready = CompletableDeferred<Unit>()
            onWasmReady { ready.complete(Unit) }
            withTimeout(10_000) { ready.await() }
            val host = document.createElement("div") as HTMLElement
            host.style.cssText = "position:fixed;left:0;top:0;width:600px;height:200px;z-index:10000"
            document.body!!.appendChild(host)
            var mounted by mutableStateOf(true)
            var requested = false
            try {
                ComposeViewport(host) {
                    MaterialTheme {
                        if (mounted) {
                            val handle = rememberUiEditorFocusHandle()
                            WithUiEditorFocus(handle) {
                                BrowserUiEditor(
                                    text = "", cursorOffset = 0, onChange = { _, _ -> null },
                                    onSubmit = { _, _ -> }, label = "Mount focus regression",
                                    enabled = true, readOnly = false, autoFocus = false,
                                    multiline = true, maximumLines = 2, submitKey = SubmitKey.CtrlEnter,
                                    revision = null,
                                )
                            }
                            SideEffect { if (!requested) requested = handle.requestFocus() }
                        }
                    }
                }
                try {
                    withTimeout(10_000) {
                        while (!requested || !mountEditorFocused(host)) delay(20)
                    }
                } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
                    val input = editorInHost(host, "Mount focus regression")
                    throw AssertionError(
                        "Mount focus: requested=$requested connected=${input?.isConnected} " +
                            "disabled=${input?.disabled} active=${deepActiveElement()?.tagName} " +
                            "windowFocused=${document.hasFocus()}", timeout,
                    )
                }
                assertTrue(requested)
                assertTrue(mountEditorFocused(host))
            } finally {
                mounted = false
                delay(100)
                host.remove()
            }
        }
    }

    test("composer keeps its textarea and does not reclaim native focus after blur or an overlay") {
        withContext(Dispatchers.Default) {
            val ready = CompletableDeferred<Unit>()
            onWasmReady { ready.complete(Unit) }
            withTimeout(10_000) { ready.await() }
            val host = document.createElement("div") as HTMLElement
            val outside = document.createElement("button") as HTMLElement
            host.style.cssText = "position:fixed;left:0;top:0;width:600px;height:200px;z-index:10000"
            document.body!!.appendChild(host)
            document.body!!.appendChild(outside)
            var mounted by mutableStateOf(true)
            var syncReady by mutableStateOf(true)
            var covered by mutableStateOf(false)
            val label = "Composer focus regression"
            try {
                ComposeViewport(host) {
                    MaterialTheme {
                        if (mounted) WithUiEditorSurface {
                            ComposeComposerCard(
                                variant = ComposerCardVariant.Docked,
                                editor = {
                                    BrowserUiEditor(
                                        text = "Retained draft", cursorOffset = 2,
                                        onChange = { _, _ -> null }, onSubmit = { _, _ -> }, label = label,
                                        enabled = true, readOnly = !syncReady, autoFocus = true,
                                        multiline = true, maximumLines = 2, submitKey = SubmitKey.Enter,
                                        revision = 1,
                                    )
                                },
                                trailingAction = if (syncReady) { { Text("Send") } } else null,
                            )
                            if (covered) UiEditorOverlay { Text("Modal") }
                        }
                    }
                }
                suspend fun waitFor(condition: () -> Boolean) = withTimeout(10_000) {
                    while (!condition()) delay(20)
                }
                waitFor { editorInHost(host, label)?.let(::editorHasFocus) == true }
                val input = assertNotNull(editorInHost(host, label))
                input.setSelectionRange(2, 6)
                syncReady = false
                waitFor { editorInHost(host, label)?.readOnly == true }
                assertTrue(editorInHost(host, label) === input)
                assertTrue(editorHasFocus(input))
                assertEquals("Retained draft", input.value)
                assertEquals(2, input.selectionStart)
                assertEquals(6, input.selectionEnd)

                outside.focus()
                syncReady = true
                waitFor { !input.readOnly }
                assertTrue(document.activeElement === outside, "An editor update must not undo native blur.")

                input.focus()
                covered = true
                waitFor { input.disabled }
                outside.focus()
                covered = false
                waitFor { !input.disabled }
                repeat(2) {
                    suspendCoroutine<Unit> { nextFrame -> window.requestAnimationFrame { nextFrame.resume(Unit) } }
                }
                assertTrue(editorInHost(host, label) === input)
                assertTrue(document.activeElement === outside, "Uncovering a mounted editor must not autofocus it again.")
            } finally {
                mounted = false
                delay(100)
                host.remove()
                outside.remove()
            }
        }
    }

    test("vertical focus eligibility preserves ambiguous multiline editing") {
        fun eligible(key: String, multiline: Boolean, value: String, start: Int?, end: Int? = start,
                     scroll: Int = 24, client: Int = 24) =
            shouldBridgeVerticalFocus(key, multiline, value, start, end, scroll, client)
        for (key in listOf("ArrowUp", "ArrowDown")) {
            assertTrue(eligible(key, true, "", 0))
            for (cursor in 0..3) assertTrue(eligible(key, false, "abc", cursor))
            assertFalse(eligible(key, false, "abc", null))
            assertFalse(eligible(key, true, "abc", 0, 3))
            for (value in listOf("a\nb", "a\rb", "a\r\nb")) {
                for (cursor in listOf(0, value.length)) assertFalse(eligible(key, true, value, cursor))
            }
            for (cursor in 0..3) assertFalse(eligible(key, true, "abc", cursor, scroll = 48))
            assertFalse(eligible(key, true, "abc", 1))
        }
        assertTrue(eligible("ArrowUp", true, "abc", 0))
        assertTrue(eligible("ArrowDown", true, "abc", 3))
        assertFalse(eligible("ArrowUp", true, "abc", 3))
        assertFalse(eligible("ArrowDown", true, "abc", 0))
        assertTrue(eligible("ArrowUp", true, "abc", 0, scroll = 26))
        assertFalse(eligible("ArrowUp", true, "abc", 0, scroll = 27))
        assertTrue(eligible("ArrowDown", true, "abc", 3, scroll = 48, client = 0))
        assertFalse(eligible("ArrowLeft", false, "", 0))
    }
    test("DOM vertical keys bridge only eligible selections and return focus to canvas on success") {
        verticalFocusDom { input, canvas ->
            val bridge = BrowserEditorBridge()
            val moves = mutableListOf<FocusDirection>()
            var multiline = true
            var succeeds = true
            input.onkeydown = { event -> bridge.routeVerticalFocus(event, input, multiline) {
                moves += it; succeeds
            } }
            fun dispatch(key: String, value: String, start: Int, end: Int = start, expected: Boolean) {
                input.value = value
                val normalizedValue = input.value
                input.setSelectionRange(start, end)
                input.focus()
                val count = moves.size
                val event = verticalEditorKey(key)
                assertEquals(!expected, input.dispatchEvent(event))
                assertEquals(expected, event.defaultPrevented)
                assertEquals(count + if (expected) 1 else 0, moves.size)
                assertEquals(if (expected) canvas else input, document.activeElement)
                assertEquals(normalizedValue, input.value)
                assertEquals(start, input.selectionStart)
                assertEquals(end, input.selectionEnd)
                if (expected) assertEquals(if (key == "ArrowUp") FocusDirection.Up else FocusDirection.Down, moves.last())
            }
            for (key in listOf("ArrowUp", "ArrowDown")) {
                dispatch(key, "", 0, expected = true)
                multiline = false
                for (cursor in 0..3) dispatch(key, "abc", cursor, expected = true)
                multiline = true
                dispatch(key, "abc", if (key == "ArrowUp") 0 else 3, expected = true)
                dispatch(key, "abc", 1, expected = false)
                dispatch(key, "abc", if (key == "ArrowUp") 3 else 0, expected = false)
                dispatch(key, "abc", 0, 3, expected = false)
                for (value in listOf("a\nb", "a\rb")) {
                    dispatch(key, value, 0, expected = false)
                    dispatch(key, value, value.length, expected = false)
                }
                input.wrap = "soft"
                syncOverlayElement(input, singleLine = false, adaptive = false, maximumLines = 1)
                input.value = "x".repeat(200)
                assertTrue(input.scrollHeight > input.clientHeight + 2)
                dispatch(key, input.value, if (key == "ArrowUp") 0 else input.value.length, expected = false)
            }
            input.value = ""
            input.setSelectionRange(0, 0)
            input.focus()
            succeeds = false
            val count = moves.size
            val event = verticalEditorKey("ArrowDown")
            assertTrue(input.dispatchEvent(event))
            assertFalse(event.defaultPrevented)
            assertEquals(count + 1, moves.size)
            assertEquals(input, document.activeElement)
            assertEquals(0, input.selectionStart)
            assertEquals(0, input.selectionEnd)
        }
    }
    test("DOM vertical keys preserve modifiers composition and already consumed events") {
        verticalFocusDom { input, _ ->
            val bridge = BrowserEditorBridge()
            var moves = 0
            input.onkeydown = { event -> bridge.routeVerticalFocus(event, input, true) { moves++; true } }
            input.focus()
            for (key in listOf("ArrowUp", "ArrowDown")) {
                for (modifier in listOf("shift", "ctrl", "alt", "meta", "composing", "229")) {
                    val event = verticalEditorKey(key, modifier)
                    assertTrue(input.dispatchEvent(event))
                    assertFalse(event.defaultPrevented)
                }
                bridge.composing = true
                assertTrue(input.dispatchEvent(verticalEditorKey(key)))
                bridge.composing = false
                val consumed = verticalEditorKey(key)
                consumed.preventDefault()
                input.dispatchEvent(consumed)
            }
            assertEquals(0, moves)
            assertEquals(input, document.activeElement)
            assertEquals("", input.value)
        }
    }
    test("adaptive overflow starts strictly above the six line cap") {
        for (height in listOf(0, 24, 120, 143, 144)) assertEquals("hidden", adaptiveOverflowY(height, 144))
        for (height in listOf(145, 168, 240)) assertEquals("auto", adaptiveOverflowY(height, 144))
    }
    test("single line scrolls horizontally without wrapping or visible scrollbars") {
        softWrapInput { input ->
            input.wrap = "off"
            input.value = "token".repeat(100)
            syncOverlayElement(input, singleLine = true, adaptive = false, maximumLines = 1)
            assertEquals("pre", input.style.whiteSpace)
            assertEquals("normal", input.style.getPropertyValue("overflow-wrap"))
            assertEquals("normal", input.style.getPropertyValue("word-break"))
            assertEquals("none", input.style.getPropertyValue("scrollbar-width"))
            assertEquals("auto", input.style.getPropertyValue("overflow-x"))
            assertEquals("hidden", input.style.getPropertyValue("overflow-y"))
            assertEquals(24.0, measureEditorHeight(input))
            assertTrue(input.scrollWidth > input.clientWidth)
            input.scrollLeft = 100.0
            assertTrue(input.scrollLeft > 0)
        }
    }
    test("long tokens wrap without changing text or selection and adaptive height shrinks") {
        softWrapInput { input ->
            input.wrap = "soft"
            syncOverlayElement(input, singleLine = false, adaptive = true, maximumLines = 6)
            for (text in listOf("https://example.test/" + "x".repeat(80), "/path/".repeat(30), "a".repeat(200))) {
                input.value = text
                input.setSelectionRange(2, text.length)
                val height = measureAdaptiveEditorHeight(input, 6)
                input.style.height = "${height}px"
                assertTrue(height > 24.0)
                assertTrue(input.scrollWidth <= input.clientWidth)
                assertEquals(text, input.value)
                assertEquals(2, input.selectionStart)
                assertEquals(text.length, input.selectionEnd)
            }
            for (lines in listOf(1, 2, 5, 6, 7, 10, 6, 3, 1)) {
                input.value = List(lines) { "x" }.joinToString("\n")
                val height = measureAdaptiveEditorHeight(input, 6)
                input.style.height = "${height}px"
                assertEquals(24.0 * minOf(lines, 6), height)
                assertEquals(if (lines > 6) "auto" else "hidden", input.style.getPropertyValue("overflow-y"))
                syncOverlayElement(input, singleLine = false, adaptive = true, maximumLines = 6)
                assertEquals(if (lines > 6) "auto" else "hidden", input.style.getPropertyValue("overflow-y"))
            }
        }
    }

    test("kodex-dom-fonts-updated remeasures adaptive editor without recreating textarea or losing focus, selection, or draft") {
        withContext(Dispatchers.Default) {
            val ready = CompletableDeferred<Unit>()
            onWasmReady { ready.complete(Unit) }
            withTimeout(10_000) { ready.await() }
            val host = document.createElement("div") as HTMLElement
            host.style.cssText = "position:fixed;left:0;top:0;width:190px;height:260px;z-index:10000"
            document.body!!.appendChild(host)
            var mounted by mutableStateOf(true)
            var changeCalls = 0
            val draft = "i".repeat(28)
            val label = "Async font remeasure regression"
            try {
                ComposeViewport(host) {
                    MaterialTheme {
                        if (mounted) {
                            CompositionLocalProvider(LocalAdaptiveEditor provides true) {
                                BrowserUiEditor(
                                    text = draft,
                                    cursorOffset = 2,
                                    onChange = { _, _ -> changeCalls++; null },
                                    onSubmit = { _, _ -> },
                                    label = label,
                                    enabled = true,
                                    readOnly = false,
                                    autoFocus = true,
                                    multiline = true,
                                    maximumLines = 4,
                                    submitKey = SubmitKey.Enter,
                                    revision = 7L,
                                )
                            }
                        }
                    }
                }
                suspend fun waitFor(condition: () -> Boolean) = withTimeout(10_000) {
                    while (!condition()) delay(20)
                }
                waitFor { editorInHost(host, label)?.let(::editorHasFocus) == true }
                val input = assertNotNull(editorInHost(host, label))
                // Wait for initial adaptive measurement to settle on 1 line with narrow sans-serif 'i'.
                waitFor { editorCssHeight(input) in 20.0..30.0 }
                val initialHeight = editorCssHeight(input)
                input.setSelectionRange(2, 8)
                repeat(2) {
                    suspendCoroutine<Unit> { nextFrame -> window.requestAnimationFrame { nextFrame.resume(Unit) } }
                }
                val changeCallsBeforeFontEvent = changeCalls
                assertEquals("16px", input.style.fontSize)
                assertEquals("24px", input.style.lineHeight)
                assertEquals("400", input.style.fontWeight)

                // Simulate wider glyph metrics arriving via async DOM font swap without altering width or value.
                input.style.fontFamily = "monospace"
                assertTrue(measureEditorHeight(input) > initialHeight + 10.0)
                dispatchDomFontsUpdatedEvent()
                waitFor { editorCssHeight(input) > initialHeight + 10.0 }

                assertTrue(editorInHost(host, label) === input, "Font update must never recreate the textarea.")
                assertTrue(editorHasFocus(input), "Font update remeasure must preserve native focus.")
                assertEquals(draft, input.value)
                assertEquals(2, input.selectionStart)
                assertEquals(8, input.selectionEnd)
                assertEquals(changeCallsBeforeFontEvent, changeCalls)
                assertEquals("16px", input.style.fontSize)
                assertEquals("24px", input.style.lineHeight)
                assertEquals("400", input.style.fontWeight)

                // Unmount and confirm dispatching the event after dispose does not throw.
                mounted = false
                waitFor { editorInHost(host, label) == null }
                dispatchDomFontsUpdatedEvent()
            } finally {
                mounted = false
                delay(100)
                host.remove()
            }
        }
    }

    test("adaptive editor mounts, preserves Chinese draft/selection, and remeasures when document.fonts is missing") {
        withContext(Dispatchers.Default) {
            val ready = CompletableDeferred<Unit>()
            onWasmReady { ready.complete(Unit) }
            withTimeout(10_000) { ready.await() }
            val host = document.createElement("div") as HTMLElement
            host.style.cssText = "position:fixed;left:0;top:0;width:240px;height:240px;z-index:10000"
            document.body!!.appendChild(host)
            var mounted by mutableStateOf(true)
            val label = "Null document.fonts regression"
            val draft = "你好世界\n异步字体缺失兼容测试"
            val savedFonts = stubMissingDocumentFonts()
            try {
                assertNull(browserEditorFontEvents(), "browserEditorFontEvents() must return null when document.fonts is absent.")
                ComposeViewport(host) {
                    MaterialTheme {
                        if (mounted) {
                            CompositionLocalProvider(LocalAdaptiveEditor provides true) {
                                BrowserUiEditor(
                                    text = draft,
                                    cursorOffset = 4,
                                    onChange = { _, _ -> null },
                                    onSubmit = { _, _ -> },
                                    label = label,
                                    enabled = true,
                                    readOnly = false,
                                    autoFocus = true,
                                    multiline = true,
                                    maximumLines = 4,
                                    submitKey = SubmitKey.CtrlEnter,
                                    revision = 3L,
                                )
                            }
                        }
                    }
                }
                withTimeout(10_000) {
                    while (editorInHost(host, label)?.let(::editorHasFocus) != true) delay(20)
                }
                val input = assertNotNull(editorInHost(host, label))
                input.setSelectionRange(1, 4)
                dispatchDomFontsUpdatedEvent()
                repeat(2) {
                    suspendCoroutine<Unit> { nextFrame -> window.requestAnimationFrame { nextFrame.resume(Unit) } }
                }
                assertTrue(editorInHost(host, label) === input)
                assertEquals(draft, input.value)
                assertEquals(1, input.selectionStart)
                assertEquals(4, input.selectionEnd)
            } finally {
                mounted = false
                delay(100)
                restoreDocumentFonts(savedFonts)
                host.remove()
            }
        }
    }
}

private inline fun softWrapInput(block: (HTMLTextAreaElement) -> Unit) {
    val input = document.createElement("textarea") as HTMLTextAreaElement
    input.style.cssText = "box-sizing:border-box;width:120px;height:24px;resize:none;" +
        "font:16px/24px monospace;padding:0;border:0"
    document.body!!.appendChild(input)
    try { block(input) } finally { input.remove() }
}

private fun verticalFocusDom(block: (HTMLTextAreaElement, HTMLElement) -> Unit) {
    val host = document.createElement("div") as HTMLElement
    val canvas = document.createElement("canvas") as HTMLElement
    canvas.tabIndex = 0
    host.appendChild(canvas)
    document.body!!.appendChild(host)
    val input = document.createElement("textarea") as HTMLTextAreaElement
    input.style.cssText = "width:120px;height:24px;font:16px/24px monospace;padding:0;border:0"
    host.appendChild(input)
    try { block(input, canvas) } finally { input.onkeydown = null; host.remove() }
}

private fun verticalEditorKey(key: String, modifier: String = ""): KeyboardEvent = js("""new KeyboardEvent(
    "keydown", {key, code:key, bubbles:true, cancelable:true,
        shiftKey:modifier === "shift", ctrlKey:modifier === "ctrl", altKey:modifier === "alt",
        metaKey:modifier === "meta", isComposing:modifier === "composing", keyCode:modifier === "229" ? 229 : 0}
)""")

private fun enterEditorKey(
    modifier: String = "", composition: String = "", code: String = "Enter", type: String = "keydown",
    repeat: Boolean = false,
): KeyboardEvent = js("""new KeyboardEvent(type, {
    key: "Enter", code, bubbles: true, cancelable: true, repeat,
    shiftKey: modifier === "shift", ctrlKey: modifier === "ctrl",
    isComposing: composition === "composing", keyCode: composition === "229" ? 229 : 13
})""")

private fun unidentifiedImeKey(): KeyboardEvent = js("""new KeyboardEvent("keydown", {
    key: "Unidentified", code: "", bubbles: true, cancelable: true, isComposing: false, keyCode: 229
})""")

private fun mountEditorFocused(host: HTMLElement): Boolean =
    editorInHost(host, "Mount focus regression")?.let(::editorHasFocus) == true

private fun editorHasFocus(input: HTMLTextAreaElement): Boolean =
    js("input.getRootNode().activeElement === input")

private fun editorCssHeight(input: HTMLTextAreaElement): Double =
    js("input.getBoundingClientRect().height")

private fun dispatchDomFontsUpdatedEvent(): Unit = js("""{
    const evt = typeof CustomEvent === "function"
        ? new CustomEvent("kodex-dom-fonts-updated", { detail: { family: "Kodex Browser SC" } })
        : new Event("kodex-dom-fonts-updated");
    window.dispatchEvent(evt);
}""")

private fun stubMissingDocumentFonts(): kotlin.js.JsAny = js("""(() => {
    const hadOwn = Object.prototype.hasOwnProperty.call(document, "fonts");
    const descriptor = hadOwn ? Object.getOwnPropertyDescriptor(document, "fonts") : null;
    Object.defineProperty(document, "fonts", { value: undefined, configurable: true, writable: true });
    return { hadOwn, descriptor };
})()""")

private fun restoreDocumentFonts(saved: kotlin.js.JsAny): Unit = js("""{
    if (saved.hadOwn && saved.descriptor) {
        Object.defineProperty(document, "fonts", saved.descriptor);
    } else {
        delete document.fonts;
    }
}""")

private fun editorInHost(host: HTMLElement, label: String): HTMLTextAreaElement? = js("""(() => {
    function find(root) {
        for (const e of root.querySelectorAll('*')) {
            if (e.tagName === 'TEXTAREA' && e.getAttribute('aria-label') === label) return e;
            const nested = e.shadowRoot && find(e.shadowRoot);
            if (nested) return nested;
        }
        return null;
    }
    return find(host);
})()""")
