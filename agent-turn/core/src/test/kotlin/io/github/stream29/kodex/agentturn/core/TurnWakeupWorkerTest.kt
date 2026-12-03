package io.github.stream29.kodex.agentturn.core

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentturn.contract.TurnAlreadyActiveException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private class InMemoryTurnWakeupSource : TurnWakeupSource {
    private val queue = Channel<String>(capacity = Channel.UNLIMITED)
    private val readyFlag = AtomicBoolean(false)

    override val isReady: Boolean
        get() = readyFlag.get()

    fun sendRaw(agentIdValue: String) {
        queue.trySend(agentIdValue)
    }

    fun send(agentId: AgentId) {
        queue.trySend(agentId.value.toString())
    }

    override suspend fun consume(
        prefetch: Int,
        onWakeup: suspend (agentIdValue: String) -> Boolean,
    ) {
        val semaphore = if (prefetch > 0) Semaphore(prefetch) else null
        readyFlag.set(true)
        try {
            coroutineScope {
                for (agentIdValue in queue) {
                    semaphore?.acquire()
                    launch {
                        try {
                            val acked = onWakeup(agentIdValue)
                            if (!acked) {
                                // Simulate XAUTOCLAIM redelivery after transient failure.
                                delay(10L)
                                queue.trySend(agentIdValue)
                            }
                        } finally {
                            semaphore?.release()
                        }
                    }
                }
            }
        } finally {
            readyFlag.set(false)
        }
    }
}

val turnWakeupWorkerTest by testSuite(
    testConfig = TestConfig.testScope(isEnabled = false),
) {
    test("competing TurnWakeupWorkers dispatch wakeups concurrently with bounded prefetch and expose readiness") {
        val source = InMemoryTurnWakeupSource()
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

        val workerA = TurnWakeupWorker(source = source, prefetch = 2, onWakeup = onWakeup)
        val workerB = TurnWakeupWorker(source = source, prefetch = 2, onWakeup = onWakeup)
        assertFalse(workerA.isReady)

        coroutineScope {
            val jobA = launch { workerA.run() }
            val jobB = launch { workerB.run() }
            try {
                withTimeout(2_000L) { while (!workerA.isReady) delay(5L) }
                for (id in expectedAgents) {
                    source.send(id)
                }
                withTimeout(5_000L) { allDone.await() }
            } finally {
                jobA.cancelAndJoin()
                jobB.cancelAndJoin()
            }
        }

        assertFalse(workerA.isReady)
        assertEquals(expectedAgents.toSet(), handled.toSet())
        assertEquals(expectedAgents.size, handled.size)
        assertTrue(maxInFlight in 2..4, "Expected bounded concurrent fan-out (2..4), got $maxInFlight")
    }

    test("TurnWakeupWorker ACKs malformed payloads, TurnAlreadyActiveException, and business Stop without cancelling worker") {
        val source = InMemoryTurnWakeupSource()
        val handled = mutableListOf<AgentId>()
        val finalProcessed = CompletableDeferred<Unit>()
        val mutex = Mutex()

        val worker = TurnWakeupWorker(source = source, prefetch = 1) { agentId ->
            when (agentId) {
                AgentId(20) -> throw TurnAlreadyActiveException("already active")
                AgentId(25) -> throw CancellationException("business stop")
                else -> {
                    mutex.withLock {
                        handled.add(agentId)
                        if (agentId == AgentId(30)) {
                            finalProcessed.complete(Unit)
                        }
                    }
                }
            }
        }

        coroutineScope {
            val job = launch { worker.run() }
            try {
                source.sendRaw("not-a-number")
                source.send(AgentId(20))
                source.send(AgentId(25)) // Business stop must NOT cancel worker!
                source.send(AgentId(30))
                withTimeout(3_000L) { finalProcessed.await() }
                assertTrue(job.isActive)
            } finally {
                job.cancelAndJoin()
            }
        }

        assertEquals(listOf(AgentId(30)), handled)
    }

    test("TurnWakeupWorker leaves transient failures unacked for recovery and retries cleanly") {
        val source = InMemoryTurnWakeupSource()
        var attempts = 0
        val succeeded = CompletableDeferred<Unit>()

        val worker = TurnWakeupWorker(source = source, prefetch = 1) { agentId ->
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
                source.send(AgentId(42))
                withTimeout(3_000L) { succeeded.await() }
            } finally {
                job.cancelAndJoin()
            }
        }

        assertEquals(2, attempts)
    }

    test("cancelling TurnWakeupWorker cancels child handlers cleanly") {
        val source = InMemoryTurnWakeupSource()
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()

        val worker = TurnWakeupWorker(source = source, prefetch = 1) {
            started.complete(Unit)
            try {
                delay(60_000L)
            } catch (e: CancellationException) {
                cancelled.complete(Unit)
                throw e
            }
        }

        coroutineScope {
            val job = launch { worker.run() }
            source.send(AgentId(99))
            withTimeout(2_000L) { started.await() }
            job.cancelAndJoin()
            withTimeout(2_000L) { cancelled.await() }
        }
    }
}
