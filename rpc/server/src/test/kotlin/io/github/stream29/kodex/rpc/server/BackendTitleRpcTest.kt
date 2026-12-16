package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.agentturn.test.toDequeueCandidate

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.cli.sessiontitle.SessionTitleGenerationResult
import io.github.stream29.kodex.cli.sessiontitle.SessionTitleGenerator
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds

val backendTitleRpcTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("first accepted submit names a running session without moving its head; revert and fork keep the title semantics") {
        withServices(titleGenerator = SessionTitleGenerator { _, _, _ ->
            SessionTitleGenerationResult.Generated("Name while running")
        }) { services, _ ->
            val id = services.global.spawnTestSession()
            val agent = services.agent
            val store = services.sessionRepository.turnStore
            val lease = TurnLeaseId("held-title")
            store.startTurn(id, lease)
            try {
                val original = agent.getHead(id)
                assertNull(agent.getSessionName(id))
                assertFailsWith<IllegalArgumentException> { agent.submit(id, titleSubmit("")) }
                agent.submit(id, titleSubmit("valid"))
                withTimeout(5.seconds) { while (agent.getSessionName(id) == null) delay(10) }
                assertEquals(original, agent.getHead(id))
                assertEquals("Name while running", agent.getSessionName(id))
            } finally {
                store.releaseAndWake(id, lease)
            }
            val storage = services.sessionRepository.getAgentStorage(id) as MutableKodexAgentStorage
            val f = storage.currentMainTrackFrontier()
            storage.revertTo(f.revertClock, f.turnClock, 0)
            assertEquals("Name while running", agent.getSessionName(id))
            val fork = services.global.forkAgent(id)
            assertEquals("[fork] Name while running", agent.getSessionName(fork))
        }
    }

    test("a manual Session N name wins over delayed automatic output during the turn") {
        val started = CompletableDeferred<Job>()
        val release = CompletableDeferred<Unit>()
        withServices(titleGenerator = SessionTitleGenerator { _, _, _ ->
            started.complete(currentCoroutineContext().job)
            release.await()
            SessionTitleGenerationResult.Generated("Must not overwrite manual title")
        }) { services, _ ->
            val id = services.global.spawnTestSession()
            val store = services.sessionRepository.turnStore
            val lease = TurnLeaseId("held-manual")
            store.startTurn(id, lease)
            try {
                val head = services.agent.getHead(id)
                services.agent.submit(id, titleSubmit("first"))
                val job = withTimeout(5.seconds) { started.await() }
                services.agent.renameSession(id, "  Session 42  ")
                assertEquals("Session 42", services.agent.getSessionName(id))
                release.complete(Unit)
                job.join()
                assertEquals("Session 42", services.agent.getSessionName(id))
                assertEquals(head, services.agent.getHead(id))
            } finally {
                release.complete(Unit)
                store.releaseAndWake(id, lease)
            }
        }
    }

    test("rejection does not retry on a later message") {
        val request = CompletableDeferred<Job>()
        var calls = 0
        withServices(titleGenerator = SessionTitleGenerator { _, _, _ ->
            calls++
            request.complete(currentCoroutineContext().job)
            SessionTitleGenerationResult.Rejected("Unavailable")
        }) { services, _ ->
            val id = services.global.spawnTestSession()
            val store = services.sessionRepository.turnStore
            val lease = TurnLeaseId("held-failure")
            store.startTurn(id, lease)
            try {
                services.agent.submit(id, titleSubmit("first"))
                withTimeout(5.seconds) { request.await().join() }
                services.agent.submit(id, titleSubmit("second"))
                assertEquals(2, store.listControlsWithVersion(id).commands.filterIsInstance<TurnControl.Steer>().size)
                assertEquals(1, calls)
                assertNull(services.agent.getSessionName(id))
            } finally {
                store.releaseAndWake(id, lease)
            }
        }
    }

    test("duplicate submit admission does not trigger title generation again after dequeue") {
        var calls = 0
        val firstDone = CompletableDeferred<Unit>()
        withServices(titleGenerator = SessionTitleGenerator { _, _, _ ->
            calls++
            firstDone.complete(Unit)
            SessionTitleGenerationResult.Rejected("Transient")
        }) { services, _ ->
            val id = services.global.spawnTestSession()
            val store = services.sessionRepository.turnStore
            val lease = TurnLeaseId("held-dedup-title")
            store.startTurn(id, lease)
            try {
                val request = titleSubmit("same-cmd")
                services.agent.submit(id, request)
                withTimeout(5.seconds) { firstDone.await() }
                val claimed = checkNotNull(store.peekHeadEntry(id, lease)).toDequeueCandidate()
                store.dequeueHead(id, lease, claimed)
                // Re-submitting the exact same commandId returns AlreadyAccepted; title generator must not run again.
                services.agent.submit(id, request)
                delay(50)
                assertEquals(1, calls)
            } finally {
                store.releaseAndWake(id, lease)
            }
        }
    }
}

private fun titleSubmit(id: String) = TurnControlRequests.Submit(id, listOf(ContentItem.InputText("Title this session")))
