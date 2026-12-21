package io.github.stream29.kodex.agentsession

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentsession.contract.AgentSnapshotReadScope
import io.github.stream29.kodex.agentsession.contract.BackendAskReceipt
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
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.eventbus.contract.TimelineHeadBus
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.rpcexception.AgentNotActive
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Instant

private inline fun <reified T> unusedPort(): T = Proxy.newProxyInstance(
    T::class.java.classLoader, arrayOf(T::class.java),
) { _, method, _ -> error("Unexpected backend call: ${method.name}") } as T

private fun sampleQuestion(id: String): RequestUserInputArgs =
    RequestUserInputArgs(listOf(RequestUserInputQuestion(id, "Header $id", "Question $id?")))

private fun sampleAnswer(epoch: RevertClock, answeredAt: Instant): AskUserAnswer =
    AskUserAnswer(
        response = RequestUserInputResponse(mapOf("q" to RequestUserInputAnswer(listOf("ok")))),
        answeredAt = answeredAt,
        resolvedEpoch = epoch,
    )

val askListOperationsTest by testSuite {
    test("parent listAskUsers(null) verifies live caller and admission, calls readPendingChildAsks once, and never opens a snapshot") {
        val parent = AgentId(1)
        val childA = AgentId(2)
        val childB = AgentId(3)
        val expected = listOf(
            BackendAskReceipt(
                agentId = childB,
                entry = AskUserEntry(AskId(1), sampleQuestion("b1"), createdAt = Instant.fromEpochSeconds(20)),
                epoch = RevertClock(4),
            ),
            BackendAskReceipt(
                agentId = childA,
                entry = AskUserEntry(
                    AskId(2),
                    sampleQuestion("a2"),
                    createdAt = Instant.fromEpochSeconds(10),
                    deliveryMode = AskUserDeliveryMode.SynchronousCli,
                ),
                epoch = RevertClock(1),
            ),
        )
        val events = mutableListOf<String>()
        // Deliberately do not override withAgentReadSnapshot: unusedPort fails if a snapshot transaction is opened.
        val sessions = object : SessionApplicationService by unusedPort<SessionApplicationService>() {
            override suspend fun getAgentRecord(agentId: AgentId): StoredAgent? {
                events += "record:${agentId.value}"
                return if (agentId == parent) StoredAgent(parent, parent, null) else null
            }

            override suspend fun readPendingChildAsks(parentAgentId: AgentId): List<BackendAskReceipt> {
                events += "readPendingChildAsks:${parentAgentId.value}"
                return expected
            }
        }
        val asks = AskOperations(
            sessions = sessions,
            headBus = unusedPort<TimelineHeadBus>(),
            invocations = InvocationVerifierPort { id, invocationId ->
                events += "live:${id.value}:$invocationId"
                true
            },
            callerContext = CallerContextPort { AuthenticatedCaller(parent, "inv-1") },
            checkAdmission = { events += "admission" },
        )

        assertEquals(expected, asks.listAskUsers(null))
        assertEquals(
            listOf("live:1:inv-1", "admission", "record:1", "readPendingChildAsks:1"),
            events,
        )

        val inactive = AskOperations(
            sessions = unusedPort(),
            headBus = unusedPort(),
            invocations = InvocationVerifierPort { _, _ -> false },
            callerContext = CallerContextPort { AuthenticatedCaller(parent, "stale-inv") },
            checkAdmission = { error("Must reject dead invocation before admission") },
        )
        assertFailsWith<AgentNotActive> { inactive.listAskUsers(null) }

        val blocked = AskOperations(
            sessions = unusedPort(),
            headBus = unusedPort(),
            invocations = InvocationVerifierPort { _, _ -> true },
            callerContext = CallerContextPort { AuthenticatedCaller(parent, "inv-1") },
            checkAdmission = { throw IllegalStateException("admission rejected") },
        )
        val failure = assertFailsWith<IllegalStateException> { blocked.listAskUsers(null) }
        assertEquals("admission rejected", failure.message)
    }

    test("parent listAskUsers(null) throws AgentNotFound when readPendingChildAsks returns null") {
        val parent = AgentId(10)
        var readCalls = 0
        // Deliberately do not override withAgentReadSnapshot.
        val sessions = object : SessionApplicationService by unusedPort<SessionApplicationService>() {
            override suspend fun getAgentRecord(agentId: AgentId): StoredAgent? =
                if (agentId == parent) StoredAgent(parent, parent, null) else null

            override suspend fun readPendingChildAsks(parentAgentId: AgentId): List<BackendAskReceipt>? {
                readCalls++
                assertEquals(parent, parentAgentId)
                return null
            }
        }
        val asks = AskOperations(
            sessions = sessions,
            headBus = unusedPort(),
            invocations = InvocationVerifierPort { _, _ -> true },
            callerContext = CallerContextPort { AuthenticatedCaller(parent, "inv-10") },
        )

        assertFailsWith<AgentNotFound> { asks.listAskUsers(null) }
        assertEquals(1, readCalls)

        val missingCallerSessions = object : SessionApplicationService by unusedPort<SessionApplicationService>() {
            override suspend fun getAgentRecord(agentId: AgentId): StoredAgent? = null
        }
        val missingCallerAsks = AskOperations(
            sessions = missingCallerSessions,
            headBus = unusedPort(),
            invocations = InvocationVerifierPort { _, _ -> true },
            callerContext = CallerContextPort { AuthenticatedCaller(parent, "inv-10") },
        )
        assertFailsWith<AgentNotFound> { missingCallerAsks.listAskUsers(null) }
    }

    test("user caller omitting agentId is rejected with INVALID_REQUEST without querying storage") {
        val asks = AskOperations(
            sessions = unusedPort(),
            headBus = unusedPort(),
            invocations = InvocationVerifierPort { _, _ -> error("User caller has no invocation") },
            callerContext = CallerContextPort { null },
        )

        val rejection = assertFailsWith<AgentOperationRejected> { asks.listAskUsers(null) }
        assertEquals(BusinessErrorCode.INVALID_REQUEST, rejection.code)
    }

    test("explicit listAskUsers(agentId) preserves own-history, designated-answerer pending-only, and forbidden semantics") {
        val root = AgentId(1)
        val child = AgentId(2)
        val sibling = AgentId(3)
        val grandchild = AgentId(4)
        val records = mapOf(
            root to StoredAgent(root, root, null),
            child to StoredAgent(child, root, root),
            sibling to StoredAgent(sibling, root, root),
            grandchild to StoredAgent(grandchild, root, child),
        )
        val rootEpoch = RevertClock(2)
        val childEpoch = RevertClock(5)
        val rootPending = AskUserEntry(AskId(1), sampleQuestion("r1"), createdAt = Instant.fromEpochSeconds(10))
        val rootAnswered = AskUserEntry(
            AskId(2),
            sampleQuestion("r2"),
            answer = sampleAnswer(rootEpoch, Instant.fromEpochSeconds(15)),
            createdAt = Instant.fromEpochSeconds(12),
        )
        val childPending = AskUserEntry(AskId(1), sampleQuestion("c1"), createdAt = Instant.fromEpochSeconds(20))
        val childAnswered = AskUserEntry(
            AskId(2),
            sampleQuestion("c2"),
            answer = sampleAnswer(childEpoch, Instant.fromEpochSeconds(25)),
            createdAt = Instant.fromEpochSeconds(22),
        )
        val snapshots = mapOf(
            root to (rootEpoch to listOf(rootPending, rootAnswered)),
            child to (childEpoch to listOf(childPending, childAnswered)),
        )
        // Deliberately do not override readPendingChildAsks: explicit --agent must stay on the single-agent snapshot path.
        val sessions = object : SessionApplicationService by unusedPort<SessionApplicationService>() {
            override suspend fun getAgentRecord(agentId: AgentId): StoredAgent? = records[agentId]

            override suspend fun <T> withAgentReadSnapshot(
                agentId: AgentId,
                block: suspend AgentSnapshotReadScope.() -> T,
            ): T? {
                val (epoch, entries) = snapshots[agentId] ?: return null
                val storage = object : KodexAgentStorage by unusedPort<KodexAgentStorage>() {
                    override suspend fun currentHead(): TimelineHead = TimelineHead(epoch, 4L)
                    override suspend fun getLastCommitsIn(
                        range: LongRange,
                        types: Set<CommitType>,
                        limit: Int,
                        expectedRevertClock: RevertClock?,
                    ): List<IndexedAgentCommit> {
                        assertEquals(setOf(CommitType.SnapshotAskUser), types)
                        assertEquals(epoch, expectedRevertClock)
                        return listOf(
                            IndexedAgentCommit(4L, AskUserSnapshot(entries), Instant.fromEpochSeconds(30), 0),
                        )
                    }
                }
                return object : AgentSnapshotReadScope by unusedPort<AgentSnapshotReadScope>() {
                    override val storage: KodexAgentStorage = storage
                }.block()
            }
        }
        var currentCaller: AuthenticatedCaller? = null
        val asks = AskOperations(
            sessions = sessions,
            headBus = unusedPort(),
            invocations = InvocationVerifierPort { _, _ -> true },
            callerContext = CallerContextPort { currentCaller },
        )

        // Own history includes answered and pending entries.
        currentCaller = AuthenticatedCaller(child, "inv-child")
        assertEquals(
            listOf(
                BackendAskReceipt(child, childPending, childEpoch),
                BackendAskReceipt(child, childAnswered, childEpoch),
            ),
            asks.listAskUsers(child),
        )
        currentCaller = AuthenticatedCaller(root, "inv-root")
        assertEquals(
            listOf(
                BackendAskReceipt(root, rootPending, rootEpoch),
                BackendAskReceipt(root, rootAnswered, rootEpoch),
            ),
            asks.listAskUsers(root),
        )

        // Direct parent sees only pending entries of its direct child.
        assertEquals(
            listOf(BackendAskReceipt(child, childPending, childEpoch)),
            asks.listAskUsers(child),
        )

        // User sees only pending entries of a root Agent.
        currentCaller = null
        assertEquals(
            listOf(BackendAskReceipt(root, rootPending, rootEpoch)),
            asks.listAskUsers(root),
        )

        // Unauthorized callers are rejected with FORBIDDEN.
        val forbiddenPairs = listOf(
            null to child,
            AuthenticatedCaller(sibling, "inv-sibling") to child,
            AuthenticatedCaller(root, "inv-root") to grandchild,
            AuthenticatedCaller(child, "inv-child") to root,
        )
        for ((caller, target) in forbiddenPairs) {
            currentCaller = caller
            val rejection = assertFailsWith<AgentOperationRejected> { asks.listAskUsers(target) }
            assertEquals(BusinessErrorCode.FORBIDDEN, rejection.code)
        }
    }
}
