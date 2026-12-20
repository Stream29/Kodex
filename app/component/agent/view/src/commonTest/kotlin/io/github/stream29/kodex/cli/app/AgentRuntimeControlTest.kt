package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composition
import androidx.compose.runtime.Recomposer
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwaitRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.app.agent.contract.AgentCoreSyncState
import io.github.stream29.kodex.app.agent.contract.AgentViewModel
import io.github.stream29.kodex.app.agent.contract.ComposerFailure
import io.github.stream29.kodex.app.agent.contract.ComposerLifecycle
import io.github.stream29.kodex.app.agent.contract.ComposerOwnerId
import io.github.stream29.kodex.app.agent.contract.ComposerState
import io.github.stream29.kodex.app.agent.contract.ComposerSubmissionState
import io.github.stream29.kodex.app.agent.contract.ComposerViewModel
import io.github.stream29.kodex.app.history.contract.AgentHistoryViewModel
import io.github.stream29.kodex.app.history.contract.HistoryItemWindow
import io.github.stream29.kodex.app.history.contract.HistoryScrollEffect
import io.github.stream29.kodex.app.history.contract.item.HistoryItemViewModel
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationModelOption
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationProviderOption
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationResult
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationState
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationViewModel
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeMenuControl
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeMenuSelection
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeRunnerConfiguration
import io.github.stream29.kodex.app.runtimeconfiguration.projectRuntimeMenuControls
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.cli.agent.AgentIdleControl
import io.github.stream29.kodex.cli.agent.AgentIdleControl.*
import io.github.stream29.kodex.cli.agent.ComposerPrimaryAction
import io.github.stream29.kodex.cli.agent.ComposerPrimaryAction.Send
import io.github.stream29.kodex.cli.agent.ComposerPrimaryAction.Stop
import io.github.stream29.kodex.cli.agent.composerPrimaryAction
import io.github.stream29.kodex.cli.agent.idleControls
import io.github.stream29.kodex.cli.agent.isCancelling
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolArguments
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Instant

private val awaits: List<PendingAwaitRecord> = listOf(
    PendingAwait(
        callId = "await-1",
        arguments = AwaitEventArguments(message = "wait", timeoutSeconds = 5),
        timeoutAt = Instant.fromEpochSeconds(5),
    ),
    PendingSpawnTerminalAwait(
        callId = "terminal-1",
        arguments = SpawnTerminalArguments(cmd = "echo done", name = "finish", timeout = 5),
        terminalId = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA"),
        startedAt = Instant.fromEpochSeconds(0),
        timeoutAt = Instant.fromEpochSeconds(5),
    ),
)

private val matrix = mapOf(
    AgentStateSnapshot(AgentStateValue.Empty) to emptyList(),
    AgentStateSnapshot(AgentStateValue.Resuming, canResume = true, canCompact = true) to listOf(Resume, Compact, CompactAndResume),
    AgentStateSnapshot(AgentStateValue.Completed.Success, canCompact = true) to listOf(Compact, CompactAndResume),
    AgentStateSnapshot(AgentStateValue.Completed.Failure("error", false), canResume = true) to listOf(Resume),
    AgentStateSnapshot(AgentStateValue.ToolPending(listOf(PendingReadMedia(
        "media-1", arguments = ReadMediaToolArguments(path = "/tmp/example.png"),
    ))), canResume = true) to listOf(Resume),
) + awaits.associate { AgentStateSnapshot(AgentStateValue.AwaitPending(listOf(it))) to emptyList<AgentIdleControl>() }

