package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.cli.historyindex.*

import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import com.jakewharton.mosaic.layout.height
import com.jakewharton.mosaic.layout.KeyEvent
import com.jakewharton.mosaic.layout.onPreviewKeyEvent
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.terminal.AnsiLevel
import com.jakewharton.mosaic.terminal.KeyboardEvent
import com.jakewharton.mosaic.terminal.MouseEvent
import com.jakewharton.mosaic.testing.SnapshotStrategy
import com.jakewharton.mosaic.testing.TestMosaic
import com.jakewharton.mosaic.testing.runMosaicTest as runScene
import com.jakewharton.mosaic.ui.Color
import com.jakewharton.mosaic.ui.Column
import com.jakewharton.mosaic.ui.Row
import com.jakewharton.mosaic.ui.Text
import com.jakewharton.mosaic.ui.unit.IntOffset
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.app.agent.contract.AgentTerminal
import io.github.stream29.kodex.app.agent.contract.AgentTerminalRegistry
import io.github.stream29.kodex.app.agent.contract.AgentViewModel
import io.github.stream29.kodex.app.faketest.startFakeRpcFrontendFixture as startRpcFrontendFixture
import io.github.stream29.kodex.app.agent.contract.HistoryIndexEntry
import io.github.stream29.kodex.app.agent.contract.HistoryIndexEntryDetail
import io.github.stream29.kodex.app.agent.contract.HistoryIndexEntryKind
import io.github.stream29.kodex.app.agent.contract.HistoryIndexViewModel
import io.github.stream29.kodex.app.agent.contract.HistoryIndexWindow
import io.github.stream29.kodex.app.application.contract.ApplicationPopupState
import io.github.stream29.kodex.app.application.contract.TerminalOutputReader
import io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers
import io.github.stream29.kodex.cli.components.LazyListState
import io.github.stream29.kodex.cli.components.DefaultTuiColorScheme
import io.github.stream29.kodex.cli.components.TuiDropdownState
import io.github.stream29.kodex.cli.components.TuiPopupHost
import io.github.stream29.kodex.cli.components.TuiTheme
import io.github.stream29.kodex.cli.components.rememberTuiDropdownState
import io.github.stream29.kodex.cli.components.rememberTuiPopupAnchor
import io.github.stream29.kodex.cli.components.tuiPopupAnchor
import io.github.stream29.kodex.cli.settings.SidebarContent
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestionOption
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalOutputFrame
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.TerminalLifecycle
import io.github.stream29.kodex.utils.shellclient.Shell
import io.github.stream29.kodex.utils.shellclient.ShellType
import io.github.stream29.kodex.utils.shellclient.StdoutSlice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.transformWhile
import kotlinx.io.files.Path
import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.assertSame
import kotlin.math.roundToInt
import kotlin.time.Instant

private const val TestCollapsedButtonColumns: Int = SessionSidebarCollapsedButtonColumns
private const val TestCollapsedButtonRows: Int = SessionSidebarCollapsedButtonRows

val sessionSidebarTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("terminal inspector renders the backend omission between retained head and tail") {
        val head = "retained head\n".encodeToByteArray()
        val tail = "retained tail\n".encodeToByteArray()
        val omitted = 1234uL
        val total = head.size.toULong() + omitted + tail.size.toULong()
        val session = TestTerminal(7, "test command").apply {
            retainedSlice = StdoutSlice(head, tail, omitted, 0uL, total, total)
            lifecycle.value = TerminalLifecycle.Exited(0)
        }
        val reader = TerminalOutputReader(session)
        runMosaicTest {
            setContentAndSnapshot {
                WithMosaicComponentRenderers {
                    TuiPopupHost(Modifier.width(76).height(16)) {
                        LaunchedEffect(reader) { reader.observe() }
                        MosaicTerminalOutput(76, 16, "Output", "test command", reader.state) {}
                    }
                }
            }
            val snapshot = awaitSnapshotContaining("Exit code 0")
            val lines = snapshot.lines()
            val headRow = lines.indexOfFirst { "retained head" in it }
            val noticeRow = lines.indexOfFirst { "1234 bytes omitted by backend" in it }
            val tailRow = lines.indexOfFirst { "retained tail" in it }
            assertTrue(headRow >= 0 && noticeRow == headRow + 1 && tailRow == noticeRow + 1, snapshot)
            assertFalse('\u00B7' in snapshot, snapshot)
        }
    }

    for ((columns, rows) in listOf(30 to 9, 76 to 16)) {
        test("terminal output dialog follows, pages, and returns to the original menu at ${columns}x$rows") {
            val fixture = startRpcFrontendFixture(this)
            try {
                val real = requireNotNull(fixture.create().rootAgent.value)
                val session = TestTerminal(7, "long test command " + "argument ".repeat(15), "读取输出 🧪")
                session.output.value = (1..64).joinToString("") { "sample $it 界界 ${"cell".repeat(13)}\n" }.encodeToByteArray()
                val registry = MutableStateFlow(terminalMap(session))
                val agent = object : AgentViewModel by real {
                    override val terminals = object : AgentTerminalRegistry { override val terminals = registry }
                }
                var fallback = 0
                runMosaicTest {
                    setContentAndSnapshot {
                        io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                            val state = rememberApplicationOverlays(
                                agent, SidebarContent.TerminalSessions, SidebarContent.None, ApplicationPopupState.Closed,
                            )
                            val anchor = rememberTuiPopupAnchor()
                            LaunchedEffect(anchor) {
                                snapshotFlow { anchor.isPlaced }.first { it }
                                state.openMenu(ApplicationOverlayMenu.Shell(
                                    SessionSidebarSide.Left, mosaicShellMenu(ShellSessionMenuRequest(session, anchor, null)),
                                ))
                            }
                            TuiPopupHost(Modifier.width(columns).height(rows)) {
                                Text("fixture sidebar", Modifier.tuiPopupAnchor(anchor))
                                ApplicationSidebarOverlaysContent(
                                    state, agent, rememberMosaicSidebarOverlayRenderer(columns, rows),
                                    rememberMosaicIndexOverlayRenderer(columns, rows),
                                    onShellOutputFallback = { fallback++ },
                                )
                            }
                        }
                    }
                    val menu = awaitSnapshotContaining("View output")
                    assertTrue("读取输出" in menu, menu)
                    if (columns >= 70) {
                        assertTrue("Terminal: ${session.id.value}" in menu, menu)
                        assertTrue("Environment: ${session.environmentName}" in menu, menu)
                        assertTrue("Kill terminal" in menu, menu)
                    }
                    assertEquals(0, session.readCount)
                    sendKeyEvent(KeyboardEvent(13))
                    val latest = awaitSnapshotContaining("cell")
                    assertTrue("读取输出" in latest)
                    sendKeyEvent(KeyboardEvent(KeyboardEvent.PageUp))
                    val paused = awaitSnapshotContaining("[↓]")
                    assertTrue("读取输出" in paused)
                    sendKeyEvent(KeyboardEvent(KeyboardEvent.PageDown))
                    var resumed = awaitSnapshot()
                    if ("[↓]" in resumed) {
                        sendKeyEvent(KeyboardEvent(KeyboardEvent.PageDown))
                        resumed = awaitSnapshot()
                    }
                    assertFalse("[↓]" in resumed, resumed)
                    sendKeyEvent(KeyboardEvent(27))
                    awaitSnapshotContaining("View output")
                    val stopped = session.readCount
                    delay(225)
                    assertEquals(stopped, session.readCount)
                    sendKeyEvent(KeyboardEvent(13))
                    awaitSnapshotContaining("读取输出")
                    session.output.value += "FINAL🙂\n".encodeToByteArray()
                    session.lifecycle.value = TerminalLifecycle.Exited(23)
                    val completed = awaitSnapshotContaining("Exit code 23")
                    assertTrue("FINAL" in completed, completed)
                    assertTrue("读取输出" in completed, completed)
                    sendKeyEvent(KeyboardEvent(27))
                    val recent = awaitSnapshotContaining("View output")
                    assertFalse("Kill terminal" in recent, recent)
                    registry.value = emptyMap()
                    awaitSnapshotContaining("fixture sidebar")
                    assertEquals(0, fallback)
                    assertEquals(0, session.closeCount)
                }
            } finally { fixture.closeAndJoin() }
        }
    }

    test("primary clicking a terminal session row opens read-only output directly without closing") {
        val fixture = startRpcFrontendFixture(this)
        try {
            val real = requireNotNull(fixture.create().rootAgent.value)
            val session = TestTerminal(9, "echo direct", "Direct inspector")
            session.output.value = "tui direct output\n".encodeToByteArray()
            val registry = MutableStateFlow(terminalMap(session))
            val agent = object : AgentViewModel by real {
                override val terminals = object : AgentTerminalRegistry { override val terminals = registry }
            }
            var fallback = 0
            runMosaicTest {
                setContentAndSnapshot {
                    io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                        val state = rememberApplicationOverlays(
                            agent, SidebarContent.None, SidebarContent.TerminalSessions, ApplicationPopupState.Closed,
                        )
                        TuiPopupHost(Modifier.width(44).height(12)) {
                            SessionSidebar(
                                side = SessionSidebarSide.Right,
                                content = SidebarContent.TerminalSessions,
                                selectedAgent = agent,
                                columns = 24,
                                rows = 12,
                                onToggleExpanded = {},
                                onOpenShellSessionMenu = { request ->
                                    state.openMenu(ApplicationOverlayMenu.Shell(SessionSidebarSide.Right, mosaicShellMenu(request)))
                                },
                                onOpenShellSessionOutput = { request ->
                                    val opening = mosaicShellMenu(request)
                                    mosaicShellOutputPlacement(opening)?.let { placement ->
                                        state.openDirectShellOutput(
                                            ApplicationOverlayMenu.Shell(SessionSidebarSide.Right, opening),
                                            agent,
                                            placement,
                                        )
                                    }
                                },
                            )
                            ApplicationSidebarOverlaysContent(
                                state, agent, rememberMosaicSidebarOverlayRenderer(44, 12),
                                rememberMosaicIndexOverlayRenderer(44, 12),
                                onShellOutputFallback = { fallback++ },
                            )
                        }
                    }
                }
                val initial = awaitSnapshotContaining("● Direct inspector")
                assertFalse("tui direct output" in initial, initial)
                sendMouseEvent(MouseEvent(x = 4, y = 2, type = MouseEvent.Type.Press, button = MouseEvent.Button.Left))
                sendMouseEvent(MouseEvent(x = 4, y = 2, type = MouseEvent.Type.Release, button = MouseEvent.Button.Left))
                val opened = awaitSnapshotContaining("tui direct output")
                assertTrue("Dismiss" in opened, opened)
                assertFalse("Kill terminal" in opened, opened)
                assertEquals(0, session.closeCount)
                sendKeyEvent(KeyboardEvent(27))
                val dismissed = awaitSnapshotContaining("● Direct inspector")
                assertFalse("tui direct output" in dismissed, dismissed)
                assertFalse("Kill terminal" in dismissed, dismissed)
                assertEquals(0, fallback)
                assertEquals(0, session.closeCount)
            }
        } finally { fixture.closeAndJoin() }
    }

    test("collapsedButtonLayoutConstantsRemainCompileTimeConstants") {
        assertEquals(3, TestCollapsedButtonColumns)
        assertEquals(1, TestCollapsedButtonRows)
    }

    test("noneSidebarShowsAnEmptyBody") {
        runMosaicTest {
            val snapshot = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                SessionSidebar(
                    side = SessionSidebarSide.Left,
                    content = SidebarContent.None,
                    selectedAgent = null,
                    columns = 28,
                    rows = 8,
                    onHoverChanged = {},
                    onToggleExpanded = {},
                    onOpenShellSessionMenu = {},
                )
            }
            }

            assertTrue("[—]" in snapshot, snapshot)
            assertTrue("None" in snapshot, snapshot)
            assertFalse("Terminal sessions" in snapshot, snapshot)
            assertFalse("No Agent selected" in snapshot, snapshot)
        }
    }

    test("terminalSessionsCanRenderOnBothSides") {
        runMosaicTest {
            val snapshot = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                Row {
                    SessionSidebar(
                        side = SessionSidebarSide.Left,
                        content = SidebarContent.TerminalSessions,
                        selectedAgent = null,
                        columns = 28,
                        rows = 2,
                        onHoverChanged = {},
                        onToggleExpanded = {},
                        onOpenShellSessionMenu = {},
                    )
                    SessionSidebar(
                        side = SessionSidebarSide.Right,
                        content = SidebarContent.TerminalSessions,
                        selectedAgent = null,
                        columns = 28,
                        rows = 2,
                        onHoverChanged = {},
                        onToggleExpanded = {},
                        onOpenShellSessionMenu = {},
                    )
                }
            }
            }

            assertEquals(2, "Terminal sessions".toRegex().findAll(snapshot).count())
        }
    }

    test("running terminal menu kills its terminal") {
        val session = TestTerminal()
        runMosaicTest {
            setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                val anchor = rememberTuiPopupAnchor()
                TuiPopupHost(modifier = Modifier.width(48).height(12)) {
                    Text("terminal", modifier = Modifier.tuiPopupAnchor(anchor))
                    SidebarShellMenuContent(
                        opening = mosaicShellMenu(
                            ShellSessionMenuRequest(
                                session = session,
                                anchor = anchor,
                                clickPosition = null,
                            ),
                        ),
                        renderer = rememberMosaicSidebarOverlayRenderer(0, 0),
                        onDismiss = {},
                    )
                }
            }
            }
            awaitSnapshotContaining("Kill terminal")

            sendKeyEvent(KeyboardEvent(codepoint = 13))
            awaitSnapshot()
        }

        assertEquals(1, session.closeCount)
    }

    test("terminal rows show names, ref, and environment without the command") {
        runMosaicTest {
            setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                TuiPopupHost(modifier = Modifier.width(48).height(4)) {
                    val renderer = rememberMosaicSidebarOverlayRenderer(48, 1)
                    Column(modifier = Modifier.width(48)) {
                        ShellSessionSidebarContent(
                            side = SessionSidebarSide.Left,
                            session = TestTerminal(
                                index = 41,
                                command = "command-one",
                                name = "first",
                            ),
                            renderer = renderer,
                        )
                        ShellSessionSidebarContent(
                            side = SessionSidebarSide.Left,
                            session = TestTerminal(
                                index = 42,
                                command = "command-two",
                                name = "abcdefghijklmnop",
                            ),
                            renderer = renderer,
                        )
                    }
                }
            }
            }

            val snapshot = awaitSnapshot()
            assertTrue("● first" in snapshot, snapshot)
            assertTrue("● abcdefghijklmnop" in snapshot, snapshot)
            assertTrue(TestTerminal(41).id.value in snapshot, snapshot)
            assertTrue(TestTerminal(42).id.value in snapshot, snapshot)
            assertTrue("Fixture environment" in snapshot, snapshot)
            assertFalse("command-" in snapshot, snapshot)
            assertEquals(2, snapshot.lines().count { line -> "● " in line }, snapshot)
        }
    }

    test("terminal hover shows the registered name and complete command without optional metadata") {
        val session = TestTerminal(
            index = 42,
            command = "echo first\necho second",
            name = "Inspect command output",
        )
        runMosaicTest {
            setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                TuiPopupHost(modifier = Modifier.width(64).height(14)) {
                    val anchor = rememberTuiPopupAnchor()
                    Text("● echo...", modifier = Modifier.tuiPopupAnchor(anchor))
                    val request = remember(anchor) {
                        ShellSessionInteractionRequest(
                            side = SessionSidebarSide.Left,
                            session = session,
                            anchor = anchor,
                        )
                    }
                    SidebarShellHoverContent(
                        interaction = remember(request) { mosaicShellHover(request) },
                        renderer = rememberMosaicSidebarOverlayRenderer(52, 13),
                        onHoverChanged = {},
                    )
                }
            }
            }

            val snapshot = awaitSnapshotContaining("echo second")
            assertTrue("Inspect command output" in snapshot, snapshot)
            assertTrue("Terminal: ${session.id.value}" in snapshot, snapshot)
            assertTrue("echo first" in snapshot, snapshot)
            assertTrue("Environment: ${session.environmentName}" in snapshot, snapshot)
            assertTrue("Workdir: /work" in snapshot, snapshot)
            assertFalse("Shell:" in snapshot, snapshot)
        }
    }

    test("terminal hover starts after its delay and shows metadata, full command and growing output") {
        val session = TestTerminal(
            index = 42, command = "echo first\necho second", name = "Live terminal",
            workdir = "/tmp/example", shell = "/bin/bash",
        )
        val newest = "first line\nnew line\n".encodeToByteArray()
        session.output.value = "first line\n".encodeToByteArray()
        runMosaicTest {
            val initial = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    val anchor = rememberTuiPopupAnchor()
                    val request = remember(anchor) { ShellSessionInteractionRequest(SessionSidebarSide.Left, session, anchor) }
                    TuiPopupHost(Modifier.width(80).height(16)) {
                        Text("sidebar", Modifier.tuiPopupAnchor(anchor))
                        SidebarShellHoverContent(
                            interaction = remember(request) { mosaicShellHover(request) },
                            renderer = rememberMosaicSidebarOverlayRenderer(64, 15),
                            onHoverChanged = {},
                        )
                    }
                }
            }
            assertFalse("echo second" in initial, initial)
            assertEquals(0, session.readCount)
            val snapshot = awaitSnapshotContaining("first line")
            listOf("Live terminal", "Terminal: ${session.id.value}", "Environment: ${session.environmentName}",
                "Workdir: /tmp/example", "Shell: /bin/bash", "echo first", "echo second")
                .forEach { assertTrue(it in snapshot, snapshot) }
            session.output.value = newest
            val updated = awaitSnapshotContaining("new line")
            assertTrue("Reading output" !in updated, updated)
            session.lifecycle.value = TerminalLifecycle.Exited(0)
            val recent = awaitSnapshotContaining("Status: exit 0")
            assertTrue("Live terminal" in recent && "new line" in recent, recent)
        }
        assertEquals(0, session.closeCount)
    }

    test("historyIndexRendersAConnectedOldestFirstTimeline") {
        val viewModel = TestHistoryIndexViewModel(
            entries = listOf(
                HistoryIndexEntry(0, HistoryIndexEntryKind.CompactionPoint, "Context compacted"),
                HistoryIndexEntry(2, HistoryIndexEntryKind.UserMessage, "Question"),
                HistoryIndexEntry(5, HistoryIndexEntryKind.AssistantFinal, "Answer"),
            ),
        )
        runMosaicTest {
            setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                HistoryIndexSidebarBody(
                    viewModel = viewModel,
                    columns = 28,
                    rows = 4,
                )
            }
            }
            val snapshot = awaitSnapshotContaining("Answer")

            assertEquals(
                listOf(
                    "┌● Context compacted",
                    "├● Question",
                    "└● Answer",
                ),
                snapshot.lines().map(String::trimEnd).filter(String::isNotEmpty),
            )
        }
    }

    test("historyIndexContextMenuShowsIndexAndRunsGoTo") {
        var checkOutCount = 0
        runMosaicTest {
            setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                TuiPopupHost(modifier = Modifier.width(30).height(5)) {
                    val anchor = rememberTuiPopupAnchor()
                    Text("entry", modifier = Modifier.tuiPopupAnchor(anchor))
                    HistoryIndexContextMenuPopup(
                        anchor = anchor,
                        clickPosition = null,
                        index = 42,
                        timestamp = null,
                        actions = listOf(HistoryIndexMenuAction("GoTo", "Go to") { checkOutCount += 1 }),
                        onDismissRequest = {},
                    )
                }
            }
            }
            val snapshot = awaitSnapshotContaining("Go to")
            assertTrue("Index: 42" in snapshot, snapshot)

            sendKeyEvent(KeyboardEvent(codepoint = 13))
            awaitSnapshot()
        }

        assertEquals(1, checkOutCount)
    }

    test("history Index hover is opaque outside the row edge") {
        val viewModel = TestHistoryIndexViewModel(
            entries = listOf(
                HistoryIndexEntry(
                    index = 7,
                    kind = HistoryIndexEntryKind.UserMessage,
                    summary = "Complete content",
                ),
            ),
        )
        runMosaicTest {
            setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                TuiPopupHost(modifier = Modifier.width(40).height(8)) {
                    val anchor = rememberTuiPopupAnchor()
                    Column {
                        Text("entry", modifier = Modifier.tuiPopupAnchor(anchor))
                        repeat(7) {
                            Text("x".repeat(40))
                        }
                    }
                    val current = remember(anchor) {
                        HistoryIndexInteractionRequest(
                            side = HistoryIndexSide.Left,
                            viewModel = viewModel,
                            generation = 0,
                            index = 7,
                            anchor = anchor,
                        )
                    }
                    HistoryIndexHoverContent(
                        interaction = remember(current) { mosaicIndexHover(current) },
                        renderer = rememberMosaicIndexOverlayRenderer(30, 7),
                        onHoverChanged = {},
                        onDismiss = {},
                    )
                }
            }
            }
            val snapshot = awaitSnapshotContaining("Complete content")
            assertTrue("User message" in snapshot, snapshot)
            assertTrue("Index: 7" in snapshot, snapshot)
            assertEquals(6, snapshot.lines()[1].indexOf("User message"), snapshot)
            assertTrue("User message    x" in snapshot.lines()[1], snapshot)
        }
    }

    test("requestUserInputHoverReusesTheHistoryReadOnlyForm") {
        val event = StableAskUserEvent(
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
                    RequestUserInputQuestion(
                        id = "note",
                        header = "Note",
                        question = "Anything else?",
                    ),
                ),
            ),
            response = RequestUserInputResponse(
                answers = mapOf(
                    "layout" to RequestUserInputAnswer(listOf("Compact")),
                    "note" to RequestUserInputAnswer(listOf("Keep it readable")),
                ),
            ),
        )
        val viewModel = TestHistoryIndexViewModel(
            entries = listOf(
                HistoryIndexEntry(
                    index = 7,
                    kind = HistoryIndexEntryKind.RequestUserInput,
                    summary = "Which layout should be used?",
                ),
            ),
            details = mapOf(
                7 to HistoryIndexEntryDetail(
                    kind = HistoryIndexEntryKind.RequestUserInput,
                    content = "fallback",
                    requestUserInput = event,
                ),
            ),
        )

        runMosaicTest {
            setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                TuiPopupHost(modifier = Modifier.width(60).height(12)) {
                    val anchor = rememberTuiPopupAnchor()
                    Text("entry", modifier = Modifier.tuiPopupAnchor(anchor))
                    HistoryIndexHoverContent(
                        interaction = mosaicIndexHover(
                            HistoryIndexInteractionRequest(
                                side = HistoryIndexSide.Left,
                                viewModel = viewModel,
                                generation = 0,
                                index = 7,
                                anchor = anchor,
                            ),
                        ),
                        renderer = rememberMosaicIndexOverlayRenderer(50, 11),
                        onHoverChanged = {},
                        onDismiss = {},
                    )
                }
            }
            }
            val snapshot = awaitSnapshotContaining("Keep it readable")
            assertTrue("Layout: Which layout should be used?" in snapshot, snapshot)
            assertTrue("[● Compact]" in snapshot, snapshot)
            assertTrue("  Use less space" in snapshot, snapshot)
            assertTrue("Note: Anything else?" in snapshot, snapshot)
            assertTrue("  > Keep it readable" in snapshot, snapshot)
            assertFalse("Detailed" in snapshot, snapshot)
            assertFalse("Options:" in snapshot, snapshot)
            assertFalse("Answer:" in snapshot, snapshot)
        }
    }

    test("historyIndexInitiallyFollowsTheLatestEntry") {
        val viewModel = TestHistoryIndexViewModel(
            entries = listOf(
                HistoryIndexEntry(0, HistoryIndexEntryKind.CompactionPoint, "Context compacted"),
                HistoryIndexEntry(1, HistoryIndexEntryKind.UserMessage, "Question"),
                HistoryIndexEntry(2, HistoryIndexEntryKind.AssistantCommentary, "Thinking"),
            ),
        )
        val listState = LazyListState().apply { requestScrollToEnd() }
        runMosaicTest {
            setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                HistoryIndexSidebarBody(
                    viewModel = viewModel,
                    columns = 28,
                    rows = 2,
                    listState = listState,
                )
            }
            }
            awaitSnapshotContaining("Thinking")

            viewModel.append(
                HistoryIndexEntry(3, HistoryIndexEntryKind.AssistantFinal, "Answer"),
            )
            val snapshot = awaitSnapshotContaining("Answer")
            assertTrue("Question" !in snapshot, snapshot)
            assertFalse(listState.canScrollForward)
        }
    }

    test("historyIndexStopsFollowingWhileReadingOlderEntries") {
        val viewModel = TestHistoryIndexViewModel(
            entries = listOf(
                HistoryIndexEntry(0, HistoryIndexEntryKind.CompactionPoint, "Context compacted"),
                HistoryIndexEntry(1, HistoryIndexEntryKind.UserMessage, "Question"),
                HistoryIndexEntry(2, HistoryIndexEntryKind.AssistantCommentary, "Thinking"),
            ),
        )
        val listState = LazyListState().apply { requestScrollToEnd() }
        runMosaicTest {
            setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                HistoryIndexSidebarBody(
                    viewModel = viewModel,
                    columns = 28,
                    rows = 2,
                    listState = listState,
                )
            }
            }
            awaitSnapshotContaining("Thinking")

            sendKeyEvent(KeyboardEvent(KeyboardEvent.PageUp))
            awaitSnapshotContaining("Context compacted")
            viewModel.append(
                HistoryIndexEntry(3, HistoryIndexEntryKind.AssistantFinal, "Answer"),
            )
            val readingOlder = awaitSnapshot()
            assertTrue("Context compacted" in readingOlder, readingOlder)
            assertTrue("Answer" !in readingOlder, readingOlder)
            assertTrue(listState.canScrollForward)

            sendKeyEvent(KeyboardEvent(KeyboardEvent.PageDown))
            awaitSnapshotContaining("Thinking")
            sendKeyEvent(KeyboardEvent(KeyboardEvent.PageDown))
            awaitSnapshotContaining("Answer")
            viewModel.append(
                HistoryIndexEntry(4, HistoryIndexEntryKind.AgentMessage, "Agent body"),
            )
            val followingAgain = awaitSnapshotContaining("Agent body")
            assertTrue("Context compacted" !in followingAgain, followingAgain)
            assertFalse(listState.canScrollForward)
        }
    }

    test("splitterUsesBackgroundStateColorsWithoutAGlyph") {
        val scheme = DefaultTuiColorScheme
        val ansiSnapshots = SnapshotStrategy { mosaic ->
            mosaic.draw().render(AnsiLevel.TRUECOLOR, supportsKittyUnderlines = false)
        }
        runMosaicTest(snapshotStrategy = ansiSnapshots) {
            val idle = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                TuiTheme(colorScheme = scheme) {
                    Row {
                        SessionSidebar(
                            side = SessionSidebarSide.Left,
                            content = SidebarContent.None,
                            selectedAgent = null,
                            columns = 8,
                            rows = 2,
                            onHoverChanged = {},
                            onToggleExpanded = {},
                            onOpenShellSessionMenu = {},
                        )
                        Text("M")
                    }
                }
            }
            }
            assertFalse(scheme.surfaceContainerHover.backgroundEscape() in idle, idle)
            assertFalse(scheme.surfaceContainerActive.backgroundEscape() in idle, idle)
            assertFalse("│" in idle || "|" in idle, idle)
            awaitSnapshot() // settle initial focus frame on header collapse button

            sendMouseEvent(MouseEvent(7, 1, MouseEvent.Type.Motion))
            val hovered = awaitSnapshot()
            assertTrue(scheme.surfaceContainerHover.backgroundEscape() in hovered, hovered)

            sendMouseEvent(MouseEvent(7, 1, MouseEvent.Type.Press, MouseEvent.Button.Left))
            val active = awaitSnapshot()
            assertTrue(scheme.surfaceContainerActive.backgroundEscape() in active, active)

            sendMouseEvent(MouseEvent(7, 1, MouseEvent.Type.Release))
            awaitSnapshot()
        }
    }

    test("splitterTracksCapturedPointerWhileItsBoundaryMoves") {
        var columns by mutableStateOf(8)
        val started = mutableListOf<Int>()
        val resized = mutableListOf<Int>()
        val ended = mutableListOf<Int>()

        runMosaicTest {
            setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                SessionSidebar(
                    side = SessionSidebarSide.Left,
                    content = SidebarContent.None,
                    selectedAgent = null,
                    columns = columns,
                    rows = 2,
                    onHoverChanged = {},
                    onToggleExpanded = {},
                    onOpenShellSessionMenu = {},
                    onResizeStart = started::add,
                    onResize = { requested ->
                        resized += requested
                        columns = requested
                    },
                    onResizeEnd = ended::add,
                )
            }
            }

            sendMouseEvent(MouseEvent(7, 1, MouseEvent.Type.Press, MouseEvent.Button.Left))
            awaitSnapshot()
            sendMouseEvent(MouseEvent(11, 1, MouseEvent.Type.Drag, MouseEvent.Button.Left))
            awaitSnapshot()
            sendMouseEvent(MouseEvent(13, 1, MouseEvent.Type.Drag, MouseEvent.Button.Left))
            awaitSnapshot()
            sendMouseEvent(MouseEvent(13, 1, MouseEvent.Type.Release))
            awaitSnapshot()
        }

        assertEquals(listOf(8), started)
        assertEquals(listOf(12, 14, 14), resized)
        assertEquals(listOf(14), ended)
        assertEquals(14, columns)
    }

    for (side in SessionSidebarSide.entries) {
        test("$side splitter clears preview and commit in the same Escape/Drag/Release batch") {
            val handle = SessionSidebarResizeHandle()
            val resized = mutableListOf<Int>()
            val committed = mutableListOf<Int>()
            var cancelled = 0
            val x = if (side == SessionSidebarSide.Left) 7 else 0
            val moved = if (side == SessionSidebarSide.Left) 11 else 4
            val scheme = DefaultTuiColorScheme
            val ansi = SnapshotStrategy { mosaic -> mosaic.draw().render(AnsiLevel.TRUECOLOR, false) }
            runMosaicTest(ansi) {
                setContentAndSnapshot {
                    TuiTheme(colorScheme = scheme) {
                        Column(Modifier.onPreviewKeyEvent { it == KeyEvent("Escape") && handle.cancel() }) {
                            SessionSidebarFrame(
                                side, 8, 2, resizeHandle = handle, onResize = { resized += it },
                                onResizeEnd = { committed += it }, onResizeCancel = { cancelled++ },
                            ) { width -> Text("", Modifier.width(width)) }
                        }
                    }
                }
                sendMouseEvent(MouseEvent(x, 1, MouseEvent.Type.Press, MouseEvent.Button.Left))
                val dragging = awaitSnapshot()
                assertTrue(scheme.surfaceContainerActive.backgroundEscape() in dragging, dragging)
                sendKeyEvent(KeyboardEvent(27))
                sendMouseEvent(MouseEvent(moved, 1, MouseEvent.Type.Drag, MouseEvent.Button.Left))
                sendMouseEvent(MouseEvent(moved, 1, MouseEvent.Type.Release))
                val stopped = awaitSnapshot()
                assertFalse(scheme.surfaceContainerActive.backgroundEscape() in stopped, stopped)
                assertEquals(1, cancelled)
                assertTrue(resized.isEmpty())
                assertTrue(committed.isEmpty())
                assertFalse(handle.cancel())
            }
        }
    }

    for (unmount in listOf(false, true)) {
        test("splitter cannot commit an old gesture after ${if (unmount) "unmount" else "disable"}") {
            val handle = SessionSidebarResizeHandle()
            val resized = mutableListOf<Int>()
            val committed = mutableListOf<Int>()
            var cancelled by mutableStateOf(0)
            var available by mutableStateOf(true)
            runMosaicTest {
                setContentAndSnapshot {
                    Row {
                        if (!unmount || available) {
                            SessionSidebarFrame(
                                SessionSidebarSide.Left, 8, 2, resizable = available, resizeHandle = handle,
                                onResize = { resized += it }, onResizeEnd = { committed += it },
                                onResizeCancel = { cancelled++ },
                            ) { width -> Text("", Modifier.width(width)) }
                        }
                        Text("Cancelled: $cancelled")
                    }
                }
                sendMouseEvent(MouseEvent(7, 1, MouseEvent.Type.Press, MouseEvent.Button.Left))
                awaitSnapshot()
                available = false
                awaitSnapshotContaining("Cancelled: 1")
                assertFalse(handle.cancel())
                available = true
                awaitSnapshot()
                sendMouseEvent(MouseEvent(11, 1, MouseEvent.Type.Drag, MouseEvent.Button.Left))
                sendMouseEvent(MouseEvent(11, 1, MouseEvent.Type.Release))
                // A fresh gesture also flushes the old tail and must be the only one to commit.
                sendMouseEvent(MouseEvent(7, 1, MouseEvent.Type.Press, MouseEvent.Button.Left))
                sendMouseEvent(MouseEvent(11, 1, MouseEvent.Type.Release))
                kotlinx.coroutines.withTimeoutOrNull(150) { awaitSnapshot() }
                assertEquals(listOf(12), resized)
                assertEquals(listOf(12), committed)
                assertEquals(1, cancelled)
            }
        }
    }

    test("shiftDragIsNotConsumedByTheSplitter") {
        val events = mutableListOf<Int>()
        runMosaicTest {
            setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                SessionSidebar(
                    side = SessionSidebarSide.Left,
                    content = SidebarContent.None,
                    selectedAgent = null,
                    columns = 8,
                    rows = 2,
                    onHoverChanged = {},
                    onToggleExpanded = {},
                    onOpenShellSessionMenu = {},
                    onResizeStart = events::add,
                    onResize = events::add,
                    onResizeEnd = events::add,
                )
            }
            }

            sendMouseEvent(
                MouseEvent(
                    x = 7,
                    y = 1,
                    type = MouseEvent.Type.Press,
                    button = MouseEvent.Button.Left,
                    shift = true,
                ),
            )
            awaitSnapshot()
            sendMouseEvent(
                MouseEvent(
                    x = 10,
                    y = 1,
                    type = MouseEvent.Type.Drag,
                    button = MouseEvent.Button.Left,
                    shift = true,
                ),
            )
            awaitSnapshot()
        }

        assertTrue(events.isEmpty())
    }

    test("layoutAndResizeKeepOneMainContentColumn") {
        assertEquals(
            SessionSidebarColumns(left = 25, content = 1, right = 25),
            resolveSessionSidebarColumns(
                columns = 51,
                leftColumns = 30,
                rightColumns = 30,
            ),
        )
        assertEquals(
            29,
            clampSessionSidebarResize(
                columns = 50,
                oppositeColumns = 20,
                requestedColumns = 40,
            ),
        )
        assertEquals(
            4,
            clampSessionSidebarResize(
                columns = 50,
                oppositeColumns = 20,
                requestedColumns = 2,
            ),
        )
        assertEquals(
            null,
            clampSessionSidebarResize(
                columns = 4,
                oppositeColumns = 0,
                requestedColumns = 4,
            ),
        )
    }

    test("shellSessionSummaryFlattensAndTruncatesCommands") {
        assertEquals(
            "● abc...",
            shellSessionSidebarSummary(command = "abcdefghijkl\nnext", columns = 8),
        )
        assertEquals(
            "● ab cd",
            shellSessionSidebarSummary(command = "ab\ncd", columns = 10),
        )
        assertEquals(
            "●",
            shellSessionSidebarSummary(command = "command", columns = 1),
        )
    }

    test("two sidebars group Running and Recent without losing terminal refs") {
        val fixture = startRpcFrontendFixture(this)
        try {
            val real = requireNotNull(fixture.create().rootAgent.value)
            val first = TestTerminal(1, "raw first", "first")
            val second = TestTerminal(2, "raw second", "second")
            val retained = TestTerminal(3, "raw retained", "retained").apply { lifecycle.value = TerminalLifecycle.Killed }
            val sessions = MutableStateFlow(terminalMap(second, retained, first))
            val agent = object : AgentViewModel by real {
                override val terminals = object : AgentTerminalRegistry {
                    override val terminals = sessions
                }
            }
            runMosaicTest {
                setContentAndSnapshot {
                    io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    Row {
                        SessionSidebar(
                            SessionSidebarSide.Left, SidebarContent.TerminalSessions, agent,
                            44, 10, {}, {}, {},
                        )
                        SessionSidebar(
                            SessionSidebarSide.Right, SidebarContent.TerminalSessions, agent,
                            44, 10, {}, {}, {},
                        )
                    }
                }
                }
                val both = awaitSnapshotContaining("second")
                assertEquals(2, Regex("● first").findAll(both).count(), both)
                assertEquals(2, Regex("● second").findAll(both).count(), both)
                assertTrue(both.indexOf("● second") < both.indexOf("● first"), both)
                assertTrue("Running" in both && "Recent" in both && "[killed] retained" in both, both)
                for (title in listOf("● second", "[killed] retained")) {
                    val row = both.lines().indexOfFirst { title in it }
                    val column = both.lines()[row].indexOf(title) + 2
                    // Release outside the row to leave focus without activating Open output.
                    sendMouseEvent(MouseEvent(column, row, MouseEvent.Type.Press, MouseEvent.Button.Left))
                    sendMouseEvent(MouseEvent(43, row, MouseEvent.Type.Release))
                    // Hover can produce a frame before the focus change has been drawn.
                    var line: String
                    var frames = 0
                    do {
                        awaitSnapshot()
                        line = draw().render(AnsiLevel.TRUECOLOR, false).lines()[row]
                    } while (++frames < 5 && ";4m" !in line && "\u001B[4m" !in line)
                    assertTrue(";4m" in line || "\u001B[4m" in line, line)
                    assertFalse("\u001B[7m" in line || ";7m" in line || "\u001B[7;" in line, line)
                }
                first.lifecycle.value = TerminalLifecycle.Exited(7)
                val recent = awaitSnapshotContaining("[exit 7] first")
                assertEquals(2, Regex("● second").findAll(recent).count(), recent)
            }
            // UI filtering and unmounting do not delete/close execution-owned registry entries.
            assertEquals(3, sessions.value.size)
            assertSame(first, sessions.value[first.id])
            assertEquals(0, first.closeCount)
            assertEquals(0, second.closeCount)
            assertEquals(0, retained.closeCount)
        } finally { fixture.closeAndJoin() }
    }

    test("an open terminal menu acts on its captured handle, not a newly selected ref") {
        val captured = TestTerminal(7, "old")
        val replacement = TestTerminal(8, "new")
        var selected: AgentTerminal by mutableStateOf(captured)
        var menuOpen by mutableStateOf(true)
        runMosaicTest {
            setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                val anchor = rememberTuiPopupAnchor()
                val request = remember(anchor) { ShellSessionMenuRequest(captured, anchor, null) }
                TuiPopupHost(Modifier.width(48).height(12)) {
                    Text("${selected.command} menu=$menuOpen", Modifier.tuiPopupAnchor(anchor))
                    SidebarShellMenuContent(
                        opening = if (menuOpen) mosaicShellMenu(request) else null,
                        renderer = rememberMosaicSidebarOverlayRenderer(0, 0),
                        onDismiss = { menuOpen = false },
                    )
                }
            }
            }
            awaitSnapshotContaining("Kill terminal")
            selected = replacement
            awaitSnapshot()
            sendKeyEvent(KeyboardEvent(13))
            awaitSnapshotContaining("menu=false")
        }
        assertEquals(1, captured.closeCount)
        assertEquals(0, replacement.closeCount)
    }

    test("completion removes Kill without dismissing the retained output menu") {
        val session = TestTerminal()
        var dismissals = 0
        var menuOpen by mutableStateOf(true)
        runMosaicTest {
            setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                val anchor = rememberTuiPopupAnchor()
                val request = remember(anchor) { ShellSessionMenuRequest(session, anchor, null) }
                TuiPopupHost(Modifier.width(48).height(12)) {
                    Text("terminal menu=$menuOpen", Modifier.tuiPopupAnchor(anchor))
                    SidebarShellMenuContent(
                        opening = if (menuOpen) mosaicShellMenu(request) else null,
                        renderer = rememberMosaicSidebarOverlayRenderer(0, 0),
                        onViewOutput = {},
                        onDismiss = {
                            dismissals++
                            menuOpen = false
                        },
                    )
                }
            }
            }
            awaitSnapshotContaining("Kill terminal")
            session.lifecycle.value = TerminalLifecycle.Killed
            val retained = awaitSnapshotContaining("Status: killed")
            assertTrue("View output" in retained, retained)
            assertFalse("Kill terminal" in retained, retained)
        }
        assertEquals(0, dismissals)
        assertEquals(0, session.closeCount)
    }
}

