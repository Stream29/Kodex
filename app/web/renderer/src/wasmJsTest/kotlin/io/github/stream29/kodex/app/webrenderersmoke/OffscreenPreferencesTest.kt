@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package io.github.stream29.kodex.app.webrenderersmoke

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.applicationpreferences.*
import io.github.stream29.kodex.app.ui.compose.rememberComposeSettingsRenderer
import io.github.stream29.kodex.cli.settings.ApplicationPreferencesContent
import io.github.stream29.kodex.cli.settings.NewLineKey
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.*

val offscreenPreferencesTest by testSuite {
    test("graphical General hides terminal columns and the sole key menu writes the canonical pair") {
        preferencesScene(showSidebarWidths = false) { ports, _, scene ->
            assertFalse(scene.hasText("Sidebars"))
            assertFalse(scene.hasText("28 columns"))
            assertTrue(ports.resizes.isEmpty() && ports.keys.isEmpty())
            scene.clickDescription(defaultKeys)
            scene.settle { scene.hasDescription(alternateKeys) }
            scene.clickDescription(alternateKeys)
            scene.settle { !scene.hasDescription(defaultKeys) }
            assertEquals(listOf(NewLineKey.Enter), ports.keys)
            scene.clickDescription(alternateKeys)
            scene.settle { scene.hasDescription(defaultKeys) }
            scene.clickDescription(defaultKeys)
            scene.settle { !scene.hasDescription(alternateKeys) }
            assertEquals(listOf(NewLineKey.Enter, NewLineKey.ShiftEnter), ports.keys)
            scene.frame()
        }
    }
    test("minimum and maximum disable only their exact width action without correcting source") {
        preferencesScene(0 to Int.MAX_VALUE) { ports, _, scene ->
            assertTrue(scene.hasText("4 columns"))
            scene.click("-")
            scene.click("+", occurrence = 1)
            assertTrue(ports.resizes.isEmpty())
            assertEquals(0 to Int.MAX_VALUE, ports.widths.value)
            scene.click("+")
            scene.settle { scene.hasText("5 columns") }
            assertEquals(5 to Int.MAX_VALUE, ports.resizes.single())
        }
    }
    test("Escape dismisses a graphical menu and failure acknowledgment neither writes nor closes its child") {
        preferencesScene { ports, child, scene ->
            scene.clickDescription(defaultKeys)
            scene.settle { scene.hasDescription(alternateKeys) }
            scene.escape()
            scene.settle { !scene.hasDescription(alternateKeys) }
            assertTrue(ports.keys.isEmpty())
            assertTrue(ports.resizes.isEmpty() && ports.keys.isEmpty())
            assertFalse(child.state.value.closed)
        }
    }
}

private const val defaultKeys = "Send and new line: Enter sends; Shift+Enter adds a new line"
private const val alternateKeys = "Send and new line: Ctrl+Enter sends; Enter adds a new line"

private suspend fun preferencesScene(
    widths: Pair<Int, Int> = 28 to 24,
    showSidebarWidths: Boolean = true,
    block: suspend (PreferencePorts, ApplicationPreferencesViewModel, OffscreenScene) -> Unit,
) = offscreenTest {
    val ports = PreferencePorts(widths)
    val owner = CoroutineScope(currentCoroutineContext() + Job(currentCoroutineContext()[Job]))
    val child = createApplicationPreferencesViewModel(ports, owner)
    var scene: OffscreenScene? = null
    try {
        val rendered = OffscreenScene.create {
            ApplicationPreferencesContent(child, rememberComposeSettingsRenderer(), showSidebarWidths)
        }.also { scene = it }
        rendered.settle { rendered.hasDescription(defaultKeys) }
        block(ports, child, rendered)
        rendered.close()
        scene = null
        assertFalse(child.state.value.closed)
    } finally {
        scene?.close()
        child.close()
        owner.coroutineContext.job.cancelAndJoin()
    }
}

internal class PreferencePorts(widths: Pair<Int, Int>) : ApplicationPreferencesDependencies {
    override val widths = MutableStateFlow(widths)
    override val newLineKey = MutableStateFlow(NewLineKey.ShiftEnter)
    val resizes = mutableListOf<Pair<Int, Int>>()
    val keys = mutableListOf<NewLineKey>()
    var dismissals = 0
    override fun setLeftWidth(columns: Int) {
        widths.value = columns to widths.value.second
        resizes += widths.value
    }
    override fun setRightWidth(columns: Int) {
        widths.value = widths.value.first to columns
        resizes += widths.value
    }
    override fun setNewLineKey(newLineKey: NewLineKey) {
        keys += newLineKey
        this.newLineKey.value = newLineKey
    }
    override fun reportFailure(failure: Throwable) { throw AssertionError("Unexpected preferences failure", failure) }
    override fun dismissFailure() { dismissals++ }
}
