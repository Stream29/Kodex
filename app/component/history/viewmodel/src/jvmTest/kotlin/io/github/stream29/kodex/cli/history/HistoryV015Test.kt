package io.github.stream29.kodex.cli.history

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableRetry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableFallbackJsonTool
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReasoning
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminalResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStream
import io.github.stream29.kodex.app.history.contract.AgentHistoryLoadState
import io.github.stream29.kodex.app.history.contract.HistoryRowKey
import io.github.stream29.kodex.app.history.contract.HistoryStreamingItem
import io.github.stream29.kodex.app.history.contract.HistoryStreamingOutput
import io.github.stream29.kodex.app.history.contract.HistoryStreamingPart
import io.github.stream29.kodex.app.history.contract.HistoryScrollTarget
import io.github.stream29.kodex.app.history.contract.item.ObservationHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.MessageCommitHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.ToolHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.ToolHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.WorkGroupHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.WorkGroupHistoryItemViewModel
import io.github.stream29.kodex.history.testing.HistoryTestStorage
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.ReasoningItemReasoningSummary
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.rpc.models.StreamingContentFrame
import io.github.stream29.kodex.rpc.models.StreamingDelta
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalOutput
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

val historyV015Test by testSuite {
    test("pending mailbox and spawned terminal retain their deadlines until stable output replaces them") {
        withContext(Dispatchers.Default) {
            val storage = HistoryTestStorage()
            storage.commit(user("prompt"))
            val args = SpawnTerminalArguments("printf ok", "Check output", timeout = 10)
            val id = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA")
            val startedAt = Instant.fromEpochSeconds(1000)
            val deadline = Instant.fromEpochSeconds(1010)
            val mailbox = PendingAwait("await", arguments = AwaitEventArguments("Wait for work", 10), timeoutAt = deadline)
            val terminal = PendingSpawnTerminalAwait(
                "spawn", arguments = args, terminalId = id, startedAt = startedAt, timeoutAt = deadline,
            )
            storage.commit(UnstableSnapshot(listOf(mailbox, terminal)), startedAt)
            val model = createAgentHistoryViewModel(
                AgentHistorySource(storage, storage.latestIndexFlow, head = storage.head),
                supervisorChildScope(), MutableStateFlow(false),
            )
            try {
                val pending = withTimeout(5_000) { model.pendingTools.first { it.size == 2 } }
                assertEquals(listOf(mailbox, terminal), pending)
                val command = StableSpawnTerminal(
                    terminal.callId,
                    arguments = args,
                    result = StableSpawnTerminalResult.Output(
                        SpawnTerminalOutput("chunk", 0.1, exitCode = 0, originalTokenCount = 1, output = "ok", terminalId = id),
                    ),
                )
                storage.commit(listOf(command, UnstableSnapshot(emptyList())), deadline)
                val window = withTimeout(5_000) { model.historyItems.first { it.size == 2 } }
                withTimeout(5_000) { model.pendingTools.first { it.isEmpty() } }
                val tool = assertIs<ToolHistoryItemViewModel>(window.peek(0))
                tool.expand()
                assertEquals(command, assertIs<ToolHistoryItemState.Expanded>(tool.state.value).event)
            } finally {
                model.close()
            }
        }
    }

    test("pending-tool read failures preserve the cause and recover independently of committed History") {
        withContext(Dispatchers.Default) {
            val storage = HistoryTestStorage()
            storage.commit(user("readable message"))
            val failure = IllegalStateException("pending snapshot unavailable", IllegalArgumentException("read timed out"))
            val pendingFailure = MutableStateFlow<Throwable?>(failure)
            val proxy = object : KodexAgentStorage by storage {
                override suspend fun getLastCommitsIn(
                    range: IntRange, types: Set<AgentCommitType>, limit: Int, expectedRevertClock: RevertClock?,
                ): List<IndexedAgentCommit> {
                    if (types == AgentCommitType.UnstableTypes) pendingFailure.value?.let { throw it }
                    return storage.getLastCommitsIn(range, types, limit, expectedRevertClock)
                }
            }
            val epoch = MutableStateFlow<Any?>(Any())
            val model = createAgentHistoryViewModel(
                AgentHistorySource(proxy, storage.latestIndexFlow, head = storage.head, readEpoch = epoch),
                supervisorChildScope(), MutableStateFlow(false),
            )
            try {
                val diagnostic = checkNotNull(model.pendingToolsFailure)
                val failed = withTimeout(5_000) { checkNotNull(diagnostic.first { it != null }) }
                assertEquals(failure.message, failed.cause.message)
                assertTrue("read timed out" in failed.message)
                assertEquals(1, withTimeout(5_000) { model.historyItems.first { it.size == 1 } }.size)
                pendingFailure.value = null
                epoch.value = Any()
                withTimeout(5_000) { diagnostic.first { it == null } }
                assertTrue(model.pendingTools.value.isEmpty())
            } finally {
                model.close()
            }
        }
    }

    test("both page directions keep all ordinals of a boundary group") {
        val storage = HistoryTestStorage()
        storage.commit(user("older"))
        val records = List(HistoryPaging.PageSize + 2) { user("row $it") }
        storage.commit(records)
        storage.commit(user("newer"))
        val newest = storage.readHistoryPage(2, 2, size = 1)
        assertEquals(1, newest.nextOlderIndex)
        val group = storage.readHistoryPage(1, 2, size = 1)
        assertEquals(records.size, group.items.size)
        assertEquals(records.indices.reversed().map { HistoryRowKey(1, it) }, group.items.map { it.rowKey })
        assertEquals(0, group.nextOlderIndex)
        assertEquals(group.items, storage.readNewerHistoryChunk(0, 2)?.items)
    }

    test("same-index RevertClock change replaces cached children and preserves exact ordinal seeking") {
        withContext(Dispatchers.Default) {
            val storage = HistoryTestStorage()
            storage.commit(listOf(user("older ordinal"), user("newer ordinal")))
            val model = createAgentHistoryViewModel(
                AgentHistorySource(storage, storage.latestIndexFlow, head = storage.head),
                supervisorChildScope(), MutableStateFlow(false),
            )
            try {
                val original = withTimeout(5_000) { model.historyItems.first { it.size == 2 } }
                assertEquals(HistoryRowKey(0, 1), original.keyAt(0))
                assertEquals(HistoryRowKey(0, 0), original.keyAt(1))
                model.requestScrollToRow(HistoryRowKey(0, 0))
                val effect = withTimeout(5_000) { model.pendingScrollEffect.first { it != null } }!!
                assertSame(original.peek(1), assertIs<HistoryScrollTarget.Item>(effect.target).item)
                storage.revert(1)
                val replacement = withTimeout(5_000) { model.historyItems.first { it.generation == 1L && it.size == 2 } }
                assertNotSame(original.peek(0), replacement.peek(0))
                assertEquals(original.keyAt(0), replacement.keyAt(0))
                assertNull(model.pendingScrollEffect.value)
            } finally {
                model.close()
            }
        }
    }

    test("sealed work counts records and expands same-index children by ordinal") {
        withContext(Dispatchers.Default) {
            val storage = HistoryTestStorage()
            storage.commit(user("prompt"))
            val tools = List(3) { ordinal ->
                StableFallbackJsonTool(callId = "call-$ordinal", name = "tool", arguments = JsonObject(emptyMap()),
                    result = JsonPrimitive("ok"), success = true)
            }
            val index = storage.commit(tools + StableAssistantMessage(listOf(ContentItem.OutputText("answer"))))
            val model = createAgentHistoryViewModel(
                AgentHistorySource(storage, storage.latestIndexFlow, head = storage.head),
                supervisorChildScope(), MutableStateFlow(false),
            )
            try {
                val window = withTimeout(5_000) { model.historyItems.first { it.size == 3 } }
                assertEquals(HistoryRowKey(index, -1), window.keyAt(1))
                val group = assertIs<WorkGroupHistoryItemViewModel>(window.peek(1))
                assertEquals(3, group.itemCount)
                group.expand()
                val expanded = assertIs<WorkGroupHistoryItemState.Expanded>(
                    withTimeout(5_000) { group.state.first { it is WorkGroupHistoryItemState.Expanded } },
                )
                assertEquals(listOf(2, 1, 0).map { HistoryRowKey(index, it) }, expanded.childKeys)
            } finally {
                model.close()
            }
        }
    }

    test("silent final anchors a collapsed tool and reasoning group without a message row") {
        val storage = HistoryTestStorage()
        val prompt = storage.commit(user("Work"))
        val tool = storage.commit(StableFallbackJsonTool(
            callId = "lookup", name = "fixture", arguments = JsonObject(emptyMap()),
            result = JsonPrimitive("ok"), success = true,
        ))
        val thought = storage.commit(StableReasoning(ResponseItem.Reasoning(
            summary = listOf(ReasoningItemReasoningSummary.SummaryText("Review the result")),
        )))
        val seal = storage.commit(StableAssistantMessage(emptyList(), phase = MessagePhase.FinalAnswer))

        val page = storage.readHistoryPage(seal, seal)
        assertEquals(listOf(HistoryRowKey(seal, -1), HistoryRowKey(prompt, 0)), page.items.map { it.rowKey })
        val group = assertIs<HistoryProjectionItem.WorkGroup>(page.items.first())
        assertEquals(seal, group.anchorIndex)
        assertEquals(tool..thought, group.indexRange)
        assertEquals(2, group.itemCount)
        assertEquals(page.items.take(1), storage.readNewerHistoryPage(prompt, seal)?.items)
    }

    test("replay resumes at a gap and A/O commits keep the typed stream until persisted replacement") {
        withContext(Dispatchers.Default) {
            val storage = HistoryTestStorage()
            storage.commit(user("prompt"))
            val stream = TurnStream(RevertClock(0), TurnClock(1), "flow-1", 0)
            val turn = MutableStateFlow<TurnState>(TurnState.Active(TurnLeaseId("lease"), TurnClock(1), TurnPhase.RequestLlm(stream)))
            val hold = CompletableDeferred<Unit>()
            val deltas = listOf(
                StreamingDelta.PartStarted(0u),
                StreamingDelta.ReasoningDelta(0u, "reason"),
                StreamingDelta.PartEnded(0u),
                StreamingDelta.PartStarted(1u),
                StreamingDelta.MessageDelta(1u, MessagePhase.Commentary, "commentary"),
                StreamingDelta.PartEnded(1u),
                StreamingDelta.PartStarted(2u),
                StreamingDelta.MessageDelta(2u, MessagePhase.FinalAnswer, "answer"),
                StreamingDelta.PartEnded(2u),
                StreamingDelta.PartStarted(3u),
                StreamingDelta.ToolCallDelta(3u, "id", "tool", "{"),
                StreamingDelta.ToolCallDelta(3u, "id", "tool", "}"),
                StreamingDelta.PartEnded(3u),
            )
            val requests = mutableListOf<ULong>()
            val model = createAgentHistoryViewModel(
                AgentHistorySource(
                    storage, storage.latestIndexFlow, head = storage.head,
                    streaming = HistoryStreamingSource(turn) { cursor ->
                        flow {
                            requests += cursor.offset
                            emit(StreamingContentFrame.Snapshot(cursor, deltas.size.toULong()))
                            if (cursor.offset == 0uL) {
                                emit(StreamingContentFrame.Delta(cursor, deltas[0]))
                                emit(StreamingContentFrame.Delta(cursor.copy(offset = 2uL), deltas[2]))
                            } else {
                                for (offset in cursor.offset.toInt() until deltas.size) {
                                    emit(StreamingContentFrame.Delta(cursor.copy(offset = offset.toULong()), deltas[offset]))
                                }
                                hold.await()
                            }
                        }
                    },
                ),
                supervisorChildScope(), MutableStateFlow(false),
            )
            try {
                val frames = checkNotNull(model.presentation)
                val ready = withTimeout(5_000) {
                    frames.first { frame ->
                        val last = (frame.streaming as? HistoryStreamingItem.Output)?.typed?.parts?.lastOrNull()
                        frame.window.size == 1 && last is HistoryStreamingPart.ToolCall && last.args == "{}"
                    }
                }
                val output = assertIs<HistoryStreamingItem.Output>(ready.streaming)
                assertEquals(listOf(0uL, 1uL), requests)
                assertEquals(
                    listOf(
                        HistoryStreamingPart.Reasoning(0u, "reason"),
                        HistoryStreamingPart.Message(1u, MessagePhase.Commentary, "commentary"),
                        HistoryStreamingPart.Message(2u, MessagePhase.FinalAnswer, "answer"),
                        HistoryStreamingPart.ToolCall(3u, "id", "tool", "{}"),
                    ),
                    output.typed?.parts,
                )
                storage.commit(AskUserSnapshot(emptyList()))
                val note = storage.appendMessageCommit("Progress without invalidating the stream")
                storage.commit(listOf(StableRetry(1, "retrying"), StableRetry(2, "still retrying")))
                val observed = withTimeout(5_000) { frames.first { it.window.size == 4 } }
                assertEquals(output, observed.streaming)
                assertEquals(0L, observed.window.generation)
                assertIs<ObservationHistoryItemViewModel>(observed.window.peek(0))
                assertEquals(note.index, assertIs<MessageCommitHistoryItemViewModel>(observed.window.peek(2)).commitIndex)
                assertSame(ready.window.peek(0), observed.window.peek(3))
                val index = storage.commit(StableAssistantMessage(listOf(ContentItem.OutputText("answer"))))
                val handedOff = withTimeout(5_000) {
                    frames.first { it.window.size > 0 && it.window.keyAt(0) == HistoryRowKey(index, 0) }
                }
                assertNull(handedOff.streaming)
                assertTrue(handedOff.window.size == 5)
            } finally {
                model.close()
            }
        }
    }

    test("work group failure preserves elapsed, allows collapse, and recovers on retry via expand") {
        withContext(Dispatchers.Default) {
            val storage = HistoryTestStorage()
            val start = Instant.fromEpochSeconds(100)
            storage.commit(user("prompt"), start)
            val tools = List(2) { ordinal ->
                StableFallbackJsonTool(
                    callId = "call-$ordinal", name = "tool", arguments = JsonObject(emptyMap()),
                    result = JsonPrimitive("ok"), success = true,
                )
            }
            storage.commit(tools + StableAssistantMessage(listOf(ContentItem.OutputText("answer"))), start + 3.seconds)
            val workFailure = MutableStateFlow<Throwable?>(IllegalStateException("work range unavailable"))
            val proxy = object : KodexAgentStorage by storage {
                override suspend fun getFirstCommitsIn(
                    range: IntRange, types: Set<AgentCommitType>, limit: Int, expectedRevertClock: RevertClock?,
                ): List<IndexedAgentCommit> {
                    if (types == AgentCommitType.WorkTypes) workFailure.value?.let { throw it }
                    return storage.getFirstCommitsIn(range, types, limit, expectedRevertClock)
                }
            }
            val model = createAgentHistoryViewModel(
                AgentHistorySource(proxy, storage.latestIndexFlow, head = storage.head),
                supervisorChildScope(), MutableStateFlow(false),
            )
            try {
                val window = withTimeout(5_000) { model.historyItems.first { it.size == 3 } }
                val group = assertIs<WorkGroupHistoryItemViewModel>(window.peek(1))
                val initial = assertIs<WorkGroupHistoryItemState.Collapsed>(group.state.value)
                assertEquals(3.seconds, initial.elapsed)

                group.expand()
                val failed = assertIs<WorkGroupHistoryItemState.Failed>(
                    withTimeout(5_000) { group.state.first { it is WorkGroupHistoryItemState.Failed } },
                )
                assertEquals(3.seconds, failed.elapsed)
                assertEquals("work range unavailable", failed.failure.message)

                group.collapse()
                val collapsed = assertIs<WorkGroupHistoryItemState.Collapsed>(group.state.value)
                assertEquals(3.seconds, collapsed.elapsed)

                group.expand()
                withTimeout(5_000) { group.state.first { it is WorkGroupHistoryItemState.Failed } }

                workFailure.value = null
                group.expand()
                val expanded = assertIs<WorkGroupHistoryItemState.Expanded>(
                    withTimeout(5_000) { group.state.first { it is WorkGroupHistoryItemState.Expanded } },
                )
                assertEquals(3.seconds, expanded.elapsed)
                assertEquals(2, expanded.children.size)
            } finally {
                model.close()
            }
        }
    }

    test("history load failure preserves raw exception and recovers via retry") {
        withContext(Dispatchers.Default) {
            val storage = HistoryTestStorage()
            storage.commit(user("prompt"))
            val rawFailure = RevertClockMismatchException(RevertClock(1), RevertClock(2))
            val readFailure = MutableStateFlow<Throwable?>(rawFailure)
            val proxy = object : KodexAgentStorage by storage {
                override suspend fun getLastCommitsIn(
                    range: IntRange, types: Set<AgentCommitType>, limit: Int, expectedRevertClock: RevertClock?,
                ): List<IndexedAgentCommit> {
                    if (types != AgentCommitType.UnstableTypes) readFailure.value?.let { throw it }
                    return storage.getLastCommitsIn(range, types, limit, expectedRevertClock)
                }
            }
            val model = createAgentHistoryViewModel(
                AgentHistorySource(proxy, storage.latestIndexFlow),
                supervisorChildScope(), MutableStateFlow(false),
            )
            try {
                val failed = assertIs<AgentHistoryLoadState.Failed>(
                    withTimeout(5_000) { model.loadState.first { it is AgentHistoryLoadState.Failed } },
                )
                assertSame(rawFailure, failed.cause)
                assertEquals(rawFailure.message, failed.message)

                readFailure.value = null
                model.retry()
                withTimeout(5_000) { model.loadState.first { it is AgentHistoryLoadState.Ready } }
                val window = withTimeout(5_000) { model.historyItems.first { it.size == 1 } }
                assertEquals(1, window.size)
            } finally {
                model.close()
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    test("typed history streaming deduplicates identical consecutive failures and backs off exponentially") {
        runTest {
            val stream = TurnStream(RevertClock(0), TurnClock(1), "flow-backoff", 0)
            val turn = MutableStateFlow<TurnState>(
                TurnState.Active(TurnLeaseId("lease"), TurnClock(1), TurnPhase.RequestLlm(stream)),
            )
            var attempts = 0
            val reported = mutableListOf<String>()
            val published = mutableListOf<HistoryStreamingOutput>()
            val source = HistoryStreamingSource(
                turnState = turn,
                reportFailure = { reported += it.message.orEmpty() },
                observe = { cursor ->
                    flow {
                        attempts++
                        when (attempts) {
                            1, 2, 3 -> throw IllegalStateException("stream broken")
                            4 -> {
                                emit(StreamingContentFrame.Snapshot(cursor, 2uL))
                                emit(StreamingContentFrame.Delta(cursor, StreamingDelta.PartStarted(0u)))
                                emit(
                                    StreamingContentFrame.Delta(
                                        cursor.copy(offset = 1uL),
                                        StreamingDelta.MessageDelta(0u, MessagePhase.FinalAnswer, "hi"),
                                    ),
                                )
                                throw IllegalStateException("stream broken")
                            }
                            else -> throw IllegalArgumentException("invalid stream")
                        }
                    }
                },
            )
            val job = backgroundScope.launch {
                source.collectOutput(isRetryableFailure = { it is IllegalStateException }) { published += it }
            }
            runCurrent()
            assertEquals(1, attempts)
            assertEquals(listOf("stream broken"), reported)

            // Backoff 250ms -> attempt 2 (duplicate failure not re-reported)
            advanceTimeBy(249); runCurrent()
            assertEquals(1, attempts)
            advanceTimeBy(1); runCurrent()
            assertEquals(2, attempts)
            assertEquals(listOf("stream broken"), reported)

            // Backoff 500ms -> attempt 3 (duplicate failure still not re-reported)
            advanceTimeBy(499); runCurrent()
            assertEquals(2, attempts)
            advanceTimeBy(1); runCurrent()
            assertEquals(3, attempts)
            assertEquals(listOf("stream broken"), reported)

            // Backoff 1000ms -> attempt 4 advances nextOffset (resets delay to 250ms & clears dedup signature)
            advanceTimeBy(999); runCurrent()
            assertEquals(3, attempts)
            advanceTimeBy(1); runCurrent()
            assertEquals(4, attempts)
            assertEquals(1, published.size)
            assertEquals(listOf("stream broken", "stream broken"), reported)

            // Delay reset to 250ms -> permanent rejection stops this stream.
            advanceTimeBy(249); runCurrent()
            assertEquals(4, attempts)
            advanceTimeBy(1); runCurrent()
            assertEquals(5, attempts)
            assertEquals(listOf("stream broken", "stream broken", "invalid stream"), reported)
            advanceTimeBy(60_000); runCurrent()
            assertEquals(5, attempts)

            job.cancel()
        }
    }
}

private fun user(text: String) = StableUserMessage(listOf(ContentItem.InputText(text)))
