package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.*
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.app.agent.contract.*
import io.github.stream29.kodex.app.history.contract.*
import io.github.stream29.kodex.app.history.contract.item.HistoryItemViewModel
import io.github.stream29.kodex.cli.agent.createRequestUserInputViewModel
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.tool.requestuserinput.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.*
import kotlin.time.Duration
import kotlin.time.Instant

val agentPageAskTest by testSuite {
    test("reconnecting page mounts and counts Ask, retains a failed draft and waits for settlement") {
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val epoch = RevertClock(8)
        val entry = AskUserEntry(
            AskId(1), RequestUserInputArgs(listOf(RequestUserInputQuestion("q", "Input", "What?"))),
            createdAt = Instant.fromEpochSeconds(1),
        )
        val deps = object : RequestUserInputDependencies {
            override val askUserUpdates = MutableStateFlow(AskUserTrackSnapshot(epoch, AskUserSnapshot(listOf(entry))))
            var attempts = 0
            override suspend fun submitAnswer(
                askId: AskId, expectedEpoch: RevertClock, response: RequestUserInputResponse,
            ): AskUserEntry {
                check(askId == entry.askId && expectedEpoch == epoch)
                if (++attempts == 1) error("Offline")
                return entry.copy(answer = AskUserAnswer(response, Instant.fromEpochSeconds(2), epoch))
            }
        }
        val input = createRequestUserInputViewModel(deps, scope)
        val page = AskPage(input)
        val recomposer = Recomposer(scope.coroutineContext)
        val composition = Composition(object : AbstractApplier<Unit>(Unit) {
            override fun insertTopDown(index: Int, instance: Unit) = Unit
            override fun insertBottomUp(index: Int, instance: Unit) = Unit
            override fun remove(index: Int, count: Int) = Unit
            override fun move(from: Int, to: Int, count: Int) = Unit
            override fun onClear() = Unit
        }, recomposer)
        try {
            val renderer = AskRenderer()
            composition.setContent { AgentPageContent(page, NewLineKey.ShiftEnter, renderer, {}, {}) }
            assertEquals(AgentCoreSyncState.Reconnecting, renderer.frame.coreSync)
            assertEquals(1, renderer.frame.pendingToolPanelCount)
            val mounted = assertNotNull(renderer.mounted)
            assertSame(input, mounted)
            fun pending() = assertIs<RequestUserInputState.Pending>(mounted.state.value)
            assertTrue(mounted.updateFreeForm(entry.askId, "q", "draft"))
            val draft = pending()
            mounted.submit(entry.askId, draft.revision)
            assertIs<RequestUserInputSubmissionState.Failed>(pending().submission)
            assertEquals(draft.answers, pending().answers)
            assertTrue(pending().canSubmit)
            mounted.submit(entry.askId, pending().revision)
            assertEquals(RequestUserInputSubmissionState.Accepted, pending().submission)
            assertFalse(pending().canEdit)
            assertEquals(2, deps.attempts)
            val second = entry.copy(askId = AskId(2))
            deps.askUserUpdates.value = AskUserTrackSnapshot(epoch, AskUserSnapshot(listOf(second)))
            assertEquals(second.askId, pending().askId)
            assertTrue(pending().answers.isEmpty())
            deps.askUserUpdates.value = AskUserTrackSnapshot(epoch, null)
            assertEquals(RequestUserInputState.Idle, mounted.state.value)
        } finally {
            composition.dispose()
            recomposer.cancel()
            input.close()
            scope.cancel()
        }
    }
}

private class AskRenderer : AgentPageRenderer, AgentPageRenderScope, AgentHistorySeparatorRenderer {
    lateinit var frame: AgentPageMeasureInputs
    var mounted: RequestUserInputViewModel? = null
    override val separator get() = this
    @Composable override fun Frame(inputs: AgentPageMeasureInputs, content: @Composable (AgentPageRenderScope) -> Unit) {
        frame = inputs
        content(this)
    }
    @Composable override fun UserInput(viewModel: RequestUserInputViewModel, state: RequestUserInputState.Pending) {
        mounted = viewModel
    }
    @Composable override fun History(viewModel: AgentHistoryViewModel, canEdit: Boolean) = Unit
    @Composable override fun PendingSteer() = Unit
    @Composable override fun Composer(viewModel: ComposerViewModel, newLineKey: NewLineKey, autoFocus: Boolean) = Unit
    @Composable override fun Separator(label: String?, showScrollToLatest: Boolean, onScrollToLatest: () -> Unit) = Unit
}

private class AskPage(override val requestUserInput: RequestUserInputViewModel) : AgentViewModel {
    override val coreSync = MutableStateFlow(AgentCoreSyncState.Reconnecting)
    override val state = MutableStateFlow(AgentStateSnapshot(AgentStateValue.Empty))
    override val turnState = MutableStateFlow<TurnState>(TurnState.NotActive)
    override val tokenCount = MutableStateFlow<Long?>(null)
    override val settings = MutableStateFlow(KodexAgentSettings(
        AgentCwd("test", "/"), runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("test")),
    ))
    override val models = MutableStateFlow(emptyList<ModelInfo>())
    override val pendingSteer = MutableStateFlow(emptyList<AgentCommit.Steerable>())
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
    override val runtimeConfiguration: Nothing get() = error("Unexpected configuration read")
    override val terminals: Nothing get() = error("Unexpected terminal read")
    override val historyAction: Nothing get() = error("Unexpected history action")
    override val lifecycle: Nothing get() = error("Unexpected lifecycle read")
    override val head: Nothing get() = error("Unexpected head read")
    override fun resume() = Unit
    override fun cancel() = Unit
    override fun forceCompact(resume: Boolean) = Unit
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
        model: OpenAiModelId, reasoningEffort: ReasoningEffort, serviceTier: ServiceTier,
    ) = Unit
    override fun close() = Unit
}
