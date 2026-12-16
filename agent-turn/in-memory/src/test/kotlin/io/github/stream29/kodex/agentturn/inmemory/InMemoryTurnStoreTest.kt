package io.github.stream29.kodex.agentturn.inmemory

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitId
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.*
import kotlinx.coroutines.flow.onEach
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.assertIs
import kotlin.test.assertNull
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ControlClaim
import io.github.stream29.kodex.agentturn.contract.ControlDeduplicationScope
import io.github.stream29.kodex.agentturn.contract.ControlSelection
import io.github.stream29.kodex.agentturn.contract.QueuedControlEntry
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnCancellingException
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnInvalidException
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnRecoveryPendingException
import io.github.stream29.kodex.agentturn.contract.TurnReleasePhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.test.TurnStoreContractTests
import io.github.stream29.kodex.agentturn.test.toDequeueCandidate
import io.github.stream29.kodex.openai.ContentItem
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private class FakeClock(var currentMs: Long = 1_000_000L) {
    fun now(): Long = currentMs
    fun advance(deltaMs: Long) {
        currentMs += deltaMs
    }
}

val inMemoryTurnStoreTest by testSuite(
    testConfig = TestConfig.testScope(isEnabled = false),
) {
    test("ACP tickets wake unchanged snapshots, reject stale attachments and preserve exact winners through handoff") {
        val clock = FakeClock()
        InMemoryTurnStore(nowMs = clock::now).use { store ->
            val agent = AgentId(501)
            val lease = TurnLeaseId("large")
            val big = 9_007_199_254_740_993L
            val epoch = RevertClock(Long.MAX_VALUE)
            val state = TurnState.Active(lease, TurnClock(big), TurnPhase.RequestLlm(), big)
            store.startTurn(agent, lease)
            assertTrue(store.transitionTurnState(agent, TurnState.Active(lease), state))
            assertNull(store.openAcpPromptScope(agent, state, 1, "id", big, epoch))
            val p = assertNotNull(store.openAcpPromptScope(agent, state, 0, "id", big, epoch))
            assertEquals(big + 1, p.promptSeq)
            assertNull(store.openAcpPromptScope(agent, state.copy(promptSeq = big + 1), 0, "next", big, epoch))
            val id = AwaitId(big)
            val ticket = AcpWaitTicket(big, big, "one")
            val next = AcpWaitTicket(big + 1, big + 1, "two")
            val event = TurnControl.AcpAwaitEvent("wait:$big", epoch, id, lease, p.turnClock, p.promptSeq,
                EventOutcome.DeliveryFailed("reason"), enqueuedAtEpochMs = big)
            suspend fun rejected(reason: AcpNotLiveReason) {
                assertEquals(AcpControlAdmission.NotLiveAwait(reason), store.enqueueAcpAwaitControl(agent, event))
            }
            rejected(AcpNotLiveReason.Unarmed)
            assertEquals(AcpWaitArmResult.Armed, store.armOrResumeAcpWait(agent, p, id, ticket, 5))
            clock.advance(4)
            assertEquals(AcpWaitArmResult.AlreadyLiveSameTicket, store.armOrResumeAcpWait(agent, p, id, ticket, 500))
            clock.advance(2)
            rejected(AcpNotLiveReason.PausedOrActiveExpired)
            assertEquals(AcpWaitPauseResult.Paused, store.pauseAcpWait(agent, p, id, ticket))
            assertEquals(AcpWaitHeartbeatResult.RejectedNotLive, store.heartbeatAcpWait(agent, p, id, ticket, 500))
            assertEquals(AcpWaitArmResult.RejectedStaleTicket, store.armOrResumeAcpWait(agent, p, id, ticket, 500))
            store.injectCorruptedControlForTest(agent, "bad")
            var first = true
            val snapshots = withTimeout(5_000) {
                store.subscribeControls(agent).onEach {
                    if (first) {
                        first = false
                        assertEquals(AcpWaitArmResult.Armed, store.armOrResumeAcpWait(agent, p, id, next, 500))
                    }
                }.take(2).toList()
            }
            assertEquals(listOf(ControlsSnapshot(1, emptyList()), ControlsSnapshot(1, emptyList())), snapshots)
            assertEquals(AcpWaitPauseResult.Superseded, store.pauseAcpWait(agent, p, id, ticket))
            assertEquals(AcpWaitRevokeResult.NotMatched, store.revokeAcpWait(agent, p, id, big, big))
            assertTrue(store.ackControl(agent, lease, "bad"))
            val loser = AwaitId(big + 1)
            assertEquals(AcpWaitRevokeResult.Revoked, store.revokeAcpWait(agent, p, loser))
            assertEquals(AcpWaitArmResult.RejectedRevoked, store.armOrResumeAcpWait(agent, p, loser, next, 500))
            assertEquals(AcpControlAdmission.NotLiveAwait(AcpNotLiveReason.RevokedOrScopeClosed),
                store.enqueueAcpAwaitControl(agent, event.copy(awaitId = loser)))
            store.enqueueControl(agent, TurnControl.Resume("prefix", RevertClock(big)))
            assertEquals(AcpControlAdmission.Accepted, store.enqueueAcpAwaitControl(agent, event))
            val snapshot = store.inspectControlsAndAcpScope(agent, p)
            assertEquals(setOf(id), snapshot.liveAwaitIds)
            val item = snapshot.controls.entries.last()
            suspend fun claim(raw: String) = store.tryClaimAcpAwaitWinner(
                agent, p, snapshot.controls.version, 1, raw, id, event.commandId,
            )
            assertIs<AcpWinnerClaimResult.Rejected>(claim(item.rawToken + " "))
            assertEquals(AcpWinnerClaimResult.Won(id), claim(item.rawToken))
            assertEquals(AcpWinnerClaimResult.AlreadyWinner(id), claim(item.rawToken))
            assertTrue(store.checkAcpWinnerStillValid(agent, p, id))
            assertEquals(AcpWaitPauseResult.AlreadyWinner, store.pauseAcpWait(agent, p, id, next))
            assertEquals(AcpWaitRevokeResult.ProtectedWinner, store.revokeAcpWait(agent, p, id))
            assertEquals(AcpWaitHeartbeatResult.AlreadyWinner, store.heartbeatAcpWait(agent, p, id, next, 10))
            val seal = AcpScopeArbitrationMode.SealWinner(p, id, event.commandId)
            assertEquals(AcpScopeArbitrationResult.SealedWinner(id, listOf(AcpClosableWait(p, loser))),
                store.arbitrateAcpPromptScope(agent, seal))
            val proof = assertIs<QueuedControlEntry.Valid>(store.listRawControlsWithVersion(agent).entries[1])
            assertEquals(p, proof.sealedScope)
            assertEquals(item.rawToken, TurnControlJson.parseToJsonElement(proof.rawToken).jsonObject.getValue("raw").jsonPrimitive.content)
            store.pruneControls(agent, RevertClock(big))
            store.releaseAndWake(agent, lease)
            clock.advance(10_001)
            assertTrue(store.wakeWatchdogWorkIfClaimed(store.claimExpiredWatchdog().single()))
            val newLease = TurnLeaseId("new")
            store.startTurn(agent, newLease)
            val head = assertNotNull(store.peekHeadEntry(agent, newLease)).toDequeueCandidate()
            assertEquals(p, head.sealedScope)
            assertEquals(proof.rawToken, head.rawToken)
            assertFalse(store.dequeueHead(agent, newLease, head))
            assertFalse(store.ackControl(agent, newLease, item.rawToken))
            assertTrue(store.ackControl(agent, newLease, proof.rawToken, head.version))
        }
    }

    test("ACP rechecks a resumed predecessor and consumes only the indexed winner proof") {
        val clock = FakeClock()
        InMemoryTurnStore(nowMs = clock::now).use { store ->
            val agent = AgentId(503)
            val lease = TurnLeaseId("resume")
            store.startTurn(agent, lease)
            val state = TurnState.Active(lease, TurnClock(1), TurnPhase.RequestLlm())
            assertTrue(store.transitionTurnState(agent, TurnState.Active(lease), state))
            val p = assertNotNull(store.openAcpPromptScope(agent, state, 0, "first", 1, RevertClock(1)))
            val ticket = AcpWaitTicket(1, 1, "a")
            val a = AwaitId(1)
            val b = AwaitId(2)
            for (id in listOf(a, b)) {
                val activeMs = if (id == a) 100L else 60_000L
                assertEquals(AcpWaitArmResult.Armed, store.armOrResumeAcpWait(agent, p, id, ticket, activeMs))
                val event = TurnControl.AcpAwaitEvent("wait:${id.value}", p.epoch, id, lease, p.turnClock, p.promptSeq,
                    EventOutcome.DeliveryFailed("no delivery"))
                assertEquals(AcpControlAdmission.Accepted, store.enqueueAcpAwaitControl(agent, event))
            }
            val recovery = AcpWaitTicket(1, 2, "recovered")
            assertEquals(AcpWaitPauseResult.Superseded, store.pauseAcpWait(agent, p, a, recovery))
            clock.advance(101)
            assertEquals(AcpWaitPauseResult.Paused, store.pauseAcpWait(agent, p, a, recovery))
            assertEquals(AcpWaitHeartbeatResult.RejectedNotLive, store.heartbeatAcpWait(agent, p, a, recovery, 500))
            assertEquals(AcpWaitArmResult.RejectedStaleTicket, store.armOrResumeAcpWait(agent, p, a, recovery, 500))
            val observed = store.inspectControlsAndAcpScope(agent, p)
            assertEquals(setOf(b), observed.liveAwaitIds)
            val q = observed.controls
            val next = AcpWaitTicket(2, 3, "resumed")
            assertEquals(AcpWaitArmResult.Armed, store.armOrResumeAcpWait(agent, p, a, next, 60_000))
            suspend fun claimB() = store.tryClaimAcpAwaitWinner(
                agent, p, q.version, 1, q.entries[1].rawToken, b, "wait:2", skippedPrecedingAwaitIds = setOf(a),
            )
            assertEquals(AcpWinnerClaimResult.Rejected("preceding_wait_became_live"), claimB())
            assertEquals(AcpWaitPauseResult.Paused, store.pauseAcpWait(agent, p, a, next))
            assertEquals(AcpWinnerClaimResult.Won(b), claimB())
            val won = store.inspectControlsAndAcpScope(agent, p)
            assertEquals(b, won.winnerAwaitId)
            assertEquals("wait:2", won.winnerCommandId)
            val seal = AcpScopeArbitrationMode.SealWinner(p, b, "wait:2")
            assertIs<AcpScopeArbitrationResult.SealedWinner>(store.arbitrateAcpPromptScope(agent, seal))
            val sealed = store.listRawControlsWithVersion(agent)
            val proof = sealed.entries[1].rawToken
            assertFalse(store.ackControl(agent, lease, proof, sealed.version, 0))
            assertFalse(store.ackControl(agent, lease, proof, q.version, 1))
            assertTrue(store.ackControl(agent, lease, proof, sealed.version, 1))
            assertEquals(q.entries.first().rawToken, store.listRawControlsWithVersion(agent).entries.single().rawToken)
            assertEquals(AcpWaitRevokeResult.NotMatched, store.revokeAcpWait(agent, p, b))
            assertNull(store.inspectControlsAndAcpScope(agent, p).winnerCommandId)
            assertIs<AcpScopeArbitrationResult.SealedEmpty>(
                store.arbitrateAcpPromptScope(agent, AcpScopeArbitrationMode.RecoverStaleScope(p)))
            assertIs<AcpScopeArbitrationResult.CannotSealWinner>(store.arbitrateAcpPromptScope(agent, seal))
            assertEquals(1, store.ackTerminatedAcpControls(agent, lease, setOf(a)))
            assertEquals(AcpWaitRevokeResult.NotMatched, store.revokeAcpWait(agent, p, a))
        }
    }

    test("ACP stale recovery never preempts active scopes; explicit termination blocks sealing") {
        InMemoryTurnStore().use { store ->
            val agent = AgentId(502)
            val lease = TurnLeaseId("recover")
            store.startTurn(agent, lease)
            val state = TurnState.Active(lease, TurnClock(1), TurnPhase.RequestLlm())
            assertTrue(store.transitionTurnState(agent, TurnState.Active(lease), state))
            val p = assertNotNull(store.openAcpPromptScope(agent, state, 0, "first", 1, RevertClock(1)))
            val recover = AcpScopeArbitrationMode.RecoverStaleScope(p, setOf(AwaitId(4)))
            assertEquals(AcpScopeArbitrationResult.StillActive, store.arbitrateAcpPromptScope(agent, recover))
            assertIs<AcpScopeArbitrationResult.SealedEmpty>(store.arbitrateAcpPromptScope(agent, AcpScopeArbitrationMode.ForbidNewSeal()))
            assertIs<AcpScopeArbitrationResult.CannotSealWinner>(store.arbitrateAcpPromptScope(agent,
                AcpScopeArbitrationMode.SealWinner(p, AwaitId(4), "wait:4")))
            val second = assertNotNull(store.openAcpPromptScope(agent, state.copy(promptSeq = 1), 0, "next", 2, p.epoch))
            assertTrue(store.finishTurnIfIdle(agent, lease))
            assertEquals(AcpScopeArbitrationResult.SealedEmpty(listOf(AcpClosableWait(second, AwaitId(4)))),
                store.arbitrateAcpPromptScope(agent, recover.copy(scope = second)))
        }
    }

    test("active lease snapshot matches per-agent observations at the deadline") {
        val clock = FakeClock()
        InMemoryTurnStore(nowMs = clock::now).use { store ->
            val ids = (1..1_000).map(::AgentId)
            val expired = ids.first()
            val running = ids.last()
            val lease = TurnLeaseId("lease")
            val deadline = store.startTurn(expired, lease).deadlineEpochMs
            clock.advance(1)
            store.startTurn(running, lease)
            store.signalCancel(running, lease)
            clock.currentMs = deadline
            assertEquals(setOf(running), ids.filter { store.getTurnState(it) is TurnState.Active }.toSet())
            assertEquals(setOf(running), store.listActiveAgents())
            assertEquals(setOf(running), store.listActiveAgents(ids))
            assertEquals(emptySet(), store.listActiveAgents(listOf(expired)))
            assertEquals(emptySet(), store.listActiveAgents(emptyList()))
        }
    }

    test("fingerprint deduplication ignores queue observations and survives dequeue") {
        InMemoryTurnStore().use { TurnStoreContractTests.testAdmissionFingerprint(it) }
    }

    test("fingerprint deduplication expires") {
        val clock = FakeClock()
        val dedupTtl = 1_000L
        InMemoryTurnStore(nowMs = clock::now, dedupTtlMs = dedupTtl).use {
            TurnStoreContractTests.testDeduplicationExpires(it, dedupTtl, clock::advance)
        }
    }

    test("dequeue checks lease, selected command and version; only one contender wins") {
        InMemoryTurnStore().use { TurnStoreContractTests.testDequeueCas(it) }
    }

    test("Resume bypasses a leading Steer prefix but cannot cross a blocking control") {
        InMemoryTurnStore().use { TurnStoreContractTests.testResumeBehindSteers(it) }
    }

    test("Resume bypasses AwaitTimeout followed by Steer") {
        assertResumeBypassesMixedPrefix(awaitTimeoutFirst = true)
    }

    test("Resume bypasses Steer followed by AwaitTimeout") {
        assertResumeBypassesMixedPrefix(awaitTimeoutFirst = false)
    }

    test("Stop parks the FIFO without moving or restoring commands") {
        InMemoryTurnStore().use { TurnStoreContractTests.testPureStop(it) }
    }

    test("controls subscription preserves the version across an observation gap") {
        InMemoryTurnStore().use { TurnStoreContractTests.testVersionedControls(it) }
    }

    test("prune is one versioned mutation and keeps admission fingerprints") {
        InMemoryTurnStore().use { TurnStoreContractTests.testPruneControls(it) }
    }

    test("TurnState CAS fences lease, phase and durable clock") {
        InMemoryTurnStore().use { TurnStoreContractTests.testTurnStateCas(it) }
    }

    test("Head merges monotonically by revert clock and index") {
        InMemoryTurnStore().use { TurnStoreContractTests.testHeadMerge(it) }
    }

    test("Head delivery never regresses under reentrant publication") {
        coroutineScope {
            InMemoryTurnStore().use { store ->
                val agent = AgentId(17)
                val first = TimelineHead(RevertClock(1), 9)
                val second = TimelineHead(RevertClock(2), 0)
                val publisher = async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                    assertEquals(first, store.subscribeHead(agent).first())
                    store.publishHead(agent, second)
                }
                val observer = async(start = CoroutineStart.UNDISPATCHED) { store.subscribeHead(agent).toList() }
                store.publishHead(agent, first)
                publisher.await()
                store.close()
                assertEquals(second, observer.await().last())
            }
        }
    }

    test("TurnError delivers live without replay") {
        InMemoryTurnStore().use { TurnStoreContractTests.testLiveTurnErrors(it) }
    }

    test("lease is exclusive and heartbeat renews it") {
        val clock = FakeClock()
        InMemoryTurnStore(nowMs = clock::now).use {
            TurnStoreContractTests.testStartTurnAndHeartbeat(it, clock::advance)
        }
    }

    test("Watchdog fences expired claims, recovers and discards through the versioned FIFO") {
        val clock = FakeClock()
        InMemoryTurnStore(nowMs = clock::now).use {
            TurnStoreContractTests.testWatchdogRecovery(it, clock::advance)
        }
    }

    test("Watchdog preserves stopped work unless fresh admission supersedes the claim") {
        val clock = FakeClock()
        InMemoryTurnStore(nowMs = clock::now).use {
            TurnStoreContractTests.testStoppedWatchdogAndReadmission(it, clock::advance)
        }
    }

    test("Watchdog wakes tools-only ClearPending after Stop, but rejects Resume and bare wakeups") {
        val clock = FakeClock()
        var wakeups = 0L
        InMemoryTurnStore(nowMs = clock::now, onWakeup = { wakeups++ }).use {
            TurnStoreContractTests.testStoppedWatchdogClearPending(it, clock::advance) { wakeups }
        }
    }

    test("idle wakeups coalesce; duplicates and conflicts do not wake; Stop release wakes remaining work") {
        val clock = FakeClock()
        val wakes = mutableListOf<AgentId>()
        val agent = AgentId(1)
        val command = TurnControl.Resume("first")
        InMemoryTurnStore(nowMs = clock::now, onWakeup = { wakes.add(it) }).use { store ->
            assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, command))
            assertEquals(ControlAdmission.AlreadyAccepted, store.enqueueControl(agent, command))
            assertEquals(listOf(agent), wakes)
            store.clearPendingWakeup(agent)
            assertEquals(ControlAdmission.PayloadConflict, store.enqueueControl(agent, command.copy(targetEpoch = RevertClock(1))))
            assertEquals(listOf(agent), wakes, "conflict did not wake")
            assertEquals(ControlAdmission.AlreadyAccepted, store.enqueueControl(agent, command))
            assertEquals(listOf(agent), wakes, "an idempotent duplicate does not wake again")
            clock.advance(10_000L)
            assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, TurnControl.Resume("fresh")))
            assertEquals(2, wakes.size, "a fresh control wakes after marker expiry")

            val firstLease = store.startTurn(agent, TurnLeaseId("running")).leaseId
            assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, TurnControl.Resume("second")))
            assertEquals(2, wakes.size)
            assertEquals(TurnReleasePhase.Active, store.releaseAndWake(agent, firstLease))
            assertFailsWith<TurnInvalidException> { store.releaseAndWake(agent, firstLease) }
            assertEquals(3, wakes.size)

            val stopped = store.startTurn(agent, TurnLeaseId("stopped")).leaseId
            store.signalCancel(agent, stopped)
            assertFailsWith<TurnCancellingException> { store.releaseAndWake(agent, stopped, stopSettled = false) }
            assertEquals(TurnReleasePhase.Cancelling, store.releaseAndWake(agent, stopped, stopSettled = true))
            assertEquals(4, wakes.size, "Stop release wakes remaining queued work")
            assertEquals(listOf("first", "fresh", "second"), store.listControlsWithVersion(agent).commands.map { it.commandId })
            clock.advance(10_000L)
            val queuedOnly = store.claimExpiredWatchdog().single()
            assertEquals(null, queuedOnly.expiredTurn, "Stop release re-armed Watchdog for remaining queued work")
            assertFailsWith<TurnRecoveryPendingException> { store.startTurn(agent, TurnLeaseId("queued-claim")) }
            assertTrue(store.wakeWatchdogWorkIfClaimed(queuedOnly))

            val cleanup = store.startTurn(agent, TurnLeaseId("cleanup")).leaseId
            repeat(3) { assertTrue(store.dequeueHead(agent, cleanup, assertNotNull(store.peekHeadEntry(agent, cleanup)).toDequeueCandidate())) }
            assertTrue(store.finishTurnIfIdle(agent, cleanup))
            assertEquals(ControlAdmission.AlreadyAccepted, store.enqueueControl(agent, command))
            assertEquals(5, wakes.size, "a deduplicated retry does not wake an empty queue")
        }
    }

    test("Stop recovery restores only a matching missing FailTurn ahead of queued work") {
        val clock = FakeClock()
        InMemoryTurnStore(nowMs = clock::now, leaseTtlMs = 5_000L).use { store ->
            val agent = AgentId(124)
            val lease = store.startTurn(agent, TurnLeaseId("lost")).leaseId
            val fail = TurnControl.FailTurn("stop-recovery:lost", RevertClock(1), "cancel")
            val tail = TurnControl.Resume("tail")
            store.enqueueControl(agent, fail, ControlDeduplicationScope.System)
            val head = assertNotNull(store.peekHeadEntry(agent, lease))
            assertTrue(store.ackControl(agent, lease, head.entry.rawToken, head.version))
            store.enqueueControl(agent, tail)
            assertEquals(StopResult.Requested, store.signalCancel(agent, lease))
            clock.advance(5_001L)
            val claim = store.claimExpiredWatchdog().single()
            assertFalse(store.wakeWatchdogWorkIfClaimed(claim, fail.copy(message = "other")))
            assertEquals(listOf(tail), store.listControlsWithVersion(agent).commands)
            assertTrue(store.wakeWatchdogWorkIfClaimed(claim, fail))
            assertEquals(listOf(fail, tail), store.listControlsWithVersion(agent).commands)
            assertFalse(store.wakeWatchdogWorkIfClaimed(claim, fail))
        }
    }

    test("dequeueFailTurn verifies head non-destructively without mutating phase and ackControl removes after commit") {
        InMemoryTurnStore().use { store ->
            val agent = AgentId(3)
            val fail = TurnControl.FailTurn("fail-1", RevertClock(1), "Turn cancelled.")
            val steer = TurnControl.Steer("steer-1", events = listOf(StableUserMessage(listOf(ContentItem.InputText("next")))))
            assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, steer))
            assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, fail, ControlDeduplicationScope.System))

            val lease = store.startTurn(agent, TurnLeaseId("owner")).leaseId
            val claim = assertNotNull(store.peekHeadEntry(agent, lease)).toDequeueCandidate()
            assertEquals(fail, claim.control)
            // Non-FailTurn or wrong selection returns false without mutating phase or queue.
            assertFalse(store.dequeueFailTurn(agent, lease, ControlClaim(steer, claim.version, ControlSelection.Head)))
            assertEquals(TurnPhase.Running, (store.getTurnState(agent) as TurnState.Active).phase)

            // Non-destructive verification leaves FailTurn at head and keeps phase Running.
            assertTrue(store.dequeueFailTurn(agent, lease, claim))
            assertEquals(TurnPhase.Running, (store.getTurnState(agent) as TurnState.Active).phase)
            assertEquals(listOf(fail, steer), store.listControlsWithVersion(agent).commands)

            // Conditional ACK after durable commit removes only that exact element.
            assertTrue(store.ackControl(agent, lease, claim.rawToken))
            assertEquals(listOf(steer), store.listControlsWithVersion(agent).commands)

            // Non-owner lease is fenced with TurnInvalidException.
            assertFailsWith<TurnInvalidException> {
                store.dequeueFailTurn(agent, TurnLeaseId("other"), ControlClaim(fail, claim.version + 1, ControlSelection.Head))
            }
        }
    }

    test("releaseAndWake(Cancelling) requires stopSettled and preserves leading FailTurns across release and watchdog") {
        val clock = FakeClock()
        val wakes = mutableListOf<AgentId>()
        InMemoryTurnStore(nowMs = clock::now, onWakeup = { wakes += it }).use { store ->
            val agent = AgentId(4)
            val f1 = TurnControl.FailTurn("f1", RevertClock(1), "cancel-1")
            val steer = TurnControl.Steer("s1", events = listOf(StableUserMessage(listOf(ContentItem.InputText("after-stop")))))
            val lease1 = store.startTurn(agent, TurnLeaseId("l1")).leaseId
            assertEquals(StopResult.Requested, store.signalCancel(agent, lease1))
            store.enqueueControl(agent, steer)
            store.enqueueControl(agent, f1, ControlDeduplicationScope.System)

            assertFailsWith<TurnCancellingException> { store.releaseAndWake(agent, lease1, stopSettled = false) }
            assertEquals(TurnReleasePhase.Cancelling, store.releaseAndWake(agent, lease1, stopSettled = true))
            val afterRelease = store.listControlsWithVersion(agent)
            assertEquals(listOf(f1, steer), afterRelease.commands, "release must not pop leading FailTurn")
            assertEquals(listOf(agent), wakes)

            // Watchdog settled-stop path preserves FailTurn for worker PG verification + ACK and hands off cleanly.
            val lease2 = store.startTurn(agent, TurnLeaseId("l2")).leaseId
            assertEquals(StopResult.Requested, store.signalCancel(agent, lease2))
            clock.advance(5_001L)
            val entry = store.claimExpiredWatchdog().single()
            assertFailsWith<TurnRecoveryPendingException> { store.startTurn(agent, TurnLeaseId("blocked")) }
            assertTrue(store.wakeWatchdogWorkIfClaimed(entry, recovery = null))
            assertEquals(listOf(f1, steer), store.listControlsWithVersion(agent).commands)
            val lease3 = store.startTurn(agent, TurnLeaseId("l3")).leaseId
            val head = assertNotNull(store.peekHeadEntry(agent, lease3, allowCancellingForFailTurn = true))
            assertTrue(store.ackControl(agent, lease3, head.entry.rawToken))
            assertEquals(listOf(steer), store.listControlsWithVersion(agent).commands)
            assertEquals(TurnReleasePhase.Active, store.releaseAndWake(agent, lease3))
        }
    }

    test("BuiltinAwaitEvent bypasses ResumeBehindSteers, supports non-destructive peek/ack, and isolates corrupted head") {
        val clock = FakeClock()
        InMemoryTurnStore(nowMs = clock::now).use { store ->
            TurnStoreContractTests.testBuiltinAwaitNonDestructiveAndRelayWindow(store, clock::advance)

            val agent = AgentId(122)
            val epoch = RevertClock(1L)
            val awaitCmd = TurnControl.BuiltinAwaitEvent(
                commandId = "wait:42",
                targetEpoch = epoch,
                awaitId = AwaitId(42L),
                callId = "call-42",
                outcome = EventOutcome.TimedOut("await:42:timeout", Instant.fromEpochSeconds(1_700_000_000L)),
            )
            val resume = TurnControl.Resume("resume-behind-await", epoch)
            assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, awaitCmd, ControlDeduplicationScope.System))
            assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, resume))
            val lease = store.startTurn(agent, TurnLeaseId("bypass")).leaseId
            val bypassed = assertNotNull(store.peekHeadEntry(agent, lease, ControlSelection.ResumeBehindSteers)).toDequeueCandidate()
            assertEquals(resume, bypassed.control)
            assertTrue(store.dequeueHead(agent, lease, bypassed))

            // Inject a corrupted element at head and verify non-destructive isolation + conditional ACK.
            store.injectCorruptedControlForTest(agent, rawToken = "{broken-json", commandId = "wait:99", awaitId = AwaitId(99L))
            val peeked = assertNotNull(store.peekHeadEntry(agent, lease))
            val corrupted = assertNotNull(peeked.entry as? QueuedControlEntry.Corrupted)
            assertEquals("{broken-json", corrupted.rawToken)
            assertEquals(AwaitId(99L), corrupted.awaitId)
            assertTrue(store.ackControl(agent, lease, corrupted.rawToken))
            assertEquals(listOf(awaitCmd), store.listControlsWithVersion(agent).commands)
            assertEquals(TurnReleasePhase.Active, store.releaseAndWake(agent, lease))
        }
    }

    test("enqueueControl preserves Cancelling Watchdog claim and isolates Client vs System deduplication scopes") {
        val clock = FakeClock()
        val wakes = mutableListOf<AgentId>()
        InMemoryTurnStore(nowMs = clock::now, onWakeup = { wakes += it }).use { store ->
            val agent = AgentId(5)
            val lease = store.startTurn(agent, TurnLeaseId("stopping")).leaseId
            assertEquals(StopResult.Requested, store.signalCancel(agent, lease))
            clock.advance(5_001L)
            val claim = store.claimExpiredWatchdog().single()

            // Concurrent enqueueControl while Cancelling claim is active must preserve the claim & not wake yet.
            val steer = TurnControl.Steer("shared-id", events = listOf(StableUserMessage(listOf(ContentItem.InputText("hi")))))
            assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, steer, ControlDeduplicationScope.Client))
            assertTrue(wakes.isEmpty(), "Cancelling claim must not be superseded before Stop reconciliation")
            // Non-empty queue prevents removeWatchdogIfClaimed even after Stop.
            assertFalse(store.removeWatchdogIfClaimed(claim))

            // Same commandId in System scope does not conflict with Client scope.
            val fail = TurnControl.FailTurn("shared-id", RevertClock(1), "Turn cancelled.")
            assertTrue(store.wakeWatchdogWorkIfClaimed(claim, fail))
            assertEquals(listOf(fail, steer), store.listControlsWithVersion(agent).commands)
            assertEquals(listOf(agent), wakes)
            // Duplicate in Client scope is AlreadyAccepted; different payload in Client scope is PayloadConflict.
            assertEquals(ControlAdmission.AlreadyAccepted, store.enqueueControl(agent, steer, ControlDeduplicationScope.Client))
            assertEquals(
                ControlAdmission.PayloadConflict,
                store.enqueueControl(agent, TurnControl.Resume("shared-id"), ControlDeduplicationScope.Client),
            )
            // System scope retains its own fingerprint independently.
            assertEquals(ControlAdmission.AlreadyAccepted, store.enqueueControl(agent, fail, ControlDeduplicationScope.System))
        }
    }

    test("legacy unscoped admission fallback is read-only without extending TTL or guessing prefixes") {
        val clock = FakeClock()
        val wakes = mutableListOf<AgentId>()
        val legacyTtlMs = 2_000L
        InMemoryTurnStore(nowMs = clock::now, dedupTtlMs = 60_000L, onWakeup = { wakes += it }).use { store ->
            TurnStoreContractTests.testLegacyUnscopedAdmissionFallback(
                store = store,
                legacyTtlMs = legacyTtlMs,
                seedLegacyUnscoped = { agent, control, ttlMs -> store.seedLegacyUnscopedAdmission(agent, control, ttlMs) },
                readLegacyTtlMs = { agent, commandId -> store.legacyAdmissionRemainingTtlMs(agent, commandId) },
                hasScopedAdmission = { agent, scope, commandId -> store.hasScopedAdmission(agent, scope, commandId) },
                advanceMs = { ms -> clock.advance(ms) },
            )
            // Wakeups only happened after expiry when the 4 agents finally had fresh controls accepted.
            assertEquals(setOf(AgentId(117), AgentId(118), AgentId(119), AgentId(120)), wakes.toSet())
        }
    }

    test("close ends all subscriptions, is idempotent, and rejects further operations") {
        coroutineScope {
            val store = InMemoryTurnStore()
            val agent = AgentId(2)
            val collectors = listOf(
                async(start = CoroutineStart.UNDISPATCHED) { store.subscribeTurnState(agent).toList() },
                async(start = CoroutineStart.UNDISPATCHED) { store.subscribeControls(agent).toList() },
                async(start = CoroutineStart.UNDISPATCHED) { store.subscribeHead(agent).toList() },
                async(start = CoroutineStart.UNDISPATCHED) { store.subscribeTurnErrors().toList() },
            )
            store.close()
            store.close()
            withTimeout(5_000L) { collectors.forEach { it.await() } }
            assertFailsWith<IllegalStateException> { store.getTurnState(agent) }
            assertFailsWith<IllegalStateException> { store.startTurn(agent, TurnLeaseId("closed")) }
        }
    }

    test("subscribeTurnErrors uses bounded DROP_OLDEST capacity 16 for slow subscribers") {
        coroutineScope {
            InMemoryTurnStore().use { store ->
                val agent = AgentId(22)
                val releaseCollector = CompletableDeferred<Unit>()
                val firstSeen = CompletableDeferred<Unit>()
                val collector = async(start = CoroutineStart.UNDISPATCHED) {
                    val observed = mutableListOf<TurnError>()
                    store.subscribeTurnErrors().take(17).collect { event ->
                        assertEquals(agent, event.agentId)
                        observed += event.error
                        if (observed.size == 1) {
                            firstSeen.complete(Unit)
                            releaseCollector.await()
                        }
                    }
                    observed
                }
                store.publishTurnError(agent, TurnError("err-0", "turn", "CODE", "msg-0"))
                withTimeout(5_000L) { firstSeen.await() }
                for (i in 1..64) {
                    store.publishTurnError(agent, TurnError("err-$i", "turn", "CODE", "msg-$i"))
                }
                releaseCollector.complete(Unit)
                val collected = withTimeout(5_000L) { collector.await() }
                assertEquals(17, collected.size)
                assertEquals("err-0", collected.first().commandId)
                assertEquals((49..64).map { "err-$it" }, collected.drop(1).map { it.commandId })
            }
        }
    }
}

