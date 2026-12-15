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
