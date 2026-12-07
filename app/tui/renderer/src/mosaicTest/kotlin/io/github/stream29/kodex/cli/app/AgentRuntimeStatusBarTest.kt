package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.testSuite
import com.jakewharton.mosaic.terminal.MouseEvent
import com.jakewharton.mosaic.testing.runMosaicTest
import io.github.stream29.kodex.app.agent.contract.AgentCoreSyncState
import io.github.stream29.kodex.app.agent.contract.AgentViewModel
import io.github.stream29.kodex.app.faketest.startFakeRpcFrontendFixture as startRpcFrontendFixture
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingReadMedia
import io.github.stream29.kodex.cli.runtimeconfiguration.RuntimeConfigurationDropdowns
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolArguments
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

val agentRuntimeStatusBarTest by testSuite {
    test("busy recovery displays reconnecting instead of the previous running controls") {
        val fixture = startRpcFrontendFixture(this)
        try {
            val underlying = requireNotNull(fixture.create().rootAgent.value)
            val agent = object : AgentViewModel by underlying {
                override val coreSync = MutableStateFlow(AgentCoreSyncState.Busy)
            }
            for (columns in listOf(40, 60, 80)) {
                runMosaicTest {
                    val state = AgentStateValue.Compacting
                    val settings = agent.settings.value
                    val snapshot = setContentAndSnapshot {
                        io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                            AgentRuntimeStatusContent(
                                agent, state, true, settings, 123L,
                                MosaicAgentStatusRenderer(columns, RuntimeConfigurationDropdowns.remember(agent)),
                                {}, {},
                            )
                        }
                    }
                    assertTrue("Backend busy; reconnecting…" in snapshot, snapshot)
                    assertFalse("[Stop]" in snapshot || "123t" in snapshot, snapshot)
                    assertEquals(
                        agentRuntimeStatusBarRows(
                            columns, state, true, settings, 123L,
                            agent.environmentId.value, agent.environment.value, coreSync = AgentCoreSyncState.Busy,
                        ),
                        snapshot.lines().size,
                    )
                }
            }
        } finally { fixture.closeAndJoin() }
    }
    test("runningAgentHidesOnlyCompact") {
        assertTrue(compactVisible(false))
        assertFalse(compactVisible(true))
    }

    test("Agent status controls preserve exact callbacks counters and wrapped row measurements") {
        val fixture = startRpcFrontendFixture(this)
        try {
            val real = requireNotNull(fixture.create().rootAgent.value)
            val commands = mutableListOf<String>()
            // Only commands are recorded: configuration and all child observations remain real.
            val agent = object : AgentViewModel by real {
                override fun resume() { commands += "resume" }
                override fun cancel() { commands += "stop" }
                override fun clearPending() { commands += "clear" }
                override fun forceCompact() { commands += "compact" }
            }
            val settings = agent.settings.value
            val pending = AgentStateValue.ToolPending(listOf(PendingReadMedia(
                "media", arguments = ReadMediaToolArguments("sample.png"),
            )))
            listOf(
                Triple(AgentStateValue.UserMessage, false, listOf("Resume" to "resume", "Compact" to "compact")),
                Triple(AgentStateValue.Compacting, true, listOf("Stop" to "stop")),
                Triple(pending, false, listOf("Clear pending" to "clear")),
            ).forEach { (state, running, actions) ->
                listOf(40, 60, 80, 120).forEach { columns ->
                    runMosaicTest {
                        val snapshot = setContentAndSnapshot {
                            io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                            AgentRuntimeStatusContent(
                                agent, state, running, settings, 123L,
                                MosaicAgentStatusRenderer(columns, RuntimeConfigurationDropdowns.remember(agent)),
                                {}, {},
                            )
                        }
                        }
                        assertTrue("123t" in snapshot, snapshot)
                        assertEquals(
                            agentRuntimeStatusBarRows(
                                columns, state, running, settings, 123L,
                                agent.environmentId.value, agent.environment.value,
                            ),
                            snapshot.lines().size,
                            snapshot,
                        )
                        assertTrue(snapshot.lines().all { it.length <= columns - 1 }, snapshot)
                        assertTrue(snapshot.lines().first().endsWith("[Settings]"), snapshot)
                        if (running) assertFalse("[Compact]" in snapshot, snapshot)
                        actions.forEach { (label, command) ->
                            val row = snapshot.lines().indexOfFirst { "[$label]" in it }
                            assertTrue(row >= 0, snapshot)
                            val column = snapshot.lines()[row].indexOf("[$label]") + 1
                            val before = commands.size
                            sendMouseEvent(MouseEvent(column, row, MouseEvent.Type.Press, MouseEvent.Button.Left))
                            awaitSnapshot()
                            sendMouseEvent(MouseEvent(column, row, MouseEvent.Type.Release))
                            awaitSnapshot()
                            assertEquals(before + 1, commands.size)
                            assertEquals(command, commands.last())
                        }
                    }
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
                    environmentId = EnvironmentId("macbook"),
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
                                    state = AgentStateValue.AssistantMessage,
                                    running = false,
                                    settings = settings,
                                    tokenCount = 256L,
                                    renderer = MosaicAgentStatusRenderer(columns, RuntimeConfigurationDropdowns.remember(agent)),
                                    onBrowseWorkingDirectory = {},
                                    onOpenSettings = {},
                                    environmentId = "macbook",
                                    environment = descriptor,
                                )
                            }
                        }
                        assertEquals(
                            agentRuntimeStatusBarRows(
                                columns = columns,
                                state = AgentStateValue.AssistantMessage,
                                running = false,
                                settings = settings,
                                tokenCount = 256L,
                                environmentId = "macbook",
                                environment = descriptor,
                            ),
                            snapshot.lines().size,
                            "Row count parity failed for columns=$columns status=$status:\n$snapshot",
                        )
                        val expectedLabel = workspaceButtonLabel("MacBook Pro", settings.cwd, columns)
                        assertTrue("[$expectedLabel]" in snapshot, snapshot)
                        assertFalse("env:" in snapshot, snapshot)
                    }
                }
            }
        } finally { fixture.closeAndJoin() }
    }
}
