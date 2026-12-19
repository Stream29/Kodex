package io.github.stream29.kodex.agentsession

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentsession.contract.SessionApplicationService
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.eventbus.contract.TimelineHeadBus
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import io.github.stream29.kodex.utils.rpcexception.SessionNotFound
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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
