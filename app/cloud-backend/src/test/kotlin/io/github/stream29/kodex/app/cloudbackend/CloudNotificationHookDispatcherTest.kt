@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentruntime.contract.TurnStreamPublishResult
import io.github.stream29.kodex.agentsession.contract.AgentReadService
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnStream
import io.github.stream29.kodex.agentturn.redis.RedisTurnStreamAppendResult
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.rpc.models.Notification
import io.github.stream29.kodex.rpc.models.NotificationHook
import io.github.stream29.kodex.rpc.models.NotificationHookType
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

val cloudNotificationHookDispatcherTest by testSuite(testConfig = TestConfig.testScope(isEnabled = false)) {
    test("turn completion reads the named ordinal in the exact commit group") {
        runTest {
            withDispatcher { fixture ->
                val commentary = StableAssistantMessage(listOf(ContentItem.OutputText("working")), phase = MessagePhase.Commentary)
                val final = StableAssistantMessage(listOf(ContentItem.OutputText("done")))
                val index = fixture.commit(commentary, final)
                fixture.commit(StableAssistantMessage(listOf(ContentItem.OutputText("unrelated later turn"))))
                val epoch = fixture.storage.currentHead().revertClock
                fixture.events.emit(CloudNotificationHookEvent.TurnCompleted(fixture.agentId, epoch, index, 99))
                fixture.events.emit(CloudNotificationHookEvent.TurnCompleted(fixture.agentId, epoch, index, 1))
                runCurrent()
                fixture.assertDelivered(
                    NotificationHookType.StopAssistantMessage,
                    Notification.Stop.AssistantMessage(fixture.rootId, final, fixture.agentId),
                )
            }
        }
    }

    test("only a still-unanswered AskUser creation dispatches from the latest A-track snapshot") {
        runTest {
            withDispatcher { fixture ->
                val questions = RequestUserInputArgs(listOf(RequestUserInputQuestion("scope", "Scope", "Which scope?")))
                val answered = fixture.storage.createAskUser(questions)
                val unanswered = fixture.storage.createAskUser(questions)
                fixture.storage.answerAskUser(
                    answered.askId,
                    RequestUserInputResponse(mapOf("scope" to RequestUserInputAnswer(listOf("local")))),
                )
                val epoch = fixture.storage.currentHead().revertClock
                fixture.events.emit(CloudNotificationHookEvent.AskUserCreated(fixture.agentId, epoch, answered.askId))
                fixture.events.emit(CloudNotificationHookEvent.AskUserCreated(fixture.agentId, epoch, unanswered.askId))
                runCurrent()
                fixture.assertDelivered(
                    NotificationHookType.AskUserCreated,
                    Notification.AskUserCreated(fixture.rootId, unanswered, fixture.agentId),
                )
            }
        }
    }

    test("a live TurnError reaches the error hook without an assistant commit") {
        runTest {
            withDispatcher { fixture ->
                val epoch = fixture.storage.currentHead().revertClock
                val error = TurnError("command-7", "resume", "FAILED", "Unable to resume")
                fixture.events.emit(CloudNotificationHookEvent.TurnFailed(fixture.agentId, epoch, error))
                runCurrent()
                fixture.assertDelivered(
                    NotificationHookType.StopUnhandledError,
                    Notification.Stop.UnhandledError(fixture.rootId, error.message, fixture.agentId),
                )
            }
        }
    }

    test("events from a discarded generation are dropped even when their commit index is reused") {
        runTest {
            withDispatcher { fixture ->
                val old = StableAssistantMessage(listOf(ContentItem.OutputText("discarded")))
                val fresh = StableAssistantMessage(listOf(ContentItem.OutputText("replacement")))
                val original = fixture.storage.currentHead()
                val index = fixture.commit(old)
                assertTrue(fixture.events.tryEmit(CloudNotificationHookEvent.TurnCompleted(fixture.agentId, original.revertClock, index, 0)))
                val frontier = fixture.storage.currentMainTrackFrontier()
                val reverted = fixture.storage.revertTo(frontier.revertClock, frontier.turnClock, original.headIndex)
                assertEquals(index, fixture.commit(fresh))
                assertTrue(fixture.events.tryEmit(CloudNotificationHookEvent.TurnCompleted(fixture.agentId, reverted.revertClock, index, 0)))
                runCurrent()
                fixture.assertDelivered(
                    NotificationHookType.StopAssistantMessage,
                    Notification.Stop.AssistantMessage(fixture.rootId, fresh, fixture.agentId),
                )
            }
        }
    }

    test("a deleted Agent cannot dispatch hooks") {
        runTest {
            withDispatcher { fixture ->
                val epoch = fixture.storage.currentHead().revertClock
                fixture.deleted = true
                fixture.events.emit(CloudNotificationHookEvent.TurnFailed(fixture.agentId, epoch, TurnError("command-8", "resume", "FAILED", "Gone")))
                runCurrent()
                assertTrue(fixture.delivered.isEmpty())
            }
        }
    }

    test("zero configured hooks short-circuit with zero storage or record queries") {
        runTest {
            val fixture = DispatcherFixture(this, configuredHooks = emptyList())
            val notifications = MutableSharedFlow<Notification>(extraBufferCapacity = 4)
            val dispatcher = CloudNotificationHookDispatcher(
                parentScope = this,
                hooksProvider = { emptyList() },
                agents = fixture.agents,
                notifications = notifications,
            ) { _, _ -> error("No hook should run when none are configured") }
            dispatcher.start()
            try {
                val epoch = fixture.storage.currentHead().revertClock
                val msg = StableAssistantMessage(listOf(ContentItem.OutputText("ignored")))
                val index = fixture.commit(msg)
                val questions = RequestUserInputArgs(listOf(RequestUserInputQuestion("q", "Q", "Continue?")))
                val ask = fixture.storage.createAskUser(questions)

                assertFalse(dispatcher.submit(CloudNotificationHookEvent.TurnCompleted(fixture.agentId, epoch, index, 0, msg)))
                assertFalse(dispatcher.submit(CloudNotificationHookEvent.AskUserCreated(fixture.agentId, epoch, ask.askId, ask)))
                assertFalse(dispatcher.submit(CloudNotificationHookEvent.TurnFailed(fixture.agentId, epoch, TurnError("c", "turn", "ERR", "fail"))))
                notifications.emit(Notification.AskUserCreated(fixture.rootId, ask, fixture.agentId))
                runCurrent()

                assertEquals(0, fixture.recordQueries.get(), "No configured hooks must perform 0 getAgentRecord queries")
                assertEquals(0, fixture.storageQueries.get(), "No configured hooks must perform 0 getAgentStorage queries")
                assertEquals(0L, dispatcher.droppedCount)
            } finally {
                dispatcher.closeAndJoin()
            }
        }
    }

    test("single bounded queue overflow tracks droppedCount and prioritizes preserving terminal events") {
        runTest {
            val fixture = DispatcherFixture(this)
            val gate = CompletableDeferred<Unit>()
            val firstStarted = CompletableDeferred<Unit>()
            val delivered = mutableListOf<Notification>()
            val dispatcher = CloudNotificationHookDispatcher(
                parentScope = this,
                hooksProvider = { fixture.hooks },
                agents = fixture.agents,
                queueCapacity = 4,
            ) { _, payload ->
                if (!firstStarted.isCompleted) {
                    firstStarted.complete(Unit)
                    gate.await()
                }
                delivered += Json.decodeFromString<Notification>(payload)
            }
            dispatcher.start()
            try {
                val questions = RequestUserInputArgs(listOf(RequestUserInputQuestion("q", "Q", "Ask?")))
                val asks = List(6) { fixture.storage.createAskUser(questions) }
                val m1 = StableAssistantMessage(listOf(ContentItem.OutputText("final-1")))
                val m2 = StableAssistantMessage(listOf(ContentItem.OutputText("final-2")))
                val m3 = StableAssistantMessage(listOf(ContentItem.OutputText("final-3")))
                val idx1 = fixture.commit(m1)
                val idx2 = fixture.commit(m2)
                val idx3 = fixture.commit(m3)
                val epoch = fixture.storage.currentHead().revertClock

                // Occupy the worker with ask-0 so the bounded queue (capacity 4) backs up.
                assertTrue(dispatcher.submit(CloudNotificationHookEvent.AskUserCreated(fixture.agentId, epoch, asks[0].askId, asks[0])))
                runCurrent()
                assertTrue(firstStarted.isCompleted)

                // Fill queue with 3 non-terminal AskUserCreated + 1 terminal TurnCompleted.
                assertTrue(dispatcher.submit(CloudNotificationHookEvent.AskUserCreated(fixture.agentId, epoch, asks[1].askId, asks[1])))
                assertTrue(dispatcher.submit(CloudNotificationHookEvent.AskUserCreated(fixture.agentId, epoch, asks[2].askId, asks[2])))
                assertTrue(dispatcher.submit(CloudNotificationHookEvent.AskUserCreated(fixture.agentId, epoch, asks[3].askId, asks[3])))
                assertTrue(dispatcher.submit(CloudNotificationHookEvent.TurnCompleted(fixture.agentId, epoch, idx1, 0, m1)))
                assertEquals(0L, dispatcher.droppedCount)

                // 3 more terminal events evict the 3 non-terminal AskUserCreated events while preserving all 4 terminal events.
                assertTrue(dispatcher.submit(CloudNotificationHookEvent.TurnCompleted(fixture.agentId, epoch, idx2, 0, m2)))
                assertTrue(dispatcher.submit(CloudNotificationHookEvent.TurnCompleted(fixture.agentId, epoch, idx3, 0, m3)))
                assertTrue(dispatcher.submit(CloudNotificationHookEvent.TurnFailed(fixture.agentId, epoch, TurnError("c-fail", "turn", "ERR", "fatal"))))
                assertEquals(3L, dispatcher.droppedCount)

                // Incoming non-terminal events when queue is full of terminal events are dropped instead of evicting terminal events.
                assertFalse(dispatcher.submit(CloudNotificationHookEvent.AskUserCreated(fixture.agentId, epoch, asks[4].askId, asks[4])))
                assertFalse(dispatcher.submit(CloudNotificationHookEvent.AskUserCreated(fixture.agentId, epoch, asks[5].askId, asks[5])))
                assertEquals(5L, dispatcher.droppedCount)

                gate.complete(Unit)
                runCurrent()

                assertEquals(5, delivered.size)
                assertIs<Notification.AskUserCreated>(delivered[0])
                assertEquals(Notification.Stop.AssistantMessage(fixture.rootId, m1, fixture.agentId), delivered[1])
                assertEquals(Notification.Stop.AssistantMessage(fixture.rootId, m2, fixture.agentId), delivered[2])
                assertEquals(Notification.Stop.AssistantMessage(fixture.rootId, m3, fixture.agentId), delivered[3])
                assertEquals(Notification.Stop.UnhandledError(fixture.rootId, "fatal", fixture.agentId), delivered[4])
            } finally {
                dispatcher.closeAndJoin()
            }
        }
    }

    test("CloudTurnStreaming deduplicates onTurnCompleted, cleans up on termination/error/close, and freezes batch retries on transport failure") {
        runTest {
            val capturedHooks = mutableListOf<CloudNotificationHookEvent>()
            val appendCalls = mutableListOf<Pair<ULong, List<String>>>()
            var nextAppendResult: RedisTurnStreamAppendResult = RedisTurnStreamAppendResult.Appended(0uL)
            var closeCalls = 0
            val fakeLog = object : StreamingLogBackend {
                override suspend fun initialize(agentId: AgentId, stream: TurnStream): Boolean = true
                override suspend fun appendBatch(
                    agentId: AgentId,
                    leaseId: TurnLeaseId,
                    stream: TurnStream,
                    startOffset: ULong,
                    payloads: List<String>,
                ): RedisTurnStreamAppendResult {
                    appendCalls += startOffset to payloads
                    return nextAppendResult
                }

                override suspend fun renew(agentId: AgentId, leaseId: TurnLeaseId, stream: TurnStream): Boolean = true
                override suspend fun closeStream(agentId: AgentId, leaseId: TurnLeaseId, stream: TurnStream): Boolean {
                    closeCalls++
                    return true
                }
            }

            CloudTurnStreaming(fakeLog, capturedHooks::add).use { streaming ->
                val agent = AgentId(42)
                val lease1 = TurnLeaseId("lease-1")
                val epoch = RevertClock(9_007_199_254_740_993L)
                val stream = TurnStream(epoch, TurnClock(9_007_199_254_740_994L), "flow-a", 1)

                // Open stream and verify ToolStatusChanged / UnknownItem short-circuit with 0 backend calls.
                streaming.openStream(agent, lease1, stream)
                assertEquals(1, streaming.activeStreamCount())
                assertEquals(TurnStreamPublishResult.NoDelta, streaming.publish(agent, lease1, stream, AgentStreamEvent.ToolStatusChanged("running")))
                assertEquals(TurnStreamPublishResult.NoDelta, streaming.publish(agent, lease1, stream, AgentStreamEvent.UnknownItem("ignored")))
                assertTrue(appendCalls.isEmpty())

                // Simulate UnknownTransportFailure on a multi-delta event (ToolCallStarted -> [PartStarted, ToolCallDelta]).
                val transportError = RuntimeException("redis timeout")
                nextAppendResult = RedisTurnStreamAppendResult.UnknownTransportFailure(transportError)
                val failed = streaming.publish(
                    agent, lease1, stream,
                    AgentStreamEvent.ToolCallStarted(callId = "call-1", name = "search", initialInput = "{}"),
                )
                assertIs<TurnStreamPublishResult.UnknownTransportFailure>(failed)
                assertEquals(1, appendCalls.size)
                assertEquals(0uL, appendCalls[0].first)
                assertEquals(2, appendCalls[0].second.size)

                // Retry flushes the exact frozen batch (same startOffset=0 and identical encoded payloads, never re-projected).
                nextAppendResult = RedisTurnStreamAppendResult.DuplicateIdempotent(2uL)
                assertEquals(TurnStreamPublishResult.DuplicateIdempotent(2uL), streaming.retryPending(agent, lease1, stream))
                assertEquals(2, appendCalls.size)
                assertEquals(appendCalls[0], appendCalls[1])

                // Subsequent event advances from confirmed offset 2.
                nextAppendResult = RedisTurnStreamAppendResult.Appended(3uL)
                assertEquals(
                    TurnStreamPublishResult.Appended(3uL),
                    streaming.publish(agent, lease1, stream, AgentStreamEvent.PartEnded),
                )
                assertEquals(2uL, appendCalls[2].first)
                assertEquals(1, appendCalls[2].second.size)

                // FencedRejected evicts active entry immediately.
                nextAppendResult = RedisTurnStreamAppendResult.FencedRejected
                assertEquals(
                    TurnStreamPublishResult.FencedRejected,
                    streaming.publish(agent, lease1, stream, AgentStreamEvent.MessageStarted()),
                )
                assertEquals(0, streaming.activeStreamCount())

                // Completion dedup by (agentId, leaseId, revertClock, headIndex) and cleanup on UserMessage / failure / termination.
                val finalMsg = StableAssistantMessage(listOf(ContentItem.OutputText("final")))
                streaming.onCommitsCommitted(agent, lease1, epoch, 5, listOf(finalMsg))
                assertEquals(1, streaming.pendingCompletionCount())
                // UserMessage clears pending completion.
                streaming.onCommitsCommitted(agent, lease1, epoch, 6, listOf(StableUserMessage(listOf(ContentItem.InputText("next")))))
                assertEquals(0, streaming.pendingCompletionCount())

                // Record completion at headIndex 7 and emit once; duplicate (agentId, leaseId, epoch, 7) is deduplicated.
                streaming.onCommitsCommitted(agent, lease1, epoch, 7, listOf(finalMsg))
                streaming.onTurnCompleted(agent, lease1)
                assertEquals(0, streaming.pendingCompletionCount())
                assertEquals(1, capturedHooks.size)
                streaming.onCommitsCommitted(agent, lease1, epoch, 7, listOf(finalMsg))
                streaming.onTurnCompleted(agent, lease1)
                assertEquals(1, capturedHooks.size, "Duplicate (agentId, leaseId, revertClock, headIndex) must not emit twice")

                // Turn failure clears pending completion and emits TurnFailed only.
                val lease2 = TurnLeaseId("lease-2")
                streaming.onCommitsCommitted(agent, lease2, epoch, 8, listOf(finalMsg))
                streaming.onTurnFailed(agent, lease2, epoch, TurnError("cmd", "turn", "FAILED", "err"))
                assertEquals(0, streaming.pendingCompletionCount())
                streaming.onTurnCompleted(agent, lease2)
                assertEquals(2, capturedHooks.size)
                assertIs<CloudNotificationHookEvent.TurnFailed>(capturedHooks.last())

                // Cancelling / TurnInvalidException termination clears pending completion and active stream with no fake success.
                val lease3 = TurnLeaseId("lease-3")
                streaming.openStream(agent, lease3, stream.copy(flowId = "flow-b"))
                streaming.onCommitsCommitted(agent, lease3, epoch, 9, listOf(finalMsg))
                streaming.closeStream(agent, lease3)
                streaming.onTurnTerminated(agent, lease3)
                assertEquals(0, streaming.activeStreamCount())
                assertEquals(0, streaming.pendingCompletionCount())
                assertEquals(1, closeCalls)
                assertEquals(2, capturedHooks.size)
            }
        }
    }
}