val agentRuntimeControlTest by testSuite {
    matrix.forEach { (state, expected) ->
        val phase = when (val value = state.value) {
            is AgentStateValue.AwaitPending -> "AwaitPending (${value.events.single().toolName})"
            else -> value::class.simpleName
        }
        test("idle $phase projects $expected") {
            assertEquals(expected, state.idleControls())
        }
    }
    test("only the Cancelling phase of an active turn is cancelling") {
        assertFalse(TurnState.NotActive.isCancelling())
        val phases = listOf(TurnPhase.Running, TurnPhase.RequestLlm(), TurnPhase.ExecuteTool,
            TurnPhase.Compacting, TurnPhase.Cancelling())
        for (phase in phases) {
            val active = TurnState.Active(TurnLeaseId("test-lease"), TurnClock(1), phase)
            assertEquals(phase is TurnPhase.Cancelling, active.isCancelling(), phase.toString())
        }
    }
    test("composer projects all ten idle, running and cancelling truth-table rows") {
        val idle = TurnState.NotActive
        val running = TurnState.Active(TurnLeaseId("test-lease"), TurnClock(1), TurnPhase.Running)
        val cancelling = running.copy(phase = TurnPhase.Cancelling())
        val ready = AgentCoreSyncState.Ready
        val notReady = AgentCoreSyncState.entries.filter { it != ready }
        val blank = ComposerState(ComposerOwnerId("agent-1"), text = " \t\n")
        val draft = ComposerState(blank.ownerId, text = "steer")
        val failed = draft.copy(submission = ComposerSubmissionState.Failed(ComposerFailure("Retry")))
        val submitting = draft.copy(submission = ComposerSubmissionState.Submitting("submit-1"))
        fun row(
            number: Int,
            expected: ComposerPrimaryAction,
            turn: TurnState,
            composer: ComposerState,
            coreSync: AgentCoreSyncState = ready,
            providerRequired: Boolean = false,
        ) = assertEquals(expected, composerPrimaryAction(turn, composer, coreSync, providerRequired), "row $number")

        for (sync in AgentCoreSyncState.entries) {
            for (providerRequired in listOf(false, true)) {
                row(1, Send(false), idle, blank, sync, providerRequired)
                row(6, Stop(enabled = false, cancelling = true), cancelling, blank, sync, providerRequired)
                row(10, Send(false), cancelling, draft, sync, providerRequired)
            }
        }
        for (editable in listOf(draft, failed)) {
            row(2, Send(true), idle, editable)
            row(7, Send(true), running, editable)
            row(4, Stop(enabled = true, cancelling = false), running, blank.copy(submission = editable.submission))
        }
        for (sync in notReady) {
            row(3, Send(false), idle, draft, sync)
            row(5, Stop(enabled = false, cancelling = false), running, blank, sync)
        }
        row(3, Send(false), idle, draft, providerRequired = true)
        row(3, Send(false), idle, submitting)
        row(4, Stop(enabled = true, cancelling = false), running, blank, providerRequired = true)
        row(8, Send(false), running, submitting)
        row(9, Send(false), running, draft, providerRequired = true)
        assertEquals(Send(false), composerPrimaryAction(running, draft, AgentCoreSyncState.Busy, false))
        assertEquals(Send(false), composerPrimaryAction(running, draft.copy(submitEnabled = false), ready, false))
        assertEquals(Send(false), composerPrimaryAction(idle, draft.copy(lifecycle = ComposerLifecycle.Closed), ready, false))
    }
    test("history editing requires ready sync and no active turn") {
        assertTrue(canEditHistory(AgentCoreSyncState.Ready, TurnState.NotActive))
        assertFalse(canEditHistory(AgentCoreSyncState.Busy, TurnState.NotActive))
        assertFalse(canEditHistory(AgentCoreSyncState.Reconnecting, TurnState.NotActive))
        assertFalse(canEditHistory(AgentCoreSyncState.Ready, TurnState.Active(TurnLeaseId("test-lease"))))
    }

    test("Running snapshot preserves capabilities while TurnState.Active hides idle controls") {
        val runningSnapshot = AgentStateSnapshot(
            value = AgentStateValue.Running(AgentStateValue.Resuming),
            canResume = true,
            canCompact = true,
        )
        assertEquals(listOf(Resume, Compact, CompactAndResume), runningSnapshot.idleControls())

        val activeTurn = TurnState.Active(TurnLeaseId("test-lease"), TurnClock(1), TurnPhase.Running)
        val viewModel = StatusTestAgentViewModel(runningSnapshot, activeTurn)
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val recomposer = Recomposer(scope.coroutineContext)
        fun renderStatus(turnState: TurnState, renderer: RecordingStatusRenderer) {
            val composition = Composition(object : AbstractApplier<Unit>(Unit) {
                override fun insertTopDown(index: Int, instance: Unit) = Unit
                override fun insertBottomUp(index: Int, instance: Unit) = Unit
                override fun remove(index: Int, count: Int) = Unit
                override fun move(from: Int, to: Int, count: Int) = Unit
                override fun onClear() = Unit
            }, recomposer)
            try {
                composition.setContent {
                    AgentRuntimeStatusContent(
                        viewModel = viewModel,
                        state = runningSnapshot,
                        turnState = turnState,
                        settings = viewModel.settings.value,
                        metrics = null,
                        renderer = renderer,
                        onBrowseWorkingDirectory = {},
                        onOpenSettings = {},
                        environment = null,
                        coreSync = AgentCoreSyncState.Ready,
                    )
                }
            } finally {
                composition.dispose()
            }
        }
        try {
            val activeRenderer = RecordingStatusRenderer()
            renderStatus(activeTurn, activeRenderer)
            assertEquals(listOf("Stop"), activeRenderer.actions.map { it.label })
            assertTrue(activeRenderer.actions.single().enabled)
            activeRenderer.actions.single().onClick()
            assertEquals(listOf("cancel"), viewModel.invocations)

            viewModel.turnState.value = TurnState.NotActive
            val idleRenderer = RecordingStatusRenderer()
            renderStatus(TurnState.NotActive, idleRenderer)
            assertEquals(listOf("Resume", "Compact", "Compact and resume"), idleRenderer.actions.map { it.label })
            assertTrue(idleRenderer.actions.all { it.enabled })
            idleRenderer.actions.forEach { it.onClick() }
            assertEquals(
                listOf("cancel", "resume", "compact:false", "compact:true"),
                viewModel.invocations,
            )
        } finally {
            recomposer.cancel()
            scope.cancel()
        }
    }

    test("Gemini runtime trigger labels use parentheses without U+00B7") {
        val model = RuntimeConfigurationModelOption(OpenAiModelId("gemini-2.5-pro"), emptyList(), emptyList())
        val stored = RuntimeConfigurationProviderOption(
            "g-on", "Gemini", ProviderProtocol.GeminiInteractions, listOf(model), geminiStore = true,
        )
        val unstored = RuntimeConfigurationProviderOption(
            "g-off", "Gemini NoStore", ProviderProtocol.GeminiInteractions, listOf(model), geminiStore = false,
        )
        val onTrigger = projectRuntimeMenuControls(
            RuntimeConfigurationState(
                runner = RuntimeRunnerConfiguration.Gemini("g-on", model.model),
                providerOptions = listOf(stored, unstored),
                modelOptions = listOf(model),
            ),
        ).single().triggerLabel
        val offTrigger = projectRuntimeMenuControls(
            RuntimeConfigurationState(
                runner = RuntimeRunnerConfiguration.Gemini("g-off", model.model),
                providerOptions = listOf(stored, unstored),
                modelOptions = listOf(model),
            ),
        ).single().triggerLabel
        assertEquals("gemini-2.5-pro (Google storage on)", onTrigger)
        assertEquals("gemini-2.5-pro (Google storage off)", offTrigger)
        assertFalse('\u00b7' in onTrigger)
        assertFalse('\u00b7' in offTrigger)
    }
}

