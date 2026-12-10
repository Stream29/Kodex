package io.github.stream29.kodex.cli.history

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.testing.runMosaicTest
import com.jakewharton.mosaic.ui.Column
import com.jakewharton.mosaic.terminal.AnsiLevel
import com.jakewharton.mosaic.terminal.MouseEvent
import com.jakewharton.mosaic.testing.SnapshotStrategy
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCreatedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableFallbackJsonTool
import kotlinx.serialization.json.JsonPrimitive
import io.github.stream29.kodex.app.agent.contract.AgentShellSession
import io.github.stream29.kodex.app.agent.contract.AgentShellSessionRegistry
import io.github.stream29.kodex.app.history.contract.item.CommandExecutionHistoryAction
import io.github.stream29.kodex.app.history.contract.item.CommandExecutionHistoryResult
import io.github.stream29.kodex.app.history.contract.item.MessageHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.MessageHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.ReasoningHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.RequestUserInputHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.RequestUserInputHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.ToolHistoryItemHeader
import io.github.stream29.kodex.app.history.contract.item.ToolHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.ToolHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.WorkGroupChildHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.WorkGroupHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.WorkGroupHistoryItemViewModel
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestionOption
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.tool.unifiedexec.ExecCommandArguments
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.JsonObject
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration

private val ansiSnapshots = SnapshotStrategy { mosaic ->
    mosaic.draw().render(AnsiLevel.TRUECOLOR, supportsKittyUnderlines = false)
}

