package io.github.stream29.kodex.app.ui.compose

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.app.agent.contract.*
import io.github.stream29.kodex.app.ui.*
import io.github.stream29.kodex.cli.agent.UserInputFocusTarget
import io.github.stream29.kodex.tool.requestuserinput.*
import kotlinx.browser.document
import kotlinx.browser.window
import kotlinx.coroutines.suspendCancellableCoroutine
import org.w3c.dom.HTMLElement
import org.w3c.dom.HTMLTextAreaElement
import kotlin.coroutines.resume
import kotlin.test.*

val webAskFocusTest by testSuite {
    val pending = RequestUserInputState.Pending(
        AskId(1), RequestUserInputArgs(listOf(RequestUserInputQuestion("q", "", "?"))),
        mapOf("q" to RequestUserInputDraftAnswer.FreeForm("yes")),
    )
    test("an older option retry cannot overtake the same target or a newer edit, cover or scene") {
        val host = SceneFocusHost(null)
        val scene = SceneFocusScope(host)
        host.enter(scene)
        var revision = 1L
        var obscured = false
        val target = UserInputFocusTarget.Option(0)
        val focus = ComposeUserInputFocus(emptyList(), target, scene, { revision }, { obscured })
        val initial = assertNotNull(focus.pending)
        focus.request(target)
        assertFalse(focus.retry(initial))
        val second = assertNotNull(focus.pending)
        assertTrue(focus.retry(second))
        revision++
        assertFalse(focus.retry(second))
        focus.request(target)
        val third = assertNotNull(focus.pending)
        assertEquals(2L, third.revision)
        obscured = true
        assertFalse(focus.retry(third))
        obscured = false
        val overlay = SceneFocusScope(host)
        host.enter(overlay)
        host.exit(overlay)
        assertFalse(focus.retry(third))
    }
    test("editable completion preserves typing but a superseding focus or scene cancels frozen return") {
        val host = SceneFocusHost(null)
        val scene = SceneFocusScope(host)
        host.enter(scene)
        var live: RequestUserInputState = pending
        val editing = WebAskFocus(scene) { live }
        editing.focusChanged(true)
        host.advance()
        live = RequestUserInputState.Idle
        editing.focusChanged(false)
        assertTrue(editing.depart() && editing.canReturn())
        live = pending
        assertFalse(editing.canReturn())
        val submitting = WebAskFocus(scene) { live }
        submitting.submit { live = pending.copy(submission = RequestUserInputSubmissionState.Submitting) }
        submitting.focusChanged(false)
        assertFalse(submitting.depart())
        live = RequestUserInputState.Idle
        assertTrue(submitting.depart() && submitting.canReturn())
        host.advance()
        assertFalse(submitting.canReturn())
        live = pending
        val blur = WebAskFocus(scene) { live }
        blur.focusChanged(true)
        host.revoke()
        live = RequestUserInputState.Idle
        assertFalse(blur.depart())
    }
    test("a mounted editable or submitted Ask survives reconnect but not an overlay") {
        val host = SceneFocusHost(null)
        val scene = SceneFocusScope(host)
        host.enter(scene)
        for (submitted in listOf(false, true)) for (obscured in listOf(false, true)) {
            val owner = WebAskFocusOwner()
            var live: RequestUserInputState = pending
            val ask = WebAskFocus(scene) { live }
            owner.mount(ask)
            owner.update(obscured = false, ready = true)
            ask.focusChanged(true)
            if (submitted) ask.submit { live = pending.copy(submission = RequestUserInputSubmissionState.Accepted) }
            owner.update(obscured, ready = false)
            assertSame(ask, owner.mountedAsk)
            owner.update(obscured = false, ready = true)
            live = RequestUserInputState.Idle
            owner.unmount(ask)
            assertEquals(!obscured, owner.consume(ask) && ask.canReturn())
            assertFalse(owner.consume(ask))
        }
    }
    test("native editor hands a connected textarea to canvas across a Compose generation change") {
        val container = document.createElement("div") as HTMLElement
        val canvas = document.createElement("canvas") as HTMLElement
        canvas.tabIndex = 0
        val input = document.createElement("textarea") as HTMLTextAreaElement
        input.className = "kodex-browser-editor"
        container.appendChild(canvas)
        container.appendChild(input)
        document.body!!.appendChild(container)
        val host = BrowserFocusHost(container) { null }
        val scene = SceneFocusScope(host.scenes)
        val bridge = BrowserEditorBridge(scene)
        try {
            host.mount()
            host.scenes.enter(scene)
            input.focus()
            assertSame(input, deepActiveElement())
            bridge.composeFocus(true)
            bridge.rememberCanvasForRelease(input)
            val generation = host.revocationGeneration
            bridge.transferFocus(input) {
                bridge.composeFocus(false)
                host.scenes.advance()
                true
            }
            assertEquals(generation, host.revocationGeneration)
            assertSame(canvas, deepActiveElement())
            bridge.focus(input, requested = true)
            bridge.focus(input, requested = false)
            suspendCancellableCoroutine<Unit> { continuation ->
                val frame = window.requestAnimationFrame { continuation.resume(Unit) }
                continuation.invokeOnCancellation { window.cancelAnimationFrame(frame) }
            }
            assertSame(canvas, deepActiveElement())
            input.focus()
            bridge.rememberCanvasForRelease(input)
            input.remove()
            bridge.release()
            assertSame(canvas, deepActiveElement())
        } finally {
            bridge.release()
            host.close()
            container.remove()
        }
    }
}
