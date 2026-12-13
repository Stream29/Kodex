package io.github.stream29.kodex.cli.app

import com.jakewharton.mosaic.layout.height
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestCompartment
import com.jakewharton.mosaic.terminal.MouseEvent
import com.jakewharton.mosaic.testing.runMosaicTest
import io.github.stream29.kodex.app.agent.contract.AgentCoreSyncState
import io.github.stream29.kodex.app.agent.contract.AgentViewModel
import io.github.stream29.kodex.app.agent.contract.ResponseTpsSample
import io.github.stream29.kodex.app.faketest.startFakeRpcFrontendFixture as startRpcFrontendFixture
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers
import io.github.stream29.kodex.cli.components.TuiPopupHost
import io.github.stream29.kodex.cli.runtimeconfiguration.RuntimeConfigurationDropdowns
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolArguments
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

val agentRuntimeStatusBarTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("busy recovery replaces metrics and disables the displayed Stop control") {
        val fixture = startRpcFrontendFixture(this)
        try {
            val underlying = requireNotNull(fixture.create().rootAgent.value)
            var stops = 0
            val agent = object : AgentViewModel by underlying {
                override val coreSync = MutableStateFlow(AgentCoreSyncState.Busy)
                override fun cancel() { stops++ }
            }
            for (columns in listOf(40, 60, 80)) {
                runMosaicTest {
                    val state = AgentStateSnapshot.UserMessage
                    val turn = TurnState.Active(TurnLeaseId("status-test"), TurnClock(1), TurnPhase.Compacting)
                    val settings = agent.settings.value
                    val snapshot = setContentAndSnapshot {
                        io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                            AgentRuntimeStatusContent(
                                agent, state, turn, settings, AgentStatusMetrics(123L, null, null),
                                MosaicAgentStatusRenderer(columns, RuntimeConfigurationDropdowns.remember(agent)),
                                {}, {},
                            )
                        }
                    }
                    assertFalse("Backend busy; reconnecting…" in snapshot, snapshot)
                    assertFalse("123t" in snapshot, snapshot)
                    val row = snapshot.lines().indexOfFirst { "[Stop]" in it }
                    assertTrue(row >= 0, snapshot)
                    val column = snapshot.lines()[row].indexOf("[Stop]") + 1
                    sendMouseEvent(MouseEvent(column, row, MouseEvent.Type.Press, MouseEvent.Button.Left))
                    sendMouseEvent(MouseEvent(column, row, MouseEvent.Type.Release))
                    withTimeoutOrNull(100) { awaitSnapshot() }
                    assertEquals(0, stops)
                    assertEquals(
                        agentRuntimeStatusBarRows(
                            columns, state, turn, settings, AgentStatusMetrics(123L, null, null),
                            agent.environmentId.value, agent.environment.value, coreSync = AgentCoreSyncState.Busy,
                        ),
                        snapshot.lines().size,
                    )
                }
            }
        } finally { fixture.closeAndJoin() }
    }
    test("all nine durable states and running and cancelling turns render exact controls, callbacks and measured rows") {
        val fixture = startRpcFrontendFixture(this)
        try {
            val real = requireNotNull(fixture.create().rootAgent.value)
            val commands = mutableListOf<String>()
            // Only commands are recorded: configuration and all child observations remain real.
            val agent = object : AgentViewModel by real {
                override val state = MutableStateFlow<AgentStateSnapshot>(AgentStateSnapshot.Empty)
                override val turnState = MutableStateFlow<TurnState>(TurnState.NotActive)
                override fun resume() { commands += "resume" }
                override fun cancel() { commands += "stop" }
                override fun clearPending() { commands += "clear" }
                override fun forceCompact() { commands += "compact" }
            }
            val settings = agent.settings.value
            val pending = AgentStateSnapshot.ToolPending(listOf(PendingReadMedia(
                "media", arguments = ReadMediaToolArguments("sample.png"),
            )))
            val startedAt = Instant.fromEpochSeconds(100)
            val await = AgentStateSnapshot.AwaitPending(listOf(
                PendingAwait(
                    "await", arguments = AwaitEventArguments(message = "Wait for work", timeoutSeconds = 10),
                    timeoutAt = startedAt + 10.seconds,
                ),
                PendingSpawnTerminalAwait(
                    "spawn", arguments = SpawnTerminalArguments("printf ok", "Check output", timeout = 10),
                    terminalId = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA"),
                    startedAt = startedAt, timeoutAt = startedAt + 10.seconds,
                ),
            ))
            val idle = TurnState.NotActive
            val active = TurnState.Active(TurnLeaseId("status-test"), TurnClock(1), TurnPhase.Compacting)
            val resume = "Resume" to "resume"
            val compact = "Compact" to "compact"
            val clear = "Clear pending" to "clear"
            listOf(
                Triple(AgentStateSnapshot.Empty, idle, emptyList()),
                Triple(AgentStateSnapshot.UserMessage, idle, listOf(resume, compact)),
                Triple(AgentStateSnapshot.AssistantCommentary, idle, listOf(resume, compact)),
                Triple(AgentStateSnapshot.AssistantFinal, idle, listOf(compact)),
                Triple(pending, idle, listOf(resume, clear)),
                Triple(await, idle, listOf(clear)),
                Triple(AgentStateSnapshot.ToolCompleted, idle, listOf(resume, compact)),
                Triple(AgentStateSnapshot.Compacted, idle, emptyList()),
                Triple(AgentStateSnapshot.Error(canResume = false, canCompact = false), idle, emptyList()),
                Triple(AgentStateSnapshot.Error(canResume = false, canCompact = true), idle, listOf(compact)),
                Triple(AgentStateSnapshot.Error(canResume = true, canCompact = false), idle, listOf(resume)),
                Triple(AgentStateSnapshot.Error(canResume = true, canCompact = true), idle, listOf(resume, compact)),
                Triple(AgentStateSnapshot.UserMessage, active, listOf("Stop" to "stop")),
                Triple(AgentStateSnapshot.UserMessage, active.copy(phase = TurnPhase.Cancelling), listOf("Stop" to null)),
            ).forEach { (state, turn, actions) ->
                agent.state.value = state
                agent.turnState.value = turn
                listOf(44, 60, 80, 120).forEach { columns ->
                    runMosaicTest {
                        val snapshot = setContentAndSnapshot {
                            WithMosaicComponentRenderers {
                                AgentRuntimeStatusContent(
                                    agent, state, turn, settings, AgentStatusMetrics(123L, null, null),
                                    MosaicAgentStatusRenderer(columns, RuntimeConfigurationDropdowns.remember(agent)),
                                    {}, {},
                                )
                            }
                        }
                        assertTrue("123t" in snapshot, snapshot)
                        assertEquals(
                            agentRuntimeStatusBarRows(
                                columns, state, turn, settings, AgentStatusMetrics(123L, null, null),
                                agent.environmentId.value, agent.environment.value,
                            ),
                            snapshot.lines().size,
                            snapshot,
                        )
                        assertTrue(snapshot.lines().all { it.length <= columns - 1 }, snapshot)
                        assertTrue(snapshot.lines().first().endsWith("[Settings]"), snapshot)
                        val labels = listOf("Stop", "Resume", "Compact", "Clear pending")
                        assertEquals(actions.map { it.first }.toSet(), labels.filter { "[$it]" in snapshot }.toSet(), snapshot)
                        assertFalse('\u00B7' in snapshot, snapshot)
                        actions.forEach { (label, command) ->
                            val row = snapshot.lines().indexOfFirst { "[$label]" in it }
                            assertTrue(row >= 0, snapshot)
                            val column = snapshot.lines()[row].indexOf("[$label]") + 1
                            val before = commands.size
                            sendMouseEvent(MouseEvent(column, row, MouseEvent.Type.Press, MouseEvent.Button.Left))
                            if (command != null) awaitSnapshot()
                            sendMouseEvent(MouseEvent(column, row, MouseEvent.Type.Release))
                            if (command == null) {
                                withTimeoutOrNull(100) { awaitSnapshot() }
                                assertEquals(before, commands.size, "Cancelling must not issue another Stop")
                            } else {
                                awaitSnapshot()
                                assertEquals(before + 1, commands.size)
                                assertEquals(command, commands.last())
                            }
                        }
                    }
                }
            }
        } finally { fixture.closeAndJoin() }
    }

    test("real Agent page fits four metric labels without displacing controls or miscounting content rows") {
        val fixture = startRpcFrontendFixture(this)
        try {
            val tab = fixture.create()
            val real = requireNotNull(tab.rootAgent.value)
            fixture.agentBusiness.submit(
                tab.rootAgentId,
                TurnControlRequests.Submit("metrics-history", listOf(ContentItem.InputText("Metrics history"))),
            )
            real.composer.update("Metrics draft")
            val settings = real.settings.value
            val runnerModel = (settings.runner as AgentRunnerSettings.Responses).providerConfig.model
            val sample = ResponseTpsSample(40, 2_000_000_000)
            val agent = object : AgentViewModel by real {
                override val state = MutableStateFlow<AgentStateSnapshot>(AgentStateSnapshot.AssistantCommentary)
                override val turnState = MutableStateFlow<TurnState>(TurnState.NotActive)
                override val providerCatalog = MutableStateFlow(emptyList<io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry>())
                override val models = MutableStateFlow(listOf(
                    ModelInfo(runnerModel, "Test", contextWindow = 256_000, effectiveContextWindowPercent = 100),
                ))
                override val tokenCount = MutableStateFlow<Long?>(64_000)
                override val latestResponseTpsSample = MutableStateFlow<ResponseTpsSample?>(sample)
            }
            val rows = 18
            val metrics = AgentStatusMetrics(64_000, 256_000, sample)
            for ((columns, label) in listOf(
                60 to "64000t/256000t(25%) 20tps",
                52 to "64k/256k(25%) 20tps",
                43 to "25% 20tps",
                36 to "25%",
                32 to "2",
            )) {
                runMosaicTest {
                    var snapshot = setContentAndSnapshot {
                        WithMosaicComponentRenderers {
                            TuiPopupHost(Modifier.width(columns).height(rows)) {
                                AgentRuntimeScreen(
                                    agent, columns, rows, NewLineKey.ShiftEnter,
                                    RuntimeConfigurationDropdowns.remember(agent), { _, _, _, _, _ -> }, {}, {},
                                )
                            }
                        }
                    }
                    withTimeout(6_000) {
                        while ("Metrics history" !in snapshot) snapshot = awaitSnapshot(5.seconds)
                    }
                    val measured = agentRuntimeStatusBarRows(
                        columns, agent.state.value, agent.turnState.value, settings, metrics, agent.environmentId.value,
                        agent.environment.value, runtimeState = agent.runtimeConfiguration.state.value,
                        executionUnavailable = agent.executionUnavailable.value,
                    )
                    val lines = snapshot.lines()
                    val statusIndex = lines.indexOfFirst { "[Settings]" in it }
                    assertEquals(rows - measured, statusIndex, snapshot)
                    assertTrue(lines[statusIndex].startsWith("$label "), snapshot)
                    assertTrue("[Resume]" in lines[statusIndex] && "[Compact]" in lines[statusIndex], snapshot)
                    val composerIndex = lines.indexOfFirst { "> Metrics draft" in it }
                    assertEquals(statusIndex - 1, composerIndex, snapshot)
                    val historyIndex = lines.indexOfFirst { "Metrics history" in it }
                    assertTrue(historyIndex in 0 until composerIndex, snapshot)
                    assertTrue(lines.all { it.length <= columns }, snapshot)
                }
            }
        } finally { fixture.closeAndJoin() }
    }

    test("active Agent renders Online Offline and Revoked environment badges with exact row measurement parity") {
        val fixture = startRpcFrontendFixture(this)
        try {
            val agent = requireNotNull(fixture.create().rootAgent.value)
            val settings = agent.settings.value
            for (status in listOf(EnvironmentStatus.Online, EnvironmentStatus.Offline, EnvironmentStatus.Revoked)) {
                val descriptor = EnvironmentDescriptor(
                    environmentId = EnvironmentId(settings.cwd.environmentId),
                    displayName = "MacBook Pro",
                    osPlatform = OsPlatform.Macos,
                    hostname = "mac.local",
                    capabilities = EnvironmentCapabilities(),
                    status = status,
                )
                for (columns in listOf(40, 60, 80, 120)) {
                    runMosaicTest {
                        val snapshot = setContentAndSnapshot {
                            io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                                AgentRuntimeStatusContent(
                                    viewModel = agent,
                                    state = AgentStateSnapshot.AssistantFinal,
                                    turnState = TurnState.NotActive,
                                    settings = settings,
                                    metrics = AgentStatusMetrics(256L, null, null),
                                    renderer = MosaicAgentStatusRenderer(columns, RuntimeConfigurationDropdowns.remember(agent)),
                                    onBrowseWorkingDirectory = {},
                                    onOpenSettings = {},
                                    environment = descriptor,
                                )
                            }
                        }
                        assertEquals(
                            agentRuntimeStatusBarRows(
                                columns = columns,
                                state = AgentStateSnapshot.AssistantFinal,
                                turnState = TurnState.NotActive,
                                settings = settings,
                                metrics = AgentStatusMetrics(256L, null, null),
                                environmentId = "macbook",
                                environment = descriptor,
                            ),
                            snapshot.lines().size,
                            "Row count parity failed for columns=$columns status=$status:\n$snapshot",
                        )
                        val expectedLabel = workspaceButtonLabel("MacBook Pro", settings.cwd.path, columns)
                        assertTrue("[$expectedLabel]" in snapshot, snapshot)
                        assertFalse("env:" in snapshot, snapshot)
                    }
                }
            }
        } finally { fixture.closeAndJoin() }
    }
}
