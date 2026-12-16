@file:Suppress("DEPRECATION")

package io.github.stream29.kodex.cli.history

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpPlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwaitEventResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableFallbackJsonTool
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatch
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatchToolExecutionResult
import io.github.stream29.kodex.utils.applypatch.AddFileHunk
import io.github.stream29.kodex.utils.applypatch.Patch
import io.github.stream29.kodex.utils.applypatch.PatchAffectedPaths
import io.github.stream29.kodex.utils.applypatch.PatchApplyResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSummaryCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTurnAborted
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReasoning
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableRetry
import io.github.stream29.kodex.openai.ReasoningItemContent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.TurnAbortReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAcpToolCall
import io.github.stream29.kodex.agentstorage.contract.getCommitExact
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStream
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalRange
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalSummary
import io.github.stream29.kodex.app.history.contract.AgentHistoryLoadState
import io.github.stream29.kodex.app.history.contract.AgentHistoryViewModel
import io.github.stream29.kodex.app.history.contract.HistoryItemWindow
import io.github.stream29.kodex.app.history.contract.HistoryRowKey
import io.github.stream29.kodex.app.history.contract.HistoryStreamingItem
import io.github.stream29.kodex.app.history.contract.HistoryStreamingPart
import io.github.stream29.kodex.app.history.contract.belongsToOpenMessageCommit
import io.github.stream29.kodex.app.history.contract.OpenMessageCommitTailState
import io.github.stream29.kodex.app.history.contract.item.ContextCompactionHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.HistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.MessageHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.MessageHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.PatchHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.PlanUpdateHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.PlanUpdateHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.ReasoningHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.RequestUserInputHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.RequestUserInputHistoryItemViewModel
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.awaitevent.AwaitEventInput
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.app.history.contract.item.ToolHistoryItemState
import kotlin.test.assertNotEquals
import io.github.stream29.kodex.app.history.contract.item.ToolHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.TurnStatusHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.WorkGroupHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.WorkGroupHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.MessageCommitHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.MessageCommitHistoryItemState
import io.github.stream29.kodex.history.testing.HistoryTestStorage
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.ReasoningItemReasoningSummary
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.UpdatePlanArgs
import kotlinx.serialization.json.JsonPrimitive
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import io.github.stream29.kodex.rpc.models.StreamingContentFrame
import io.github.stream29.kodex.rpc.models.StreamingDelta
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

