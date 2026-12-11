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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import de.infix.testBalloon.framework.core.testSuite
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

    test("one typed flow keeps ordered reasoning commentary tool and final parts as text grows") {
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
            val ordered = listOf("Thinking", "brief summary", "Commentary", "first", "> Running a command", "Assistant", "hello")
            assertEquals(ordered, first.lines().filter(String::isNotBlank))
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

    test("messageReplaysTextAndContinuesIncrementally") {
        val events = replayingEvents(
            AgentStreamEvent.MessageStarted("assistant"),
            AgentStreamEvent.TextDelta(slot = "0", delta = "hello"),
        )

        runMosaicTest {
            setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                Box(Modifier.width(40)) {
                    HistoryStreamingContent(
                        HistoryStreamingItem.Output(HistoryStreamingKind.Message, events),
                        MosaicHistoryContentRenderer(),
                    ) {}
                }
            }
            }
            assertEquals("Assistant responding\nhello", awaitSnapshot())

            events.emit(AgentStreamEvent.TextDelta(slot = "0", delta = " world"))
            assertEquals("Assistant responding\nhello world", awaitSnapshot())
        }
    }

    test("messageItemPrefixUsesContentIndexWhenDeltaArrives") {
        val events = replayingEvents(
            AgentStreamEvent.MessageStarted("assistant"),
            AgentStreamEvent.TextReplace(slot = "0", text = "first"),
            AgentStreamEvent.TextReplace(slot = "1", text = "second"),
            AgentStreamEvent.TextDelta(slot = "1", delta = " part"),
        )

        runMosaicTest {
            setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                Box(Modifier.width(40)) {
                    HistoryStreamingContent(
                        HistoryStreamingItem.Output(HistoryStreamingKind.Message, events),
                        MosaicHistoryContentRenderer(),
                    ) {}
                }
            }
            }
            assertEquals(
                "Assistant responding\nfirst\nsecond part",
                awaitSnapshot(),
            )
        }
    }

    test("reasoningShowsOnlySummaryReplay") {
        val events = replayingEvents(
            AgentStreamEvent.ReasoningStarted(),
            AgentStreamEvent.ReasoningDelta(slot = "0", delta = "brief summary"),
            AgentStreamEvent.UnknownItem(diagnostic = "opaque provider data"),
        )

        runMosaicTest {
            setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                Box(Modifier.width(40)) {
                    HistoryStreamingContent(
                        HistoryStreamingItem.Output(HistoryStreamingKind.Reasoning, events),
                        MosaicHistoryContentRenderer(),
                    ) {}
                }
            }
            }
            val snapshot = awaitSnapshot()
            assertTrue("Thinking" in snapshot)
            assertTrue("brief summary" in snapshot)
            assertFalse("opaque provider data" in snapshot)
        }
    }

    test("reasoningItemPrefixUsesSummaryIndexWhenDeltaArrives") {
        val events = replayingEvents(
            AgentStreamEvent.ReasoningStarted(),
            AgentStreamEvent.ReasoningReplace(slot = "0", text = "first"),
            AgentStreamEvent.ReasoningReplace(slot = "1", text = "second"),
            AgentStreamEvent.ReasoningDelta(slot = "1", delta = " part"),
        )

        runMosaicTest {
            setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                Box(Modifier.width(40)) {
                    HistoryStreamingContent(
                        HistoryStreamingItem.Output(HistoryStreamingKind.Reasoning, events),
                        MosaicHistoryContentRenderer(),
                    ) {}
                }
            }
            }
            assertEquals(
                "Thinking\nfirst\nsecond part",
                awaitSnapshot(),
            )
        }
    }

    test("messageNeverRendersInlineImageData") {
        val events = replayingEvents(
            AgentStreamEvent.MessageStarted("assistant"),
            AgentStreamEvent.TextReplace(slot = "0", text = "[image]", isText = false),
        )

        runMosaicTest {
            setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                Box(Modifier.width(40)) {
                    HistoryStreamingContent(
                        HistoryStreamingItem.Output(HistoryStreamingKind.Message, events),
                        MosaicHistoryContentRenderer(),
                    ) {}
                }
            }
            }
            val snapshot = awaitSnapshot()
            assertTrue("[image]" in snapshot)
            assertFalse("private-image-data" in snapshot)
        }
    }

    test("functionCallMergesItsArgumentsAndInputDeltas") {
        val events = replayingEvents(
            AgentStreamEvent.ToolCallStarted(
                callId = "call",
                name = "shell.run",
                initialInput = "{",
            ),
            AgentStreamEvent.ToolInputDelta(
                slot = "call",
                delta = "\"command\":\"pwd\"",
            ),
            AgentStreamEvent.ToolInputDelta(
                slot = "call",
                delta = ",\"tty\":true}",
            ),
        )

        runMosaicTest {
            setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                Box(Modifier.width(60)) {
                    HistoryStreamingContent(
                        HistoryStreamingItem.Output(HistoryStreamingKind.ToolCall, events),
                        MosaicHistoryContentRenderer(),
                    ) {}
                }
            }
            }
            val collapsed = awaitSnapshot()
            assertEquals("> Running a command", collapsed)
            assertFalse("shell.run" in collapsed)

            val expanded = clickRow()
            assertTrue("Tool: shell.run" in expanded)
            assertTrue("> Input" in expanded)
            assertFalse("Input: {\"command\":\"pwd\",\"tty\":true}" in expanded)

            val input = clickRow(y = 2)
            assertTrue("Input: {\"command\":\"pwd\",\"tty\":true}" in input)
        }
    }

    test("customToolCallMergesItsInputAndDeltas") {
        val events = replayingEvents(
            AgentStreamEvent.ToolCallStarted(
                callId = "custom-call",
                name = "apply_patch",
                status = "in_progress",
                initialInput = "*** Begin Patch",
            ),
            AgentStreamEvent.ToolInputDelta(
                slot = "custom-call",
                delta = " + tail",
            ),
        )

        runMosaicTest {
            setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                Box(Modifier.width(60)) {
                    HistoryStreamingContent(
                        HistoryStreamingItem.Output(HistoryStreamingKind.ToolCall, events),
                        MosaicHistoryContentRenderer(),
                    ) {}
                }
            }
            }
            val collapsed = awaitSnapshot()
            assertEquals("> Running apply_patch", collapsed)
        }
    }

    test("startedRequestHasAStandaloneTail") {
        runMosaicTest {
            assertEquals(
                "Starting response…",
                setContentAndSnapshot {
                    io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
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
                    io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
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

    test("unknownEventNamesTheFallbackAndRevealsItsRawJsonOnDemand") {
        val payload = JsonObject(
            mapOf(
                "type" to JsonPrimitive("future.event"),
                "detail" to JsonPrimitive("opaque"),
            ),
        )
        val events = replayingEvents(AgentStreamEvent.UnknownItem(diagnostic = payload.toString()))

        runMosaicTest {
            val collapsed = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                Box(Modifier.width(60)) {
                    HistoryStreamingContent(
                        HistoryStreamingItem.Output(
                            kind = HistoryStreamingKind.Unknown,
                            events = events,
                        ),
                        MosaicHistoryContentRenderer(),
                    ) {}
                }
            }
            }
            assertEquals("> Unknown", collapsed)
            assertFalse("future.event" in collapsed)

            val expanded = clickRow()
            assertTrue("v Unknown" in expanded)
            assertTrue(payload.toString() in expanded)
        }
    }
}

private fun replayingEvents(
    vararg initial: AgentStreamEvent,
): MutableSharedFlow<AgentStreamEvent> =
    MutableSharedFlow<AgentStreamEvent>(replay = Int.MAX_VALUE).also { events ->
        initial.forEach { event -> check(events.tryEmit(event)) }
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
