package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.jakewharton.mosaic.layout.height
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.terminal.KeyboardEvent
import com.jakewharton.mosaic.terminal.MouseEvent
import com.jakewharton.mosaic.testing.runMosaicTest
import com.jakewharton.mosaic.ui.Box
import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.application.contract.FrontendToast
import io.github.stream29.kodex.app.application.contract.FrontendToastSeverity
import io.github.stream29.kodex.app.ui.UiColumn
import io.github.stream29.kodex.app.ui.UiEditor
import io.github.stream29.kodex.app.ui.UiText
import io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers
import io.github.stream29.kodex.app.faketest.withFakeBackendServices
import io.github.stream29.kodex.agentturn.contract.TurnError
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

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
                        }
                        Box(Modifier.align(com.jakewharton.mosaic.ui.Alignment.BottomStart)) {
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
            val dismissedSnapshot = withTimeout(5_000) {
                var snapshot = awaitSnapshot()
                while ("Authentication expired." in snapshot) snapshot = awaitSnapshot()
                snapshot
            }
            assertEquals(notice.id, dismissed)
            assertFalse("Authentication expired." in dismissedSnapshot)
            sendKeyEvent(KeyboardEvent('C'.code))
            awaitText("value=draftABC")
        }
    }

    for (dismissKey in listOf(13, 32)) {
        test("keyboard Tab focuses the toast dismiss button and key=$dismissKey dismisses it") {
            var toasts by mutableStateOf(
                listOf(FrontendToast(1, "First failure detail", FrontendToastSeverity.Error, true)),
            )
            val dismissed = mutableListOf<Long>()
            runMosaicTest {
                val initial = setContentAndSnapshot {
                    WithMosaicComponentRenderers {
                        Box(Modifier.width(50).height(10)) {
                            UiColumn {
                                UiEditor("draft", 5, { _, _ -> null }, { _, _ -> }, autoFocus = true)
                                UiText("remaining=${toasts.size}")
                            }
                            MosaicFrontendToasts(toasts, 50, 10) { id ->
                                dismissed += id
                                toasts = toasts.filterNot { it.id == id }
                            }
                        }
                    }
                }
                assertTrue("First failure detail" in initial, initial)
                assertTrue("[x]" in initial, initial)

                sendKeyEvent(KeyboardEvent(codepoint = 9))
                awaitSnapshot()
                sendKeyEvent(KeyboardEvent(codepoint = dismissKey))
                var after = awaitSnapshot()
                while ("remaining=0" !in after) after = awaitSnapshot()
                assertEquals(listOf(1L), dismissed)
                assertFalse("First failure detail" in after, after)
            }
        }
    }

    test("toast expands beyond 4 lines to preserve full multiline diagnostics without a severity-only row") {
        val message = listOf(
            "POST /api/v1/agents/7/submit failed (HTTP 502)",
            "code=UPSTREAM_BAD_GATEWAY",
            "requestId=req-7742-abcd",
            "detail=upstream relay closed TLS stream",
            "cause=IOException: connection reset by peer",
            "retryable=true",
        ).joinToString("\n")
        val toast = FrontendToast(99, message, FrontendToastSeverity.Error, persistent = true)
        runMosaicTest {
            val snapshot = setContentAndSnapshot {
                WithMosaicComponentRenderers {
                    Box(Modifier.width(80).height(14)) {
                        MosaicFrontendToasts(listOf(toast), 80, 14, dismiss = {})
                    }
                }
            }
            val firstLine = snapshot.lines().first()
            assertTrue("Error: POST /api/v1/agents/7/submit failed (HTTP 502)" in firstLine, snapshot)
            assertTrue("[x]" in firstLine, snapshot)
            for (line in message.lines()) {
                assertTrue(line in snapshot, "Missing diagnostic line '$line' in:\n$snapshot")
            }
            assertFalse("…" in snapshot, snapshot)
        }
    }
}

val mosaicTurnErrorToastTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("the exact open Agent surfaces one live turn error and no pre-open error") {
        withTimeout(10_000) {
            val cwd = Path(".")
            withFakeBackendServices(cwd) { backend ->
                val id = backend.seedHistory(cwd, "Toast session", emptyMap())
                backend.emitTurnError(id, TurnError("before-open", "resume", "FAILED", "missed error"))
                withFrontendApplication(httpFrontendServices(backend.client), workingDirectory = cwd.toString()) { application ->
                    val tab = application.viewModel.openSession(id)
                    assertTrue(application.toasts.value.none { "missed error" in it.message })
                    val error = TurnError("resume-command", "resume", "FAILED", "live turn error")
                    backend.emitTurnError(id, error)
                    val header = "Agent #${id.value}: ${error.kind} (${error.code}), command ${error.commandId}"
                    val label = "$header\n${error.message}"
                    val notices = application.toasts.first { toasts -> toasts.any { it.message == label } }
                    assertEquals(FrontendToastSeverity.Error, notices.single { it.message == label }.severity)
                    runMosaicTest {
                        val snapshot = setContentAndSnapshot {
                            Box(Modifier.width(80).height(12)) {
                                MosaicFrontendToasts(application.toasts.collectAsState().value, 80, 12, application::dismissToast)
                            }
                        }
                        assertEquals(1, snapshot.lines().count { header in it }, snapshot)
                        assertEquals(1, snapshot.lines().count { error.message in it }, snapshot)
                        assertFalse("missed error" in snapshot, snapshot)
                        assertTrue(tab.rootAgent.value != null)
                    }
                }
            }
        }
    }
}
