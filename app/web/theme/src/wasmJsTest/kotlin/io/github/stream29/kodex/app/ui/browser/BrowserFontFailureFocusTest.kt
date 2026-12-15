@file:OptIn(
    androidx.compose.ui.ExperimentalComposeUiApi::class,
    androidx.compose.ui.InternalComposeUiApi::class,
    androidx.compose.runtime.InternalComposeApi::class,
    kotlin.js.ExperimentalWasmJsInterop::class,
)

package io.github.stream29.kodex.app.ui.browser

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import de.infix.testBalloon.framework.core.testSuite
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.await
import kotlinx.coroutines.withContext
import kotlin.test.assertEquals
import kotlin.test.assertTrue

val browserFontFailureFocusTest by testSuite {
    test("font failure offers Retry as the only keyboard stop and preserves selectable diagnostics") {
        withContext(Dispatchers.Default) {
            awaitSkiko.await<JsAny?>()
            val failure = BrowserFontState.Failed(1, IllegalStateException("Font unavailable"))
            var retries = 0
            val scene = ImageComposeScene(560, 320, coroutineContext = Dispatchers.Unconfined) {
                BrowserThemeScaffold(failure, { retries++ }) { error("Unexpected ready state") }
            }
            try {
                var frame = 0L
                fun render() {
                    Snapshot.sendApplyNotifications()
                    scene.render(++frame * 16_666_667).close()
                }
                fun press(key: Key) {
                    scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyDown))
                    scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyUp))
                    render()
                }
                fun focused() = scene.semanticsOwners.single().unmergedRootSemanticsNode.flattened()
                    .single { it.config.getOrNull(SemanticsProperties.Focused) == true }
                repeat(3) { render() }
                val retry = focused()
                assertTrue(retry.flattened().any { node ->
                    node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == "Retry font loading" } == true
                })
                press(Key.Tab)
                assertEquals(retry.id, focused().id)
                press(Key.DirectionDown)
                assertEquals(retry.id, focused().id)
                press(Key.Enter)
                assertEquals(1, retries)
                val diagnostic = scene.semanticsOwners.single().unmergedRootSemanticsNode.flattened().single { node ->
                    node.config.getOrNull(SemanticsProperties.Text)?.any { "Font unavailable" in it.text } == true
                }
                val point = diagnostic.boundsInWindow.center
                val down = PointerButtons(isPrimaryPressed = true)
                scene.sendPointerEvent(PointerEventType.Press, point, buttons = down, button = PointerButton.Primary)
                val end = point.copy(x = point.x + 36f)
                scene.sendPointerEvent(PointerEventType.Move, end, buttons = down)
                scene.sendPointerEvent(PointerEventType.Release, end, buttons = PointerButtons(), button = PointerButton.Primary)
                render()
                assertTrue(focused().flattened().any { it.id == diagnostic.id })
                press(Key.Tab)
                assertEquals(retry.id, focused().id)
            } finally {
                scene.close()
            }
        }
    }
}

private fun SemanticsNode.flattened(): List<SemanticsNode> = listOf(this) + children.flatMap { it.flattened() }
