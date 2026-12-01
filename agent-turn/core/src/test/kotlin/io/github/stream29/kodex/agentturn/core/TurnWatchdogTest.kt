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
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnWakeupEvent
import io.github.stream29.kodex.agentturn.contract.TurnWakeupQueue
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.mq.InMemoryMqBroker
import io.github.stream29.kodex.utils.mq.MqBroker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

private suspend fun pollWakeup(mq: MqBroker, timeoutMs: Long = 500L): TurnWakeupEvent? {
    mq.declareQueue(TurnWakeupQueue)
    return withTimeoutOrNull(timeoutMs) {
        var result: TurnWakeupEvent? = null
        mq.consumeQueue(TurnWakeupQueue, prefetch = 1).take(1).collect { delivery ->
            result = TurnControlJson.decodeFromString(
                TurnWakeupEvent.serializer(),
                delivery.message.body.decodeToString(),
            )
            delivery.ack()
        }
        result
    }
}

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
            val store = InMemoryTurnStore(leaseTtlMs = 500L, claimTtlMs = 1_000L, nowMs = { nowMs })
            val mq = InMemoryMqBroker()
            try {
                val repo = InMemoryKodexSessionRepository(testKodexAgentDependencies())
                val parkedAgent = AgentId(1)
                val racedAgent = AgentId(2)

                store.startTurn(parkedAgent, "dead-turn-1", TurnState.RequestLlm.Streaming(1L, 0))
                store.startTurn(racedAgent, "dead-turn-2", TurnState.RequestLlm.Streaming(1L, 0))

                // Expire both leases.
                nowMs += 600L

                val watchdog = TurnWatchdog(
                    turnStore = store,
                    mq = mq,
                    sessionRepository = repo,
                    inspectAgent = { id ->
                        if (id == racedAgent) {
                            // Simulate a new Turn starting AFTER claimExpiredWatchdog but BEFORE removeWatchdogIfClaimed!
                            store.startTurn(racedAgent, "fresh-turn-2", TurnState.RequestLlm.Streaming(1L, 1))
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
                // parkedAgent was removed; racedAgent's conditional removal returned false because fresh-turn-2 started!
                assertEquals(1, reconciled)
                assertEquals(TurnState.NotActive, store.getTurnState(parkedAgent))
                assertTrue(store.getTurnState(racedAgent).isActive)
                assertTrue(store.listControls(parkedAgent).isEmpty())
                assertNull(pollWakeup(mq, timeoutMs = 150L))

                // Advance past claimTtlMs: parkedAgent is gone from watchdog, while racedAgent's fresh turn is still tracked.
                nowMs += 2_000L
                val laterClaimed = store.claimExpiredWatchdog()
                assertEquals(listOf(racedAgent), laterClaimed.map { it.agentId })
            } finally {
                store.close()
            }
        }

        test("reconcileExpired enqueues Resume via enqueueControlIfIdle and publishes MQ wakeup for crashed mid-run agent") {
            var nowMs = 1_000L
            val store = InMemoryTurnStore(leaseTtlMs = 500L, claimTtlMs = 1_000L, nowMs = { nowMs })
            val mq = InMemoryMqBroker()
            try {
                val repo = InMemoryKodexSessionRepository(testKodexAgentDependencies())
                val crashedAgent = AgentId(10)

                store.startTurn(crashedAgent, "crashed-turn", TurnState.RequestLlm.Streaming(3L, 5))
                nowMs += 600L

                val watchdog = TurnWatchdog(
                    turnStore = store,
                    mq = mq,
                    sessionRepository = repo,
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
                assertEquals(TurnState.NotActive, store.getTurnState(crashedAgent))

                val controls = store.listControls(crashedAgent)
                assertEquals(1, controls.size)
                val resume = assertIs<TurnControl.Resume>(controls[0].control)
                assertEquals(3L, resume.targetEpoch)

                assertEquals(TurnWakeupEvent(crashedAgent), pollWakeup(mq))
            } finally {
                store.close()
            }
        }

        test("reconcileUndeliveredAskUser re-enqueues StableAskUserEvent with MQ wakeup and is idempotent") {
            val store = InMemoryTurnStore()
            val mq = InMemoryMqBroker()
            try {
                val repo = InMemoryKodexSessionRepository(testKodexAgentDependencies())
                val agentId = repo.create()
                val session = repo.open(agentId)
                session.storage.initialize(KodexAgentSettings(model = OpenAiModelId("gpt-5"), name = "AskUserSession"))

                val questions = RequestUserInputArgs(
                    questions = listOf(
                        RequestUserInputQuestion(
                            id = "q1",
                            header = "Confirm",
                            question = "Proceed?",
                        ),
                    ),
                )
                val response = RequestUserInputResponse(
                    answers = mapOf("q1" to RequestUserInputAnswer(listOf("yes"))),
                )

                // Create and answer ask_user WITHOUT committing StableAskUserEvent (simulating crash after answer).
                val askEntry = session.storage.createAskUser(questions, Instant.fromEpochSeconds(10))
                val answeredEntry = askEntry.copy(answer = AskUserAnswer(response, Instant.fromEpochSeconds(20)))
                session.storage.commit(AskUserSnapshot(listOf(answeredEntry)), Instant.fromEpochSeconds(20))

                val watchdog = TurnWatchdog(
                    turnStore = store,
                    mq = mq,
                    sessionRepository = repo,
                    inspectAgent = { id ->
                        val storage = repo.storageOrNull(id) ?: return@TurnWatchdog null
                        TurnAgentSnapshot(
                            frontier = storage.currentFrontier(),
                            hasNonAwaitPending = false,
                            hasOnlyAwaitPending = false,
                            isLegallyParked = true,
                            pendingCalls = emptyList(),
                        )
                    },
                )

                // First sweep recovers the undelivered answer and publishes wakeup.
                val firstCount = watchdog.reconcileUndeliveredAskUser()
                assertEquals(1, firstCount)

                val pendingSteers = store.listPendingSteers(agentId)
                assertEquals(1, pendingSteers.size)
                val askEvent = assertIs<StableAskUserEvent>(pendingSteers[0])
                assertEquals(askEntry.askId, askEvent.askId)
                assertEquals(questions, askEvent.arguments)
                assertEquals(response, askEvent.response)
                assertEquals(TurnWakeupEvent(agentId), pollWakeup(mq))

                // Second sweep is strictly idempotent: no duplicate steer, no extra wakeup.
                val secondCount = watchdog.reconcileUndeliveredAskUser()
                assertEquals(0, secondCount)
                assertEquals(1, store.listPendingSteers(agentId).size)
                assertNull(pollWakeup(mq, timeoutMs = 150L))

                // Once delivered into storage and cleared from Redis, sweep stays at 0.
                session.storage.commit(askEvent, Instant.fromEpochSeconds(30))
                store.clearControls(agentId)
                assertEquals(0, watchdog.reconcileUndeliveredAskUser())
                assertTrue(store.listPendingSteers(agentId).isEmpty())
            } finally {
                store.close()
            }
        }

        test("runLoop executes periodic sweeps and terminates cleanly on cancellation") {
            var nowMs = 1_000L
            val store = InMemoryTurnStore(leaseTtlMs = 200L, claimTtlMs = 1_000L, nowMs = { nowMs })
            val mq = InMemoryMqBroker()
            try {
                val repo = InMemoryKodexSessionRepository(testKodexAgentDependencies())
                val deadAgent = AgentId(55)
                store.startTurn(deadAgent, "loop-dead-turn", TurnState.RequestLlm.Streaming(1L, 0))
                nowMs += 300L

                val watchdog = TurnWatchdog(
                    turnStore = store,
                    mq = mq,
                    sessionRepository = repo,
                    inspectAgent = {
                        TurnAgentSnapshot(
                            frontier = StorageFrontier(epoch = 1L, latestIndex = 0),
                            hasNonAwaitPending = false,
                            hasOnlyAwaitPending = false,
                            isLegallyParked = false,
                            pendingCalls = emptyList(),
                        )
                    },
                )

                coroutineScope {
                    val loopJob = launch { watchdog.runLoop(intervalMs = 20L) }
                    try {
                        withTimeout(2_000L) {
                            while (store.listControls(deadAgent).isEmpty()) {
                                delay(10L)
                            }
                        }
                        assertEquals(TurnWakeupEvent(deadAgent), pollWakeup(mq))
                    } finally {
                        loopJob.cancelAndJoin()
                    }
                }
            } finally {
                store.close()
            }
        }
    }
}
