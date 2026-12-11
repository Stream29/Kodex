package io.github.stream29.kodex.cli.history

import androidx.compose.runtime.getValue
import androidx.compose.runtime.CompositionLocalProvider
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
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableFallbackJsonTool
import kotlinx.serialization.json.JsonPrimitive
import io.github.stream29.kodex.app.agent.contract.AgentShellSession
import io.github.stream29.kodex.app.agent.contract.AgentShellSessionRegistry
import io.github.stream29.kodex.app.agent.contract.HistoryIndexEntry
import io.github.stream29.kodex.app.agent.contract.HistoryIndexEntryKind
import io.github.stream29.kodex.app.agent.contract.HistoryIndexViewModel
import io.github.stream29.kodex.app.agent.contract.HistoryIndexWindow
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
import io.github.stream29.kodex.cli.historyindex.HistoryIndexNavigation
import io.github.stream29.kodex.cli.historyindex.HistoryIndexTarget
import io.github.stream29.kodex.cli.historyindex.LocalHistoryIndexNavigation
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestionOption
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.tool.unifiedexec.ExecCommandArguments
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val ansiSnapshots = SnapshotStrategy { mosaic ->
    mosaic.draw().render(AnsiLevel.TRUECOLOR, supportsKittyUnderlines = false)
}

val agentHistoryEntryInteractionTest by testSuite {
    test("parent History aligns creation and completion, with separate prompt and Enter hit targets") {
        val child = AgentId(37)
        val created = StableSubagentCreatedEvent(child, "Reviewer", "**First prompt line**\n\nSecond prompt line")
        val spawn = FakeMessage(4, MessageHistoryItemState.Ready(created, 2.seconds))
        val completion = FakeMessage(5, MessageHistoryItemState.Ready(StableSubagentCompletedEvent(child), 3.seconds))
        val legacy = FakeMessage(6, MessageHistoryItemState.Ready(StableSubagentCreatedEvent(AgentId(38)), 4.seconds))
        val letter = FakeMessage(7, MessageHistoryItemState.Ready(
            StableUserMessage(listOf(ContentItem.InputText("Review sent")), child, "Reviewer"), Duration.ZERO,
        ))
        val owner = object : HistoryIndexViewModel {
            override val window = MutableStateFlow(HistoryIndexWindow(11, listOf(
                HistoryIndexEntry(4, HistoryIndexEntryKind.AgentMessage, "Reviewer (spawned)", createdChildAgentId = child),
                HistoryIndexEntry(6, HistoryIndexEntryKind.AgentMessage, "Subagent #38 created", createdChildAgentId = AgentId(38)),
            ), revision = 2))
            override var isActive = true
            override fun contains(generation: Long, index: Int) =
                isActive && generation == window.value.generation && window.value.entryAtOrNull(index) != null
            override fun checkOut(generation: Long, index: Int): Boolean = error("Enter must not scroll the parent")
            override fun close() { isActive = false }
        }
        val opened = Channel<Pair<HistoryIndexTarget, AgentId>>(Channel.UNLIMITED)
        val navigation = HistoryIndexNavigation(owner, { target, agent -> check(opened.trySend(target to agent).isSuccess) })
        val title = "Subagent Reviewer (#37) created"
        val items = listOf(spawn, completion, legacy, letter, FakeTool(index = 8))
        runMosaicTest {
            val initial = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    CompositionLocalProvider(LocalHistoryIndexNavigation provides navigation) {
                        Column(Modifier.width(56)) {
                            for (item in items) {
                                HistoryItemContent(item, MosaicHistoryItemRenderer(item, 1, null, null))
                            }
                        }
                    }
                }
            }
            suspend fun waitFor(description: String, predicate: (String) -> Boolean): String {
                val current = draw().render(AnsiLevel.NONE, supportsKittyUnderlines = false)
                if (predicate(current)) return current
                return withTimeoutOrNull(5_000) {
                    var snapshot: String
                    do { snapshot = awaitSnapshot() } while (!predicate(snapshot))
                    snapshot
                } ?: error("$description:\n${draw().render(AnsiLevel.NONE, supportsKittyUnderlines = false)}")
            }
            suspend fun click(x: Int, y: Int) {
                sendMouseEvent(MouseEvent(x, y, MouseEvent.Type.Press, MouseEvent.Button.Left))
                sendMouseEvent(MouseEvent(x, y, MouseEvent.Type.Release))
            }
            val collapsed = initial.lines()
            assertTrue(collapsed[0].startsWith("> $title +2s") && collapsed[0].endsWith("[Enter]"), initial)
            assertTrue(collapsed[1].startsWith("Subagent #37 completed +3s") && collapsed[1].endsWith("[Enter]"), initial)
            assertTrue(collapsed[2].startsWith("Subagent #38 created +4s") && collapsed[2].endsWith("[Enter]"), initial)
            assertTrue(collapsed.any { "Subagent Reviewer (#37)" in it && "created" !in it }, initial)
            assertTrue(collapsed.last().startsWith("> demo"), initial)
            assertFalse("Spawn prompt" in initial || "prompt line" in initial || '\u00B7' in initial, initial)

            click(collapsed[0].indexOf("[Enter]") + 2, 0)
            // Mosaic dispatches queued input on a frame. Navigation itself need not redraw the card.
            val navigationTarget = withTimeoutOrNull(5_000) {
                var target = opened.tryReceive().getOrNull()
                while (target == null) {
                    try {
                        awaitSnapshot(100.milliseconds)
                    } catch (_: TimeoutCancellationException) {
                        // The frame can deliver Enter without producing a new snapshot.
                    }
                    target = opened.tryReceive().getOrNull()
                }
                target
            }
            val (target, enteredChild) = checkNotNull(navigationTarget) {
                "Enter did not submit a navigation target:\n${draw().render(AnsiLevel.NONE, supportsKittyUnderlines = false)}"
            }
            assertSame(owner, target.viewModel)
            assertEquals(4, target.index)
            assertEquals(11L, target.generation)
            assertEquals(2L, target.revision)
            assertEquals(child, enteredChild)
            assertFalse("prompt line" in draw().render(AnsiLevel.NONE, supportsKittyUnderlines = false))

            click(1, 0)
            val expanded = waitFor("Prompt did not open") { "Second prompt line" in it }
            assertTrue(expanded.lines().first().startsWith("v $title +2s"), expanded)
            assertTrue(expanded.indexOf("First prompt line") in 1 until expanded.indexOf("Second prompt line"), expanded)
            assertTrue(expanded.indexOf("Second prompt line") < expanded.indexOf("Subagent #37 completed"), expanded)
            assertFalse("**First prompt line**" in expanded || '\u00B7' in expanded, expanded)
            click(1, 0)
            val closed = waitFor("Prompt did not close") { it.startsWith("> $title") && "prompt line" !in it }
            assertEquals(initial, closed)
            assertTrue(opened.tryReceive().isFailure)
        }
        owner.close()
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
