package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.jakewharton.mosaic.layout.height
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.terminal.KeyboardEvent
import com.jakewharton.mosaic.terminal.MouseEvent
import com.jakewharton.mosaic.terminal.Terminal
import com.jakewharton.mosaic.testing.runMosaicTest
import com.jakewharton.mosaic.ui.Column
import com.jakewharton.mosaic.ui.Text
import io.github.stream29.kodex.app.ui.WithUiEditorFocus
import io.github.stream29.kodex.app.ui.rememberUiEditorFocusHandle
import io.github.stream29.kodex.cli.components.ScrollState
import io.github.stream29.kodex.cli.components.TuiPopupHost
import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

val settingsPageViewportTest by testSuite {
    test("showsScrolledContentInsideBoundedSettingsViewport") {
        runMosaicTest {
            val snapshot = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                Column(Modifier.width(20).height(3)) {
                    SettingsPageViewport(
                        width = 20,
                        scrollState = ScrollState(initial = 2),
                    ) {
                        repeat(5) { index ->
                            Text("setting-$index")
                        }
                    }
                }
            }
            }

            assertFalse("setting-0" in snapshot, snapshot)
            assertFalse("setting-1" in snapshot, snapshot)
            assertTrue("setting-2" in snapshot, snapshot)
            assertTrue("setting-3" in snapshot, snapshot)
            assertTrue("setting-4" in snapshot, snapshot)
        }
    }

    test("SettingsModalDialogFrame defaults to scrollable and scrolls tall forms") {
        runMosaicTest {
            state.size.value = Terminal.Size(columns = 40, rows = 9)
            val initial = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    TuiPopupHost(Modifier.width(40).height(9)) {
                        SettingsModalDialogFrame(
                            title = "Long Form",
                            maximumWidth = 36,
                            onDismiss = {},
                            content = {
                                repeat(10) { index -> Text("field-row-$index") }
                            },
                        )
                    }
                }
            }
            assertTrue("field-row-0" in initial, initial)
            assertFalse("field-row-9" in initial, initial)

            val contentRow = initial.lines().indexOfFirst { "field-row-0" in it }
            assertTrue(contentRow >= 0, initial)
            var scrolled = initial
            for (step in 0 until 8) {
                if ("field-row-9" in scrolled) break
                sendMouseEvent(MouseEvent(10, contentRow, MouseEvent.Type.Press, MouseEvent.Button.WheelDown))
                scrolled = awaitSnapshot()
            }
            assertTrue("field-row-9" in scrolled, scrolled)
        }
    }

    test("MosaicSettingsRenderer TextField renders label once, respects enabled, and submits on Enter") {
        var value by mutableStateOf("initial")
        var enabled by mutableStateOf(false)
        var submits by mutableStateOf(0)
        var focusHandle: io.github.stream29.kodex.app.ui.UiEditorFocusHandle? = null
        runMosaicTest {
            val disabledSnapshot = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    val renderer = remember { MosaicSettingsRenderer(emptyMap()) }
                    val handle = rememberUiEditorFocusHandle()
                    focusHandle = handle
                    Column(Modifier.width(40).height(6)) {
                        WithUiEditorFocus(handle) {
                            renderer.TextField(
                                token = "endpoint",
                                label = "Endpoint URL",
                                value = value,
                                autoFocus = false,
                                enabled = enabled,
                                onSubmit = { submits++ },
                                onChange = { value = it },
                            )
                        }
                        Text("submits=$submits")
                    }
                }
            }
            assertEquals(1, disabledSnapshot.lines().count { "Endpoint URL" in it }, disabledSnapshot)
            assertFalse(focusHandle!!.requestFocus())
            sendKeyEvent(KeyboardEvent('x'.code))
            sendKeyEvent(KeyboardEvent(13))
            assertEquals("initial", value)
            assertEquals(0, submits)

            enabled = true
            awaitSnapshot()
            assertTrue(focusHandle.requestFocus())
            sendKeyEvent(KeyboardEvent('!'.code))
            awaitSnapshot()
            assertEquals("initial!", value)
            sendKeyEvent(KeyboardEvent(13))
            var submitted = awaitSnapshot()
            while ("submits=1" !in submitted) submitted = awaitSnapshot()
            assertEquals(1, submits)
        }
    }
}
