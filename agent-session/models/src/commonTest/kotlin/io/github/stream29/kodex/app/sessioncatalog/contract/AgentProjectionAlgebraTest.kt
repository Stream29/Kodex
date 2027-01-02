package io.github.stream29.kodex.app.sessioncatalog.contract

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.LiveCancelReason
import io.github.stream29.kodex.agentturn.contract.LiveTurnPhase
import io.github.stream29.kodex.agentturn.contract.LiveTurnState
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnStream
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.UserId
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

private fun expectedDurableJoin(
    current: DurableAgentState,
    incoming: DurableAgentState,
): Pair<DurableAgentState?, AgentProjectionRejection.DurableVersionConflict?> = when {
    current.durableVersion < incoming.durableVersion -> incoming to null
    current.durableVersion > incoming.durableVersion -> current to null
    current == incoming -> current to null
    else -> null to AgentProjectionRejection.DurableVersionConflict(current.durableVersion)
}

private fun expectedLiveJoin(
    current: LiveTurnState,
    incoming: LiveTurnState,
): Pair<LiveTurnState?, AgentProjectionRejection.LiveVersionConflict?> {
    val clockCmp = current.turnClock.value.compareTo(incoming.turnClock.value)
    val cmp = if (clockCmp != 0) clockCmp else current.phaseSeq.compareTo(incoming.phaseSeq)
    return when {
        cmp < 0 -> incoming to null
        cmp > 0 -> current to null
        current == incoming -> current to null
        else -> null to AgentProjectionRejection.LiveVersionConflict(current.turnClock, current.phaseSeq)
    }
}