val agentHistoryEntryInteractionTest by testSuite {
    test("spawn in the parent History reveals the full prompt without hiding the completion marker") {
        val spawn = FakeMessage(4, MessageHistoryItemState.Ready(
            StableSubagentCreatedEvent(AgentId(37), "Reviewer", "First prompt line\nSecond prompt line"), Duration.ZERO,
        ))
        val completion = FakeMessage(5, MessageHistoryItemState.Ready(StableSubagentCompletedEvent(AgentId(37)), Duration.ZERO))
        runMosaicTest {
            val collapsed = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    Column(Modifier.width(34)) {
                        for (item in listOf(spawn, completion)) {
                            HistoryItemContent(item, MosaicHistoryItemRenderer(item, 1, null, null))
                        }
                    }
                }
            }
            assertTrue("Subagent Reviewer (#37) created" in collapsed)
            assertTrue("Subagent #37 completed" in collapsed)
            assertFalse("prompt line" in collapsed)
            sendMouseEvent(MouseEvent(1, 1, MouseEvent.Type.Press, MouseEvent.Button.Left))
            awaitSnapshot()
            sendMouseEvent(MouseEvent(1, 1, MouseEvent.Type.Release))
            val expanded = kotlinx.coroutines.withTimeout(5_000) {
                var draw: String
                do { draw = awaitSnapshot() } while ("Second prompt line" !in draw)
                draw
            }
            val lines = expanded.lines().map(String::trim).filter(String::isNotBlank)
            assertEquals(listOf("First prompt line", "Second prompt line"), lines.subList(2, 4))
            assertTrue(lines[4].contains("Subagent #37 completed"))
        }
    }

    for (grouped in listOf(false, true)) {
        test("terminal exit is a one-line disclosure, grouped=$grouped") {
            val code = if (grouped) 23 else 0
            val name = if (grouped) "检查作业" else "Inspect job"
            val child = FakeMessage(4, MessageHistoryItemState.Ready(
                StableTerminalExitedEvent(37, name, "first\n${"x".repeat(96)}\nlast", code),
                Duration.ZERO,
            ))
            val item = if (grouped) FakeWorkGroup(4..4, listOf(child)) else child
            runMosaicTest {
                var snapshot = setContentAndSnapshot {
                    io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                        Column(Modifier.width(24)) {
                            HistoryItemContent(item, MosaicHistoryItemRenderer(item, 1, null, null))
                        }
                    }
                }
                val line = if (grouped) 1 else 0
                val title = "$name (exit $code)"
                suspend fun waitUntil(predicate: (String) -> Boolean): String = kotlinx.coroutines.withTimeout(5_000) {
                    var draw: String
                    do { draw = awaitSnapshot() } while (!predicate(draw))
                    draw
                }
                if (grouped) {
                    assertFalse(title in snapshot)
                    sendMouseEvent(MouseEvent(1, 0, MouseEvent.Type.Press, MouseEvent.Button.Left))
                    awaitSnapshot()
                    sendMouseEvent(MouseEvent(1, 0, MouseEvent.Type.Release))
                    snapshot = waitUntil { title in it }
                }
                assertEquals("> $title", snapshot.lines().filter(String::isNotBlank)[line].trimEnd())
                assertEquals(line + 1, snapshot.lines().count(String::isNotBlank))
                sendMouseEvent(MouseEvent(1, line, MouseEvent.Type.Press, MouseEvent.Button.Left))
                awaitSnapshot()
                sendMouseEvent(MouseEvent(1, line, MouseEvent.Type.Release))
                val expanded = waitUntil { "first" in it && "last" in it }
                assertTrue("first" in expanded && "last" in expanded, expanded)
                assertEquals(name, expanded.lines().filter(String::isNotBlank)[line + 1].trim())
                assertEquals(97, expanded.count { it == 'x' }) // command plus the x in the title
                sendMouseEvent(MouseEvent(1, line, MouseEvent.Type.Press, MouseEvent.Button.Left))
                awaitSnapshot()
                sendMouseEvent(MouseEvent(1, line, MouseEvent.Type.Release))
                assertEquals(snapshot, waitUntil { it == snapshot })
            }
        }
    }
    test("requestUserInput rows preserve the original storage context action") {
        var selected: Int? = null
        val item = FakeRequestUserInput(
            index = 31,
            event = StableAskUserEvent(
                askId = AskId(1),
                arguments = RequestUserInputArgs(
                    questions = listOf(
                        RequestUserInputQuestion(id = "q", header = "Scope", question = "Which scope?"),
                    ),
                ),
                response = RequestUserInputResponse(
                    answers = mapOf("q" to RequestUserInputAnswer(listOf("All"))),
                ),
            ),
        )
        runMosaicTest {
            val rendered = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                Column(Modifier.width(40)) {
                    HistoryItemContent(
                        item = item,
                        renderer = MosaicHistoryItemRenderer(item, 4, null) { _, index, _, _, _ -> selected = index },
                        shellSessions = EmptyHistoryShellSessions,
                    )
                }
            }
            }
            assertTrue("Scope: Which scope?" in rendered)
            sendMouseEvent(com.jakewharton.mosaic.terminal.MouseEvent(
                6, 0, com.jakewharton.mosaic.terminal.MouseEvent.Type.Press,
                com.jakewharton.mosaic.terminal.MouseEvent.Button.Right,
            ))
            sendMouseEvent(com.jakewharton.mosaic.terminal.MouseEvent(
                6, 0, com.jakewharton.mosaic.terminal.MouseEvent.Type.Release,
            ))
            awaitSnapshot()
            assertEquals(31, selected)
        }
    }

    test("renders a loaded message and preserves the row context action") {
        var callbackCount = 0
        var capturedIndex: Int? = null
        val item = FakeMessage(
            index = 17,
            initialState = MessageHistoryItemState.Ready(
                event = StableAssistantMessage(
                    listOf(ContentItem.OutputText("first line\nsecond line")),
                ),
                elapsed = Duration.ZERO,
            ),
        )

        runMosaicTest(snapshotStrategy = ansiSnapshots) {
            var rendered = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                Column(modifier = Modifier.width(40)) {
                    HistoryItemContent(
                        item = item,
                        renderer = MosaicHistoryItemRenderer(item, 4, null) { _, index, _, _, _ ->
                            capturedIndex = index
                            callbackCount++
                        },
                        shellSessions = EmptyHistoryShellSessions,
                    )
                }
            }
            }
            if ("first line" !in rendered) rendered = awaitSnapshot()
            assertTrue("first line" in rendered)

            sendMouseEvent(
                com.jakewharton.mosaic.terminal.MouseEvent(
                    6,
                    0,
                    com.jakewharton.mosaic.terminal.MouseEvent.Type.Press,
                    com.jakewharton.mosaic.terminal.MouseEvent.Button.Right,
                ),
            )
            sendMouseEvent(
                com.jakewharton.mosaic.terminal.MouseEvent(
                    6,
                    0,
                    com.jakewharton.mosaic.terminal.MouseEvent.Type.Release,
                ),
            )
            awaitSnapshot()

            assertEquals(1, callbackCount)
            assertEquals(17, capturedIndex)
        }
    }

    test("renders a tool header and delegates expansion to its item state") {
        val item = FakeTool(index = 23)

        runMosaicTest {
            var collapsed = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                Column(modifier = Modifier.width(40)) {
                    HistoryItemContent(
                        item = item,
                        renderer = MosaicHistoryItemRenderer(item, 8, null, null),
                        shellSessions = EmptyHistoryShellSessions,
                    )
                }
            }
            }
            if ("> demo" !in collapsed) collapsed = awaitSnapshot()
            assertTrue("> demo" in collapsed)

            sendMouseEvent(
                com.jakewharton.mosaic.terminal.MouseEvent(
                    0,
                    0,
                    com.jakewharton.mosaic.terminal.MouseEvent.Type.Press,
                    com.jakewharton.mosaic.terminal.MouseEvent.Button.Left,
                ),
            )
            sendMouseEvent(
                com.jakewharton.mosaic.terminal.MouseEvent(
                    0,
                    0,
                    com.jakewharton.mosaic.terminal.MouseEvent.Type.Release,
                ),
            )
            awaitSnapshot()

            assertIs<ToolHistoryItemState.Expanded>(item.state.value)
        }
    }

    test("renders a work-group header and its nested children only when expanded") {
        val group = FakeWorkGroup(
            children = listOf(
                FakeTool(index = 29),
                ReasoningHistoryItemViewModel(index = 23, elapsed = Duration.ZERO),
            ),
        )

        runMosaicTest {
            var collapsed = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                Column(modifier = Modifier.width(40)) {
                    HistoryItemContent(
                        item = group,
                        renderer = MosaicHistoryItemRenderer(group, 12, null, null),
                        shellSessions = EmptyHistoryShellSessions,
                    )
                }
            }
            }
            if ("> Take 2 actions" !in collapsed) collapsed = awaitSnapshot()
            assertTrue("> Take 2 actions" in collapsed)

            sendMouseEvent(
                com.jakewharton.mosaic.terminal.MouseEvent(
                    0,
                    0,
                    com.jakewharton.mosaic.terminal.MouseEvent.Type.Press,
                    com.jakewharton.mosaic.terminal.MouseEvent.Button.Left,
                ),
            )
            sendMouseEvent(
                com.jakewharton.mosaic.terminal.MouseEvent(
                    0,
                    0,
                    com.jakewharton.mosaic.terminal.MouseEvent.Type.Release,
                ),
            )
            var expanded = awaitSnapshot()
            if ("Think" !in expanded) expanded = awaitSnapshot()

            assertIs<WorkGroupHistoryItemState.Expanded>(group.state.value)
            assertTrue("Think" in expanded)
        }
    }

    test("renders completed user input as a read-only answered panel") {
        val item = FakeRequestUserInput(
            index = 31,
            event = StableAskUserEvent(
                askId = AskId(1),
                arguments = RequestUserInputArgs(
                    questions = listOf(
                        RequestUserInputQuestion(
                            id = "layout",
                            header = "Layout",
                            question = "Which layout should be used?",
                            options = listOf(
                                RequestUserInputQuestionOption("Compact", "Use less space"),
                                RequestUserInputQuestionOption("Detailed", "Show every field"),
                            ),
                        ),
                    ),
                ),
                response = RequestUserInputResponse(
                    answers = mapOf(
                        "layout" to RequestUserInputAnswer(listOf("Compact")),
                    ),
                ),
            ),
        )

        runMosaicTest {
            val rendered = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                Column(modifier = Modifier.width(60)) {
                    HistoryItemContent(
                        item = item,
                        renderer = MosaicHistoryItemRenderer(item, 9, null, null),
                        shellSessions = EmptyHistoryShellSessions,
                    )
                }
            }
            }

            assertEquals(
                listOf(
                    "Layout: Which layout should be used? +0s",
                    "[● Compact]",
                    "  Use less space",
                ),
                rendered.lines(),
            )
            assertFalse("Detailed" in rendered)
            assertFalse("Show every field" in rendered)
            assertFalse("request_user_input" in rendered)
            assertFalse("Arguments" in rendered)
            assertFalse("Result" in rendered)
        }
    }

    test("collapsed command header ignores live terminal session changes") {
        val session = FakeShellSession(
            sessionId = 7,
            arguments = ExecCommandArguments(command = "tail -f build.log", name = "Follow build log", yieldTimeMillis = 10_000),
        )
        val sessions = FakeShellSessions(mapOf(session.sessionId to session))
        var width by mutableIntStateOf(60)
        val item = FakeTool(
            index = 33,
            header = ToolHistoryItemHeader.CommandExecution(
                action = CommandExecutionHistoryAction.Wait(session.sessionId),
                result = CommandExecutionHistoryResult.Output(
                    exitCode = null,
                    sessionId = session.sessionId,
                ),
                elapsed = Duration.ZERO,
            ),
        )

        runMosaicTest(snapshotStrategy = ansiSnapshots) {
            val running = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                Column(modifier = Modifier.width(width)) {
                    HistoryItemContent(
                        item = item,
                        renderer = MosaicHistoryItemRenderer(item, 10, null, null),
                        shellSessions = sessions,
                    )
                }
            }
            }
            assertTrue("> Poll terminal output" in running, running)
            assertFalse("38;2;0;255;0" in running, running)
            assertFalse("tail -f build.log" in running)

            session.completed.value = true
            width = 61
            val completed = awaitSnapshot()
            assertEquals(running, completed)
        }
    }
}

