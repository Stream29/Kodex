package io.github.stream29.kodex.app.backend.persistence

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.rpc.models.AgentCliHostKey
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

val cloudAgentCliHostLivenessTest by testSuite {
    val agentId = AgentId(7)
    val envId = EnvironmentId("env-main")
    val otherEnvId = EnvironmentId("env-other")
    val generation = ConnectionGeneration(3L)
    val driftedGeneration = ConnectionGeneration(4L)
    val terminalRef = EnvironmentTerminalRef("7:1")

    fun hostKey(
        environmentId: EnvironmentId = envId,
        connectionGeneration: ConnectionGeneration? = generation,
        terminalId: EnvironmentTerminalRef? = null,
    ) = AgentCliHostKey(
        agentId = agentId,
        invocationId = "inv-1",
        environmentId = environmentId,
        connectionGeneration = connectionGeneration,
        terminalId = terminalId,
    )

    fun recorder(
        agent: AgentCliHostAgent? = AgentCliHostAgent(environmentId = envId.value, acp = false),
        generations: List<ConnectionGeneration?> = listOf(generation, generation),
        turnState: TurnState = TurnState.NotActive,
        liveBridge: Boolean = false,
        liveTerminal: Boolean = false,
    ): Pair<CloudAgentCliHostLiveness, List<String>> {
        val calls = mutableListOf<String>()
        var generationIndex = 0
        val liveness = CloudAgentCliHostLiveness(
            readAgent = { requestedAgent ->
                assertEquals(agentId, requestedAgent)
                calls += "readAgent"
                agent
            },
            activeGeneration = { requestedEnv ->
                assertEquals(envId, requestedEnv)
                calls += "activeGeneration"
                generations.getOrElse(generationIndex++) { generations.lastOrNull() }
            },
            readTurnState = { requestedAgent ->
                assertEquals(agentId, requestedAgent)
                calls += "readTurnState"
                turnState
            },
            hasLiveBridge = { requestedHost ->
                assertEquals(agentId, requestedHost.agentId)
                calls += "hasLiveBridge"
                liveBridge
            },
            hasLiveTerminal = { requestedHost ->
                assertEquals(agentId, requestedHost.agentId)
                calls += "hasLiveTerminal"
                liveTerminal
            },
        )
        return liveness to calls
    }

    test("terminal host delegates to terminal liveness when agent and environment match regardless of acp or generation") {
        for (acp in listOf(false, true)) {
            for (liveTerminal in listOf(false, true)) {
                for (hostGeneration in listOf(null, generation)) {
                    val (liveness, calls) = recorder(
                        agent = AgentCliHostAgent(environmentId = envId.value, acp = acp),
                        turnState = TurnState.Active(TurnLeaseId("lease-unused")),
                        liveBridge = true,
                        liveTerminal = liveTerminal,
                    )
                    val result = liveness.isLiveHost(
                        hostKey(connectionGeneration = hostGeneration, terminalId = terminalRef),
                    )
                    assertEquals(liveTerminal, result)
                    assertEquals(listOf("readAgent", "hasLiveTerminal"), calls)
                }
            }
        }
    }

    test("terminal host returns false and short-circuits before terminal check when agent is missing or environment mismatches") {
        val (missingLiveness, missingCalls) = recorder(agent = null, liveTerminal = true)
        assertFalse(missingLiveness.isLiveHost(hostKey(connectionGeneration = null, terminalId = terminalRef)))
        assertEquals(listOf("readAgent"), missingCalls)

        for (acp in listOf(false, true)) {
            val (mismatchLiveness, mismatchCalls) = recorder(
                agent = AgentCliHostAgent(environmentId = otherEnvId.value, acp = acp),
                liveTerminal = true,
            )
            assertFalse(mismatchLiveness.isLiveHost(hostKey(connectionGeneration = generation, terminalId = terminalRef)))
            assertEquals(listOf("readAgent"), mismatchCalls)
        }
    }

    test("non-terminal host short-circuits on missing or mismatched generation and missing or mismatched agent") {
        val (nullGenLiveness, nullGenCalls) = recorder(
            agent = AgentCliHostAgent(environmentId = envId.value, acp = false),
            turnState = TurnState.Active(TurnLeaseId("lease-1")),
        )
        assertFalse(nullGenLiveness.isLiveHost(hostKey(connectionGeneration = null, terminalId = null)))
        assertEquals(emptyList(), nullGenCalls)

        for (preGeneration in listOf(null, driftedGeneration)) {
            val (preMismatchLiveness, preMismatchCalls) = recorder(
                agent = AgentCliHostAgent(environmentId = envId.value, acp = false),
                generations = listOf(preGeneration),
                turnState = TurnState.Active(TurnLeaseId("lease-1")),
            )
            assertFalse(preMismatchLiveness.isLiveHost(hostKey(connectionGeneration = generation, terminalId = null)))
            assertEquals(listOf("activeGeneration"), preMismatchCalls)
        }

        val (missingAgentLiveness, missingAgentCalls) = recorder(
            agent = null,
            generations = listOf(generation, generation),
            turnState = TurnState.Active(TurnLeaseId("lease-1")),
            liveBridge = true,
        )
        assertFalse(missingAgentLiveness.isLiveHost(hostKey(connectionGeneration = generation, terminalId = null)))
        assertEquals(listOf("activeGeneration", "readAgent"), missingAgentCalls)

        for (acp in listOf(false, true)) {
            val (mismatchEnvLiveness, mismatchEnvCalls) = recorder(
                agent = AgentCliHostAgent(environmentId = otherEnvId.value, acp = acp),
                generations = listOf(generation, generation),
                turnState = TurnState.Active(TurnLeaseId("lease-1")),
                liveBridge = true,
            )
            assertFalse(mismatchEnvLiveness.isLiveHost(hostKey(connectionGeneration = generation, terminalId = null)))
            assertEquals(listOf("activeGeneration", "readAgent"), mismatchEnvCalls)
        }
    }

    test("non-terminal responses host requires active turn state and matching generation before and after check") {
        val (activeLiveness, activeCalls) = recorder(
            agent = AgentCliHostAgent(environmentId = envId.value, acp = false),
            generations = listOf(generation, generation),
            turnState = TurnState.Active(TurnLeaseId("lease-1")),
            liveBridge = false,
            liveTerminal = false,
        )
        assertTrue(activeLiveness.isLiveHost(hostKey(connectionGeneration = generation, terminalId = null)))
        assertEquals(listOf("activeGeneration", "readAgent", "readTurnState", "activeGeneration"), activeCalls)

        val (inactiveLiveness, inactiveCalls) = recorder(
            agent = AgentCliHostAgent(environmentId = envId.value, acp = false),
            generations = listOf(generation, generation),
            turnState = TurnState.NotActive,
            liveBridge = true,
            liveTerminal = true,
        )
        assertFalse(inactiveLiveness.isLiveHost(hostKey(connectionGeneration = generation, terminalId = null)))
        assertEquals(listOf("activeGeneration", "readAgent", "readTurnState"), inactiveCalls)

        for (postGeneration in listOf(driftedGeneration, null)) {
            val (driftedLiveness, driftedCalls) = recorder(
                agent = AgentCliHostAgent(environmentId = envId.value, acp = false),
                generations = listOf(generation, postGeneration),
                turnState = TurnState.Active(TurnLeaseId("lease-1")),
            )
            assertFalse(driftedLiveness.isLiveHost(hostKey(connectionGeneration = generation, terminalId = null)))
            assertEquals(listOf("activeGeneration", "readAgent", "readTurnState", "activeGeneration"), driftedCalls)
        }
    }

    test("non-terminal acp host requires live bridge and matching generation before and after check") {
        val (liveLiveness, liveCalls) = recorder(
            agent = AgentCliHostAgent(environmentId = envId.value, acp = true),
            generations = listOf(generation, generation),
            turnState = TurnState.NotActive,
            liveBridge = true,
            liveTerminal = false,
        )
        assertTrue(liveLiveness.isLiveHost(hostKey(connectionGeneration = generation, terminalId = null)))
        assertEquals(listOf("activeGeneration", "readAgent", "hasLiveBridge", "activeGeneration"), liveCalls)

        val (deadLiveness, deadCalls) = recorder(
            agent = AgentCliHostAgent(environmentId = envId.value, acp = true),
            generations = listOf(generation, generation),
            turnState = TurnState.Active(TurnLeaseId("lease-1")),
            liveBridge = false,
            liveTerminal = true,
        )
        assertFalse(deadLiveness.isLiveHost(hostKey(connectionGeneration = generation, terminalId = null)))
        assertEquals(listOf("activeGeneration", "readAgent", "hasLiveBridge"), deadCalls)

        for (postGeneration in listOf(driftedGeneration, null)) {
            val (driftedLiveness, driftedCalls) = recorder(
                agent = AgentCliHostAgent(environmentId = envId.value, acp = true),
                generations = listOf(generation, postGeneration),
                liveBridge = true,
            )
            assertFalse(driftedLiveness.isLiveHost(hostKey(connectionGeneration = generation, terminalId = null)))
            assertEquals(listOf("activeGeneration", "readAgent", "hasLiveBridge", "activeGeneration"), driftedCalls)
        }
    }
}