private suspend fun CoroutineScope.withDispatcher(block: suspend (DispatcherFixture) -> Unit) {
    val fixture = DispatcherFixture(this)
    fixture.dispatcher.start()
    try {
        assertEquals(1, fixture.events.subscriptionCount.value)
        block(fixture)
    } finally {
        fixture.dispatcher.closeAndJoin()
    }
}

private class DispatcherFixture(
    scope: CoroutineScope,
    configuredHooks: List<NotificationHook> = NotificationHookType.entries.map {
        NotificationHook(it.name, setOf(it), "capture", "test-env")
    },
) {
    val agentId = AgentId(17)
    val rootId = AgentId(2)
    private val settings = KodexAgentSettings(
        AgentCwd("test-env", "/work"),
        runner = AgentRunnerSettings.fresh(AgentProviderConfig.Responses("test-provider", OpenAiModelId("test-model"))),
    )
    val storage = InMemoryKodexAgentStorage(settings, agentId)
    var deleted = false
    val recordQueries = AtomicInteger(0)
    val storageQueries = AtomicInteger(0)
    val agents = object : AgentReadService {
        override suspend fun getAgentRecord(agentId: AgentId): StoredAgent? {
            recordQueries.incrementAndGet()
            return if (agentId == this@DispatcherFixture.agentId && !deleted) StoredAgent(agentId, rootId, rootId, completed = false) else null
        }

        override suspend fun getAgentCwd(agentId: AgentId): AgentCwd? =
            getAgentRecord(agentId)?.let { settings.cwd }

        override suspend fun getAgentStorage(agentId: AgentId): KodexAgentStorage? {
            storageQueries.incrementAndGet()
            return getAgentRecord(agentId)?.let { storage }
        }
    }
    val events = MutableSharedFlow<CloudNotificationHookEvent>(extraBufferCapacity = 4)
    val delivered = mutableListOf<Pair<NotificationHookType, Notification>>()
    val hooks = configuredHooks
    val dispatcher by lazy {
        CloudNotificationHookDispatcher(scope, events, { hooks }, agents) { hook, payload ->
            delivered += hook.types.single() to Json.decodeFromString<Notification>(payload)
        }
    }

    fun assertDelivered(type: NotificationHookType, notification: Notification) {
        assertEquals(type to notification, delivered.single())
    }

    suspend fun commit(vararg commits: AgentCommit): Int {
        val (_, frontier) = storage.beginTurn()
        return storage.commitIfAt(frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex, commits.toList())
    }
}
