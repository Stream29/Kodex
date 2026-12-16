@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.app.ui

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.ui.compose.SceneFocusHost
import io.github.stream29.kodex.app.ui.compose.SceneFocusScope
import io.github.stream29.kodex.app.ui.compose.copyRegistrationFallback
import kotlinx.browser.document
import kotlinx.browser.window
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.w3c.dom.HTMLElement
import org.w3c.dom.HTMLTextAreaElement
import kotlin.js.js
import kotlin.test.*

val browserEditorFocusLifecycleTest by testSuite {
    test("mount and retry frames yield to another editor or a newer scene intent") {
        withContext(Dispatchers.Default) {
            val host = SceneFocusHost(null)
            val scene = SceneFocusScope(host, root = true)
            host.enter(scene)
            val other = document.createElement("textarea") as HTMLTextAreaElement
            document.body!!.appendChild(other)
            try {
                for (retry in listOf(false, true)) {
                    for (move in listOf("none", "another editor", "scene input", "covered")) {
                        other.blur()
                        val input = document.createElement("textarea") as HTMLTextAreaElement
                        val bridge = BrowserEditorBridge(scene)
                        try {
                            if (retry) {
                                bridge.bindFocus { if (it) bridge.focusNative(input) }
                                bridge.composeFocus(true)
                            } else {
                                bridge.focus(input, requested = true)
                            }
                            document.body!!.appendChild(input)
                            when (move) {
                                "another editor" -> other.focus()
                                "scene input" -> host.advance()
                                "covered" -> bridge.deactivate()
                            }
                            awaitEditorFocusFrame()
                            bridge.focus(input, requested = !retry)
                            assertEquals(move == "none", deepActiveElement() === input, "retry=$retry move=$move")
                            if (move == "another editor") assertTrue(deepActiveElement() === other)
                        } finally {
                            bridge.release()
                            input.remove()
                        }
                    }
                }
            } finally {
                host.exit(scene)
                other.remove()
            }
        }
    }

    test("window blur keeps the editor, page blur clears only the original Compose owner") {
        withContext(Dispatchers.Default) {
            val container = document.createElement("div") as HTMLElement
            val canvas = document.createElement("canvas") as HTMLElement
            canvas.tabIndex = 0
            val input = document.createElement("textarea") as HTMLTextAreaElement
            container.appendChild(canvas)
            container.appendChild(input)
            document.body!!.appendChild(container)
            val bridge = BrowserEditorBridge()
            var clears = 0
            try {
                input.focus()
                bridge.composeFocus(true)
                bridge.nativeBlur(input, windowFocused = false) { clears++ }
                awaitEditorFocusFrame()
                assertTrue(bridge.composeFocused && deepActiveElement() === input)
                assertEquals(0, clears)

                input.onblur = { bridge.nativeBlur(input) { clears++ } }
                canvas.focus()
                assertEquals(0, clears, "blur must not synchronously clear a focus transfer")
                bridge.composeFocus(false)
                awaitEditorFocusFrame()
                assertEquals(0, clears, "a new Compose target already owns focus")
                input.focus()
                bridge.composeFocus(true)
                canvas.focus()
                bridge.focus(input, requested = false)
                awaitEditorFocusFrame()
                assertEquals(1, clears)
                assertTrue(deepActiveElement() === canvas)
            } finally {
                input.onblur = null
                bridge.release()
                container.remove()
            }
        }
    }

    test("a newer scene intent cancels a pending canvas handoff") {
        withContext(Dispatchers.Default) {
            val container = document.createElement("div") as HTMLElement
            val input = document.createElement("textarea") as HTMLTextAreaElement
            val canvas = document.createElement("canvas") as HTMLElement
            canvas.tabIndex = 0
            container.appendChild(canvas)
            container.appendChild(input)
            document.body!!.appendChild(container)
            val host = SceneFocusHost(null)
            val scene = SceneFocusScope(host, root = true)
            host.enter(scene)
            val bridge = BrowserEditorBridge(scene)
            try {
                input.focus()
                bridge.restoreCanvasAfterFocusChange(input)
                host.advance()
                awaitEditorFocusTimeout()
                assertTrue(deepActiveElement() === input)
                bridge.restoreCanvasAfterFocusChange(input)
                awaitEditorFocusTimeout()
                assertTrue(deepActiveElement() === canvas)
            } finally {
                bridge.release()
                host.exit(scene)
                container.remove()
            }
        }
    }

    test("registration fallback restores the deep shadow owner unless copy moved focus") {
        val container = document.createElement("div") as HTMLElement
        val other = document.createElement("button") as HTMLElement
        document.body!!.appendChild(other)
        document.body!!.appendChild(container)
        try {
            val canvas = shadowCanvas(container)
            canvas.focus()
            assertTrue(document.activeElement === container && deepActiveElement() === canvas)
            assertTrue(copyRegistrationFallback("example") {
                val field = assertIs<HTMLTextAreaElement>(deepActiveElement())
                assertEquals("example", field.value)
                assertEquals(0, field.selectionStart)
                assertEquals(field.value.length, field.selectionEnd)
                true
            })
            assertTrue(deepActiveElement() === canvas)
            assertFalse(copyRegistrationFallback("example") { other.focus(); false })
            assertTrue(deepActiveElement() === other)
        } finally {
            other.remove()
            container.remove()
        }
    }
}

private suspend fun awaitEditorFocusTimeout() {
    val ready = CompletableDeferred<Unit>()
    val token = window.setTimeout({ ready.complete(Unit); null }, 0)
    try { withTimeout(10_000) { ready.await() } } finally { window.clearTimeout(token) }
}

private suspend fun awaitEditorFocusFrame() {
    val ready = CompletableDeferred<Unit>()
    val token = window.requestAnimationFrame { ready.complete(Unit) }
    try { withTimeout(10_000) { ready.await() } } finally { window.cancelAnimationFrame(token) }
}

private fun shadowCanvas(container: HTMLElement): HTMLElement = js("""{
    const root = container.attachShadow({mode: 'open'});
    const canvas = document.createElement('canvas');
    canvas.tabIndex = 0;
    root.appendChild(canvas);
    return canvas;
}""")
