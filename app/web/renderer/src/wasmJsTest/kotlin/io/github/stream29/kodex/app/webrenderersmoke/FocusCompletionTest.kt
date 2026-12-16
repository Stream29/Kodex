@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, androidx.compose.ui.InternalComposeUiApi::class,
    kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.scene.ComposeScenePointer
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.ComposeViewport
import androidx.compose.ui.window.LocalActiveClipEventsTarget
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.app.ui.*
import io.github.stream29.kodex.app.ui.compose.*
import io.github.stream29.kodex.cli.history.HistoryItemContent
import io.github.stream29.kodex.cli.settings.SubmitKey
import io.github.stream29.kodex.cli.settings.ToolWindowSide
import io.github.stream29.kodex.openai.ContentItem
import kotlinx.browser.document
import kotlinx.coroutines.*
import org.jetbrains.skiko.wasm.onWasmReady
import org.w3c.dom.HTMLElement
import org.w3c.dom.events.KeyboardEvent
import org.w3c.dom.pointerevents.PointerEvent as NativePointerEvent
import kotlin.js.js
import kotlin.test.*
import kotlin.time.Duration

val focusCompletionTest by testSuite {
    test("cancelled selection does not leave a keyboard stop") { offscreenTest {
        val scene = OffscreenScene.create {
            CompactTextButton({}, Modifier.sceneFocusAnchor()) { Text("Before") }
            KodexSelectionContainer { Text("Selectable") }
            CompactTextButton({}) { Text("After") }
        }
        try {
            scene.settle { scene.overlayTextFocused("Before") }
            val point = scene.text("Selectable").boundsInWindow.center
            fun finger(down: Boolean) = ComposeScenePointer(
                id = PointerId(1L), position = point, pressed = down, type = PointerType.Touch,
            )
            scene.scene.sendPointerEvent(PointerEventType.Press, pointers = listOf(finger(true)))
            scene.scene.sendPointerEvent(PointerEventType.Release, pointers = listOf(finger(false)),
                nativeEvent = NativePointerEvent("pointercancel"))
            scene.click("Before")
            scene.settle { scene.overlayTextFocused("Before") }
            scene.key(Key.Tab)
            scene.settle { scene.overlayTextFocused("After") }
        } finally { scene.close() }
    } }

    test("selection follows the asymmetric corners of a user bubble") { offscreenTest {
        val message = "Select this user message"
        val item = testMessageHistoryItem(0, StableUserMessage(listOf(ContentItem.InputText(message))), Duration.ZERO)
        var primary = Color.Unspecified
        val scene = OffscreenScene.create {
            UiTheme {
                primary = MaterialTheme.colorScheme.primary
                HistoryItemContent(item, rememberComposeHistoryItemRenderer())
            }
        }
        try {
            scene.settle { scene.hasText(message) }
            repeat(2) { scene.click(message) }
            scene.settle { scene.overlayTextFocused(message) }
            val bubble = scene.nodes().single {
                it.config.getOrNull(SemanticsProperties.TestTag) == "history-user-bubble"
            }.boundsInWindow
            val top = bubble.top.toInt()
            val bottom = bubble.bottom.toInt() - 1
            val x = bubble.right.toInt() - 6
            assertTrue(primary in scene.pixels(bubble.center.x.toInt(), top..top + 1))
            assertFalse(primary in scene.pixels(x, top..top + 1), "16dp upper corner must curve away")
            assertTrue(primary in scene.pixels(x, bottom - 1..bottom), "4dp lower corner must reach the edge")
        } finally { scene.close() }
    } }

    test("dropdown exit keeps the underlying ring suppressed until physical disposal") { offscreenTest {
        var open by mutableStateOf(false)
        lateinit var root: SceneFocusScope
        lateinit var menu: SceneFocusScope
        var primary = Color.Unspecified
        val scene = OffscreenScene.create {
            root = checkNotNull(LocalSceneFocusScope.current)
            primary = MaterialTheme.colorScheme.primary
            CompactTextButton({}, Modifier.sceneFocusAnchor()) { Text("Background") }
            Box(Modifier.padding(start = 200.dp)) {
                EditorDropdownMenu(open, { open = false }) {
                    menu = checkNotNull(LocalSceneFocusScope.current)
                    CompactTextButton({}, Modifier.sceneFocusAnchor(open), enabled = open) { Text("Choice") }
                }
            }
        }
        try {
            scene.settle { scene.overlayTextFocused("Background") }
            val bounds = scene.text("Background").boundsInWindow
            fun ring() = primary in scene.pixels(bounds.center.x.toInt(),
                (bounds.top.toInt() - 12)..(bounds.top.toInt() - 1))
            assertTrue(ring())
            open = true
            scene.settle { scene.hasText("Choice") && scene.overlayTextFocused("Choice") }
            open = false
            var exitingFrames = 0
            withTimeout(3_000) {
                while (scene.hasText("Choice")) {
                    val visible = ring()
                    if (scene.hasText("Choice") && !menu.enabled) {
                        assertTrue(menu.isTop && !root.isTop)
                        assertFalse(visible)
                        exitingFrames++
                    }
                    delay(1)
                }
            }
            assertTrue(exitingFrames > 0)
            scene.settle { root.isTop && scene.overlayTextFocused("Background") }
            assertTrue(ring())
        } finally { scene.close() }
    } }

    test("empty dropdown leaves Up and Down to Material") { offscreenTest {
        lateinit var manager: FocusManager
        lateinit var menu: SceneFocusScope
        val scene = OffscreenScene.create {
            EditorDropdownMenu(true, {}) {
                manager = LocalFocusManager.current
                menu = checkNotNull(LocalSceneFocusScope.current)
                CompactTextButton({}) { Text("First") }
                CompactTextButton({}) { Text("Last") }
            }
        }
        try {
            scene.settle { scene.hasText("Last") }
            for ((key, label) in listOf(Key.DirectionDown to "First", Key.DirectionUp to "Last")) {
                manager.clearFocus(force = true)
                assertFalse(menu.hasFocus)
                assertTrue(scene.key(key))
                scene.settle { scene.overlayTextFocused(label) }
            }
        } finally { scene.close() }
    } }

    test("html hands the first navigation key to the canvas") { inFocusViewport {
        manager.clearFocus()
        canvas.blur()
        val html = document.documentElement as HTMLElement
        val old = html.getAttribute("tabindex")
        try {
            html.setAttribute("tabindex", "-1")
            html.focus()
            assertTrue(deepActiveElement() === html)
            val key = focusTab()
            html.dispatchEvent(key)
            assertTrue(key.defaultPrevented && safe && deepActiveElement() === canvas)
        } finally {
            if (old == null) html.removeAttribute("tabindex") else html.setAttribute("tabindex", old)
        }
    } }

    test("Tab from the private password input returns to the canvas and visible button") { inFocusViewport {
        val input = focusPassword()
        input.dispatchEvent(focusTab())
        await("Tab to visible safe anchor") { !input.isConnected && safe && deepActiveElement() === canvas }
        assertTrue(host.allowsRecovery)
        checkRing("button", true)
    } }

    test("all five focus projections disappear under the veil and return with their owner") { inFocusViewport {
        for (control in listOf("button", "splitter", "editor", "composer", "password")) {
            if (control == "password") focusPassword()
            else if (control != "button") assertTrue(requesters.getValue(control).requestFocus(), control)
            await("$control focus") { owners[control] == true && host.hostAllowsProjection }
            checkRing(control, true)
            veil.hidden = false
            await("$control suppression") { !host.hostAllowsProjection }
            checkRing(control, false)
            assertTrue(owners[control] == true, "$control lost physical focus")
            veil.hidden = true
            await("$control readmission") { host.hostAllowsProjection }
            checkRing(control, true)
        }
    } }
}