private suspend fun assertResumeBypassesMixedPrefix(awaitTimeoutFirst: Boolean) {
    InMemoryTurnStore().use { store ->
        val agent = AgentId(1)
        val lease = store.startTurn(agent, TurnLeaseId("mixed-prefix")).leaseId
        val timeout = TurnControl.AwaitTimeout("timeout", RevertClock(1L), "call-1")
        val steer = TurnControl.Steer(
            commandId = "steer",
            events = listOf(StableUserMessage(content = listOf(ContentItem.InputText("steer")))),
        )
        val prefix = if (awaitTimeoutFirst) listOf(timeout, steer) else listOf(steer, timeout)
        val resume = TurnControl.Resume("resume")
        val queue = prefix + resume
        for (control in queue) assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, control))

        val head = assertNotNull(store.peekHeadEntry(agent, lease)).toDequeueCandidate()
        assertEquals(prefix.first(), head.control)
        val bypass = assertNotNull(store.peekHeadEntry(agent, lease, ControlSelection.ResumeBehindSteers)).toDequeueCandidate()
        assertEquals(resume, bypass.control)
        assertEquals(queue, store.listControlsWithVersion(agent).commands)
        assertTrue(store.dequeueHead(agent, lease, bypass))
        assertEquals(prefix, store.listControlsWithVersion(agent).commands)
    }
}
