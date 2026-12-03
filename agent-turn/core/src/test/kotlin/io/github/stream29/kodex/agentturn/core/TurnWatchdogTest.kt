package io.github.stream29.kodex.agentturn.core

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentsession.inmemory.InMemoryKodexSessionRepository
import io.github.stream29.kodex.agentsession.test.testKodexAgentDependencies
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserAnswer
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.contract.StorageFrontier
import io.github.stream29.kodex.agentstorage.contract.ext.createAskUser
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

val turnWatchdogTest by testSuite(
    testConfig = TestConfig.testScope(isEnabled = false),
) {
    testFixture {
        CoroutineScope(SupervisorJob() + Dispatchers.Default)
    } closeWith {
        cancel()
    } asContextForEach {
        test("reconcileExpired removes legally parked idle agent conditionally and does NOT remove if a new Turn started") {
            var nowMs = 1_000L
            val wakeups = mutableListOf<AgentId>()
            val store = InMemoryTurnStore(
                leaseTtlMs = 500L,
                claimTtlMs = 1_000L,
                nowMs = { nowMs },
                onWakeup = { wakeups.add(it) },
            )
            try {
                val repo = InMemoryKodexSessionRepository(testKodexAgentDependencies())
                val parkedAgent = AgentId(1)
                val racedAgent = AgentId(2)

                store.startTurn(parkedAgent, "dead-turn-1")
                store.startTurn(racedAgent, "dead-turn-2")

                nowMs += 600L

                val watchdog = TurnWatchdog(
                    turnStore = store,
                    inspectAgent = { id ->
                        if (id == racedAgent) {
                            store.startTurn(racedAgent, "fresh-turn-2")
                        }
                        TurnAgentSnapshot(
                            frontier = StorageFrontier(epoch = 1L, latestIndex = 1),
                            hasNonAwaitPending = false,
                            hasOnlyAwaitPending = false,
                            isLegallyParked = true,
                            pendingCalls = emptyList(),
                        )
                    },
                )

                val reconciled = watchdog.reconcileExpired()
                assertEquals(1, reconciled)
                assertNull(store.getTurnState(parkedAgent))
                assertNotNull(store.getTurnState(racedAgent))
                assertTrue(store.listControls(parkedAgent).isEmpty())
                assertTrue(wakeups.isEmpty())

                nowMs += 2_000L
                val laterClaimed = store.claimExpiredWatchdog()
                assertEquals(listOf(racedAgent), laterClaimed.map { it.agentId })
            } finally {
                store.close()
            }
        }

        test("reconcileExpired enqueues Resume via atomic enqueueControlIfIdle for crashed mid-run agent") {
            var nowMs = 1_000L
            val wakeups = mutableListOf<AgentId>()
            val store = InMemoryTurnStore(
                leaseTtlMs = 500L,
                claimTtlMs = 1_000L,
                nowMs = { nowMs },
                onWakeup = { wakeups.add(it) },
            )
            try {
                val repo = InMemoryKodexSessionRepository(testKodexAgentDependencies())
                val crashedAgent = AgentId(10)

                store.startTurn(crashedAgent, "crashed-turn")
                nowMs += 600L

                val watchdog = TurnWatchdog(
                    turnStore = store,
                    inspectAgent = {
                        TurnAgentSnapshot(
                            frontier = StorageFrontier(epoch = 3L, latestIndex = 5),
                            hasNonAwaitPending = false,
                            hasOnlyAwaitPending = false,
                            isLegallyParked = false,
                            pendingCalls = emptyList(),
                        )
                    },
                )

                val reconciled = watchdog.reconcileExpired()
                assertEquals(1, reconciled)
                assertNull(store.getTurnState(crashedAgent))

                val controls = store.listControls(crashedAgent)
                assertEquals(1, controls.size)
                val resume = assertIs<TurnControl.Resume>(controls.single().control)
                assertEquals(3L, resume.targetEpoch)
                assertEquals(listOf(crashedAgent), wakeups)
            } finally {
                store.close()
            }
        }
    }
}
