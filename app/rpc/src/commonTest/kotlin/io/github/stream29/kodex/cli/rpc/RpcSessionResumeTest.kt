@file:OptIn(kotlinx.rpc.internal.utils.ExperimentalRpcApi::class)

package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ControlQueueSnapshot
import io.github.stream29.kodex.agentturn.contract.ResumeReason
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.rpc.models.AgentStateValue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.rpc.RpcCall
import kotlinx.rpc.RpcClient
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class RpcSessionResumeTest {
    @Test fun directResumeReturnsOnAdmissionAndSkipsClicksWhileQueuedOrRunning() = runTest {
        val rpc = ResumeRpcClient()
        val id = AgentId(41)
        val binding = RpcSessionBinding.create(RpcServices(rpc), backgroundScope, id) { throw it }
        val agent = createRpcAgentViewModel(binding, backgroundScope, reportUnhandledError = { throw it })

        val resume = async { binding.resume() }
        runCurrent()
        val call = rpc.writes.single()
        assertEquals("submitControl", call.callableName)
        val command = assertIs<TurnControl.Resume>(call.parameters[1])
        assertEquals(listOf(id, command, null), call.parameters.toList())
        assertEquals(binding.storage.cacheNonce.value, command.targetEpoch)
        assertEquals(ResumeReason.UserRequested, command.reason)
        assertTrue(resume.isCompleted)
        resume.await()
        assertFalse(binding.running.value)

        // The click guard must see queued controls even without a queue UI collector.
        rpc.controls.value = ControlQueueSnapshot(listOf(command))
        runCurrent()
        assertEquals(rpc.controls.value, binding.controls.value)
        repeat(2) { agent.resume() }
        runCurrent()
        assertEquals(1, rpc.writes.size)

        rpc.running.value = true
        rpc.controls.value = ControlQueueSnapshot(emptyList())
        runCurrent()
        assertTrue(binding.running.value)
        assertTrue(binding.controls.value.commands.isEmpty())
        repeat(2) { agent.resume() }
        runCurrent()
        assertEquals(1, rpc.writes.size)

        rpc.running.value = false
        runCurrent()
        agent.resume()
        runCurrent()
        assertEquals(listOf("submitControl", "submitControl"), rpc.writes.map { it.callableName })
    }
}

private class ResumeRpcClient : RpcClient {
    private val nonce = MutableStateFlow(301L)
    private val tail = MutableStateFlow(0)
    private val state = MutableStateFlow(AgentStateValue.Empty)
    private val pendingSteer = MutableStateFlow(emptyList<AgentCommit.Steerable>())
    private val settings = IndexedAgentCommit(
        0,
        KodexAgentSettings(
            cwd = AgentCwd("local", "/fixture"),
            runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test", model = OpenAiModelId("test"))),
        ),
        Instant.DISTANT_PAST,
    )
    val running = MutableStateFlow(false)
    val controls = MutableStateFlow(ControlQueueSnapshot(emptyList()))
    val writes = mutableListOf<RpcCall>()

    @Suppress("UNCHECKED_CAST")
    override suspend fun <T> call(call: RpcCall): T = when (call.callableName) {
        "getCacheNonce" -> nonce.value
        "getLatestIndex" -> tail.value
        "getState" -> state.value
        "getRunningTurn" -> running.value
        "getPendingSteer" -> pendingSteer.value
        "getLastCommitsIn" -> if (AgentCommitType.SettingsSnapshot in (call.parameters[4] as Set<*>)) {
            listOf(settings)
        } else {
            emptyList<IndexedAgentCommit>()
        }
        "submitControl" -> {
            writes += call
            ControlAdmission.Accepted
        }
        else -> error("Unexpected direct RPC call: ${call.callableName}")
    } as T

    @Suppress("UNCHECKED_CAST")
    override fun <T> callServerStreaming(call: RpcCall): Flow<T> = when (call.callableName) {
        "getCacheNonceFlow" -> nonce
        "getLatestIndexFlow" -> tail
        "getStateFlow" -> state
        "getRunningTurnFlow" -> running
        "getPendingSteerFlow" -> pendingSteer
        "observeControls" -> controls
        else -> error("Unexpected direct RPC stream: ${call.callableName}")
    } as Flow<T>
}