private class TestTerminal(
    index: Int = 1,
    override val command: String = "sleep 1",
    override val name: String = "Run terminal fixture",
    workdir: String? = null,
    override val shell: String? = null,
) : AgentTerminal {
    override val id = EnvironmentTerminalRef("${('A' + index / 4)}${"AQgw"[index % 4]}${"A".repeat(20)}")
    override val createdAt = Instant.fromEpochMilliseconds(index.toLong())
    override val hardDeadlineAt: Instant? = null
    override val environmentId = "fixture"
    override val environmentName = "Fixture environment"
    override val cwd = workdir ?: "/work"
    override val lifecycle = MutableStateFlow<TerminalLifecycle>(TerminalLifecycle.Running)
    val output = MutableStateFlow(ByteArray(0))
    var retainedSlice: StdoutSlice? = null
    var readCount = 0
        private set
    override fun followOutput(offset: ULong) = flow {
        readCount++
        val custom = retainedSlice
        if (custom != null) {
            emit(EnvironmentTerminalOutputFrame(id, lifecycle.value, custom))
        } else {
            var cursor = offset
            combine(output, lifecycle, ::Pair).transformWhile { (bytes, phase) ->
                val end = bytes.size.toULong()
                val slice = StdoutSlice(bytes.copyOfRange(cursor.toInt(), bytes.size), ByteArray(0), 0uL, cursor, end, end)
                cursor = end
                emit(EnvironmentTerminalOutputFrame(id, phase, slice))
                phase == TerminalLifecycle.Running
            }.collect { emit(it) }
        }
    }
    var closeCount: Int = 0

    override fun kill() {
        closeCount += 1
    }
}

