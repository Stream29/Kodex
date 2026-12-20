package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.app.agent.contract.ComposerOwnerId
import io.github.stream29.kodex.app.agent.contract.ComposerState
import io.github.stream29.kodex.cli.agent.ActiveComposerMaximumRows
import io.github.stream29.kodex.cli.components.buttonWidth
import io.github.stream29.kodex.openai.OpenAiModelId
import kotlin.test.assertEquals
import kotlin.test.assertTrue

val agentPendingPanelBudgetTest by testSuite {
    test("two pending panels share the remaining rows instead of reserving one panel twice") {
        assertEquals(11, agentPendingToolRows(23, 2))
        assertEquals(12, agentPendingToolRows(24, 2))
        assertEquals(0, agentPendingToolRows(1, 2))
        assertEquals(1, agentPendingToolRows(2, 2))
    }
    test("zero and one panel preserve their previous allocation") {
        for (available in 0..60) {
            assertEquals(0, agentPendingToolRows(available, 0))
            assertEquals(minOf(available, 12), agentPendingToolRows(available, 1))
        }
    }
    test("all mounted panels fit without consuming the caller's reserved Composer row") {
        for (panels in 0..3) for (rows in 0..60) {
            val reservedComposer = minOf(rows, 1)
            val perPanel = agentPendingToolRows(rows - reservedComposer, panels)
            assertTrue(perPanel in 0..12)
            assertTrue(perPanel * panels + reservedComposer <= rows)
        }
    }

    test("providerSelectionRequired is counted once so the status bar is never clipped") {
        val settings = KodexAgentSettings(
            cwd = AgentCwd("local", "/workspace"),
            runner = AgentRunnerSettings.Responses(
                AgentProviderConfig.Responses(providerId = "default", model = OpenAiModelId("gpt-5")),
            ),
        )
        val inputs = AgentPageMeasureInputs(
            composer = ComposerState(ComposerOwnerId("agent-1"), text = "hello"),
            pendingSteer = emptyList(),
            settings = settings,
            statusMetrics = null,
            providerSelectionRequired = true,
        )
        val statusBarRows = agentRuntimeStatusBarRows(
            columns = 100,
            turnState = inputs.turnState,
            idleControls = inputs.idleControls,
            settings = settings,
            metrics = null,
        )
        val rows = 20
        val layout = measureAgentPage(inputs, columns = 100, rows = rows)
        val renderedTotal = layout.historyRows + HistoryComposerSeparatorRows +
            layout.composerRows + 1 + statusBarRows
        assertEquals(rows, renderedTotal)
        assertEquals(1, layout.composerRows)
        assertTrue(layout.historyRows > 0)
    }

    test("20-line pasted composer text caps composer height and preserves visible history rows") {
        val settings = KodexAgentSettings(
            cwd = AgentCwd("local", "/workspace"),
            runner = AgentRunnerSettings.Responses(
                AgentProviderConfig.Responses(providerId = "default", model = OpenAiModelId("gpt-5")),
            ),
        )
        val twentyLines = (1..20).joinToString("\n") { "line $it" }
        val inputs = AgentPageMeasureInputs(
            composer = ComposerState(ComposerOwnerId("agent-1"), text = twentyLines),
            pendingSteer = emptyList(),
            settings = settings,
            statusMetrics = null,
        )
        val standard = measureAgentPage(inputs, columns = 100, rows = 24)
        assertEquals(ActiveComposerMaximumRows, standard.composerRows)
        assertTrue(standard.historyRows >= 10, "standard=$standard")

        val compact = measureAgentPage(inputs, columns = 100, rows = 8)
        assertTrue(compact.composerRows <= ActiveComposerMaximumRows, "compact=$compact")
        assertTrue(compact.historyRows >= 1, "History must remain visible on compact height: $compact")
    }

    test("parked stoppable AwaitPending reserves Stop button width in the status bar") {
        assertEquals(emptyList(), agentStatusActionWidths(TurnState.NotActive, emptyList(), canStopParked = false))
        assertEquals(
            listOf(buttonWidth("Stop")),
            agentStatusActionWidths(TurnState.NotActive, emptyList(), canStopParked = true),
        )
    }
}
