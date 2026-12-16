package io.github.stream29.kodex.cli.rpc

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.app.agent.contract.AgentCoreSyncState
import io.github.stream29.kodex.utils.rpcexception.CacheNonceMismatch
import kotlinx.coroutines.flow.first
import kotlin.test.*

val agentHistoryActionTest by testSuite {
    test("history fork targets the source Agent even when multiple Agents have the same cache nonce") {
        frontend {
            val first = create("first")
            val second = create("second")
            val agent = requireNotNull(first.agent.value)
            val head = first.current().head.value
            val nonce = head.revertClock.value
            assertEquals(nonce, second.current().head.value.revertClock.value)
            val fork = agent.forkHistory(head.headIndex + 1, nonce)
            views.open(fork).name.first { it == "[fork] first" }
        }
    }
    test("revert changes cache identity and a stale fork is not retried") {
        frontend {
            val session = create("history")
            val binding = session.current()
            binding.coreSync.first { it == AgentCoreSyncState.Ready }
            binding.submit(listOf(ContentItem.InputText("first")))
            binding.state.first { it == AgentStateSnapshot.AssistantFinal }
            binding.running.first { !it }
            val nonce = binding.head.value.revertClock.value
            val agent = requireNotNull(session.agent.value)
            // Keep initialization, discard all later events.
            agent.revertHistory(1, nonce)
            val reverted = binding.head.first { it.revertClock.value != nonce }
            binding.publishedCore.first { it?.head == reverted }
            assertEquals(AgentStateSnapshot.Empty, binding.state.value)
            assertFailsWith<CacheNonceMismatch> { agent.forkHistory(1, nonce) }
            assertEquals(1, services.global.getSessionCatalog(true).size)
        }
    }
}
