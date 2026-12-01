package io.github.stream29.kodex.agentturn.core

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentturn.contract.TurnAlreadyActiveException
import io.github.stream29.kodex.agentturn.contract.TurnWakeupQueue
import io.github.stream29.kodex.utils.mq.InMemoryMqBroker
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals
import kotlin.test.assertTrue

val turnWakeupWorkerTest by testSuite(
    testConfig = TestConfig.testScope(isEnabled = false),
) {
    test("competing TurnWakeupWorkers dispatch wakeups concurrently with bounded prefetch and exactly-once delivery") {
        val mq = InMemoryMqBroker()
        mq.declareQueue(TurnWakeupQueue)

        val mutex = Mutex()
        val handled = mutableListOf<AgentId>()
        var inFlight = 0
        var maxInFlight = 0
        val allDone = CompletableDeferred<Unit>()
        val expectedAgents = (1..8).map { AgentId(it) }

        val onWakeup: suspend (AgentId) -> Unit = { agentId ->
            mutex.withLock {
                inFlight++
                if (inFlight > maxInFlight) maxInFlight = inFlight
            }
            try {
                delay(20L)
                mutex.withLock {
                    handled.add(agentId)
                    if (handled.size == expectedAgents.size) {
                        allDone.complete(Unit)
                    }
                }
            } finally {
                mutex.withLock { inFlight-- }
            }
        }

        val workerA = TurnWakeupWorker(mq = mq, prefetch = 2, onWakeup = onWakeup)
        val workerB = TurnWakeupWorker(mq = mq, prefetch = 2, onWakeup = onWakeup)

        coroutineScope {
            val jobA = launch { workerA.run() }
            val jobB = launch { workerB.run() }
            try {
                for (id in expectedAgents) {
                    publishTurnWakeup(mq, id)
                }
                withTimeout(5_000L) { allDone.await() }
            } finally {
                jobA.cancelAndJoin()
                jobB.cancelAndJoin()
            }
        }

        assertEquals(expectedAgents.toSet(), handled.toSet())
        assertEquals(expectedAgents.size, handled.size)
        // Two workers * prefetch 2 => at most 4 concurrent executions.
        assertTrue(maxInFlight in 2..4, "Expected bounded concurrent fan-out (2..4), got $maxInFlight")
    }

    test("TurnWakeupWorker ACKs malformed payloads and TurnAlreadyActiveException without poisoning queue") {
        val mq = InMemoryMqBroker()
        mq.declareQueue(TurnWakeupQueue)

        val handled = mutableListOf<AgentId>()
        val finalProcessed = CompletableDeferred<Unit>()
        val mutex = Mutex()

        val worker = TurnWakeupWorker(mq = mq, prefetch = 1) { agentId ->
            if (agentId == AgentId(20)) {
                throw TurnAlreadyActiveException("already active")
            }
            mutex.withLock {
                handled.add(agentId)
                if (agentId == AgentId(30)) {
                    finalProcessed.complete(Unit)
                }
            }
        }

        coroutineScope {
            val job = launch { worker.run() }
            try {
                // 1. Malformed JSON payload -> should be ACKed and discarded.
                mq.publish(
                    exchange = "",
                    routingKey = TurnWakeupQueue,
                    body = "{not-valid-json".encodeToByteArray(),
                )
                // 2. Agent throwing TurnAlreadyActiveException -> should be ACKed cleanly.
                publishTurnWakeup(mq, AgentId(20))
                // 3. Valid agent -> should still be processed right after!
                publishTurnWakeup(mq, AgentId(30))

                withTimeout(3_000L) { finalProcessed.await() }
            } finally {
                job.cancelAndJoin()
            }
        }

        assertEquals(listOf(AgentId(30)), handled)
    }

    test("TurnWakeupWorker nacks with requeue on transient failure and retries cleanly") {
        val mq = InMemoryMqBroker()
        mq.declareQueue(TurnWakeupQueue)

        var attempts = 0
        val succeeded = CompletableDeferred<Unit>()

        val worker = TurnWakeupWorker(mq = mq, prefetch = 1) { agentId ->
            assertEquals(AgentId(42), agentId)
            attempts++
            if (attempts == 1) {
                throw IllegalStateException("transient failure")
            }
            succeeded.complete(Unit)
        }

        coroutineScope {
            val job = launch { worker.run() }
            try {
                publishTurnWakeup(mq, AgentId(42))
                withTimeout(3_000L) { succeeded.await() }
            } finally {
                job.cancelAndJoin()
            }
        }

        assertEquals(2, attempts)
    }

    test("cancelling TurnWakeupWorker cancels child handlers cleanly") {
        val mq = InMemoryMqBroker()
        mq.declareQueue(TurnWakeupQueue)

        val entered = CompletableDeferred<Unit>()
        val cancelledFlag = CompletableDeferred<Unit>()

        val worker = TurnWakeupWorker(mq = mq, prefetch = 2) { _ ->
            entered.complete(Unit)
            try {
                delay(10_000L)
            } finally {
                cancelledFlag.complete(Unit)
            }
        }

        coroutineScope {
            val job = launch { worker.run() }
            publishTurnWakeup(mq, AgentId(99))
            withTimeout(2_000L) { entered.await() }

            job.cancelAndJoin()
            withTimeout(2_000L) { cancelledFlag.await() }
        }
    }
}
