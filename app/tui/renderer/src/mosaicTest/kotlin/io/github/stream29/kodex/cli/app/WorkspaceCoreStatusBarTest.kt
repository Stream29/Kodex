package io.github.stream29.kodex.cli.app

import com.jakewharton.mosaic.terminal.MouseEvent
import com.jakewharton.mosaic.testing.runMosaicTest
import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.app.agent.contract.AgentCoreSyncState
import io.github.stream29.kodex.app.agent.contract.AgentViewModel
import io.github.stream29.kodex.app.faketest.startFakeRpcFrontendFixture
import io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers
import io.github.stream29.kodex.cli.runtimeconfiguration.RuntimeConfigurationDropdowns
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

val workspaceCoreStatusBarTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("workspace retains its label during reconnect, blocks Browse, and immediately restores Browse at Ready") {
        val fixture = startFakeRpcFrontendFixture(this)
        try {
            val real = requireNotNull(fixture.create().rootAgent.value)
            val agent = object : AgentViewModel by real {
                override val coreSync = MutableStateFlow(AgentCoreSyncState.Reconnecting)
            }
            val settings = agent.settings.value.let { it.copy(cwd = it.cwd.copy(path = "/workspace/project")) }
            val label = "[Unknown:/workspace/project]"
            var browseCalls = 0
            runMosaicTest {
                val unavailable = setContentAndSnapshot {
                    WithMosaicComponentRenderers {
                        AgentRuntimeStatusContent(
                            agent, AgentStateSnapshot.AssistantFinal, TurnState.NotActive, settings, null,
                            MosaicAgentStatusRenderer(90, RuntimeConfigurationDropdowns.remember(agent)),
                            { browseCalls++ }, {}, environment = null,
                        )
                    }
                }
                assertFalse("Reconnecting…" in unavailable, unavailable)
                assertFalse("Workspace unsynced" in unavailable || "[Retry]" in unavailable, unavailable)
                suspend fun clickWorkspace(snapshot: String) {
                    val lines = snapshot.lines()
                    val row = lines.indexOfFirst { label in it }
                    assertTrue(row >= 0, snapshot)
                    val column = lines[row].indexOf(label) + 1
                    sendMouseEvent(MouseEvent(column, row, MouseEvent.Type.Press, MouseEvent.Button.Left))
                    sendMouseEvent(MouseEvent(column, row, MouseEvent.Type.Release))
                    withTimeoutOrNull(100) { awaitSnapshot() }
                }
                clickWorkspace(unavailable)
                assertEquals(0, browseCalls)

                agent.coreSync.value = AgentCoreSyncState.Ready
                val ready = withTimeout(5_000) { awaitSnapshot() }
                assertFalse("Workspace unsynced" in ready || "[Retry]" in ready, ready)
                clickWorkspace(ready)
                assertEquals(1, browseCalls)
            }
        } finally {
            fixture.closeAndJoin()
        }
    }
}