private fun terminalMap(vararg terminals: AgentTerminal): Map<EnvironmentTerminalRef, AgentTerminal> =
    terminals.associateBy(AgentTerminal::id)

// Drive each scene's frame clock, recomposition and snapshot reads on one dispatcher, like the TUI.
private suspend fun runMosaicTest(
    snapshotStrategy: SnapshotStrategy<String>? = null,
    block: suspend TestMosaic<String>.() -> Unit,
) =
    withContext(Dispatchers.Default.limitedParallelism(1)) {
        val run: suspend TestMosaic<String>.() -> Unit = {
            try { block() } finally { cancel() }
        }
        if (snapshotStrategy == null) runScene(block = run) else runScene(snapshotStrategy, block = run)
    }

private class TestHistoryIndexViewModel(
    entries: List<HistoryIndexEntry>,
    private val details: Map<Int, HistoryIndexEntryDetail> = emptyMap(),
) : HistoryIndexViewModel {
    override var isActive = true
        private set

    private val mutableEntries = entries.associateTo(linkedMapOf()) { entry ->
        val resolved = details[entry.index]?.let { entry.copy(detail = it) } ?: entry
        resolved.index to resolved
    }
    override val window = MutableStateFlow(
        HistoryIndexWindow(
            generation = 0,
            entries = mutableEntries.values.toList(),
        ),
    )

    override fun contains(generation: Long, index: Int): Boolean =
        isActive && generation == window.value.generation && index in mutableEntries

    override fun checkOut(generation: Long, index: Int): Boolean = contains(generation, index)
    override fun close() { isActive = false }

    fun append(entry: HistoryIndexEntry) {
        val resolved = details[entry.index]?.let { entry.copy(detail = it) } ?: entry
        mutableEntries[resolved.index] = resolved
        window.value = window.value.copy(entries = window.value.entries + resolved)
    }
}

private suspend fun TestMosaic<String>.awaitSnapshotContaining(expected: String): String {
    var latest = ""
    repeat(5) {
        latest = try {
            awaitSnapshot()
        } catch (_: TimeoutCancellationException) {
            draw().render(AnsiLevel.NONE, supportsKittyUnderlines = false)
        }
        if (expected in latest) return latest
    }
    assertTrue(expected in latest, "Expected '$expected' in:\n$latest")
    return latest
}

private fun Color.backgroundEscape(): String {
    val (red, green, blue) = this
    return "48;2;${(red * 255).roundToInt()};${(green * 255).roundToInt()};" +
        "${(blue * 255).roundToInt()}"
}