val agentProjectionAlgebraTest by testSuite {
    val tenant1 = TenantId("00000000-0000-0000-0000-000000000001")
    val tenant2 = TenantId("00000000-0000-0000-0000-000000000002")
    val user1 = UserId("10000000-0000-0000-0000-000000000001")
    val user2 = UserId("10000000-0000-0000-0000-000000000002")
    val rootId = AgentId(1)
    val childId = AgentId(2)
    val grandchildId = AgentId(3)
    val otherRootId = AgentId(9)
    val rootIdentity = AgentIdentity(tenant1, user1, rootId, rootId, parentAgentId = null)
    val childIdentity = AgentIdentity(tenant1, user1, childId, rootId, parentAgentId = rootId)
    val grandchildIdentity = AgentIdentity(tenant1, user1, grandchildId, rootId, parentAgentId = childId)

    val t1 = Instant.parse("2026-12-28T00:00:01Z")
    val t2 = Instant.parse("2026-12-28T00:00:02Z")
    val t3 = Instant.parse("2026-12-28T00:00:03Z")
    val cwd1 = AgentCwd("env-1", "/repo-a")
    val cwd2 = AgentCwd("env-2", "/repo-b")
    val responsesRef = RunnerRef(SessionRunnerKind.Responses, clientConfigId = null)
    val acpRef = RunnerRef(SessionRunnerKind.Acp, clientConfigId = "acp-1")

    fun rootDurable(
        identity: AgentIdentity = rootIdentity,
        version: Long = InitialDurableVersion,
        head: TimelineHead = TimelineHead(RevertClock(0L), 1L),
        phase: DurablePhase = DurablePhase.CompletedSuccess,
        hasPendingAsk: Boolean = false,
        name: String? = "alpha",
        cwd: AgentCwd = cwd1,
        runnerRef: RunnerRef = responsesRef,
        createdAt: Instant? = t1,
        updatedAt: Instant? = t1,
        activityAt: Instant? = t1,
        lifecycle: SessionLifecycle? = SessionLifecycle.Active,
        childCount: Long = 0L,
    ) = DurableAgentState(
        identity = identity,
        durableVersion = version,
        head = head,
        durablePhase = phase,
        hasPendingAsk = hasPendingAsk,
        name = name,
        cwd = cwd,
        runnerRef = runnerRef,
        createdAt = createdAt,
        updatedAt = updatedAt,
        activityAt = activityAt,
        lifecycle = lifecycle,
        childCount = childCount,
    )

    test("DurablePhase preserves the ten-value domain, error flags, and nine-value legacy folding") {
        val expectedTable = listOf(
            Triple(DurablePhase.Empty, "empty", "empty"),
            Triple(DurablePhase.UserMessage, "user_message", "user_message"),
            Triple(DurablePhase.AssistantCommentary, "assistant_commentary", "assistant_commentary"),
            Triple(DurablePhase.CompletedSuccess, "completed_success", "completed_success"),
            Triple(DurablePhase.CompletedFailure, "completed_failure", "error"),
            Triple(DurablePhase.CompletedCancelled, "completed_cancelled", "error"),
            Triple(DurablePhase.ToolPending, "tool_pending", "tool_pending"),
            Triple(DurablePhase.AwaitPending, "await_pending", "await_pending"),
            Triple(DurablePhase.ToolCompleted, "tool_completed", "tool_completed"),
            Triple(DurablePhase.Resuming, "resuming", "resuming"),
        )
        assertEquals(10, DurablePhase.entries.size)
        assertEquals(expectedTable.map { it.first }, DurablePhase.entries)
        assertEquals(9, expectedTable.map { it.third }.toSet().size)
        for ((phase, wire, legacy) in expectedTable) {
            assertEquals(wire, phase.wireName)
            assertEquals(phase, DurablePhase.fromWireName(wire))
            assertEquals(legacy, phase.legacyCatalogFrontier)
            assertEquals(
                phase == DurablePhase.CompletedFailure || phase == DurablePhase.CompletedCancelled,
                phase.hasError,
            )
            assertEquals(phase == DurablePhase.AwaitPending, phase.awaitingEvent)
            assertEquals(
                phase == DurablePhase.CompletedSuccess ||
                    phase == DurablePhase.CompletedFailure ||
                    phase == DurablePhase.CompletedCancelled,
                phase.isCompleted,
            )
        }
        assertFailsWith<IllegalArgumentException> { DurablePhase.fromWireName("error") }
        assertFailsWith<IllegalArgumentException> { DurablePhase.fromWireName("unknown") }
    }

    test("identity, runner ref, and durable invariants enforce exact valid domains") {
        assertTrue(rootIdentity.isRoot)
        assertFalse(childIdentity.isRoot)
        assertFalse(grandchildIdentity.isRoot)
        assertFailsWith<IllegalArgumentException> { AgentIdentity(tenant1, user1, rootId, otherRootId, parentAgentId = null) }
        assertFailsWith<IllegalArgumentException> { AgentIdentity(tenant1, user1, childId, rootId, parentAgentId = childId) }
        assertFailsWith<IllegalArgumentException> { AgentIdentity(tenant1, user1, childId, childId, parentAgentId = rootId) }

        assertEquals(acpRef, RunnerRef(SessionRunnerKind.Acp, "acp-1"))
        assertFailsWith<IllegalArgumentException> { RunnerRef(SessionRunnerKind.Acp, null) }
        assertFailsWith<IllegalArgumentException> { RunnerRef(SessionRunnerKind.Acp, " ") }
        assertFailsWith<IllegalArgumentException> { RunnerRef(SessionRunnerKind.Responses, "acp-1") }
        assertFailsWith<IllegalArgumentException> { RunnerRef(SessionRunnerKind.Gemini, "acp-1") }

        val emptyHead = TimelineHead(RevertClock(0L), 0L)
        val emptyRoot = rootDurable(head = emptyHead, phase = DurablePhase.Empty, hasPendingAsk = false, activityAt = null)
        assertEquals(DurablePhase.Empty, emptyRoot.durablePhase)
        assertFailsWith<IllegalArgumentException> { rootDurable(version = 0L) }
        assertFailsWith<IllegalArgumentException> { rootDurable(childCount = -1L) }
        assertFailsWith<IllegalArgumentException> { rootDurable(lifecycle = null) }
        assertFailsWith<IllegalArgumentException> { rootDurable(identity = childIdentity, lifecycle = SessionLifecycle.Active) }
        assertFailsWith<IllegalArgumentException> { rootDurable(head = emptyHead, phase = DurablePhase.ToolCompleted, activityAt = null) }
        assertFailsWith<IllegalArgumentException> { rootDurable(head = emptyHead, phase = DurablePhase.Empty, hasPendingAsk = true, activityAt = null) }
        assertFailsWith<IllegalArgumentException> { rootDurable(head = emptyHead, phase = DurablePhase.Empty, activityAt = t1) }

        val pendingOutsideAwait = rootDurable(phase = DurablePhase.ToolPending, hasPendingAsk = true, activityAt = t2, updatedAt = t3)
        assertTrue(pendingOutsideAwait.hasPendingAsk)
        assertFalse(pendingOutsideAwait.awaitingEvent)
        assertEquals(t2, pendingOutsideAwait.activityAt)
        assertEquals(t3, pendingOutsideAwait.updatedAt)
    }

    test("durable version advances monotonically once per fact change, stays idempotent, and exhausts without wrap") {
        assertEquals(1L, InitialDurableVersion)
        assertEquals(2L, nextDurableVersionOrNull(1L))
        assertEquals(Long.MAX_VALUE, nextDurableVersionOrNull(Long.MAX_VALUE - 1L))
        assertNull(nextDurableVersionOrNull(Long.MAX_VALUE))
        for (bad in listOf(0L, -1L, Long.MIN_VALUE)) {
            assertFailsWith<IllegalArgumentException> { nextDurableVersionOrNull(bad) }
        }

        val base = rootDurable(version = 4L)
        assertTrue(base.hasSameDurableFacts(base.copy(durableVersion = 99L)))
        assertEquals(DurableVersionAdvance.Unchanged(base), base.advanceTo(base.copy(durableVersion = 99L)))

        val renamed = base.copy(durableVersion = 1L, name = "beta", updatedAt = t2)
        val renamedResult = assertIs<DurableVersionAdvance.Advanced>(base.advanceTo(renamed))
        assertEquals(5L, renamedResult.state.durableVersion)
        assertEquals(base.activityAt, renamedResult.state.activityAt)
        assertEquals("beta", renamedResult.state.name)

        val singleFactVariants = listOf(
            base.copy(head = TimelineHead(RevertClock(1L), 1L)),
            base.copy(durablePhase = DurablePhase.CompletedCancelled),
            base.copy(hasPendingAsk = true),
            base.copy(name = "renamed-only"),
            base.copy(cwd = cwd2),
            base.copy(runnerRef = acpRef),
            base.copy(createdAt = t2),
            base.copy(updatedAt = t2),
            base.copy(activityAt = t2),
            base.copy(lifecycle = SessionLifecycle.Archived(t3)),
            base.copy(childCount = 1L),
        )
        for (variant in singleFactVariants) {
            assertFalse(base.hasSameDurableFacts(variant))
            val adv = assertIs<DurableVersionAdvance.Advanced>(base.advanceTo(variant.copy(durableVersion = Long.MAX_VALUE)))
            assertEquals(5L, adv.state.durableVersion)
        }

        val atLimit = base.copy(durableVersion = Long.MAX_VALUE)
        assertEquals(DurableVersionAdvance.Unchanged(atLimit), atLimit.advanceTo(base.copy(durableVersion = 1L)))
        for (variant in singleFactVariants) {
            assertEquals(DurableVersionAdvance.GenerationExhausted, atLimit.advanceTo(variant))
        }

        val childSameFacts = rootDurable(identity = childIdentity, lifecycle = null)
        assertFalse(base.hasSameDurableFacts(childSameFacts))
        assertFailsWith<IllegalArgumentException> { base.advanceTo(childSameFacts) }
    }

    test("identity mismatch is rejected across all five identity fields on compose and merge") {
        val baseD = rootDurable(identity = childIdentity, lifecycle = null, version = 2L)
        val baseL = LiveTurnState.Idle(TurnClock(1L))
        val baseP = assertIs<AgentProjectionMergeResult.Accepted>(
            composeAgentProjection(baseD, IdentifiedLiveTurnState(childIdentity, baseL)),
        ).projection

        val mismatchedIdentities = listOf(
            childIdentity.copy(tenantId = tenant2),
            childIdentity.copy(ownerUserId = user2),
            childIdentity.copy(agentId = AgentId(4)),
            childIdentity.copy(rootAgentId = otherRootId),
            childIdentity.copy(parentAgentId = otherRootId),
        )
        for (other in mismatchedIdentities) {
            val expectedErr = AgentProjectionRejection.IdentityMismatch(expected = childIdentity, actual = other)
            assertTrue(expectedErr.requiresRebuild)
            assertEquals(
                AgentProjectionMergeResult.Rejected(expectedErr),
                composeAgentProjection(baseD, IdentifiedLiveTurnState(other, baseL)),
            )
            assertEquals(
                AgentProjectionMergeResult.Rejected(expectedErr),
                baseP.mergeLive(IdentifiedLiveTurnState(other, baseL)),
            )
            val otherD = baseD.copy(identity = other)
            assertEquals(
                AgentProjectionMergeResult.Rejected(expectedErr),
                baseP.mergeDurable(otherD),
            )
            val otherP = assertIs<AgentProjectionMergeResult.Accepted>(
                composeAgentProjection(otherD, IdentifiedLiveTurnState(other, baseL)),
            ).projection
            assertEquals(AgentProjectionMergeResult.Rejected(expectedErr), baseP.merge(otherP))
        }
    }

    test("projection merges D and L independently, rejects conflicts atomically, and enforces displayRunning truth table") {
        val leaseA = TurnLeaseId("lease-a")
        val leaseB = TurnLeaseId("lease-b")
        val k5 = TurnClock(5L)
        val k6 = TurnClock(6L)
        val kMax = TurnClock(Long.MAX_VALUE)
        val streamK5 = TurnStream(RevertClock(0L), k5, "flow-1", 0L)

        val d1 = rootDurable(version = 1L, phase = DurablePhase.UserMessage)
        val d2a = rootDurable(version = 2L, phase = DurablePhase.CompletedFailure, name = "a")
        val d2b = rootDurable(version = 2L, phase = DurablePhase.CompletedCancelled, name = "b")
        val dMax = rootDurable(version = Long.MAX_VALUE, phase = DurablePhase.AwaitPending)

        val l5a0 = LiveTurnState.Active(k5, 0L, leaseA, LiveTurnPhase.Running)
        val l5b0 = LiveTurnState.Active(k5, 0L, leaseB, LiveTurnPhase.Running)
        val l5c1 = LiveTurnState.Active(k5, 1L, leaseA, LiveTurnPhase.Cancelling(LiveCancelReason.Cancelled))
        val l5c2 = LiveTurnState.Active(k5, 2L, leaseB, LiveTurnPhase.Cancelling(LiveCancelReason.Cancelled))
        val l5c2Fail = LiveTurnState.Active(k5, 2L, leaseB, LiveTurnPhase.Cancelling(LiveCancelReason.Failed))
        val l5Req = LiveTurnState.Active(k5, 1L, leaseA, LiveTurnPhase.RequestLlm, streamRef = streamK5)
        val l5Idle = LiveTurnState.Idle(k5)
        val l6a0 = LiveTurnState.Active(k6, 0L, leaseA, LiveTurnPhase.Running)
        val lMaxIdle = LiveTurnState.Idle(kMax)

        fun compose(d: DurableAgentState, l: LiveTurnState): AgentProjection =
            assertIs<AgentProjectionMergeResult.Accepted>(
                composeAgentProjection(d, IdentifiedLiveTurnState(rootIdentity, l)),
            ).projection

        val pLeft = compose(d2a, l5c1)
        val pRight = compose(d1, l6a0)
        val crossMergedLR = assertIs<AgentProjectionMergeResult.Accepted>(pLeft.merge(pRight)).projection
        val crossMergedRL = assertIs<AgentProjectionMergeResult.Accepted>(pRight.merge(pLeft)).projection
        assertEquals(d2a, crossMergedLR.durable)
        assertEquals(l6a0, crossMergedLR.live)
        assertEquals(crossMergedLR, crossMergedRL)

        assertEquals(
            compose(d2a, l5Idle),
            assertIs<AgentProjectionMergeResult.Accepted>(compose(d1, l5Idle).merge(compose(d2a, l5c2))).projection,
        )
        assertEquals(
            compose(d2a, l6a0),
            assertIs<AgentProjectionMergeResult.Accepted>(compose(d2a, l5Idle).merge(compose(d2a, l6a0))).projection,
        )
        assertEquals(
            compose(d2a, l5a0),
            assertIs<AgentProjectionMergeResult.Accepted>(compose(d1, l5a0).mergeDurable(d2a)).projection,
        )
        assertEquals(
            compose(d2a, l5a0),
            assertIs<AgentProjectionMergeResult.Accepted>(compose(d2a, l5a0).mergeDurable(d1)).projection,
        )
        assertEquals(
            compose(d2a, l5a0),
            assertIs<AgentProjectionMergeResult.Accepted>(compose(d2a, l5a0).mergeDurable(d2a)).projection,
        )
        assertEquals(
            compose(d1, l5c1),
            assertIs<AgentProjectionMergeResult.Accepted>(compose(d1, l5a0).mergeLive(IdentifiedLiveTurnState(rootIdentity, l5c1))).projection,
        )
        assertEquals(
            compose(d1, l5c1),
            assertIs<AgentProjectionMergeResult.Accepted>(compose(d1, l5c1).mergeLive(IdentifiedLiveTurnState(rootIdentity, l5a0))).projection,
        )
        assertEquals(
            compose(d1, l5c1),
            assertIs<AgentProjectionMergeResult.Accepted>(compose(d1, l5c1).mergeLive(IdentifiedLiveTurnState(rootIdentity, l5c1))).projection,
        )
        assertEquals(
            AgentProjectionMergeResult.Rejected(AgentProjectionRejection.DurableVersionConflict(2L)),
            compose(d2a, l5Idle).mergeDurable(d2b),
        )
        assertEquals(
            AgentProjectionMergeResult.Rejected(AgentProjectionRejection.LiveVersionConflict(k5, 0L)),
            compose(d1, l5a0).mergeLive(IdentifiedLiveTurnState(rootIdentity, l5b0)),
        )
        val bothConflict = assertIs<AgentProjectionMergeResult.Rejected>(
            compose(d2a, l5c2).merge(compose(d2b, l5c2Fail)),
        ).rejection
        assertEquals(AgentProjectionRejection.BothVersionsConflict(2L, k5, 2L), bothConflict)
        assertTrue(bothConflict.requiresRebuild)

        val grid = listOf(
            compose(d1, l5a0),
            compose(d1, l5b0),
            compose(d1, l5Req),
            compose(d2a, l5c1),
            compose(d2b, l5c2),
            compose(d2a, l5c2Fail),
            compose(d2a, l5Idle),
            compose(dMax, l6a0),
            compose(dMax, lMaxIdle),
        )
        for (a in grid) {
            assertEquals(AgentProjectionMergeResult.Accepted(a), a.merge(a))
            assertEquals(a.durable.identity, a.identity)
            assertEquals(a.durable.head, a.head)
            for (b in grid) {
                val (dWin, dErr) = expectedDurableJoin(a.durable, b.durable)
                val (lWin, lErr) = expectedLiveJoin(a.live, b.live)
                val actual = a.merge(b)
                when {
                    dErr != null && lErr != null -> {
                        val rej = assertIs<AgentProjectionMergeResult.Rejected>(actual).rejection
                        assertEquals(AgentProjectionRejection.BothVersionsConflict(dErr.version, lErr.turnClock, lErr.phaseSeq), rej)
                        assertTrue(rej.requiresRebuild)
                    }
                    dErr != null -> assertEquals(AgentProjectionMergeResult.Rejected(dErr), actual)
                    lErr != null -> assertEquals(AgentProjectionMergeResult.Rejected(lErr), actual)
                    else -> {
                        val merged = assertIs<AgentProjectionMergeResult.Accepted>(actual).projection
                        assertEquals(dWin, merged.durable)
                        assertEquals(lWin, merged.live)
                        assertEquals(actual, b.merge(a))
                    }
                }
            }
        }

        val chain = listOf(
            compose(d1, l5a0),
            compose(d1, l5c1),
            compose(d2a, l5c2),
            compose(d2a, l5Idle),
            compose(dMax, l6a0),
            compose(dMax, lMaxIdle),
        )
        for (a in chain) {
            for (b in chain) {
                val ab = assertIs<AgentProjectionMergeResult.Accepted>(a.merge(b)).projection
                for (c in chain) {
                    val bc = assertIs<AgentProjectionMergeResult.Accepted>(b.merge(c)).projection
                    assertEquals(a.merge(bc), ab.merge(c))
                }
            }
        }

        val emptyHead = TimelineHead(RevertClock(0L), 0L)
        for (phase in DurablePhase.entries) {
            val durable = if (phase == DurablePhase.Empty) {
                rootDurable(head = emptyHead, phase = phase, activityAt = null)
            } else {
                rootDurable(phase = phase, hasPendingAsk = (phase != DurablePhase.AwaitPending))
            }
            assertEquals(phase == DurablePhase.AwaitPending, compose(durable, l5Idle).displayRunning)
            assertTrue(compose(durable, l5a0).displayRunning)
            assertTrue(compose(durable, l5c1).displayRunning)
        }
    }
}
