package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.jakewharton.mosaic.layout.height
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.terminal.KeyboardEvent
import com.jakewharton.mosaic.terminal.MouseEvent
import com.jakewharton.mosaic.testing.runMosaicTest
import com.jakewharton.mosaic.ui.Box
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.application.contract.FrontendToast
import io.github.stream29.kodex.app.application.contract.FrontendToastSeverity
import io.github.stream29.kodex.app.ui.UiColumn
import io.github.stream29.kodex.app.ui.UiEditor
import io.github.stream29.kodex.app.ui.UiText
import io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals
import kotlin.test.assertFalse

val mosaicFrontendToastsTest by testSuite {
    test("a persistent toast overlays the draft, consumes its dismiss click, and does not take editor focus") {
        var toasts by mutableStateOf(emptyList<FrontendToast>())
        var text by mutableStateOf("draft")
        var dismissed: Long? = null
        val notice = FrontendToast(13, "Authentication expired.\n" + "x".repeat(300), FrontendToastSeverity.Error, true)
        runMosaicTest {
            setContentAndSnapshot {
                WithMosaicComponentRenderers {
                    Box(Modifier.width(40).height(10)) {
                        UiColumn {
                            UiEditor(text, text.length, { next, _ -> text = next; null }, { _, _ -> }, autoFocus = true)
                            UiText("value=$text")
                        }
                        MosaicFrontendToasts(toasts, 40, 10) { id ->
                            dismissed = id
                            toasts = toasts.filterNot { it.id == id }
                        }
                    }
                }
            }
            suspend fun awaitText(expected: String): String = withTimeout(5_000) {
                var snapshot: String
                do { snapshot = awaitSnapshot() } while (expected !in snapshot)
                snapshot
            }
            sendKeyEvent(KeyboardEvent('A'.code))
            awaitText("value=draftA")
            toasts = listOf(notice)
            val shown = awaitText("Authentication expired.")
            assertFalse("x".repeat(40) in shown, shown)
            sendKeyEvent(KeyboardEvent('B'.code))
            awaitText("value=draftAB")
            sendMouseEvent(MouseEvent(38, 0, MouseEvent.Type.Press, MouseEvent.Button.Left))
            sendMouseEvent(MouseEvent(38, 0, MouseEvent.Type.Release))
            sendKeyEvent(KeyboardEvent('C'.code))
            val dismissedSnapshot = awaitText("value=draftABC")
            assertEquals(notice.id, dismissed)
            assertFalse("Authentication expired." in dismissedSnapshot)
        }
    }
}
