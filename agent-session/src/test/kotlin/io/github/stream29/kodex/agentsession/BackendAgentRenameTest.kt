package io.github.stream29.kodex.agentsession

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentsession.contract.AgentSnapshotReadScope
import io.github.stream29.kodex.agentsession.contract.SessionApplicationService
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserAnswer
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.eventbus.contract.TimelineHeadBus
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import io.github.stream29.kodex.utils.rpcexception.SessionNotFound
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withTimeout
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private inline fun <reified T> unusedPort(): T = Proxy.newProxyInstance(
    T::class.java.classLoader, arrayOf(T::class.java),
) { _, method, _ -> error("Unexpected backend call: ${method.name}") } as T

val backendAskCreationTest by testSuite {
    test("local Ask creation wakes head readers once even if external notification fails") {
        val root = AgentId(1)
        val args = RequestUserInputArgs(listOf(RequestUserInputQuestion("q", "Name", "Project name?")))
        val published = mutableListOf<Pair<AgentId, TimelineHead>>()
        val local = object : MutableKodexAgentStorage by unusedPort<MutableKodexAgentStorage>() {
            var head = TimelineHead(RevertClock(3), 12)
            override suspend fun currentHead(): TimelineHead = head
            override suspend fun createAskUser(
                questions: RequestUserInputArgs,
                timestamp: Instant,
                deliveryMode: AskUserDeliveryMode,
                expectedRevertClock: RevertClock?,
            ): AskUserEntry {
                assertEquals(head.revertClock, expectedRevertClock)
                head = head.copy(headIndex = head.headIndex + 1)
                return AskUserEntry(AskId(1), questions, createdAt = timestamp, deliveryMode = deliveryMode)
            }
        }
        val sessions = object : SessionApplicationService by unusedPort<SessionApplicationService>() {
            override suspend fun getAgentRecord(agentId: AgentId) = StoredAgent(root, root, null)
            override suspend fun getAgentStorage(agentId: AgentId) = local
        }
        val bus = object : TimelineHeadBus by unusedPort<TimelineHeadBus>() {
            override suspend fun publishHead(agentId: AgentId, head: TimelineHead) {
                published += agentId to head
            }
        }
        var notified = false
        val asks = AskOperations(sessions, bus, InvocationVerifierPort { _, _ -> false }) {
            notified = true
            error("offline")
        }
        val (entry, epoch) = asks.createAskUserWithRevertClock(root, args)
        assertEquals(true, notified)
        assertEquals(local.head.revertClock, epoch)
        assertEquals(args, entry.questions)
        asks.createAskUserAndNotify(root) { _, _ -> entry to Unit }
        assertEquals(listOf(root to TimelineHead(epoch, 13)), published)
    }

    test("awaitAskUserAnswer subscribes before reading, re-reads on reconnect, and recovers via periodic reconcile") {
        val root = AgentId(1)
        val epoch = RevertClock(2)
        val askId = AskId(7)
        val args = RequestUserInputArgs(listOf(RequestUserInputQuestion("q", "Next", "Proceed?")))
        val createdAt = Instant.fromEpochMilliseconds(1_000)
        val answeredAt = Instant.fromEpochMilliseconds(2_000)
        val response = RequestUserInputResponse(mapOf("q" to RequestUserInputAnswer(listOf("yes"))))
        var entry = AskUserEntry(askId, args, createdAt = createdAt)
        val events = mutableListOf<String>()
        val subscribed = CompletableDeferred<Unit>()
        val readAfterSubscribe = CompletableDeferred<Unit>()
        val storage = object : KodexAgentStorage by unusedPort<KodexAgentStorage>() {
            override suspend fun currentHead(): TimelineHead = TimelineHead(epoch, 10)
            override suspend fun getLastCommitsIn(
                range: LongRange,
                types: Set<CommitType>,
                limit: Int,
                expectedRevertClock: RevertClock?,
            ): List<IndexedAgentCommit> {
                events += "read"
                if (subscribed.isCompleted) readAfterSubscribe.complete(Unit)
                return listOf(IndexedAgentCommit(10L, AskUserSnapshot(listOf(entry)), createdAt, 0))
            }
        }
        val sessions = object : SessionApplicationService by unusedPort<SessionApplicationService>() {
            override suspend fun getAgentRecord(agentId: AgentId) = StoredAgent(root, root, null)
            override suspend fun <T> withAgentReadSnapshot(
                agentId: AgentId,
                block: suspend AgentSnapshotReadScope.() -> T,
            ): T = object : AgentSnapshotReadScope by unusedPort<AgentSnapshotReadScope>() {
                override val storage: KodexAgentStorage = storage
            }.block()
        }
        val invalidations = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
        val bus = object : TimelineHeadBus by unusedPort<TimelineHeadBus>() {
            override fun headInvalidations(agentId: AgentId): Flow<Unit> = flow {
                events += "subscribe"
                subscribed.complete(Unit)
                emit(Unit)
                invalidations.collect { emit(Unit) }
            }
        }
        val asks = AskOperations(sessions, bus, InvocationVerifierPort { _, _ -> false })

        // 1) Subscribe before reading + reconnect invalidation (same TimelineHead, no Redis head change).
        coroutineScope {
            val waiting = async { asks.awaitAskUserAnswer(root, askId, epoch, reconcileInterval = Duration.INFINITE) }
            withTimeout(5.seconds) { readAfterSubscribe.await() }
            val subIdx = events.indexOf("subscribe")
            assertTrue(subIdx >= 0 && events.drop(subIdx + 1).contains("read"), "Expected read after subscribe: $events")
            entry = entry.copy(answer = AskUserAnswer(response, answeredAt, epoch))
            invalidations.tryEmit(Unit)
            assertEquals(response, withTimeout(5.seconds) { waiting.await() }.answer?.response)
        }

        // 2) Missed invalidation recovers via bounded periodic reconcile against durable storage.
        entry = AskUserEntry(askId, args, createdAt = createdAt)
        val silentBus = object : TimelineHeadBus by unusedPort<TimelineHeadBus>() {
            override fun headInvalidations(agentId: AgentId): Flow<Unit> = flow {
                emit(Unit)
                CompletableDeferred<Unit>().await()
            }
        }
        val silentAsks = AskOperations(sessions, silentBus, InvocationVerifierPort { _, _ -> false })
        coroutineScope {
            val waiting = async { silentAsks.awaitAskUserAnswer(root, askId, epoch, reconcileInterval = 25.milliseconds) }
            entry = entry.copy(answer = AskUserAnswer(response, answeredAt, epoch))
            assertEquals(response, withTimeout(5.seconds) { waiting.await() }.answer?.response)
        }
    }
}