private fun focusTab(): KeyboardEvent = js("""new KeyboardEvent('keydown', {
    key:'Tab', code:'Tab', keyCode:9, which:9, bubbles:true, cancelable:true, composed:true
})""")

private class FocusViewport {
    lateinit var host: BrowserFocusHost
    lateinit var manager: FocusManager
    lateinit var canvas: HTMLElement
    lateinit var clip: () -> HTMLElement?
    val veil = document.createElement("div") as HTMLElement
    var mounted by mutableStateOf(true)
    var attached = false
    val owners = mutableMapOf<String, Boolean>()
    val safe get() = owners["button"] == true
    val requesters = mutableMapOf<String, FocusRequester>()
    private val layers = mutableMapOf<String, GraphicsLayer>()
    private var primary = Color.Unspecified

    suspend fun await(stage: String, ready: () -> Boolean) {
        withTimeoutOrNull(5_000) {
            while (!ready()) delay(16)
            true
        } ?: fail("$stage: active=${deepActiveElement()?.tagName}, owners=$owners")
    }

    suspend fun focusPassword(): HTMLElement {
        assertTrue(requesters.getValue("password").requestFocus())
        await("private input") { clip()?.let { it.isConnected && it === deepActiveElement() } == true }
        return checkNotNull(clip())
    }

