@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitId
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.EventWaitMode
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.OrphanWaitEvidence
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.UnconsumedResolvedWait
import io.github.stream29.kodex.agentturn.contract.QueuedControlEntry
import io.github.stream29.kodex.agentturn.contract.RawControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.AcpPromptScope
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Instant

val cloudOrphanWaitTest by testSuite {
    val wait = UnconsumedResolvedWait(AwaitId(42L), AgentId(7), EventWaitMode.Builtin, false, null)
    fun queued(id: String) = QueuedControlEntry.Valid(
        "token", 0, TurnControl.BuiltinAwaitEvent(
            commandId = id,
            targetEpoch = RevertClock(1L),
            awaitId = wait.awaitId,
            callId = "call",
            outcome = EventOutcome.TimedOut("await:42:timeout", Instant.fromEpochSeconds(1L)),
        ),
    )

    test("stable queue contains the original or retry") {
        for (id in listOf("wait:42", "wait-retry:42:99")) {
            val evidence = inspectUnconsumedWaitEvidence(
                wait, { RawControlsSnapshot(1L, listOf(queued(id))) }, { false }, { null },
            )
            assertEquals(OrphanWaitEvidence.StillInQueueOrAdmitted, evidence)
        }
    }

    test("plain and sealed ACP controls prove delivery only for the matching wait and mode") {
        val scope = AcpPromptScope(TurnLeaseId("lease"), TurnClock(1), 1, "inv", 1, RevertClock(1))
        val acp = TurnControl.AcpAwaitEvent(
            "wait:42", scope.epoch, wait.awaitId, scope.leaseId, scope.turnClock, scope.promptSeq,
            EventOutcome.DeliveryFailed("example"),
        )
        for (proof in listOf(null, scope)) {
            val entry = QueuedControlEntry.Valid("token", 0, acp, proof)
            suspend fun evidence(mode: EventWaitMode, candidate: QueuedControlEntry.Valid) = inspectUnconsumedWaitEvidence(
                wait.copy(mode = mode), { RawControlsSnapshot(1L, listOf(candidate)) }, { false }, { null },
            )
            assertEquals(OrphanWaitEvidence.StillInQueueOrAdmitted, evidence(EventWaitMode.Acp, entry))
            assertEquals(OrphanWaitEvidence.Uncertain, evidence(EventWaitMode.Builtin, entry))
            assertEquals(OrphanWaitEvidence.Uncertain, evidence(EventWaitMode.Acp, entry.copy(control = acp.copy(awaitId = AwaitId(43)))))
        }
    }

    test("empty queue remains uncertain with expired, original or retry admission") {
        for (admission in listOf(null, "wait:42", "wait-retry:42:99")) {
            val checked = mutableListOf<String>()
            val evidence = inspectUnconsumedWaitEvidence(
                wait, { RawControlsSnapshot(1L, emptyList()) }, { checked.add(it); it == admission }, { 99L },
            )
            assertEquals(OrphanWaitEvidence.Uncertain, evidence)
            if (admission != null) assertContains(checked, admission)
        }
    }

    test("version drift invalidates even a matching queue entry") {
        var version = 1L
        val evidence = inspectUnconsumedWaitEvidence(
            wait, { RawControlsSnapshot(version++, listOf(queued("wait:42"))) }, { false }, { null },
        )
        assertEquals(OrphanWaitEvidence.Uncertain, evidence)
    }

    test("corrupt matching metadata cannot prove delivery") {
        val bad = QueuedControlEntry.Corrupted("bad", 0, "invalid", "wait:42", wait.awaitId)
        val evidence = inspectUnconsumedWaitEvidence(
            wait, { RawControlsSnapshot(1L, listOf(bad)) }, { false }, { null },
        )
        assertEquals(OrphanWaitEvidence.Uncertain, evidence)
    }

    test("both uncertain and dead-lettered waits alert with delivery context") {
        val uncertain = assertNotNull(formatUnconsumedWaitAlert(wait.copy(diagnosticReason = "Uncertain")))
        assertContains(uncertain, "orphaned or uncertain delivery")
        assertContains(uncertain, "deadLetterError=null")
        assertContains(uncertain, "diagnosticReason=Uncertain")
        val dead = assertNotNull(formatUnconsumedWaitAlert(
            wait.copy(hasRetryIssued = true, deadLetterError = "WAIT_DELIVERY_UNRESOLVED"),
        ))
        assertContains(dead, "dead-lettered outbox")
        assertContains(dead, "hasRetryIssued=true")
        assertContains(dead, "deadLetterError=WAIT_DELIVERY_UNRESOLVED")
        for (message in listOf(uncertain, dead)) {
            assertContains(message, "awaitId=42")
            assertContains(message, "agentId=7")
            assertContains(message, "mode=builtin")
        }
        assertNull(formatUnconsumedWaitAlert(wait.copy(hasLiveOutboxRow = true)))
    }
}