private data class RecordedStatusAction(
    val label: String,
    val enabled: Boolean,
    val onClick: () -> Unit,
)

private class RecordingStatusRenderer : AgentStatusRenderer {
    val actions = mutableListOf<RecordedStatusAction>()

    @Composable
    override fun Frame(regular: @Composable () -> Unit, settings: @Composable () -> Unit) {
        regular()
        settings()
    }

    @Composable
    override fun Text(value: String) = Unit

    @Composable
    override fun Action(label: String, enabled: Boolean, onClick: () -> Unit) {
        actions += RecordedStatusAction(label, enabled, onClick)
    }

    @Composable
    override fun Configuration(viewModel: RuntimeConfigurationViewModel, enabled: Boolean) = Unit

    @Composable
    override fun Workspace(
        environmentName: String?,
        directory: String,
        status: EnvironmentStatus?,
        enabled: Boolean,
        onBrowse: () -> Unit,
    ) = Unit

    @Composable
    override fun Settings(onOpen: () -> Unit) = Unit
}

private class StatusTestAgentViewModel(
    initialState: AgentStateSnapshot,
    initialTurn: TurnState,
) : AgentViewModel {
    val invocations = mutableListOf<String>()
    override val coreSync = MutableStateFlow(AgentCoreSyncState.Ready)
    override val state = MutableStateFlow(initialState)
    override val turnState = MutableStateFlow(initialTurn)
    override val tokenCount = MutableStateFlow<Long?>(null)
    override val settings = MutableStateFlow(
        KodexAgentSettings(
            AgentCwd("test", "/repo"),
            runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("test")),
        ),
    )
    override val models = MutableStateFlow(emptyList<ModelInfo>())
    override val pendingSteer = MutableStateFlow(emptyList<AgentCommit.Steerable>())
    override val runtimeConfiguration: RuntimeConfigurationViewModel = object : RuntimeConfigurationViewModel {
        override val state = MutableStateFlow(RuntimeConfigurationState(RuntimeRunnerConfiguration.Unselected("test")))
        override val controls = MutableStateFlow(emptyList<RuntimeMenuControl>())
        override fun submit(selection: RuntimeMenuSelection, resume: Boolean) = Unit
        override suspend fun select(selection: RuntimeMenuSelection) = RuntimeConfigurationResult.Applied
        override suspend fun updateModelConfiguration(
            providerId: String?,
            model: OpenAiModelId,
            effort: ReasoningEffort,
            tier: ServiceTier,
        ) = RuntimeConfigurationResult.Applied
        override suspend fun updateAcpConfigOption(configId: String, value: String) = Unit
        override fun close() = Unit
    }
    override val composer = object : ComposerViewModel {
        override val state = MutableStateFlow(ComposerState(ComposerOwnerId("test")))
        override fun update(text: String, cursorOffset: Int) = error("Unexpected edit")
        override fun clear(expectedRevision: Long) = error("Unexpected clear")
        override suspend fun submit(expectedRevision: Long) = error("Unexpected submit")
        override fun close() = Unit
    }
    override val history = object : AgentHistoryViewModel {
        override val activeTurnDuration = MutableStateFlow<Duration?>(null)
        override val followsLatest = MutableStateFlow(true)
        override val historyItems: Nothing get() = error("Unexpected history read")
        override val loadState: Nothing get() = error("Unexpected history read")
        override val pendingTools: Nothing get() = error("Unexpected history read")
        override val streamingItem: Nothing get() = error("Unexpected history read")
        override val pendingScrollEffect: Nothing get() = error("Unexpected history read")
        override fun acknowledgeScrollEffect(effect: HistoryScrollEffect) = Unit
        override fun reportViewport(window: HistoryItemWindow, visibleItems: List<HistoryItemViewModel>) = Unit
        override fun setFollowsLatest(window: HistoryItemWindow, followsLatest: Boolean) = Unit
        override fun contains(generation: Long, storageIndex: Long) = false
        override fun requestScrollToLatest() = Unit
        override fun requestScrollToStorageIndex(storageIndex: Long) = Unit
        override fun close() = Unit
    }
    override val historyIndex: Nothing get() = error("Unexpected index read")
    override val requestUserInput: Nothing get() = error("Unexpected user input read")
    override val terminals: Nothing get() = error("Unexpected terminal read")
    override val historyAction: Nothing get() = error("Unexpected history action")
    override val lifecycle: Nothing get() = error("Unexpected lifecycle read")
    override val head: Nothing get() = error("Unexpected head read")
    override fun resume() {
        invocations += "resume"
    }
    override fun cancel() {
        invocations += "cancel"
    }
    override fun forceCompact(resume: Boolean) {
        invocations += "compact:$resume"
    }
    override fun requestHistoryRevert(untilExclusive: Long, expectedGeneration: Long) = error("Unexpected revert")
    override suspend fun forkHistory(untilExclusive: Long, expectedGeneration: Long) = error("Unexpected fork")
    override suspend fun revertHistory(untilExclusive: Long, expectedGeneration: Long, resume: Boolean) = Unit
    override fun dismissHistoryRevert(requestId: Long) = Unit
    override fun confirmHistoryRevert(requestId: Long, resume: Boolean) = Unit
    override suspend fun updateModel(model: OpenAiModelId) = Unit
    override suspend fun updateWorkingDirectory(workingDirectory: String) = Unit
    override suspend fun updateReasoningEffort(reasoningEffort: ReasoningEffort) = Unit
    override suspend fun updateServiceTier(serviceTier: ServiceTier) = Unit
    override suspend fun updateModelConfiguration(
        model: OpenAiModelId,
        reasoningEffort: ReasoningEffort,
        serviceTier: ServiceTier,
    ) = Unit
    override fun close() = Unit
}
