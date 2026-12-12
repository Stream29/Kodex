package io.github.stream29.kodex.cli.history

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.terminal.MouseEvent
import com.jakewharton.mosaic.testing.TestMosaic
import com.jakewharton.mosaic.testing.runMosaicTest
import com.jakewharton.mosaic.ui.Box
import com.jakewharton.mosaic.ui.Column
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.TurnStream
import io.github.stream29.kodex.app.history.contract.HistoryStreamingItem
import io.github.stream29.kodex.app.history.contract.HistoryStreamingKind
import io.github.stream29.kodex.app.history.contract.HistoryStreamingOutput
import io.github.stream29.kodex.app.history.contract.HistoryStreamingPart
import io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers
import io.github.stream29.kodex.openai.MessagePhase
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

val streamingRequestResponseViewTest by testSuite {
    test("collapsed SubagentCard keeps the title elapsed time and Enter on one line") {
        runMosaicTest {
            val snapshot = setContentAndSnapshot {
                WithMosaicComponentRenderers {
                    Box(Modifier.width(34)) {
                        MosaicHistoryContentRenderer().SubagentCard(
                            title = "Subagent #2 with a title that does not fit",
                            completed = false,
                            prompt = "A prompt only visible when expanded",
                            expansionKey = "subagent-2",
                            elapsed = 2.seconds,
                            onOpen = {},
                        )
                    }
                }
            }
            val line = snapshot.lines().single()
            assertTrue(line.startsWith("> Subagent #2"), snapshot)
            assertTrue("2s" in line && "[Enter]" in line, snapshot)
            assertFalse("A prompt" in snapshot || '\u00B7' in snapshot, snapshot)
        }
    }

    test("one typed flow keeps ordered reasoning assistant tool and final parts without Commentary flash") {
        val stream = TurnStream(RevertClock(0), TurnClock(1), "mosaic-preview", 0)
        val noLegacyEvents = MutableSharedFlow<AgentStreamEvent>()
        val tool = HistoryStreamingPart.ToolCall(2u, "call", "shell.run", "{\"command\":\"pwd\"}")
        val parts = listOf(
            HistoryStreamingPart.Reasoning(0u, "brief summary"),
            HistoryStreamingPart.Message(1u, MessagePhase.Commentary, "first"),
            tool,
            HistoryStreamingPart.Message(3u, MessagePhase.FinalAnswer, "hello"),
        )
        var output by mutableStateOf(HistoryStreamingOutput(stream, parts))
        runMosaicTest {
            val first = setContentAndSnapshot {
                WithMosaicComponentRenderers {
                    Column(Modifier.width(60)) {
                        HistoryStreamingContent(
                            HistoryStreamingItem.Output(HistoryStreamingKind.Message, noLegacyEvents, output),
                            MosaicHistoryContentRenderer(),
                        )
                    }
                }
            }
            val ordered = listOf("Thinking", "brief summary", "Assistant", "first", "> Running a command", "Assistant", "hello")
            assertEquals(ordered, first.lines().filter(String::isNotBlank))
            assertFalse("Commentary" in first, first)
            assertFalse('\u00B7' in first, first)
            val opened = clickRow(y = first.lines().indexOf("> Running a command"))
            assertTrue("Tool: shell.run" in opened, opened)
            val inputRow = opened.lines().indexOfFirst { "> Input" in it }
            val expanded = clickRow(y = inputRow)
            assertTrue(tool.args in expanded, expanded)

            output = output.copy(parts = parts.dropLast(1) +
                HistoryStreamingPart.Message(3u, MessagePhase.FinalAnswer, "hello world"))
            val updated = awaitSnapshot()
            assertTrue("hello world" in updated && tool.args in updated, updated)
        }
    }

    test("consecutive streaming commentary and final messages share a single Assistant heading") {
        val stream = TurnStream(RevertClock(0), TurnClock(2), "mosaic-consecutive", 0)
        val noLegacyEvents = MutableSharedFlow<AgentStreamEvent>()
        var output by mutableStateOf(
            HistoryStreamingOutput(
                stream,
                listOf(
                    HistoryStreamingPart.Message(0u, MessagePhase.Commentary, "first"),
                    HistoryStreamingPart.Message(1u, MessagePhase.FinalAnswer, "second"),
                ),
            ),
        )
        runMosaicTest {
            val first = setContentAndSnapshot {
                WithMosaicComponentRenderers {
                    Column(Modifier.width(40)) {
                        HistoryStreamingContent(
                            HistoryStreamingItem.Output(HistoryStreamingKind.Message, noLegacyEvents, output),
                            MosaicHistoryContentRenderer(),
                        )
                    }
                }
            }
            assertEquals(listOf("Assistant", "first", "second"), first.lines().filter(String::isNotBlank))

            output = output.copy(
                parts = listOf(
                    HistoryStreamingPart.Message(0u, MessagePhase.Commentary, "first"),
                    HistoryStreamingPart.Message(1u, MessagePhase.FinalAnswer, "second part"),
                ),
            )
            val updated = awaitSnapshot()
            assertEquals(listOf("Assistant", "first", "second part"), updated.lines().filter(String::isNotBlank))
        }
    }

    test("reasoning streaming parts render under Thinking and update incrementally") {
        val stream = TurnStream(RevertClock(0), TurnClock(3), "mosaic-reasoning", 0)
        val noLegacyEvents = MutableSharedFlow<AgentStreamEvent>()
        val output = HistoryStreamingOutput(
            stream,
            listOf(
                HistoryStreamingPart.Reasoning(0u, "first"),
                HistoryStreamingPart.Reasoning(1u, "second part"),
            ),
        )
        runMosaicTest {
            val snapshot = setContentAndSnapshot {
                WithMosaicComponentRenderers {
                    Column(Modifier.width(40)) {
                        HistoryStreamingContent(
                            HistoryStreamingItem.Output(HistoryStreamingKind.Reasoning, noLegacyEvents, output),
                            MosaicHistoryContentRenderer(),
                        )
                    }
                }
            }
            assertTrue("Thinking" in snapshot, snapshot)
            assertTrue("first" in snapshot && "second part" in snapshot, snapshot)
        }
    }

    test("streaming built-in spawn_terminal renders flat without Tool prefix or nested Input section") {
        val stream = TurnStream(RevertClock(0), TurnClock(4), "mosaic-builtin", 0)
        val noLegacyEvents = MutableSharedFlow<AgentStreamEvent>()
        val output = HistoryStreamingOutput(
            stream,
            listOf(
                HistoryStreamingPart.ToolCall(0u, "call-term", "spawn_terminal", "{\"cmd\":\"pwd\"}"),
            ),
        )
        runMosaicTest {
            val collapsed = setContentAndSnapshot {
                WithMosaicComponentRenderers {
                    Box(Modifier.width(60)) {
                        HistoryStreamingContent(
                            HistoryStreamingItem.Output(HistoryStreamingKind.ToolCall, noLegacyEvents, output),
                            MosaicHistoryContentRenderer(),
                        )
                    }
                }
            }
            assertEquals("> Running a command", collapsed)
            assertFalse("spawn_terminal" in collapsed)

            val expanded = clickRow()
            assertTrue(expanded.startsWith("v Running a command\nspawn_terminal"), expanded)
            assertTrue("{\"cmd\":\"pwd\"}" in expanded, expanded)
            assertFalse("Tool:" in expanded, expanded)
            assertFalse("> Input" in expanded, expanded)
        }
    }

    test("streaming external tool call keeps Tool prefix and deferred Input disclosure") {
        val stream = TurnStream(RevertClock(0), TurnClock(5), "mosaic-ext", 0)
        val noLegacyEvents = MutableSharedFlow<AgentStreamEvent>()
        val output = HistoryStreamingOutput(
            stream,
            listOf(
                HistoryStreamingPart.ToolCall(0u, "call-ext", "shell.run", "{\"command\":\"pwd\",\"tty\":true}"),
            ),
        )
        runMosaicTest {
            val collapsed = setContentAndSnapshot {
                WithMosaicComponentRenderers {
                    Box(Modifier.width(60)) {
                        HistoryStreamingContent(
                            HistoryStreamingItem.Output(HistoryStreamingKind.ToolCall, noLegacyEvents, output),
                            MosaicHistoryContentRenderer(),
                        )
                    }
                }
            }
            assertEquals("> Running a command", collapsed)
            assertFalse("shell.run" in collapsed)

            val expanded = clickRow()
            assertTrue("Tool: shell.run" in expanded, expanded)
            assertTrue("> Input" in expanded, expanded)
            assertFalse("{\"command\":\"pwd\",\"tty\":true}" in expanded, expanded)

            val input = clickRow(y = 2)
            assertTrue("{\"command\":\"pwd\",\"tty\":true}" in input, input)
        }
    }

    test("startedRequestHasAStandaloneTail") {
        runMosaicTest {
            assertEquals(
                "Starting response…",
                setContentAndSnapshot {
                    WithMosaicComponentRenderers {
                        Box(Modifier.width(40)) {
                            HistoryStreamingContent(
                                HistoryStreamingItem.Started,
                                MosaicHistoryContentRenderer(),
                            ) {}
                        }
                    }
                },
            )
        }
    }

    test("compactingContextHasAStandaloneTail") {
        runMosaicTest {
            assertEquals(
                "Compacting context…",
                setContentAndSnapshot {
                    WithMosaicComponentRenderers {
                        Box(Modifier.width(40)) {
                            HistoryStreamingContent(
                                HistoryStreamingItem.Compacting,
                                MosaicHistoryContentRenderer(),
                            ) {}
                        }
                    }
                },
            )
        }
    }
}

private suspend fun TestMosaic<String>.clickRow(y: Int = 0): String = kotlinx.coroutines.withTimeout(5_000) {
    sendMouseEvent(MouseEvent(0, y, MouseEvent.Type.Press, MouseEvent.Button.Left))
    awaitSnapshot()
    sendMouseEvent(MouseEvent(0, y, MouseEvent.Type.Release, MouseEvent.Button.Left))
    // A draw can still reflect the press; wait for the clicked row to actually expand.
    var snapshot: String
    do {
        snapshot = awaitSnapshot()
    } while (snapshot.lineSequence().elementAtOrNull(y)?.trimStart()?.startsWith("v ") != true)
    snapshot
}
