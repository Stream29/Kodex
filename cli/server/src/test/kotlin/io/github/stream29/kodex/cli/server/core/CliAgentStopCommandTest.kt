@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.cli.server.core

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.auth.BusinessCredential
import io.github.stream29.kodex.auth.BusinessCredentialKey
import io.github.stream29.kodex.auth.CallerIdentity
import io.github.stream29.kodex.backend.http.CliInvocation
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.rpc.models.AgentCliHostKey
import io.github.stream29.kodex.rpc.models.AgentControlStopRequest
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Instant

class CliAgentStopCommandTest {
    private val unusedPorts: CliCoreBackend = Proxy.newProxyInstance(
        CliCoreBackend::class.java.classLoader,
        arrayOf(CliCoreBackend::class.java),
    ) { _, method, _ -> error("Unexpected backend call: ${method.name}") } as CliCoreBackend

    private val defaultSettings = KodexAgentSettings(
        cwd = AgentCwd("env-1", "/repo"),
        runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("acp-1")),
    )

    private val pendingAwait = PendingAwait(
        callId = "await-1",
        arguments = AwaitEventArguments(message = "wait", timeoutSeconds = 30),
        timeoutAt = Instant.fromEpochSeconds(30),
    )

    private fun parkedSnapshot(
        state: AgentStateValue = AgentStateValue.AwaitPending(listOf(pendingAwait)),
        revertClock: RevertClock = RevertClock(4L),
        pendingSnapshotIndex: Long? = 12L,
        hasPendingAsk: Boolean = false,
    ): CliAgentSnapshot = CliAgentSnapshot(
        latestIndex = 12L,
        settings = defaultSettings,
        state = state,
        revertClock = revertClock,
        pendingSnapshotIndex = pendingSnapshotIndex,
        hasPendingAsk = hasPendingAsk,
    )

    private fun context(vararg args: String, caller: AgentId? = null): CliContext {
        val credential = BusinessCredential(BusinessCredentialKey.Device("test"), null, null) { true }
        val identity = if (caller == null) {
            CallerIdentity.OperatorBearer(credential)
        } else {
            CallerIdentity.AgentCli(AgentCliHostKey(caller, "inv-1", EnvironmentId("env-1")), credential)
        }
        return CliContext(identity, CliInvocation.Command(args.toList(), cwd = "/repo"))
    }

    private suspend fun CliEngine.runEnvelope(
        vararg args: String,
        caller: AgentId? = null,
        expectedExit: Int = 0,
    ): JsonObject {
        val result = assertIs<CliResult.Text>(execute(context(*args, caller = caller)))
        assertEquals(expectedExit, result.exitCode, result.body)
        val envelope = Json.parseToJsonElement(result.body).jsonObject
        assertEquals(JsonPrimitive(expectedExit == 0), envelope["ok"])
        return envelope.getValue(if (expectedExit == 0) "result" else "error").jsonObject
    }

    @Test
    fun stopLiveLeaseForwardsExpectedLeaseIdAndReportsActualStatus() = runBlocking {
        val target = AgentId(7)
        val lease = TurnLeaseId("lease-live")
        val calls = mutableListOf<AgentControlStopRequest>()
        var nextResult = StopResult.Requested
        val engine = CliEngine(CliHandlers().apply {
            registerCoreSessionAndAgentCommands(object : CliCoreBackend by unusedPorts {
                override suspend fun getActiveTurnLeaseId(agentId: AgentId): TurnLeaseId? {
                    assertEquals(target, agentId)
                    return lease
                }

                override suspend fun stopAgentTurn(agentId: AgentId, request: AgentControlStopRequest): StopResult {
                    assertEquals(target, agentId)
                    calls += request
                    return nextResult
                }
            })
        })

        val requested = engine.runEnvelope("agent", "stop", "--agent=7")
        assertEquals(JsonPrimitive(7), requested["agent_id"])
        assertEquals(JsonPrimitive("Requested"), requested["status"])

        nextResult = StopResult.AlreadyRequested
        val already = engine.runEnvelope("agent", "stop", "--agent=7")
        assertEquals(JsonPrimitive("AlreadyRequested"), already["status"])

        nextResult = StopResult.LeaseChanged
        val changed = engine.runEnvelope("agent", "stop", "--agent=7", expectedExit = 1)
        assertEquals(JsonPrimitive("stop_target_changed"), changed["code"])

        nextResult = StopResult.NoActiveLease
        val gone = engine.runEnvelope("agent", "stop", "--agent=7", expectedExit = 1)
        assertEquals(JsonPrimitive("no_active_work"), gone["code"])

        assertEquals(List(4) { AgentControlStopRequest(expectedLeaseId = lease) }, calls)
    }

    @Test
    fun stopParkedAwaitForwardsEpochAndPendingIndexAndHandlesAllOutcomes() = runBlocking {
        val target = AgentId(9)
        val calls = mutableListOf<AgentControlStopRequest>()
        var nextResult = StopResult.SettledParked
        val engine = CliEngine(CliHandlers().apply {
            registerCoreSessionAndAgentCommands(object : CliCoreBackend by unusedPorts {
                override suspend fun getActiveTurnLeaseId(agentId: AgentId): TurnLeaseId? = null
                override suspend fun readAgentSnapshot(agentId: AgentId): CliAgentSnapshot = parkedSnapshot()
                override suspend fun stopAgentTurn(agentId: AgentId, request: AgentControlStopRequest): StopResult {
                    assertEquals(target, agentId)
                    calls += request
                    return nextResult
                }
            })
        })

        val settled = engine.runEnvelope("agent", "stop", "--agent=9")
        assertEquals(JsonPrimitive(9), settled["agent_id"])
        assertEquals(JsonPrimitive("SettledParked"), settled["status"])

        nextResult = StopResult.TargetChanged
        val changed = engine.runEnvelope("agent", "stop", "--agent=9", expectedExit = 1)
        assertEquals(JsonPrimitive("stop_target_changed"), changed["code"])

        nextResult = StopResult.NoActiveWork
        val noWork = engine.runEnvelope("agent", "stop", "--agent=9", expectedExit = 1)
        assertEquals(JsonPrimitive("no_active_work"), noWork["code"])

        val expected = AgentControlStopRequest(epoch = RevertClock(4L), pendingSnapshotIndex = 12L)
        assertEquals(List(3) { expected }, calls)
    }

    @Test
    fun stopRejectsPendingAskIdleCompletedAndConcurrentStartWithoutMisleadingRpc() = runBlocking {
        val calls = mutableListOf<AgentControlStopRequest>()
        var snapshot = parkedSnapshot(hasPendingAsk = true)
        val engine = CliEngine(CliHandlers().apply {
            registerCoreSessionAndAgentCommands(object : CliCoreBackend by unusedPorts {
                override suspend fun getActiveTurnLeaseId(agentId: AgentId): TurnLeaseId? = null
                override suspend fun readAgentSnapshot(agentId: AgentId): CliAgentSnapshot = snapshot
                override suspend fun stopAgentTurn(agentId: AgentId, request: AgentControlStopRequest): StopResult {
                    calls += request
                    return StopResult.NoActiveWork
                }
            })
        })

        // Pending AskUser must be excluded.
        assertEquals(
            JsonPrimitive("no_active_work"),
            engine.runEnvelope("agent", "stop", "--agent=5", expectedExit = 1)["code"],
        )

        // Missing pendingSnapshotIndex must be excluded.
        snapshot = parkedSnapshot(pendingSnapshotIndex = null, hasPendingAsk = false)
        assertEquals(
            JsonPrimitive("no_active_work"),
            engine.runEnvelope("agent", "stop", "--agent=5", expectedExit = 1)["code"],
        )

        // Completed / idle must be excluded.
        snapshot = parkedSnapshot(state = AgentStateValue.Completed.Success, pendingSnapshotIndex = 12L)
        assertEquals(
            JsonPrimitive("no_active_work"),
            engine.runEnvelope("agent", "stop", "--agent=5", expectedExit = 1)["code"],
        )

        // Concurrent turn start observed between getActiveTurnLeaseId(null) and readAgentSnapshot -> target changed.
        snapshot = parkedSnapshot(
            state = AgentStateValue.Running(AgentStateValue.AwaitPending(listOf(pendingAwait))),
            pendingSnapshotIndex = 12L,
        )
        assertEquals(
            JsonPrimitive("stop_target_changed"),
            engine.runEnvelope("agent", "stop", "--agent=5", expectedExit = 1)["code"],
        )

        assertTrue(calls.isEmpty(), "Expected no stopAgentTurn call when preflight rejected, got $calls")
    }

    @Test
    fun throwRemainsLiveLeaseOnlyAndRejectsNonLiveResults() = runBlocking {
        val caller = AgentId(11)
        val lease = TurnLeaseId("lease-throw")
        var nextResult = StopResult.Requested
        val engine = CliEngine(CliHandlers().apply {
            registerCoreSessionAndAgentCommands(object : CliCoreBackend by unusedPorts {
                override suspend fun getActiveTurnLeaseId(agentId: AgentId): TurnLeaseId? = lease
                override suspend fun throwAgentTurn(
                    agentId: AgentId,
                    expectedLeaseId: TurnLeaseId,
                    message: String,
                ): StopResult {
                    assertEquals(caller, agentId)
                    assertEquals(lease, expectedLeaseId)
                    assertEquals("failed", message)
                    return nextResult
                }
            })
        })

        val ok = engine.runEnvelope("agent", "throw", "--message=failed", caller = caller)
        assertEquals(JsonPrimitive("Requested"), ok["status"])

        for (rejected in listOf(
            StopResult.NoActiveLease,
            StopResult.LeaseChanged,
            StopResult.SettledParked,
            StopResult.TargetChanged,
            StopResult.NoActiveWork,
        )) {
            nextResult = rejected
            val error = engine.runEnvelope("agent", "throw", "--message=failed", caller = caller, expectedExit = 1)
            assertEquals(JsonPrimitive("stop_target_changed"), error["code"], rejected.name)
        }
    }
}