    suspend fun checkRing(name: String, visible: Boolean) {
        val layer = layers.getValue(name)
        // Wait out Material's border animation, then sample just the edge, never text or the caret.
        delay(500)
        val bitmap = layer.toImageBitmap()
        val pixels = bitmap.toPixelMap()
        val x = bitmap.width / 2
        val edge = (0 until minOf(12, bitmap.height)).map { y -> pixels[x, y] } +
            (1..minOf(12, bitmap.height)).map { dy -> pixels[x, bitmap.height - dy] }
        assertEquals(visible, primary in edge, "$name: primary=$primary, edge=${edge.distinct()}")
    }

    @Composable
    private fun Sample(name: String, content: @Composable () -> Unit) {
        val layer = rememberGraphicsLayer()
        layers[name] = layer
        val request = requesters.getOrPut(name) { FocusRequester() }
        Box(Modifier.focusRequester(request).onFocusChanged { owners[name] = it.isFocused }
            .drawWithContent {
                layer.record { this@drawWithContent.drawContent() }
                drawLayer(layer)
            }) { content() }
    }

    @Composable
    fun Content() {
        host = checkNotNull(LocalBrowserFocusHost.current)
        manager = LocalFocusManager.current
        clip = LocalActiveClipEventsTarget.current
        DisposableEffect(Unit) {
            attached = true
            onDispose { attached = false }
        }
        MaterialTheme {
            primary = MaterialTheme.colorScheme.primary
            Column {
                Sample("password") { BrowserPasswordField("Password", "", false, false) {} }
                Sample("button") {
                    CompactTextButton({}, Modifier.sceneFocusAnchor()) { Text("Safe") }
                }
                Sample("splitter") {
                    GraphicalSidebarSplitter(ToolWindowSide.Left, 120, 60, 240, 8f,
                        remember { mutableStateOf(null) }, true, { true }, {}, Modifier.height(60.dp))
                }
                Sample("editor") { Field() }
                Sample("composer") {
                    ComposeComposerCard(ComposerCardVariant.Docked, editor = { Field() })
                }
            }
        }
    }

    @Composable
    private fun Field() {
        BrowserUiEditor("", 0, { _, _ -> null }, { _, _ -> }, "", enabled = true,
            readOnly = false, autoFocus = false, multiline = false, maximumLines = 1,
            submitKey = SubmitKey.Enter, revision = null)
    }
}

private suspend fun inFocusViewport(block: suspend FocusViewport.() -> Unit) = withContext(Dispatchers.Default) {
    val ready = CompletableDeferred<Unit>()
    onWasmReady { ready.complete(Unit) }
    withTimeout(10_000) { ready.await() }
    val fixture = FocusViewport()
    val container = document.createElement("div") as HTMLElement
    container.style.cssText = "position:fixed;left:0;top:0;width:440px;height:520px"
    val body = checkNotNull(document.body)
    fixture.veil.id = "kodex-bfcache-veil"
    fixture.veil.hidden = true
    body.appendChild(fixture.veil)
    body.appendChild(container)
    try {
        container.tabIndex = -1
        container.focus()
        container.blur()
        ComposeViewport(container) {
            if (fixture.mounted) WithBrowserFocusHost(container) {
                WithBrowserComponentRenderers { fixture.Content() }
            }
        }
        fixture.await("initial safe anchor") { fixture.attached && fixture.safe }
        fixture.canvas = assertNotNull(deepActiveElement())
        assertEquals("CANVAS", fixture.canvas.tagName)
        fixture.block()
    } finally {
        fixture.mounted = false
        try {
            fixture.await("viewport disposal") { !fixture.attached }
        } finally {
            fixture.veil.remove()
            container.remove()
        }
    }
}
