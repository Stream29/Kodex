package io.github.stream29.kodex.cli.sessioncatalog

import io.github.stream29.kodex.cli.components.formatPopupTimestamp as formatMenuTimestamp

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.jakewharton.mosaic.layout.height
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.terminal.AnsiLevel
import com.jakewharton.mosaic.terminal.KeyboardEvent
import com.jakewharton.mosaic.testing.TestMosaic
import com.jakewharton.mosaic.testing.runMosaicTest
import com.jakewharton.mosaic.ui.Column
import com.jakewharton.mosaic.ui.Text
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionRunnerKind
import io.github.stream29.kodex.cli.components.TuiPopupAnchor
import io.github.stream29.kodex.cli.components.TuiPopupHost
import io.github.stream29.kodex.utils.terminaltext.terminalCellWidth
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.datetime.TimeZone
import kotlin.test.*
import kotlin.time.Instant

val sessionCatalogVisualTest by testSuite {
    test("labels retain fallback, Unicode cell width, dim suffix, and independent running") {
        val now = Instant.parse("2026-09-28T10:30:00Z")
        assertEquals("Session 7", catalogRow(AgentId(7)).sessionBrowserLabel(80, now).text)
        assertEquals("idle", catalogRow(AgentId(7), "idle").sessionBrowserLabel(80, now).text)
        val running = catalogRow(
            AgentId(7), "中🙂abcdefghijklmnop",
            updatedAt = Instant.parse("2026-09-28T10:25:00Z"), running = true,
        )
        val runningLabel = running.sessionBrowserLabel(18, now, "⠹")
        assertTrue(runningLabel.text.startsWith("⠹"), runningLabel.text)
        assertFalse("5m ago" in runningLabel.text, runningLabel.text)
        assertEquals(18, runningLabel.text.terminalCellWidth())
        assertTrue(running.sessionBrowserLabel(3, now).text.terminalCellWidth() <= 3)

        val stoppedLabel = running.copy(running = false).sessionBrowserLabel(18, now, "⠹")
        assertFalse(stoppedLabel.text.startsWith("⠹"), stoppedLabel.text)
        assertTrue(stoppedLabel.text.endsWith(" 5m ago"), stoppedLabel.text)
        assertEquals(18, stoppedLabel.text.terminalCellWidth())
        assertTrue(stoppedLabel.spanStyles.isNotEmpty())
        assertEquals("title now", catalogRow(AgentId(0), "title", updatedAt = now).sessionBrowserLabel(80, now).text)
        assertEquals(
            "Deploy [Unknown] now",
            catalogRow(AgentId(0), "Deploy", updatedAt = now, environmentId = "macbook")
                .sessionBrowserLabel(80, now, showEnvironmentTag = true).text,
        )
        assertEquals(
            "Deploy",
            catalogRow(AgentId(0), "Deploy", environmentId = "macbook")
                .sessionBrowserLabel(80, now, showEnvironmentTag = false).text,
        )
        assertEquals(
            "Review",
            catalogRow(AgentId(1), "Review", runnerKind = SessionRunnerKind.Acp)
                .sessionBrowserLabel(80, now).text,
        )
        val runningAcpAwaitingReply = catalogRow(
            AgentId(2), "Review", runnerKind = SessionRunnerKind.Acp,
            running = true, hasPendingAsk = true, updatedAt = Instant.parse("2026-09-28T10:25:00Z"),
        )
        assertEquals("⠹[Awaiting reply] Review", runningAcpAwaitingReply.sessionBrowserLabel(80, now, "⠹").text)
        assertEquals(
            "[Awaiting reply] Review 5m ago",
            runningAcpAwaitingReply.copy(running = false).sessionBrowserLabel(80, now, "⠹").text,
        )
        assertEquals(
            "[Awaiting reply] Review 1m ago",
            runningAcpAwaitingReply.copy(running = false, updatedAt = Instant.parse("2026-09-28T10:29:00Z"))
                .sessionBrowserLabel(80, now, "⠹").text,
        )
        assertEquals(
            "⠹[Awaiting reply] [Error] Review",
            runningAcpAwaitingReply.copy(hasError = true).sessionBrowserLabel(80, now, "⠹").text,
        )
        assertEquals(
            "[Awaiting event] [Error] [Archived] Build",
            catalogRow(
                AgentId(3),
                "Build",
                lifecycle = SessionLifecycle.Archived(now),
                hasError = true,
                awaitingEvent = true,
            ).sessionBrowserLabel(80, now).text,
        )
        assertEquals(
            "[Scheduled] Daily",
            catalogRow(
                AgentId(5),
                "Daily",
                lifecycle = SessionLifecycle.Scheduled,
            ).sessionBrowserLabel(80, now).text,
        )
        assertEquals(
            "[Awaiting reply] [Awaiting event] [Completed] Worker",
            catalogRow(
                AgentId(4),
                "Worker",
                isChild = true,
                completionStatus = AgentCompletionOutcome.Success,
                hasPendingAsk = true,
                awaitingEvent = true,
            ).sessionBrowserLabel(80, now).text,
        )
    }

    test("menu dates retain second resolution, system-offset syntax and null omission") {
        val timestamp = Instant.parse("2026-01-02T03:04:05.123456789Z")
        assertEquals(
            "2026-01-02 03:04:05 UTC+00:00",
            formatMenuTimestamp(timestamp, TimeZone.UTC),
        )
        assertEquals(
            "2026-01-02 11:04:05 UTC+08:00",
            formatMenuTimestamp(timestamp, TimeZone.of("Asia/Singapore")),
        )
    }

    for (key in listOf(
        KeyboardEvent(KeyboardEvent.Menu),
        KeyboardEvent(KeyboardEvent.F10, modifiers = KeyboardEvent.ModifierShift),
    )) {
        test("keyboard menu ${key.codepoint} renders captured dates and routes entity-scoped actions") {
            var anchor by mutableStateOf<TuiPopupAnchor?>(null)
            var result by mutableStateOf("none")
            val rootEntry = catalogRow(AgentId(9), "active")
            runMosaicTest {
                setContentAndSnapshot {
                    io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                        TuiPopupHost(modifier = Modifier.width(80).height(12)) {
                            Column {
                                SessionCatalogRow(
                                    rootEntry, 60,
                                    onClick = { result = "open" },
                                    onOpenContextMenu = { next, position ->
                                        assertNull(position)
                                        anchor = next
                                    },
                                )
                                Text("result=$result")
                            }
                            anchor?.let {
                                SessionCatalogContextMenuPopup(
                                    rootEntry, it, null,
                                    onDismissRequest = { anchor = null },
                                    deleteEnabled = true,
                                    onCopyId = null,
                                    copyIdLabel = "Copy session ID",
                                    onSetArchived = { _, archived ->
                                        result = if (archived) "archive" else "unarchive"
                                        anchor = null
                                    },
                                    onDelete = { result = "delete"; anchor = null },
                                    // Missing timestamp zero is omitted independently of updatedAt.
                                    updatedAt = "2026-01-02 03:04:05 UTC+00:00",
                                )
                            }
                        }
                    }
                }
                sendKeyEvent(key)
                val menu = visualSnapshot("[Archive]")
                assertTrue("Session #9" in menu, menu)
                assertTrue("Status: Active" in menu, menu)
                assertFalse("Index: 9" in menu || '\u00B7' in menu, menu)
                assertTrue("Updated at: 2026-01-02 03:04:05 UTC+00:00" in menu, menu)
                assertFalse("Created at:" in menu, menu)
                assertTrue("[Delete]" in menu, menu)
                assertFalse("[Reopen]" in menu || "[Complete as successful]" in menu || "[Fork]" in menu, menu)
                sendKeyEvent(KeyboardEvent(13))
                visualSnapshot("result=archive")
            }

            var childAnchor by mutableStateOf<TuiPopupAnchor?>(null)
            var childResult by mutableStateOf("none")
            val childEntry = catalogRow(AgentId(9), "completed", isChild = true, completionStatus = AgentCompletionOutcome.Success)
            runMosaicTest {
                setContentAndSnapshot {
                    io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                        TuiPopupHost(modifier = Modifier.width(80).height(12)) {
                            Column {
                                SessionCatalogRow(
                                    childEntry, 60,
                                    onClick = { childResult = "open" },
                                    onOpenContextMenu = { next, position ->
                                        assertNull(position)
                                        childAnchor = next
                                    },
                                )
                                Text("result=$childResult")
                            }
                            childAnchor?.let {
                                SessionCatalogContextMenuPopup(
                                    childEntry, it, null,
                                    onDismissRequest = { childAnchor = null },
                                    deleteEnabled = false,
                                    onCopyId = null,
                                    copyIdLabel = "Copy agent ID",
                                    onSetCompletion = { _, outcome ->
                                        childResult = if (outcome == null) "reopen" else "complete"
                                        childAnchor = null
                                    },
                                    onDelete = null,
                                    updatedAt = "2026-01-02 03:04:05 UTC+00:00",
                                )
                            }
                        }
                    }
                }
                sendKeyEvent(key)
                val menu = visualSnapshot("[Reopen]")
                assertTrue("Agent #9" in menu, menu)
                assertTrue("Status: Completed" in menu, menu)
                assertFalse('\u00B7' in menu, menu)
                assertFalse("[Delete]" in menu || "[Archive]" in menu || "[Unarchive]" in menu, menu)
                sendKeyEvent(KeyboardEvent(13))
                visualSnapshot("result=reopen")
            }
        }
    }

    test("loading animation helper retains visual behavior") {
        runMosaicTest {
            val first = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers { SessionCatalogLoadingIndicator() }
            }
            assertTrue("Loading sessions…" in first, first)
            var changed = first
            repeat(20) { if (changed == first) changed = awaitSnapshot() }
            assertNotEquals(first, changed)
            assertTrue("Loading sessions…" in changed, changed)
        }
    }
}

private suspend fun TestMosaic<String>.visualSnapshot(expected: String): String {
    var latest = ""
    repeat(5) {
        latest = try {
            awaitSnapshot()
        } catch (_: TimeoutCancellationException) {
            draw().render(AnsiLevel.NONE, supportsKittyUnderlines = false)
        }
        latest = latest.replace(Regex(" +]"), "]")
        if (expected in latest) return latest
    }
    assertTrue(expected in latest, latest)
    return latest
}
