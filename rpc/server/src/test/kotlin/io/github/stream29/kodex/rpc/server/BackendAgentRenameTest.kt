package io.github.stream29.kodex.rpc.server

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agenteventbus.AgentControlSubmission
import io.github.stream29.kodex.agentsession.contract.SessionApplicationService
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.rpc.contract.http.AgentBusinessRoutes
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import io.github.stream29.kodex.utils.rpcexception.SessionNotFound
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Clock

private inline fun <reified T> unusedPort(): T = Proxy.newProxyInstance(
    T::class.java.classLoader, arrayOf(T::class.java),
) { _, method, _ -> error("Unexpected backend call: ${method.name}") } as T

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
        val store = unusedPort<TurnStore>()
        val invocations = AgentInvocationVerifier { _, _ -> error("Rename does not require a live invocation") }
        val service = BackendAgentService(
            sessions, store, AgentControlSubmission(sessions, store),
            answerTransaction = { _, _, _, _ -> error("Unexpected answer") },
            streaming = { _, _ -> error("Unexpected stream") },
            invocations = invocations, acp = null,
            subagents = BackendSubagentSpawner(sessions, invocations, AgentCreationResolver(), { emptyList() }, {}),
            checkAdmission = {}, onNotification = {}, clock = Clock.System, environments = { emptyList() },
        )
        assertEquals(AgentBusinessRoutes.renameAgent.businessMethod, service::renameAgent.name)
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
