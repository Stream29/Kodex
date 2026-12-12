package io.github.stream29.kodex.cli.components

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.jakewharton.mosaic.terminal.AnsiLevel
import com.jakewharton.mosaic.terminal.KeyboardEvent
import com.jakewharton.mosaic.testing.SnapshotStrategy
import com.jakewharton.mosaic.testing.TestMosaic
import com.jakewharton.mosaic.testing.runMosaicTest
import com.jakewharton.mosaic.ui.Box
import com.jakewharton.mosaic.ui.Row
import com.jakewharton.mosaic.ui.Text
import de.infix.testBalloon.framework.core.testSuite
import kotlinx.coroutines.TimeoutCancellationException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

private val checkboxAnsiSnapshots = SnapshotStrategy { mosaic ->
    mosaic.draw().render(AnsiLevel.TRUECOLOR, supportsKittyUnderlines = false)
}

val tuiCheckboxTest by testSuite {
    test("keyboardActivationTogglesTheCheckboxAndKeepsLabelTogether") {
        var checked by mutableStateOf(false)

        runMosaicTest(snapshotStrategy = checkboxAnsiSnapshots) {
            setContentAndSnapshot {
                Box {
                    TuiCheckbox(
                        label = "Automatic session title",
                        checked = checked,
                        onCheckedChange = { checked = it },
                    )
                }
            }
            assertEquals(
                "\u001B[7m[ ] Automatic session title\u001B[0m",
                awaitSnapshot(),
            )

            sendKeyEvent(KeyboardEvent(codepoint = 13))
            assertEquals("\u001B[7m[x] Automatic session title\u001B[0m", awaitSnapshot())
            assertEquals(true, checked)

            sendKeyEvent(KeyboardEvent(codepoint = 32))
            assertEquals("\u001B[7m[ ] Automatic session title\u001B[0m", awaitSnapshot())
            assertEquals(false, checked)
        }
    }

    test("keyboardFocusMovesVisibleHighlightBetweenCheckboxesAndUnderlinesPreserveColors") {
        runMosaicTest(snapshotStrategy = checkboxAnsiSnapshots) {
            setContentAndSnapshot {
                Row {
                    TuiCheckbox(label = "First", checked = false, onCheckedChange = {})
                    Text(" ")
                    TuiCheckbox(
                        label = "Second",
                        checked = false,
                        onCheckedChange = {},
                        interactionStyle = TuiInteractionStyle.PreserveColors,
                    )
                }
            }
            val firstFocused = awaitCheckboxAnsiUntil { it == "\u001B[7m[ ] First\u001B[27m [ ] Second" }
            assertEquals("\u001B[7m[ ] First\u001B[27m [ ] Second", firstFocused)

            sendKeyEvent(KeyboardEvent(codepoint = 9))
            val secondFocused = awaitCheckboxAnsiUntil { it != firstFocused }
            assertNotEquals(firstFocused, secondFocused)
            assertTrue(secondFocused.startsWith("[ ] First "), secondFocused)
            assertTrue(Regex("\u001B\\[(?:[0-9]+;)*4(?:;[0-9]+)*m\\[ ] Second").containsMatchIn(secondFocused), secondFocused)
            assertFalse(Regex("\u001B\\[(?:[0-9]+;)*7(?:;[0-9]+)*m\\[ ] Second").containsMatchIn(secondFocused), secondFocused)
        }
    }

    test("disabledCheckboxIsDimAndDoesNotToggle") {
        var checked by mutableStateOf(false)

        runMosaicTest(snapshotStrategy = checkboxAnsiSnapshots) {
            assertEquals(
                "\u001B[2m[ ] OAuth\u001B[0m",
                setContentAndSnapshot {
                    Box {
                        TuiCheckbox(
                            label = "OAuth",
                            checked = checked,
                            onCheckedChange = { checked = it },
                            enabled = false,
                        )
                    }
                },
            )

            sendKeyEvent(KeyboardEvent(codepoint = 13))
            assertEquals(false, checked)
        }
    }
}

private suspend fun TestMosaic<String>.awaitCheckboxAnsiUntil(predicate: (String) -> Boolean): String {
    var latest = ""
    repeat(5) {
        latest = try {
            awaitSnapshot()
        } catch (_: TimeoutCancellationException) {
            draw().render(AnsiLevel.TRUECOLOR, supportsKittyUnderlines = false)
        }
        if (predicate(latest)) return latest
    }
    return latest
}
