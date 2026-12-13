package io.github.stream29.kodex.cli.rpc

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.app.session.contract.PersistedSessionLifecycleState
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.rpc.models.AgentStateValue
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.rpc.RpcCall
import kotlinx.rpc.RpcClient
import kotlin.test.*

val fileSystemSessionViewModelOwnershipTest by testSuite {
    test("release disposes only the frontend and reopens a fresh view of the same backend") {
        frontend {
            val session = create("retained")
            val index = session.rootAgentId
            val first = requireNotNull(session.rootAgent.value)
            assertSame(session, views.open(index))
            views.release(index)
            assertEquals(PersistedSessionLifecycleState.Closed, session.lifecycle.value)
            assertNull(session.rootAgent.value)
            assertTrue(services.global.getSessionCatalog(true).single().isActive)
            val second = views.open(index)
            assertNotSame(session, second)
            assertNotSame(first, second.rootAgent.value)
            second.name.first { it == "retained" }
        }
    }
    test("closing a running tab does not stop accepted backend work") {
        val entered = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        frontend(response = { entered.complete(Unit); finish.await(); answer() }) {
            val session = create()
            session.current().submit(listOf(ContentItem.InputText("run")))
            entered.await()
            views.release(session.rootAgentId)
            assertTrue(services.global.getSessionCatalog(true).single().running)
            finish.complete(Unit)
            val fresh = views.open(session.rootAgentId)
            requireNotNull(fresh.rootAgent.value).state.first { it == AgentStateValue.AssistantMessage }
        }
    }
    test("create, completed open and fork never issue Reopen") {
        var reopenCalls = 0
        frontend(decorate = { delegate ->
            object : RpcClient by delegate {
                override suspend fun <T> call(call: RpcCall): T {
                    if (call.callableName == "reopenAgent") reopenCalls++
                    return delegate.call(call)
                }
            }
        }) {
            val session = create("source")
            views.completeAgent(session.rootAgentId, AgentCompletionOutcome.Failure)
            val afterComplete = services.global.getSessionCatalog(true).single()
            assertEquals(AgentCompletionOutcome.Failure, afterComplete.completionStatus)
            assertEquals(SessionLifecycle.Active, afterComplete.lifecycle)
            views.archiveSession(session.rootAgentId)
            assertTrue(services.global.getSessionCatalog(true).single().lifecycle.isArchived)
            assertSame(session, views.open(session.rootAgentId))
            val afterOpen = services.global.getSessionCatalog(true).single()
            assertTrue(afterOpen.lifecycle.isArchived)
            assertEquals(AgentCompletionOutcome.Failure, afterOpen.completionStatus)
            val fork = services.global.forkAgent(session.agentId)
            views.open(fork).name.first { it == "[fork] source" }
            assertEquals(0, reopenCalls)
            assertTrue(views.delete(session.rootAgentId))
            assertEquals(PersistedSessionLifecycleState.Closed, session.lifecycle.value)
            assertFalse(views.delete(session.rootAgentId))
            assertEquals(listOf(fork), services.global.getSessionCatalog(true).map { it.rootAgentId })
        }
    }
    test("settings commands observe subscriptions rather than writing a reply into the tab") {
        frontend {
            val session = create()
            session.rename("renamed")
            session.name.first { it == "renamed" }
            session.updateReasoningEffort(ReasoningEffort.High)
            session.settings.first { (it.runner as AgentRunnerSettings.Responses).reasoning.effort == ReasoningEffort.High }
            assertEquals("renamed", session.name.value)
            assertNotNull(session.readCreatedAt())
            assertNotNull(session.readUpdatedAt())
        }
    }
}