private class FakeMessage(
    override val index: Int,
    initialState: MessageHistoryItemState,
) : MessageHistoryItemViewModel {
    override val state = MutableStateFlow(initialState)
    override suspend fun readTimestamp(): kotlin.time.Instant? = null
}

private class FakeTool(
    override val index: Int,
    header: ToolHistoryItemHeader = ToolHistoryItemHeader.Summary(
        summary = "demo",
        status = "completed",
        elapsed = Duration.ZERO,
    ),
) : ToolHistoryItemViewModel {
    private val event = StableFallbackJsonTool(
        callId = "call-$index",
        name = "demo",
        arguments = JsonObject(emptyMap()),
        result = JsonPrimitive("done"),
        success = true,
    )

    override val state = MutableStateFlow<ToolHistoryItemState>(
        ToolHistoryItemState.Collapsed(header),
    )

    override fun expand() {
        val collapsed = state.value as? ToolHistoryItemState.Collapsed ?: return
        state.value = ToolHistoryItemState.Expanded(collapsed.header, event)
    }

    override fun collapse() {
        val current = state.value
        state.value = when (current) {
            is ToolHistoryItemState.Expanded -> ToolHistoryItemState.Collapsed(current.header)
            else -> current
        }
    }
}

private class FakeRequestUserInput(
    override val index: Int,
    event: StableAskUserEvent,
) : RequestUserInputHistoryItemViewModel {
    override val state = MutableStateFlow<RequestUserInputHistoryItemState>(
        RequestUserInputHistoryItemState.Ready(event, Duration.ZERO),
    )
}