val agentHistoryModelsTest by testSuite {
    test("work group expansion reads only note summaries; collapsing it cancels and releases note actions") {
        withContext(Dispatchers.Default) {
            val storage = HistoryTestBinding().storage
            storage.commit(userMessage("prompt"))
            val leading = storage.commit(textTool("bare action"))
            val first = storage.appendMessageCommit("first\nfull note")
            val a = storage.commit(textTool("first nested action"))
            val b = storage.commit(textTool("second nested action"))
            val last = storage.appendMessageCommit("no actions")
            val end = storage.commit(userMessage("seal the group"))
            val reads = mutableListOf<IntRange>()
            val summaries = mutableListOf<List<WorkIntervalRange>>()
            val started = CompletableDeferred<Unit>()
            val cancelled = CompletableDeferred<Unit>()
            var holdActions = true
            val proxy = object : KodexAgentStorage by storage {
                override suspend fun getFirstCommitsIn(
                    range: IntRange, types: Set<AgentCommitType>, limit: Int, expectedRevertClock: RevertClock?,
                ): List<IndexedAgentCommit> {
                    if (types == AgentCommitType.WorkTypes) {
                        reads += range
                        if (range == a..b && holdActions) {
                            started.complete(Unit)
                            try { awaitCancellation() } finally { cancelled.complete(Unit) }
                        }
                    }
                    return storage.getFirstCommitsIn(range, types, limit, expectedRevertClock)
                }

                override suspend fun summarizeWorkIntervals(ranges: List<WorkIntervalRange>): List<WorkIntervalSummary> {
                    summaries += ranges
                    return storage.summarizeWorkIntervals(ranges)
                }
            }
            val model = createAgentHistoryViewModel(
                AgentHistorySource(proxy, storage.latestIndexFlow, head = storage.head), supervisorChildScope(), MutableStateFlow(false),
            )
            try {
                val window = model.awaitHistoryItems { it.size == 3 && it.keyAt(0) == HistoryRowKey(end, 0) }
                val group = assertIs<WorkGroupHistoryItemViewModel>(window.peek(1))
                assertEquals(3, group.itemCount)
                assertEquals(2, group.messageCommitCount)
                assertEquals(emptyList(), reads)
                assertTrue(model.contains(window.generation, first.index))
                group.expand()
                val expanded = assertIs<WorkGroupHistoryItemState.Expanded>(awaitState(group.state) { it is WorkGroupHistoryItemState.Expanded })
                assertEquals(listOf(last.index, first.index, leading), expanded.children.map { it.index })
                assertEquals(listOf(leading..leading), reads)
                assertEquals(listOf(WorkIntervalRange(a, b)), summaries.last())
                val leaf = assertIs<MessageCommitHistoryItemViewModel>(expanded.children.first())
                leaf.toggle()
                assertEquals(MessageCommitHistoryItemState.Leaf, leaf.state.value)
                val note = assertIs<MessageCommitHistoryItemViewModel>(expanded.children[1])
                assertEquals(first.index, note.commitIndex)
                assertEquals("first\nfull note", note.message)
                assertEquals(2, note.workItemCount)
                note.toggle()
                withTimeout(5.seconds) { started.await() }
                assertIs<MessageCommitHistoryItemState.Expanding>(note.state.value)
                group.collapse()
                withTimeout(5.seconds) { cancelled.await() }
                assertEquals(MessageCommitHistoryItemState.Collapsed, note.state.value)

                holdActions = false
                group.expand()
                val reopened = assertIs<WorkGroupHistoryItemState.Expanded>(awaitState(group.state) { it is WorkGroupHistoryItemState.Expanded })
                val reopenedNote = assertIs<MessageCommitHistoryItemViewModel>(reopened.children[1])
                assertNotSame(note, reopenedNote)
                reopenedNote.toggle()
                val actions = assertIs<MessageCommitHistoryItemState.Expanded>(
                    awaitState(reopenedNote.state) { it is MessageCommitHistoryItemState.Expanded },
                )
                assertEquals(listOf(b, a), actions.children.map { it.index })
                val tool = assertIs<ToolHistoryItemViewModel>(actions.children.first())
                tool.expand()
                assertIs<ToolHistoryItemState.Expanded>(tool.state.value)
                group.collapse()
                assertEquals(MessageCommitHistoryItemState.Collapsed, reopenedNote.state.value)
                assertIs<ToolHistoryItemState.Collapsed>(tool.state.value)
            } finally {
                model.close()
            }
        }
    }

    test("message timestamp reads are exact and reject stale generations without changing content") {
        coroutineScope {
            try {
                val session = initializedHistoryTestBinding()
                val time = Instant.parse("2026-09-08T01:02:03Z")
                val userMsg = StableUserMessage(listOf(ContentItem.InputText("readable")))
                session.storage.commit(listOf(userMsg), time + 1.seconds)
                var current = true
                val context = HistoryItemLoadContext(
                    AgentHistorySource(session.storage, session.latestIndex, session.state),
                    this, { current },
                )
                val item = MessageHistoryItemViewModelImpl(
                    1,
                    HistoryItemDescriptor(
                        index = 1,
                        source = HistoryItemSource.Index,
                        kind = HistoryItemKind.Message,
                        elapsed = Duration.ZERO,
                        event = userMsg,
                        createdAt = time + 1.seconds,
                    ),
                    context,
                )
                val ready = assertIs<MessageHistoryItemState.Ready>(item.state.value)
                assertNotEquals(time, item.readTimestamp())
                assertEquals(time + 1.seconds, item.readTimestamp())
                current = false
                kotlin.test.assertFailsWith<IllegalStateException> { item.readTimestamp() }
                assertSame(ready, item.state.value)
            } finally {
            }
        }
    }

    test("invalid ask_user event payload becomes a load failure") {
        coroutineScope {
            try {
                val session = initializedHistoryTestBinding()
                val descriptor = HistoryItemDescriptor(
                    99,
                    HistoryItemSource.Index,
                    HistoryItemKind.RequestUserInput,
                    Duration.ZERO,
                    StableUserMessage(listOf(ContentItem.InputText("unexpected"))),
                )
                val context = HistoryItemLoadContext(
                    AgentHistorySource(session.storage, session.latestIndex, session.state),
                    this, { true },
                )
                val item = RequestUserInputHistoryItemViewModelImpl(99, descriptor, context)
                val failed = item.state.value as RequestUserInputHistoryItemState.Failed
                assertEquals("History item 99 is not an ask_user event.", failed.failure.message)
            } finally {
            }
        }
    }

    test("persisted ask_user events load as independent readonly items between work groups") {
        coroutineScope {
            try {
                val runtime = HistoryTestBinding()
                val event = StableAskUserEvent(
                    askId = AskId(1),
                    arguments = RequestUserInputArgs(
                        listOf(RequestUserInputQuestion("q1", "Scope", "Choose target")),
                    ),
                    response = RequestUserInputResponse(
                        mapOf("q1" to RequestUserInputAnswer(listOf("CLI"))),
                    ),
                )
                runtime.modify { storage ->
                    storage.initialize(KodexAgentSettings(cwd = AgentCwd("env-test", "."), runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test")))))
                    storage.commit(userMessage("Start"))
                    storage.commit(textTool("before"))
                    storage.commit(event)
                    storage.commit(textTool("after"))
                    storage.commit(userMessage("End"))
                }
                val model = createAgentHistoryViewModel(runtime, supervisorChildScope())
                try {
                    model.awaitReady(itemCount = 5, hasOlder = false)
                    val window = model.historyItems.value
                    assertEquals(4..4, assertIs<WorkGroupHistoryItemViewModel>(window[1]).indexRange)
                    val item = assertIs<RequestUserInputHistoryItemViewModel>(window[2])
                    val ready = assertIs<RequestUserInputHistoryItemState.Ready>(item.state.value)
                    assertEquals(event, ready.event)
                    assertEquals(3, item.index)
                    assertEquals(2..2, assertIs<WorkGroupHistoryItemViewModel>(window[3]).indexRange)
                } finally {
                    model.close()
                }
            } finally {
            }
        }
    }

    test("loads sparse history items newest-first and retains item state") {
        coroutineScope {
            val runtime = HistoryTestBinding()
            runtime.modify { storage ->
                storage.initialize(KodexAgentSettings(cwd = AgentCwd("env-test", "."), runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test-model")))))
                for (i in 1..9) {
                    when (i) {
                        1 -> storage.commit(userMessage("one"))
                        4 -> storage.commit(userMessage("four"))
                        9 -> storage.commit(userMessage("nine"))
                        else -> storage.commit(LlmRequestMeta.Response(0L, elapsedNanoseconds = 1_000_000L, outputTokens = 0), Instant.fromEpochSeconds(0))
                    }
                }
            }
            val model = createAgentHistoryViewModel(runtime, supervisorChildScope())
            try {
                model.awaitReady(itemCount = 3, hasOlder = false)
                val window = model.historyItems.value
                assertEquals(
                    listOf(9, 4, 1),
                    (0 until window.size).map { position -> window.peek(position).storageIndex },
                )

                val message = assertIs<MessageHistoryItemViewModel>(window[0])
                val ready = awaitState(message.state) { state -> state is MessageHistoryItemState.Ready }
                assertEquals(9, message.index)
                assertIs<StableUserMessage>(
                    (ready as MessageHistoryItemState.Ready).event,
                )
                assertSame(message, model.historyItems.value.peek(0))
            } finally {
                model.close()
            }
        }
    }

    test("folded groups load headers first and details only on expansion") {
        coroutineScope {
            val runtime = HistoryTestBinding()
            runtime.modify { storage ->
                storage.initialize(KodexAgentSettings(cwd = AgentCwd("env-test", "."), runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test-model")))))
                storage.commit(LlmRequestMeta.Response(0L, elapsedNanoseconds = 1_000_000L, outputTokens = 0), Instant.fromEpochSeconds(0))
                storage.commit(textTool("older"))
                storage.commit(textTool("newer"))
                storage.commit(userMessage("breaker"))
            }
            val model = createAgentHistoryViewModel(runtime, supervisorChildScope())
            try {
                model.awaitReady(itemCount = 2, hasOlder = false)
                val window = model.historyItems.value
                val group = assertIs<WorkGroupHistoryItemViewModel>(window[1])
                assertEquals(0, group.messageCommitCount)

                assertIs<WorkGroupHistoryItemState.Collapsed>(
                    awaitState(group.state) { state ->
                        state is WorkGroupHistoryItemState.Collapsed
                    },
                )
                group.expand()
                val expanded = awaitState(group.state) { state ->
                    state is WorkGroupHistoryItemState.Expanded
                } as WorkGroupHistoryItemState.Expanded
                assertEquals(listOf(3, 2), expanded.children.map { child -> child.index })

                val newestTool = assertIs<ToolHistoryItemViewModel>(expanded.children[0])
                assertIs<ToolHistoryItemState.Collapsed>(
                    awaitState(newestTool.state) { state ->
                        state is ToolHistoryItemState.Collapsed
                    },
                )
                newestTool.expand()
                assertIs<ToolHistoryItemState.Expanded>(
                    awaitState(newestTool.state) { state ->
                        state is ToolHistoryItemState.Expanded
                    },
                )

                group.collapse()
                assertIs<WorkGroupHistoryItemState.Collapsed>(group.state.value)
                assertIs<ToolHistoryItemState.Collapsed>(newestTool.state.value)

                group.expand()
                val expandedAgain = awaitState(group.state) { state ->
                    state is WorkGroupHistoryItemState.Expanded
                } as WorkGroupHistoryItemState.Expanded
                assertNotSame(newestTool, expandedAgain.children[0])
            } finally {
                model.close()
            }
        }
    }

    test("work group Reasoning projects readable summary parts without exposing encrypted content") {
        coroutineScope {
            val runtime = HistoryTestBinding()
            runtime.modify { storage ->
                storage.initialize(KodexAgentSettings(cwd = AgentCwd("env-test", "."), runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test-model")))))
                storage.commit(StableReasoning(ResponseItem.Reasoning(
                    summary = listOf(
                        ReasoningItemReasoningSummary.SummaryText("First"),
                        ReasoningItemReasoningSummary.SummaryText(" \n"),
                        ReasoningItemReasoningSummary.SummaryText("Second"),
                    ),
                    encryptedContent = "not readable",
                )))
                storage.commit(StableReasoning(ResponseItem.Reasoning(
                    summary = emptyList(),
                    content = listOf(ReasoningItemContent.ReasoningText("\n**Legacy**\n\n`code`\n")),
                )))
                storage.commit(userMessage("breaker"))
            }
            val model = createAgentHistoryViewModel(runtime, supervisorChildScope())
            try {
                model.awaitReady(itemCount = 2, hasOlder = false)
                val group = assertIs<WorkGroupHistoryItemViewModel>(model.historyItems.value[1])
                group.expand()
                val expanded = assertIs<WorkGroupHistoryItemState.Expanded>(
                    awaitState(group.state) { it is WorkGroupHistoryItemState.Expanded },
                )
                val legacy = assertIs<ReasoningHistoryItemViewModel>(expanded.children.first())
                assertEquals("\n**Legacy**\n\n`code`\n", legacy.summary)
                val reasoning = assertIs<ReasoningHistoryItemViewModel>(expanded.children.last())
                assertEquals("First\n\n \n\n\nSecond", reasoning.summary)
                assertFalse(reasoning.expanded.value)
                reasoning.toggleExpanded()
                assertTrue(reasoning.expanded.value)
            } finally {
                model.close()
            }
        }
    }

    test("await completion, terminal exit, and ACP tool stay in the same work run, while schedule splits it") {
        coroutineScope {
            try {
                val runtime = HistoryTestBinding()
                val terminal = StableTerminalExitedEvent(37, name = "Check fixture exit", command = "./fixture", exitCode = 1)
                val acpTool = StableAcpToolCall(toolCallId = "tc-7", title = "Run external task", status = "completed", summary = "Done")
                val schedule = StableScheduleEvent(8, "next task")
                runtime.modify { storage ->
                    storage.initialize(KodexAgentSettings(cwd = AgentCwd("env-test", "."), runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test")))))
                    storage.commit(userMessage("Start"))
                    storage.commit(textTool("before"))
                    storage.commit(
                        StableAwait("await",
                            arguments = AwaitEventArguments(events = listOf(AwaitEventInput.TerminalExited(37)), name = "Wait for fixture exit"),
                            result = StableAwaitEventResult.Failure("fixture")),
                    )
                    storage.commit(terminal)
                    storage.commit(acpTool)
                    storage.commit(textTool("after"))
                    storage.commit(schedule)
                    storage.commit(textTool("new run"))
                    storage.commit(StableAssistantMessage(listOf(ContentItem.OutputText("Done"))))
                }
                val model = createAgentHistoryViewModel(runtime, supervisorChildScope())
                try {
                    model.awaitReady(itemCount = 5, hasOlder = false)
                    val window = model.historyItems.value
                    assertEquals(8..8, assertIs<WorkGroupHistoryItemViewModel>(window[1]).indexRange)
                    val scheduleItem = assertIs<MessageHistoryItemViewModel>(window[2])
                    val scheduleState = awaitState(scheduleItem.state) { it is MessageHistoryItemState.Ready }
                    assertEquals(schedule, assertIs<MessageHistoryItemState.Ready>(scheduleState).event)

                    val group = assertIs<WorkGroupHistoryItemViewModel>(window[3])
                    assertEquals(2..6, group.indexRange)
                    awaitState(group.state) { it is WorkGroupHistoryItemState.Collapsed }
                    group.expand()
                    val expanded = awaitState(group.state) { it is WorkGroupHistoryItemState.Expanded }
                    val children = assertIs<WorkGroupHistoryItemState.Expanded>(expanded).children
                    assertEquals(listOf(6, 5, 4, 3, 2), children.map { it.index })
                    val acpItem = assertIs<ToolHistoryItemViewModel>(children[1])
                    acpItem.expand()
                    val acpState = awaitState(acpItem.state) { it is ToolHistoryItemState.Expanded }
                    assertEquals(acpTool, assertIs<ToolHistoryItemState.Expanded>(acpState).event)
                    val terminalItem = assertIs<MessageHistoryItemViewModel>(children[2])
                    val terminalState = awaitState(terminalItem.state) { it is MessageHistoryItemState.Ready }
                    assertEquals(terminal, assertIs<MessageHistoryItemState.Ready>(terminalState).event)
                    assertIs<ToolHistoryItemViewModel>(children[3])
                } finally {
                    model.close()
                }
            } finally {
            }
        }
    }

    test("expands a singleton sealed work group") {
        coroutineScope {
            val runtime = HistoryTestBinding()
            runtime.modify { storage ->
                storage.initialize(KodexAgentSettings(cwd = AgentCwd("env-test", "."), runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test-model")))))
                storage.commit(userMessage("prompt"))
                storage.commit(textTool("only"))
                storage.commit(userMessage("breaker"))
            }
            val model = createAgentHistoryViewModel(runtime, supervisorChildScope())
            try {
                model.awaitReady(itemCount = 3, hasOlder = false)
                val group = assertIs<WorkGroupHistoryItemViewModel>(
                    model.historyItems.value[1],
                )
                assertEquals(1, group.itemCount)
                awaitState(group.state) { it is WorkGroupHistoryItemState.Collapsed }
                group.expand()
                val expanded = awaitState(group.state) { state ->
                    state is WorkGroupHistoryItemState.Expanded
                } as WorkGroupHistoryItemState.Expanded
                assertEquals(listOf(2), expanded.children.map { child -> child.index })
            } finally {
                model.close()
            }
        }
    }

    test("sealing the newest run releases its previously materialized item VMs") {
        coroutineScope {
            val runtime = HistoryTestBinding()
            runtime.modify { storage ->
                storage.initialize(KodexAgentSettings(cwd = AgentCwd("env-test", "."), runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test-model")))))
                storage.commit(LlmRequestMeta.Response(0L, elapsedNanoseconds = 1_000_000L, outputTokens = 0), Instant.fromEpochSeconds(0))
                storage.commit(textTool("older"))
                storage.commit(textTool("newer"))
            }
            val model = createAgentHistoryViewModel(runtime, supervisorChildScope())
            try {
                model.awaitReady(itemCount = 2, hasOlder = false)
                val newestTool = assertIs<ToolHistoryItemViewModel>(model.historyItems.value[0])
                awaitState(newestTool.state) { state ->
                    state is ToolHistoryItemState.Collapsed
                }
                newestTool.expand()
                assertIs<ToolHistoryItemState.Expanded>(
                    awaitState(newestTool.state) { state ->
                        state is ToolHistoryItemState.Expanded
                    },
                )

                runtime.modify { storage ->
                    storage.commit(userMessage("breaker"))
                }
                val sealedWindow = model.awaitHistoryItems { window ->
                    window.size == 2 &&
                        window.peek(0) is MessageHistoryItemViewModel &&
                        window.peek(1) is WorkGroupHistoryItemViewModel
                }

                assertIs<ToolHistoryItemState.Collapsed>(newestTool.state.value)
                val group = assertIs<WorkGroupHistoryItemViewModel>(sealedWindow[1])
                awaitState(group.state) { state ->
                    state is WorkGroupHistoryItemState.Collapsed
                }
                group.expand()
                val expanded = awaitState(group.state) { state ->
                    state is WorkGroupHistoryItemState.Expanded
                } as WorkGroupHistoryItemState.Expanded
                assertNotSame(newestTool, expanded.children.first())
            } finally {
                model.close()
            }
        }
    }

    test("publishes a new index event without a following work event") {
        coroutineScope {
            val workCount = 2_000
            val runtime = HistoryTestBinding()
            runtime.modify { storage ->
                storage.initialize(KodexAgentSettings(cwd = AgentCwd("env-test", "."), runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test-model")))))
                repeat(workCount) { position ->
                    storage.commit(textTool("work-$position"))
                }
                storage.commit(userMessage("previous"))
            }
            val model = createAgentHistoryViewModel(runtime, supervisorChildScope())
            try {
                model.awaitReady(itemCount = 2, hasOlder = false)

                val newIndex = workCount + 2
                runtime.modify { storage ->
                    storage.commit(userMessage("new"))
                }

                val window = model.awaitHistoryItems { history ->
                    history.size >= 1 && history.peek(0).storageIndex == newIndex
                }
                assertIs<MessageHistoryItemViewModel>(window.peek(0))
            } finally {
                model.close()
            }
        }
    }

    test("unmeasured History retains recent pages only up to its budget") {
        coroutineScope {
            val runtime = HistoryTestBinding()
            runtime.modify { storage ->
                storage.initialize(KodexAgentSettings(cwd = AgentCwd("env-test", "."), runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test-model")))))
            }
            val model = createAgentHistoryViewModel(runtime, supervisorChildScope())
            try {
                model.awaitReady(itemCount = 0, hasOlder = false)

                repeat(300) { position ->
                    val index = position + 1
                    runtime.modify { storage ->
                        storage.commit(userMessage("$index"))
                    }
                    val window = model.awaitHistoryItems { history ->
                        history.size > 0 && history.peek(0).storageIndex == index
                    }
                    assertTrue(window.size <= HistoryPaging.MaxSize)
                    assertTrue(window.size >= minOf(index, HistoryPaging.PageSize))
                }
            } finally {
                model.close()
            }
        }
    }

    test("keeps a newly appended work event materialized in the open prefix") {
        coroutineScope {
            val runtime = HistoryTestBinding()
            runtime.modify { storage ->
                storage.initialize(KodexAgentSettings(cwd = AgentCwd("env-test", "."), runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test-model")))))
                storage.commit(userMessage("previous"))
            }
            val model = createAgentHistoryViewModel(runtime, supervisorChildScope())
            try {
                model.awaitReady(itemCount = 1, hasOlder = false)

                runtime.modify { storage ->
                    storage.commit(textTool("new"))
                }

                val window = model.awaitHistoryItems { history ->
                    history.size > 0 && history.peek(0) is ToolHistoryItemViewModel
                }
                assertEquals(2, window.size)
                assertFalse(window.hasOlder)
            } finally {
                model.close()
            }
        }
    }

    test("a large append never joins ranges across unread history") {
        coroutineScope {
            val runtime = HistoryTestBinding()
            runtime.modify { storage ->
                storage.initialize(KodexAgentSettings(cwd = AgentCwd("env-test", "."), runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test-model")))))
                for (index in 1..20) storage.commit(userMessage("$index"))
            }
            val model = createAgentHistoryViewModel(runtime, supervisorChildScope())
            try {
                model.awaitReady(20, hasOlder = false)
                runtime.modify { storage ->
                    for (index in 21..400) storage.commit(userMessage("$index"))
                }
                val window = model.awaitHistoryItems { it.size > 0 && it.peek(0).storageIndex == 400 }
                assertEquals(HistoryPaging.InitialLoadSize, window.size)
                assertTrue(window.hasOlder)
                assertEquals(
                    (400 downTo 400 - window.size + 1).toList(),
                    List(window.size) { window.peek(it).storageIndex },
                )
                model.reportViewport(window, listOf(window.peek(window.size - 1)))
                val next = model.awaitHistoryItems { it !== window }
                assertTrue(
                    List(next.size) { next.peek(it).storageIndex }
                        .zipWithNext().all { (newer, older) -> newer - older == 1 },
                )
            } finally {
                model.close()
            }
        }
    }

    test("uses zero for the first item and exact non-negative elapsed values") {
        coroutineScope {
            val runtime = HistoryTestBinding()
            runtime.modify { storage ->
                storage.initialize(KodexAgentSettings(cwd = AgentCwd("env-test", "."), runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test-model")))))
                storage.commit(userMessage("one"), Instant.fromEpochSeconds(100))
                storage.commit(LlmRequestMeta.Response(0L, elapsedNanoseconds = 1_000_000L, outputTokens = 0), Instant.fromEpochSeconds(101))
                storage.commit(LlmRequestMeta.Response(0L, elapsedNanoseconds = 1_000_000L, outputTokens = 0), Instant.fromEpochSeconds(102))
                storage.commit(userMessage("four"), Instant.fromEpochSeconds(111))
                for (i in 5..8) storage.commit(
                    LlmRequestMeta.Response(0L, elapsedNanoseconds = 1_000_000L, outputTokens = 0),
                    Instant.fromEpochSeconds(111),
                )
                storage.commit(userMessage("nine"), Instant.fromEpochSeconds(125))
            }
            val model = createAgentHistoryViewModel(
                agentState = runtime,
                ownerScope = supervisorChildScope(),
                runningTurn = MutableStateFlow(Job()),
            )
            try {
                model.awaitReady(itemCount = 3, hasOlder = false)
                val window = model.historyItems.value
                val newest = assertIs<MessageHistoryItemViewModel>(window[0])
                val middle = assertIs<MessageHistoryItemViewModel>(window[1])
                val oldest = assertIs<MessageHistoryItemViewModel>(window[2])

                assertEquals(14.seconds, messageReady(newest).elapsed)
                assertEquals(11.seconds, messageReady(middle).elapsed)
                assertEquals(Duration.ZERO, messageReady(oldest).elapsed)
            } finally {
                model.close()
            }
        }
    }

    test("attaches a completed turn footer to its final assistant message") {
        coroutineScope {
            val runtime = HistoryTestBinding()
            runtime.modify { storage ->
                val firstTurn = KodexAgentSettings(
                    cwd = AgentCwd("env-test", "."),
                    runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test-model"))),
                )
                storage.initialize(firstTurn)
                val turnStart = storage.getCommitExact(0).first().createdAt
                storage.commit(userMessage("first"), turnStart + 10.seconds)
                storage.commit(textTool("first-tool"), turnStart + 30.seconds)
                storage.commit(
                    StableAssistantMessage(
                        content = listOf(ContentItem.OutputText("first answer")),
                    ),
                    turnStart + 40.seconds,
                )
                storage.commit(userMessage("second"), turnStart + 50.seconds)
                storage.commit(
                    StableAssistantMessage(
                        content = listOf(ContentItem.OutputText("second answer")),
                    ),
                    turnStart + 60.seconds,
                )
            }
            val model = createAgentHistoryViewModel(
                agentState = runtime,
                ownerScope = supervisorChildScope(),
                runningTurn = MutableStateFlow<Job?>(null),
            )
            try {
                model.awaitReady(itemCount = 5, hasOlder = false)
                val window = model.historyItems.value
                val latestFinal = assertIs<MessageHistoryItemViewModel>(window[0])
                assertEquals(5, latestFinal.index)
                assertEquals(10.seconds, messageReady(latestFinal).turnDuration)

                val firstFinal = assertIs<MessageHistoryItemViewModel>(window[2])
                assertEquals(3, firstFinal.index)
                assertEquals(30.seconds, messageReady(firstFinal).turnDuration)
            } finally {
                model.close()
            }
        }
    }

    test("consecutive steer messages do not create an extra turn footer") {
        coroutineScope {
            val runtime = HistoryTestBinding()
            runtime.modify { storage ->
                storage.initialize(KodexAgentSettings(cwd = AgentCwd("env-test", "."), runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test-model")))))
                val turnStart = storage.getCommitExact(0).first().createdAt
                storage.commit(userMessage("first"), turnStart + 1.seconds)
                storage.commit(
                    StableAssistantMessage(
                        content = listOf(ContentItem.OutputText("final")),
                    ),
                    turnStart + 2.seconds,
                )
                storage.commit(userMessage("steer one"), turnStart + 3.seconds)
                storage.commit(userMessage("steer two"), turnStart + 4.seconds)
                storage.commit(
                    StableAssistantMessage(
                        content = listOf(ContentItem.OutputText("next final")),
                    ),
                    turnStart + 5.seconds,
                )
            }
            val model = createAgentHistoryViewModel(
                agentState = runtime,
                ownerScope = supervisorChildScope(),
                runningTurn = MutableStateFlow<Job?>(null),
            )
            try {
                model.awaitReady(itemCount = 5, hasOlder = false)
                val window = model.historyItems.value
                val newestFinal = assertIs<MessageHistoryItemViewModel>(window[0])
                val firstFinal = assertIs<MessageHistoryItemViewModel>(window[3])
                assertEquals(2.seconds, messageReady(newestFinal).turnDuration)
                assertEquals(1.seconds, messageReady(firstFinal).turnDuration)
                assertEquals(
                    listOf(null, null),
                    listOf(
                        messageReady(assertIs<MessageHistoryItemViewModel>(window[1])).turnDuration,
                        messageReady(assertIs<MessageHistoryItemViewModel>(window[2])).turnDuration,
                    ),
                )
            } finally {
                model.close()
            }
        }
    }

    test("invalidates the old window and item generation after revert") {
        coroutineScope {
            val runtime = HistoryTestBinding()
            runtime.modify { storage ->
                storage.initialize(KodexAgentSettings(cwd = AgentCwd("env-test", "."), runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test-model")))))
                repeat(20) { position ->
                    storage.commit(userMessage("$position"))
                }
            }
            val model = createAgentHistoryViewModel(runtime, supervisorChildScope())
            try {
                model.awaitReady(itemCount = 20, hasOlder = false)
                val oldWindow = model.historyItems.value
                val oldGeneration = oldWindow.generation
                val oldIndex = oldWindow.peek(0).storageIndex

                runtime.modify { storage -> storage.revert(10) }
                val replacement = model.awaitHistoryItems { window ->
                    window.generation > oldGeneration
                }
                model.awaitReady(itemCount = 9, hasOlder = false)

                assertEquals(oldGeneration + 1, replacement.generation)
                assertEquals(9, model.historyItems.value.peek(0).storageIndex)
                assertFalse(model.contains(oldGeneration, oldIndex))
                assertEquals(20, oldWindow.size)
                repeat(oldWindow.size) { position -> oldWindow.peek(position) }
            } finally {
                model.close()
            }
        }
    }

    test("retains stable item identity while portable viewport demands older items") {
        coroutineScope {
            val itemCount = 320
            val runtime = HistoryTestBinding()
            runtime.modify { storage ->
                storage.initialize(KodexAgentSettings(cwd = AgentCwd("env-test", "."), runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test-model")))))
                repeat(itemCount) { position ->
                    storage.commit(userMessage("$position"))
                }
            }
            val model = createAgentHistoryViewModel(runtime, supervisorChildScope())
            try {
                model.awaitReady(itemCount = HistoryPaging.InitialLoadSize, hasOlder = true)
                val firstWindow = model.historyItems.value
                val newest = firstWindow.peek(0)
                model.reportViewport(firstWindow, listOf(newest, firstWindow.peek(firstWindow.size - 1)))
                model.awaitReady(itemCount = HistoryPaging.InitialLoadSize + HistoryPaging.PageSize, hasOlder = true)
                assertSame(newest, model.historyItems.value.peek(0))

                val secondWindow = model.historyItems.value
                val secondOldest = secondWindow.peek(1)
                model.reportViewport(secondWindow, listOf(newest, secondOldest, secondWindow.peek(secondWindow.size - 1)))
                model.awaitReady(itemCount = itemCount, hasOlder = false)
                assertSame(newest, model.historyItems.value.peek(0))
                assertSame(secondOldest, model.historyItems.value.peek(1))
                assertEquals(itemCount, model.historyItems.value.peek(0).storageIndex)
                assertEquals(1, model.historyItems.value.peek(itemCount - 1).storageIndex)
            } finally {
                model.close()
            }
        }
    }

    test("publishes pending tools independently and retains manual disclosure after commit") {
        coroutineScope {
            val pending = PendingAcpToolCall(
                toolCallId = "pending-call",
                title = "pending-tool",
                kind = "execute",
            )
            val runtime = HistoryTestBinding()
            runtime.modify { storage ->
                val settings = KodexAgentSettings(cwd = AgentCwd("env-test", "."), runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test-model"))))
                storage.initialize(settings)
                storage.commit(userMessage("start"))
                storage.commit(UnstableSnapshot(listOf(pending)))
                storage.commit(settings.copy(name = "updated"))
            }
            val latest = MutableStateFlow(runtime.storage.latestIndex())
            val model = createAgentHistoryViewModel(
                AgentHistorySource(runtime.storage, latest, MutableStateFlow(false)),
                supervisorChildScope(),
                MutableStateFlow(false),
            )
            try {
                model.awaitReady(itemCount = 1, hasOlder = false)
                awaitState(model.pendingTools) { events -> events == listOf(pending) }
                assertEquals(listOf(pending), model.pendingTools.value)
                model.setPendingAcpExpanded(model.historyItems.value.generation, pending.toolCallId, true)
                assertTrue(pending.toolCallId in checkNotNull(model.pendingAcpExpansion).value)
                val committedIndex = runtime.modify { storage ->
                    storage.commit(listOf(
                        StableAcpToolCall(pending.toolCallId, pending.title, pending.kind),
                        UnstableSnapshot(emptyList()),
                    ))
                }
                latest.value = committedIndex
                val window = model.awaitHistoryItems { it.size > 0 && it.peek(0).storageIndex == committedIndex }
                val committed = assertIs<ToolHistoryItemViewModel>(window.peek(0))
                assertIs<ToolHistoryItemState.Expanded>(committed.state.value)
                committed.collapse()
                assertFalse(pending.toolCallId in checkNotNull(model.pendingAcpExpansion).value)
            } finally {
                model.close()
            }
        }
    }

    test("open notes count live tools only at the newest edge and retain the heading while folded") {
        coroutineScope {
            val storage = HistoryTestStorage()
            val note = storage.appendMessageCommit("pending tool transition", timestamp = Instant.fromEpochSeconds(10)).index
            val model = createAgentHistoryViewModel(
                AgentHistorySource(storage, storage.latestIndexFlow, head = storage.head), supervisorChildScope(), MutableStateFlow(false),
            )
            val first = PendingAcpToolCall("a", title = "First pending", kind = "execute")
            val second = PendingAcpToolCall("b", title = "Second pending", kind = "execute")
            try {
                val initial = model.awaitHistoryItems { it.size == 1 }
                val item = assertIs<MessageCommitHistoryItemViewModel>(initial.peek(0))
                assertEquals(MessageCommitHistoryItemState.Leaf, item.state.value)
                storage.commit(UnstableSnapshot(listOf(first)))
                suspend fun openState(predicate: (MessageCommitHistoryItemState.Open) -> Boolean) =
                    assertIs<MessageCommitHistoryItemState.Open>(awaitState(item.state) {
                        it is MessageCommitHistoryItemState.Open && predicate(it)
                    })
                assertEquals(MessageCommitHistoryItemState.Open(pendingWorkCount = 1, hasLiveTail = true), openState { it.pendingWorkCount == 1 })
                item.toggle()
                model.awaitHistoryItems { it.openMessageCommitTailState == OpenMessageCommitTailState.Collapsed }
                storage.commit(UnstableSnapshot(listOf(first, second)))
                assertFalse(openState { it.pendingWorkCount == 2 }.expanded)
                val work = storage.commit(listOf(
                    StableAcpToolCall(first.toolCallId, first.title, first.kind),
                    UnstableSnapshot(listOf(second)),
                ), timestamp = Instant.fromEpochSeconds(12))
                val afterCommit = openState { it.committedWorkCount == 1 && it.pendingWorkCount == 1 }
                assertFalse(afterCommit.expanded)
                assertEquals(2.seconds, afterCommit.elapsed)
                val current = model.awaitHistoryItems { it !== initial && model.contains(it.generation, work) }
                assertEquals(1, current.size)
                assertSame(item, current.peek(0))
                assertEquals(HistoryRowKey(note, 0), current.keyAt(0))

                model.setFollowsLatest(current, false)
                storage.commit(StableRetry(1, "newer observation"))
                val away = model.awaitHistoryItems { it.hasNewer }
                assertEquals(OpenMessageCommitTailState.None, away.openMessageCommitTailState)
                assertEquals(0, openState { it.pendingWorkCount == 0 }.pendingWorkCount)
                assertFalse(assertIs<MessageCommitHistoryItemState.Open>(item.state.value).hasLiveTail)
            } finally {
                model.close()
            }
        }
    }

    test("a folded open note keeps final output independent and resumes folding the next owned stream") {
        coroutineScope {
            val storage = HistoryTestStorage()
            val note = storage.appendMessageCommit("stream owner")
            val stream = TurnStream(RevertClock(0), TurnClock(1), "owned-to-final", note.index)
            val turn = MutableStateFlow<TurnState>(TurnState.Active(
                TurnLeaseId("open-test"), TurnClock(1), TurnPhase.RequestLlm(stream),
            ))
            val finish = CompletableDeferred<Unit>()
            val model = createAgentHistoryViewModel(
                AgentHistorySource(
                    storage, storage.latestIndexFlow, head = storage.head,
                    streaming = HistoryStreamingSource(turn) { cursor ->
                        flow {
                            emit(StreamingContentFrame.Snapshot(cursor))
                            val deltas = listOf(
                                StreamingDelta.PartStarted(0u),
                                StreamingDelta.MessageDelta(0u, MessagePhase.Commentary, "owned"),
                                StreamingDelta.PartEnded(0u),
                                StreamingDelta.PartStarted(1u),
                                StreamingDelta.MessageDelta(1u, MessagePhase.FinalAnswer, "independent"),
                            )
                            emit(StreamingContentFrame.Deltas(cursor, deltas.take(2)))
                            finish.await()
                            emit(StreamingContentFrame.Deltas(cursor.copy(offset = 2uL), deltas.drop(2)))
                            awaitCancellation()
                        }
                    },
                ), supervisorChildScope(), MutableStateFlow(false),
            )
            val visible = launch { model.streamingItem.collect() }
            try {
                val initial = model.awaitHistoryItems { it.size == 1 }
                val item = assertIs<MessageCommitHistoryItemViewModel>(initial.peek(0))
                awaitState(model.streamingItem) {
                    it is HistoryStreamingItem.Output && it.typed?.parts?.size == 1 && it.belongsToOpenMessageCommit()
                }
                assertTrue(assertIs<MessageCommitHistoryItemState.Open>(item.state.value).hasLiveTail)
                item.toggle()
                model.awaitHistoryItems { it.openMessageCommitTailState == OpenMessageCommitTailState.Collapsed }
                finish.complete(Unit)
                val final = awaitState(model.streamingItem) {
                    (it as? HistoryStreamingItem.Output)?.typed?.parts?.lastOrNull()
                        ?.let { part -> part is HistoryStreamingPart.Message && part.phase == MessagePhase.FinalAnswer } == true
                }
                assertFalse(assertNotNull(final).belongsToOpenMessageCommit())
                assertEquals(MessageCommitHistoryItemState.Leaf, item.state.value)
                turn.value = TurnState.Active(TurnLeaseId("open-test"), TurnClock(1), TurnPhase.Compacting)
                val reopened = awaitState(item.state) { it is MessageCommitHistoryItemState.Open }
                assertFalse(assertIs<MessageCommitHistoryItemState.Open>(reopened).expanded)
                assertSame(item, model.historyItems.value.peek(0))
            } finally {
                visible.cancel()
                model.close()
            }
        }
    }

    test("ACP history supports revert and fork and projects summary compaction, plan update, and turn aborted") {
        coroutineScope {
            val runtime = HistoryTestBinding()
            runtime.modify { storage ->
                storage.initialize(
                    KodexAgentSettings(
                        cwd = AgentCwd("env-test", "."),
                        runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp(clientConfigId = "client-1")),
                    ),
                )
                storage.commit(StableSummaryCompaction(summary = "Window handoff summary"))
                storage.commit(StableAcpPlanUpdate(UpdatePlanArgs(explanation = "ACP plan", plan = emptyList())))
                storage.commit(StableTurnAborted(reason = TurnAbortReason.Interrupted, message = "Bridge restarted"))
            }
            val model = createAgentHistoryViewModel(
                source = AgentHistorySource(runtime.storage, runtime.latestIndex, runtime.state),
                ownerScope = supervisorChildScope(),
                running = MutableStateFlow(false),
            )
            try {
                assertTrue(model.canRevertAndFork.value)
                model.awaitReady(itemCount = 3, hasOlder = false)
                val window = model.historyItems.value
                val turnStatus = assertIs<TurnStatusHistoryItemViewModel>(window[0])
                assertEquals(TurnAbortReason.Interrupted, turnStatus.event.reason)
                assertEquals("Bridge restarted", turnStatus.event.message)

                val planItem = assertIs<PlanUpdateHistoryItemViewModel>(window[1])
                val planState = awaitState(planItem.state) { it is PlanUpdateHistoryItemState.Ready }
                assertIs<StableAcpPlanUpdate>(assertIs<PlanUpdateHistoryItemState.Ready>(planState).event)

                val compaction = assertIs<ContextCompactionHistoryItemViewModel>(window[2])
                assertEquals("Window handoff summary", compaction.summary)
            } finally {
                model.close()
            }
        }
    }

    test("owns portable follow-latest intent") {
        coroutineScope {
            val runtime = HistoryTestBinding()
            val model = createAgentHistoryViewModel(runtime, supervisorChildScope())
            try {
                model.awaitReady(itemCount = 0, hasOlder = false)
                assertTrue(model.followsLatest.value)
                model.setFollowsLatest(model.historyItems.value, false)
                assertFalse(model.followsLatest.value)
                model.reportViewport(model.historyItems.value, emptyList())
                assertFalse(model.followsLatest.value)
                model.requestScrollToLatest()
                assertTrue(model.followsLatest.value)
            } finally {
                model.close()
            }
        }
    }

    test("checks out index entries as pure bounded History navigation") {
        coroutineScope {
            val runtime = HistoryTestBinding()
            runtime.modify { storage ->
                storage.initialize(KodexAgentSettings(cwd = AgentCwd("env-test", "."), runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test-model")))))
                storage.commit(userMessage("one"))
                storage.commit(userMessage("two"))
                storage.commit(userMessage("three"))
            }
            val model = createAgentHistoryViewModel(runtime, supervisorChildScope())
            try {
                model.awaitReady(itemCount = 3, hasOlder = false)

                model.requestScrollToStorageIndex(1)
                val older = model.awaitHistoryItems { window ->
                    window.hasNewer &&
                        (0 until window.size).any { position ->
                            window.peek(position).storageIndex == 1
                        }
                }
                assertFalse(model.followsLatest.value)
                assertEquals(1, older.peek(0).storageIndex)

                runtime.modify { storage ->
                    storage.commit(userMessage("four"))
                }
                model.awaitHistoryItems { window -> window.hasNewer }
                assertEquals(1, model.historyItems.value.peek(0).storageIndex)

                model.requestScrollToStorageIndex(4)
                val latest = model.awaitHistoryItems { window ->
                    !window.hasNewer &&
                        window.size > 0 &&
                        window.peek(0).storageIndex == 4
                }
                assertEquals(4, latest.peek(0).storageIndex)
                assertTrue(model.followsLatest.value)
            } finally {
                model.close()
            }
        }
    }

    test("checks out a compaction entry at its visible compaction result") {
        coroutineScope {
            val runtime = HistoryTestBinding()
            runtime.modify { storage ->
                storage.initialize(KodexAgentSettings(cwd = AgentCwd("env-test", "."), runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test-model")))))
                storage.commit(userMessage("prompt"))
                storage.commit(StableContextCompaction(encryptedContent = "encrypted"))
                storage.commit(userMessage("after"))
            }
            val model = createAgentHistoryViewModel(runtime, supervisorChildScope())
            try {
                model.awaitReady(itemCount = 3, hasOlder = false)

                model.requestScrollToStorageIndex(2)
                val checkedOut = model.awaitHistoryItems { window ->
                    window.hasNewer &&
                        window.size > 0 &&
                        window.peek(0) is ContextCompactionHistoryItemViewModel
                }
                assertEquals(2, checkedOut.peek(0).storageIndex)
                assertFalse(model.followsLatest.value)
            } finally {
                model.close()
            }
        }
    }

    test("readTurnPatches returns only succeeded patches in the containing turn") {
        coroutineScope {
            val runtime = HistoryTestBinding()
            val priorTurnPatch = StablePatch(
                callId = "patch-prior",
                diff = Patch("", listOf(AddFileHunk("prior.kt", "prior"))),
                result = StablePatchToolExecutionResult.Success(
                    PatchApplyResult(PatchAffectedPaths(listOf("prior.kt"), emptyList(), emptyList())),
                ),
            )
            val failedPatch = StablePatch(
                callId = "patch-failed",
                diff = Patch("", listOf(AddFileHunk("/etc/denied.txt", "denied"))),
                result = StablePatchToolExecutionResult.Failure(
                    "FAILED_TOOL_ERROR: Remote execution failed on environment 'thinkpad-ubuntu': IOException: mkdir failed: Permission denied",
                ),
            )
            val succeededFirst = StablePatch(
                callId = "patch-ok-1",
                diff = Patch("", listOf(AddFileHunk("src/first.kt", "first"))),
                result = StablePatchToolExecutionResult.Success(
                    PatchApplyResult(PatchAffectedPaths(listOf("src/first.kt"), emptyList(), emptyList())),
                ),
            )
            val succeededSecond = StablePatch(
                callId = "patch-ok-2",
                diff = Patch("", listOf(AddFileHunk("src/second.kt", "second"))),
                result = StablePatchToolExecutionResult.Success(
                    PatchApplyResult(PatchAffectedPaths(listOf("src/second.kt"), emptyList(), emptyList())),
                ),
            )
            runtime.modify { storage ->
                storage.initialize(KodexAgentSettings(cwd = AgentCwd("env-test", "."), runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test-model")))))
                storage.commit(userMessage("turn 1"))
                storage.commit(priorTurnPatch)
                storage.commit(StableAssistantMessage(content = listOf(ContentItem.OutputText("done 1"))))
                storage.commit(userMessage("turn 2"))
                storage.commit(failedPatch)
                storage.commit(succeededFirst)
                storage.commit(succeededSecond)
                storage.commit(StableAssistantMessage(content = listOf(ContentItem.OutputText("done 2"))))
            }
            val model = createAgentHistoryViewModel(runtime, supervisorChildScope())
            try {
                model.awaitReady(itemCount = 6, hasOlder = false)
                val window = model.historyItems.value
                val turn2Patches = model.readTurnPatches(window.generation, patchIndex = 6)
                assertEquals(listOf("patch-ok-1", "patch-ok-2"), turn2Patches.map { it.callId })

                val turn1Patches = model.readTurnPatches(window.generation, patchIndex = 2)
                assertEquals(listOf("patch-prior"), turn1Patches.map { it.callId })
            } finally {
                model.close()
            }
        }
    }
}

private suspend fun AgentHistoryViewModel.awaitReady(
    itemCount: Int,
    hasOlder: Boolean? = null,
) {
    withContext(kotlinx.coroutines.Dispatchers.Default) {
        withTimeout(5.seconds) {
            while (true) {
                val state = loadState.first { current ->
                    current == AgentHistoryLoadState.Ready ||
                        current is AgentHistoryLoadState.Failed
                }
                if (state is AgentHistoryLoadState.Failed) {
                    error("History loading failed: ${state.message}")
                }
                val window = historyItems.value
                if (
                    window.size == itemCount &&
                    (hasOlder == null || window.hasOlder == hasOlder)
                ) {
                    return@withTimeout
                }
                val needsEndDiscovery =
                    window.size == itemCount && hasOlder == false && window.hasOlder
                check(
                    (window.size < itemCount || needsEndDiscovery) &&
                        window.hasOlder &&
                        window.size > 0
                ) {
                    "Expected $itemCount History items with hasOlder=$hasOlder, but observed " +
                        "${window.size} items with hasOlder=${window.hasOlder}."
                }
                reportViewport(window, listOf(window.peek(0), window.peek(window.size - 1)))
                loadState.first { updated ->
                    updated is AgentHistoryLoadState.Failed ||
                        (
                            updated == AgentHistoryLoadState.Ready &&
                                (
                                    historyItems.value !== window ||
                                        historyItems.value.hasOlder != window.hasOlder
                                    )
                            )
                }
            }
        }
    }
}

private suspend fun AgentHistoryViewModel.awaitHistoryItems(
    predicate: (HistoryItemWindow) -> Boolean,
): HistoryItemWindow = withContext(kotlinx.coroutines.Dispatchers.Default) {
    withTimeout(5.seconds) {
        historyItems.first(predicate)
    }
}

private suspend fun <T> awaitState(
    state: StateFlow<T>,
    predicate: (T) -> Boolean,
): T = withContext(Dispatchers.Default) {
    withTimeout(5.seconds) {
        state.first(predicate)
    }
}

private suspend fun messageReady(
    item: MessageHistoryItemViewModel,
): MessageHistoryItemState.Ready =
    awaitState(item.state) { state -> state is MessageHistoryItemState.Ready }
        as MessageHistoryItemState.Ready

private val HistoryItemViewModel.storageIndex: Int
    get() = when (this) {
        is MessageHistoryItemViewModel -> index
        is ReasoningHistoryItemViewModel -> index
        is ToolHistoryItemViewModel -> index
        is RequestUserInputHistoryItemViewModel -> index
        is PatchHistoryItemViewModel -> index
        is PlanUpdateHistoryItemViewModel -> index
        is ContextCompactionHistoryItemViewModel -> index
        is TurnStatusHistoryItemViewModel -> index
        is WorkGroupHistoryItemViewModel -> indexRange.last
        is MessageCommitHistoryItemViewModel -> commitIndex
        is io.github.stream29.kodex.app.history.contract.item.ObservationHistoryItemViewModel -> index
    }

private fun userMessage(text: String): StableUserMessage =
    StableUserMessage(
        content = listOf(ContentItem.InputText(text)),
    )

private fun textTool(name: String): StableFallbackJsonTool =
    StableFallbackJsonTool(
        callId = "call-$name",
        name = name,
        arguments = JsonObject(emptyMap()),
        result = JsonPrimitive("done"),
        success = true,
    )
