package io.github.stream29.kodex.agentturn.core

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.StorageFrontier
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.ExecutionRunnerTarget
import io.github.stream29.kodex.agentturn.contract.StopInputPolicy
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.openai.ContentItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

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

        test("reconcileExpired appends a single ordered Resume for interrupted durable inference") {
            var nowMs = 1_000L
            val wakeups = mutableListOf<AgentId>()
            val store = InMemoryTurnStore(
                leaseTtlMs = 500L,
                claimTtlMs = 1_000L,
                nowMs = { nowMs },
                onWakeup = { wakeups.add(it) },
            )
            try {
                val crashedAgent = AgentId(10)

                store.startTurn(crashedAgent, "crashed-turn")
                val compact = TurnControl.Compact("compact-first", targetEpoch = 3L)
                store.enqueueControl(crashedAgent, compact)
                wakeups.clear()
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

                val controls = store.listControls(crashedAgent).map { it.control }
                assertEquals(2, controls.size)
                assertEquals(compact, controls.first())
                val resume = assertIs<TurnControl.Resume>(controls.last())
                assertEquals(3L, resume.targetEpoch)
                assertEquals(5, resume.interruptedAtIndex)
                assertEquals(listOf(crashedAgent), wakeups)

                nowMs += 1_001L
                assertEquals(1, watchdog.reconcileExpired())
                assertEquals(controls, store.listControls(crashedAgent).map { it.control })
            } finally {
                store.close()
            }
        }

        test("reconcileExpired discards work for completed children and missing agents without waking either") {
            var nowMs = 1_000L
            val wakeups = mutableListOf<AgentId>()
            InMemoryTurnStore(
                claimTtlMs = 500L,
                nowMs = { nowMs },
                onWakeup = { wakeups += it },
            ).use { store ->
                val completed = AgentId(11)
                val missing = AgentId(12)
                val staleSteer = TurnControl.Steer("late", 3L, listOf(StableSubagentCompletedEvent(AgentId(13))))
                for (id in listOf(completed, missing)) {
                    store.enqueueControl(id, staleSteer)
                    store.enqueueControl(id, TurnControl.Resume("old-recovery", targetEpoch = 3L))
                }
                wakeups.clear()
                nowMs += 501L
                val watchdog = TurnWatchdog(store) {
                    if (it == missing) null else TurnAgentSnapshot(
                        frontier = StorageFrontier(epoch = 3L, latestIndex = 5),
                        hasNonAwaitPending = false,
                        hasOnlyAwaitPending = false,
                        isLegallyParked = false,
                        pendingCalls = emptyList(),
                        isCompletedChild = true,
                    )
                }
                assertEquals(2, watchdog.reconcileExpired())
                assertTrue(store.listControls(completed).isEmpty())
                assertTrue(store.listControls(missing).isEmpty())
                nowMs += 501L
                assertEquals(0, watchdog.reconcileExpired())
                assertTrue(wakeups.isEmpty())
            }
        }

        test("reconcileExpired wakes parked config and compact commands and stopped input without adding Resume") {
            var nowMs = 1_000L
            val wakeups = mutableListOf<AgentId>()
            InMemoryTurnStore(
                leaseTtlMs = 500L,
                claimTtlMs = 1_000L,
                nowMs = { nowMs },
                onWakeup = { wakeups.add(it) },
            ).use { store ->
                val parkedAgent = AgentId(20)
                val stoppedAgent = AgentId(21)
                val config = TurnControl.ReconfigureExecution(
                    "config", 3L,
                    ExecutionConfigurationIntent.Target(AgentCwd("env-remote", "/next"), ExecutionRunnerTarget.Acp("client-1")),
                )
                val compact = TurnControl.Compact("compact", targetEpoch = 3L)
                store.enqueueControl(parkedAgent, config)
                store.enqueueControl(parkedAgent, compact)
                val stoppedLease = store.startTurn(stoppedAgent, "stopped-turn").leaseId
                val stoppedInput = TurnControl.Steer(
                    "stop-scoped", 3L, listOf(StableUserMessage(listOf(ContentItem.InputText("Cancelled input")))),
                )
                store.enqueueControl(stoppedAgent, stoppedInput)
                assertEquals(StopResult.Requested, store.stop(stoppedAgent, stoppedLease, StopInputPolicy.CancelQueuedUserInputs))
                assertTrue(store.listControls(stoppedAgent).isEmpty())
                wakeups.clear()
                nowMs += 1_001L

                val watchdog = TurnWatchdog(store) {
                    TurnAgentSnapshot(
                        frontier = StorageFrontier(epoch = 3L, latestIndex = 5),
                        hasNonAwaitPending = false,
                        hasOnlyAwaitPending = false,
                        isLegallyParked = it == parkedAgent,
                        pendingCalls = emptyList(),
                    )
                }
                assertEquals(2, watchdog.reconcileExpired())
                assertEquals(setOf(parkedAgent, stoppedAgent), wakeups.toSet())
                assertEquals(listOf(config, compact), store.listControls(parkedAgent).map { it.control })
                assertTrue(store.listControls(stoppedAgent).isEmpty())
                assertTrue(store.hasPendingControls(stoppedAgent))

                nowMs += 1_001L
                assertEquals(2, watchdog.reconcileExpired())
                assertTrue(store.listControls(stoppedAgent).isEmpty())
                val recoveryOwner = store.startTurn(stoppedAgent, "settle-stop").leaseId
                assertEquals(stoppedInput, store.peekStoppedInput(stoppedAgent, recoveryOwner)?.control)
            }
        }
    }
}