val backendAgentRenameTest by testSuite {
    test("A43 renames roots and subagents without changing the session-only command") {
        val root = AgentId(1)
        val child = AgentId(2)
        val names = mutableMapOf<AgentId, String>()
        val sessions = object : SessionApplicationService by unusedPort<SessionApplicationService>() {
            override suspend fun getAgentRecord(agentId: AgentId): StoredAgent? = when (agentId) {
                root -> StoredAgent(root, root, null)
                child -> StoredAgent(child, root, root)
                else -> null
            }

            override suspend fun renameAgent(agentId: AgentId, name: String) {
                names[agentId] = name
            }
        }
        val invocations = InvocationVerifierPort { _, _ -> error("Rename does not require a live invocation") }
        val service = SessionOperations(
            repository = sessions,
            invocations = invocations,
        )
        assertEquals("renameAgent", service::renameAgent.name)
        service.renameAgent(root, "  project  ")
        service.renameAgent(child, "  worker  ")
        assertFailsWith<SessionNotFound> { service.renameSession(child, "session") }
        assertFailsWith<AgentNotFound> { service.renameAgent(AgentId(3), "missing") }
        for (name in listOf(" ", "bad\nname")) {
            val rejection = assertFailsWith<AgentOperationRejected> { service.renameAgent(child, name) }
            assertEquals(BusinessErrorCode.INVALID_REQUEST, rejection.code)
        }
        assertEquals(mapOf(root to "project", child to "worker"), names)
    }
}