private class FakeWorkGroup(
    override val indexRange: IntRange = 23..29,
    private val children: List<WorkGroupChildHistoryItemViewModel>,
) : WorkGroupHistoryItemViewModel {
    override val itemCount: Int = children.size
    override val state = MutableStateFlow<WorkGroupHistoryItemState>(
        WorkGroupHistoryItemState.Collapsed(Duration.ZERO),
    )

    override fun expand() {
        state.value = WorkGroupHistoryItemState.Expanded(children, Duration.ZERO)
    }

    override fun collapse() {
        state.value = WorkGroupHistoryItemState.Collapsed(Duration.ZERO)
    }
}

private object EmptyHistoryShellSessions : AgentShellSessionRegistry {
    override val activeSessions: StateFlow<Map<Int, AgentShellSession>> =
        MutableStateFlow(emptyMap())
}

private class FakeShellSessions(
    sessions: Map<Int, AgentShellSession>,
) : AgentShellSessionRegistry {
    override val activeSessions: StateFlow<Map<Int, AgentShellSession>> =
        MutableStateFlow(sessions)
}

private class FakeShellSession(
    override val sessionId: Int,
    override val arguments: ExecCommandArguments,
) : AgentShellSession {
    override val completed = MutableStateFlow(false)
    override val exitCode = MutableStateFlow<Int?>(null)
    override suspend fun readOutput(offset: ULong, limit: UInt): Nothing = error("Unexpected shell read")

    override fun close() = Unit
}
