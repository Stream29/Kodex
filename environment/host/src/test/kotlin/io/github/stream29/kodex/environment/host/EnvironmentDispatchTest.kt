@file:OptIn(kotlin.time.ExperimentalTime::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.environment.host

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.env.protocol.AcpBinaryEncoding
import io.github.stream29.kodex.env.protocol.AcpBridgeCloseCause
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.DisconnectReason
import io.github.stream29.kodex.env.protocol.EnvironmentCallOutcome
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.NotDispatchedReason
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.github.stream29.kodex.env.protocol.StdioMcpSpec
import io.github.stream29.kodex.env.protocol.encodeAcpBinaryFrame
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.rpc.models.DirectoryQueryFailure
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject

private object NoopFrameSession : EnvironmentFrameSession {
    override suspend fun receive(): EnvironmentFrame? = null
    override suspend fun send(frame: EnvironmentFrame) = Unit
    override suspend fun sendControl(frame: EnvironmentControlFrame) = Unit
    override suspend fun awaitClose(): EnvironmentClose? = null
    override suspend fun close(reason: EnvironmentClose) = Unit
}

private fun registry() = EnvironmentChannel.SessionRegistry(Any(), { _, _, _ -> }, {})
private val tenantOwner = ResourceOwner.Tenant(TenantId("tenant"))

private fun session(phase: SessionPhase = SessionPhase.Live) = LiveAgentSession(
    EnvironmentId("env-model"), "tok", ConnectionGeneration(2), "/home", NoopFrameSession, tenantOwner, phase = phase,
)

// JVM coroutine stack recovery may rethrow a copy with the original as its cause.
private fun assertOriginal(expected: Throwable, actual: Throwable?) {
    if (actual === expected) return
    assertEquals(expected::class, checkNotNull(actual)::class)
    assertSame(expected, actual.cause)
}

// Extra state prevents stack recovery from copying the shared failure in the self-suppression case.
private class DispatchFailure(val stage: String) : IllegalStateException(stage)

val environmentDispatchTest by testSuite {
    test("only acknowledged submissions allow open; only proven non-dispatch excludes effects") {
        val generation = ConnectionGeneration(1)
        for (submission in CommandEnqueueResult.entries) {
            val state = submission.relayState(generation, { error("unexpected lookup") }) {
                """{"outcome":{"type":"cancelled","reason":"done"}}"""
            }
            assertEquals(submission != CommandEnqueueResult.NotDispatched, state.sideEffectsPossible)
            when (submission) {
                CommandEnqueueResult.Enqueued -> {
                    submission.requireAcpEnqueued()
                    assertEquals(RemoteCallState.CancelledByBackend("done"), state)
                }
                CommandEnqueueResult.NotDispatched -> assertIs<RemoteCallState.FailedNotDispatched>(state)
                CommandEnqueueResult.Unknown -> assertIs<RemoteCallState.FailedDisconnectedUnknownOutcome>(state)
            }
            if (submission != CommandEnqueueResult.Enqueued) assertFailsWith<IllegalStateException> {
                submission.requireAcpEnqueued()
            }
        }
        val offline = CommandEnqueueResult.Enqueued.relayState(generation, { error("unexpected lookup") }) { "offline" }
        assertFalse(offline.sideEffectsPossible)
        for (revoked in listOf(true, false)) {
            val lost = CommandEnqueueResult.Enqueued.relayState(generation, {
                relayDisconnect(revoked, { null }) { error("no generation") }
            }) { null }
            assertTrue(lost.sideEffectsPossible)
            assertEquals(
                if (revoked) DisconnectReason.EnvironmentRevoked else DisconnectReason.SocketClosed,
                assertIs<RemoteCallState.FailedDisconnectedUnknownOutcome>(lost).reason,
            )
        }
    }

    test("revocation takes precedence over supersession and lease loss") {
        for (revoked in listOf(true, false)) for (active in listOf(true, false)) for (current in listOf(true, false)) {
            val expected = when {
                revoked || !active -> DisconnectReason.EnvironmentRevoked
                !current -> DisconnectReason.GenerationSuperseded
                else -> DisconnectReason.SocketClosed
            }
            assertEquals(expected, relayDisconnect(revoked, { active }) { current }.reason)
        }
    }

    test("lost ownership stops dispatch after releasing capacity; unavailable authority cannot prove rejection") {
        for (owner in listOf(true, false)) for (timeout in listOf(true, false)) runTest {
            val budget = RelayByteBudget(1)
            val empty = RelayByteBudget.BudgetSnapshot(0, 0, 0)
            val cancelled = CompletableDeferred<Unit>()
            assertEquals(false, budget.processClaim(1, cancelled, { CommandClaim.LostOwner }) { error("lost owner") })
            assertEquals(empty, budget.snapshotForTest())
            val cause = DispatchFailure("authority")
            val disconnect = classifyWithin(100, owner, {
                if (timeout) assertIs<TimeoutCancellationException>(it) else assertOriginal(cause, it)
                it.message.orEmpty()
            }) {
                if (timeout) awaitCancellation() else throw cause
            }
            assertEquals(DisconnectReason.SocketClosed, disconnect.reason)
            assertTrue(CommandEnqueueResult.Enqueued.relayState(ConnectionGeneration(2), { disconnect }) { null }.sideEffectsPossible)
            val admission = launch(start = CoroutineStart.UNDISPATCHED) {
                budget.processClaim(1, cancelled, { CommandClaim.Claimed("payload") }) { awaitCancellation() }
            }
            assertEquals(1L, budget.snapshotForTest().usedBytes)
            admission.cancelAndJoin()
            assertEquals(empty, budget.snapshotForTest())
        }
    }

    test("detach partitions admitting, queued and sent keys and fences superseded writes") {
        for (reason in listOf(DisconnectReason.EnvironmentRevoked, DisconnectReason.HeartbeatTimeout, DisconnectReason.GenerationSuperseded)) {
            val live = session()
            val relay = Job()
            live.sessionJob = relay
            live.admittingRelayKeys.add("admitting")
            for (key in listOf("sent", "queued")) {
                val id = ExecutionCallId(key)
                val handle = PendingCallHandle(live, id, live.generation, relayKey = key)
                live.pendingCalls[id] = handle
                handle.deferred.invokeOnCompletion { assertTrue(relay.isCancelled) }
                live.outgoing.enqueuePriorityControl(EnvironmentControlFrame.DispatchCall(id, live.generation, operation = EnvironmentOperation.ProbeShells))
            }
            live.outgoing.pollControlForTest()
            val detached = checkNotNull(registry().detach(live, EnvironmentDisconnect(reason)))
            detached.settle(live) { _, _, first -> assertTrue(first) }
            assertTrue(live.pendingCalls.isEmpty() && live.admittingRelayKeys.isEmpty())
            if (reason == DisconnectReason.GenerationSuperseded) {
                assertTrue(detached.relayFailures.isEmpty())
                continue
            }
            assertEquals(setOf("sent", "queued", "admitting"), detached.relayFailures.map { it.first }.toSet())
            for ((key, failure) in detached.relayFailures) {
                val state = failure.reply().state(live.generation)
                assertEquals(key == "sent", state.sideEffectsPossible)
                if (key == "sent") {
                    assertEquals(reason, assertIs<RemoteCallState.FailedDisconnectedUnknownOutcome>(state).reason)
                    if (reason == DisconnectReason.EnvironmentRevoked) {
                        assertEquals(DirectoryQueryFailure.EnvironmentRevoked, RemoteExecutionResult.Failure(state, live.environmentId, "").directoryFailure())
                    }
                } else assertEquals(NotDispatchedReason.EnvironmentOffline, assertIs<RemoteCallState.FailedNotDispatched>(state).reason)
            }
        }
    }

    test("disconnect writes share a deadline and fail independently") {
        runTest {
            val replies = listOf("error", "slow", "other").map { it to RemoteCallState.FailedNotDispatched(NotDispatchedReason.EnvironmentOffline, "") }
            var finished = false
            withTimeoutOrNull(disconnectFlushTimeout(1_000)) {
                flushRelayFailures(replies, { key, _ ->
                    when (key) {
                        "error" -> error("write")
                        "slow" -> awaitCancellation()
                        else -> finished = true
                    }
                }) { _, _ -> }
            }
            assertTrue(finished)
            assertEquals(1_000L, testScheduler.currentTime)
        }
    }

    test("read faults back off, closed subscriptions recover, and cancellation polling continues without signals") {
        for (monitor in listOf(true, false)) runTest {
            val live = session()
            val budget = RelayByteBudget(1)
            val signals = Channel<Unit>(1)
            val polls = mutableListOf<Long>()
            val pump = launch {
                pollRelay(live, 1_000, monitor, withSubscription = { block ->
                    when (testScheduler.currentTime) {
                        0L -> block(Channel<Unit>(1).apply { close() })
                        600L -> error("subscription unavailable")
                        else -> block(signals)
                    }
                }, onFailure = {}) {
                    budget.withBytes(1) {
                        polls.add(testScheduler.currentTime)
                        if (polls.size == 1) error("read")
                    }
                    false
                }
            }
            runCurrent()
            assertEquals(RelayByteBudget.BudgetSnapshot(0, 0, 0), budget.snapshotForTest())
            advanceTimeBy(3_000)
            assertEquals(200L, polls[1])
            assertEquals(monitor, 600L in polls)
            assertTrue(polls.any { it >= 1_000 })
            pump.cancelAndJoin()
            assertEquals(RelayByteBudget.BudgetSnapshot(0, 0, 0), budget.snapshotForTest())
        }
    }

    test("frozen success retries until cancellation or deadline; only failed final seal retires the lease") {
        for (end in listOf("retry", "cancel", "lostAck", "fallback", "stalled", "unwritable")) runTest {
            val live = session()
            val success = RemoteCallState.Succeeded(EnvironmentOperationResult.FileDeleted(true))
            val frozen = Json.encodeToString(success.reply())
            val attempts = mutableListOf<Pair<Long, String>>()
            var retired = false
            val job = launch {
                commitRelayReply(live, frozen, testScheduler.timeSource, 800, 266, finish = { json ->
                    val now = testScheduler.currentTime
                    attempts.add(now to json)
                    when {
                        end == "stalled" && now == 0L -> awaitCancellation()
                        end == "unwritable" -> error("write unavailable")
                        end == "retry" && now > 0 -> Unit
                        now < 800 -> error("no acknowledgement")
                        else -> Unit
                    }
                }, report = {}) { retired = true }
            }
            runCurrent()
            if (end == "cancel") job.cancel()
            job.join()
            assertEquals(end == "unwritable", retired)
            assertEquals(0L, attempts.first().first)
            assertEquals(success, Json.decodeFromString<CallReply>(attempts.first().second).state(live.generation))
            assertTrue(attempts.all { (at, json) -> (at < 800) == (json == frozen) })
            assertTrue(attempts.zipWithNext().all { (a, b) -> b.first - a.first in 1L..2_000L })
            when (end) {
                "cancel" -> assertEquals(1, attempts.size)
                "retry" -> assertTrue(attempts.size > 1 && attempts.last().first < 800)
                else -> {
                    assertEquals(800L, attempts.last().first)
                    val fallback = Json.decodeFromString<CallReply>(attempts.last().second).state(live.generation)
                    assertEquals(DisconnectReason.SocketClosed, assertIs<RemoteCallState.FailedDisconnectedUnknownOutcome>(fallback).reason)
                }
            }
        }
    }

    test("RelayByteBudget enforces First-Fit admission, FIFO release grants, oversized exclusivity, and leak-free cancellation") {
        runTest {
            val mib = 1024L * 1024L
            val maxBytes = DefaultControlOutgoingMaxBytes
            val budget = RelayByteBudget(maxBytes)

            // 10 MiB active + 8 MiB waiting -> 1 KiB bypasses via First-Fit (no HOL blocking).
            val hold10 = CompletableDeferred<Unit>()
            val smallEntered = CompletableDeferred<Unit>()
            val largeEntered = CompletableDeferred<Unit>()
            val largeRelease = CompletableDeferred<Unit>()
            val largeSecondEntered = CompletableDeferred<Unit>()
            val job10 = launch(start = CoroutineStart.UNDISPATCHED) {
                budget.withBytes(10L * mib) { hold10.await() }
            }
            val job8 = launch(start = CoroutineStart.UNDISPATCHED) {
                budget.withBytes(8L * mib) {
                    largeEntered.complete(Unit)
                    largeRelease.await()
                }
            }
            val jobSmall = launch(start = CoroutineStart.UNDISPATCHED) {
                budget.withBytes(1024L) { smallEntered.complete(Unit) }
            }
            assertTrue(smallEntered.isCompleted)
            assertFalse(largeEntered.isCompleted)
            assertEquals(RelayByteBudget.BudgetSnapshot(activeCount = 1, usedBytes = 10L * mib, waiterCount = 1), budget.snapshotForTest())
            jobSmall.join()

            // Waiter 1 (8 MiB) blocks waiter 2 (10 MiB); release atomically grants waiter 1 in FIFO order.
            val job10Second = launch(start = CoroutineStart.UNDISPATCHED) {
                budget.withBytes(10L * mib) { largeSecondEntered.complete(Unit) }
            }
            hold10.complete(Unit)
            runCurrent()
            assertTrue(largeEntered.isCompleted)
            assertFalse(largeSecondEntered.isCompleted)
            assertEquals(RelayByteBudget.BudgetSnapshot(activeCount = 1, usedBytes = 8L * mib, waiterCount = 1), budget.snapshotForTest())
            largeRelease.complete(Unit)
            runCurrent()
            assertTrue(largeSecondEntered.isCompleted)
            job10.join()
            job8.join()
            job10Second.join()
            assertEquals(RelayByteBudget.BudgetSnapshot(0, 0L, 0), budget.snapshotForTest())

            // Oversized frame waits for idle, runs exclusively (blocking even 0 B), and handles Long.MAX_VALUE without overflow.
            val smallHold = CompletableDeferred<Unit>()
            val oversizedEntered = CompletableDeferred<Unit>()
            val oversizedHold = CompletableDeferred<Unit>()
            val zeroEntered = CompletableDeferred<Unit>()
            val smallHolder = launch(start = CoroutineStart.UNDISPATCHED) {
                budget.withBytes(1L) { smallHold.await() }
            }
            val oversized = launch(start = CoroutineStart.UNDISPATCHED) {
                budget.withBytes(maxBytes + 1L) {
                    oversizedEntered.complete(Unit)
                    oversizedHold.await()
                }
            }
            val zeroAfterOversized = launch(start = CoroutineStart.UNDISPATCHED) {
                budget.withBytes(0L) { zeroEntered.complete(Unit) }
            }
            // Note: First-Fit admits 0 B while 1 B is active (sum <= maxBytes); oversized still waits.
            assertTrue(zeroEntered.isCompleted)
            assertFalse(oversizedEntered.isCompleted)
            zeroAfterOversized.join()

            smallHold.complete(Unit)
            runCurrent()
            assertTrue(oversizedEntered.isCompleted)
            val zeroDuringOversizedEntered = CompletableDeferred<Unit>()
            val zeroDuringOversized = launch(start = CoroutineStart.UNDISPATCHED) {
                budget.withBytes(0L) { zeroDuringOversizedEntered.complete(Unit) }
            }
            assertFalse(zeroDuringOversizedEntered.isCompleted)
            oversizedHold.complete(Unit)
            runCurrent()
            assertTrue(zeroDuringOversizedEntered.isCompleted)
            smallHolder.join()
            oversized.join()
            zeroDuringOversized.join()
            assertEquals(RelayByteBudget.BudgetSnapshot(0, 0L, 0), budget.snapshotForTest())

            val maxHold = CompletableDeferred<Unit>()
            val maxBlockedZero = CompletableDeferred<Unit>()
            val maxJob = launch(start = CoroutineStart.UNDISPATCHED) {
                budget.withBytes(Long.MAX_VALUE) { maxHold.await() }
            }
            val afterMax = launch(start = CoroutineStart.UNDISPATCHED) {
                budget.withBytes(0L) { maxBlockedZero.complete(Unit) }
            }
            assertFalse(maxBlockedZero.isCompleted)
            maxHold.complete(Unit)
            runCurrent()
            assertTrue(maxBlockedZero.isCompleted)
            maxJob.join()
            afterMax.join()
            assertEquals(RelayByteBudget.BudgetSnapshot(0, 0L, 0), budget.snapshotForTest())

            // Cancellation via deferred, coroutine cancel, block exception, and grant-vs-cancel interleaving never leak.
            val fillHold = CompletableDeferred<Unit>()
            val filler = launch(start = CoroutineStart.UNDISPATCHED) {
                budget.withBytes(maxBytes) { fillHold.await() }
            }
            val cancelSignal = CompletableDeferred<Unit>()
            var deferredCancelledResult: String? = "unset"
            val waiterDeferred = launch(start = CoroutineStart.UNDISPATCHED) {
                deferredCancelledResult = budget.withBytes(4L * mib, cancelled = cancelSignal) { "ran" }
            }
            val waiterCoro = launch(start = CoroutineStart.UNDISPATCHED) {
                budget.withBytes(4L * mib) { error("should not run") }
            }
            cancelSignal.complete(Unit)
            waiterCoro.cancel()
            runCurrent()
            assertNull(deferredCancelledResult)
            assertTrue(waiterCoro.isCancelled)
            assertEquals(RelayByteBudget.BudgetSnapshot(1, maxBytes, 0), budget.snapshotForTest())

            // Grant happens in the same release turn before the waiter resumes and observes cancellation.
            val raceSignal = CompletableDeferred<Unit>()
            var raceResult: String? = "unset"
            val raceWaiter = launch(start = CoroutineStart.UNDISPATCHED) {
                raceResult = budget.withBytes(4L * mib, cancelled = raceSignal) { "ran" }
            }
            val behindRaceEntered = CompletableDeferred<Unit>()
            val behindRace = launch(start = CoroutineStart.UNDISPATCHED) {
                budget.withBytes(maxBytes) { behindRaceEntered.complete(Unit) }
            }
            fillHold.complete(Unit) // Atomically grants raceWaiter before it resumes.
            raceSignal.complete(Unit) // Completes cancellation before raceWaiter resumes.
            runCurrent()
            assertNull(raceResult)
            assertTrue(behindRaceEntered.isCompleted)
            filler.join()
            waiterDeferred.join()
            waiterCoro.join()
            raceWaiter.join()
            behindRace.join()

            // Block failure and negative byte request return capacity cleanly.
            assertFailsWith<IllegalStateException> {
                budget.withBytes(-10L) { error("boom") }
            }
            assertEquals(RelayByteBudget.BudgetSnapshot(0, 0L, 0), budget.snapshotForTest())
        }
    }

    test("AgentSessionOutgoing completes control frame settled on handoff completion, removal, and close without early release") {
        runTest {
            val gen = ConnectionGeneration(12L)
            val outgoing = AgentSessionOutgoing(gen, controlMaxBytes = 2048L)
            val callPop = EnvironmentControlFrame.DispatchCall(ExecutionCallId("s-pop"), gen, operation = EnvironmentOperation.StatFile("/a"))
            val callRemove = EnvironmentControlFrame.DispatchCall(ExecutionCallId("s-rem"), gen, operation = EnvironmentOperation.StatFile("/b"))
            val callClose = EnvironmentControlFrame.DispatchCall(ExecutionCallId("s-close"), gen, operation = EnvironmentOperation.StatFile("/c"))
            val callNeedSpace = EnvironmentControlFrame.DispatchCall(ExecutionCallId("s-space"), gen, operation = EnvironmentOperation.ApplyPatch("/w", "p".repeat(600)))
            val settledPop = CompletableDeferred<Unit>()
            val settledRemove = CompletableDeferred<Unit>()
            val settledClose = CompletableDeferred<Unit>()
            val settledNeedSpace = CompletableDeferred<Unit>()

            assertEquals(ControlEnqueueResult.Enqueued, outgoing.tryEnqueueControl(callPop, settled = settledPop))
            assertEquals(ControlEnqueueResult.Enqueued, outgoing.tryEnqueueControl(callRemove, settled = settledRemove))
            assertEquals(ControlEnqueueResult.Enqueued, outgoing.tryEnqueueControl(callClose, settled = settledClose))
            assertEquals(ControlEnqueueResult.NeedSpace, outgoing.tryEnqueueControl(callNeedSpace, settled = settledNeedSpace))
            assertFalse(settledNeedSpace.isCompleted)

            // Dequeue transfers settled without completing it prematurely.
            val popped = assertIs<OutboundWsItem.Control>(outgoing.nextItemOrNull())
            assertEquals(callPop, popped.frame)
            assertSame(settledPop, popped.settled)
            assertFalse(settledPop.isCompleted)

            // removeUnsentDispatch settles only the removed item.
            assertTrue(outgoing.removeUnsentDispatch(callRemove.callId))
            assertTrue(settledRemove.isCompleted)
            assertFalse(settledPop.isCompleted)
            assertFalse(settledClose.isCompleted)

            // closeAndCollectUnsentCallIds settles queued items, leaving already-popped item to its writer.
            assertEquals(setOf(callClose.callId), outgoing.closeAndCollectUnsentCallIds())
            assertTrue(settledClose.isCompleted)
            assertFalse(settledPop.isCompleted)

            // Closed enqueue does not settle caller's deferred.
            val settledClosed = CompletableDeferred<Unit>()
            assertEquals(ControlEnqueueResult.Closed, outgoing.tryEnqueueControl(callClose, settled = settledClosed))
            assertFalse(settledClosed.isCompleted)

            // Writer completion finally settles the popped item.
            popped.settled?.complete(Unit)
            assertTrue(settledPop.isCompleted)
        }
    }

    test("terminal credential retention depends on outcome, send evidence and cancellation source") {
        for (outcome in listOf(
            RemoteCallState.Succeeded(EnvironmentOperationResult.SpawnTerminalStarted),
            RemoteCallState.FailedDisconnectedUnknownOutcome(ConnectionGeneration(2), DisconnectReason.SocketClosed, "lost"),
        )) assertTrue(outcome.retainsTerminalCredential())
        for (outcome in listOf(
            RemoteCallState.FailedNotDispatched(NotDispatchedReason.EnvironmentOffline, ""),
            RemoteCallState.FailedToolError("failed"), RemoteCallState.CancelledByBackend("cancelled"),
        )) assertFalse(outcome.retainsTerminalCredential())
        val stopped = CancellationException("relay stopped")
        for (unsent in listOf(false, true)) {
            assertFalse(retainCancelledTerminalCredential(unsent, stopped.fromCaller(relayed = false)))
            assertFalse(retainCancelledTerminalCredential(unsent, RelayCallerCancelled().fromCaller(relayed = true)))
            assertEquals(!unsent, retainCancelledTerminalCredential(unsent, stopped.fromCaller(relayed = true)))
        }
    }

    test("revoke failures respect primary failures, cancellation, fatal errors and the cleanup deadline") {
        for (primary in listOf(null, CancellationException("caller"), RelayCallerCancelled(), DispatchFailure("admission"))) {
            for (cleanup in listOf(DispatchFailure("revoke"), null, AssertionError("fatal"))) runTest {
                val timeout = EnvironmentHubConfig().deadTimeoutMillis
                val before = primary?.suppressed?.size ?: 0
                val result = runCatching {
                    revokeWithDeadline(timeout, primary, { throw (cleanup ?: awaitCancellation()) }) {}
                }
                if (cleanup == null) assertEquals(timeout, testScheduler.currentTime)
                if (primary == null && cleanup is Error) {
                    assertOriginal(cleanup, result.exceptionOrNull())
                } else {
                    result.getOrThrow()
                    if (primary != null) {
                        val suppressed = primary.suppressed.drop(before).single()
                        if (cleanup == null) assertIs<TimeoutCancellationException>(suppressed)
                        else assertOriginal(cleanup, suppressed)
                    }
                }
            }
        }
        val same = DispatchFailure("shared")
        revokeWithDeadline(1_000, same, { throw same }) {}
        assertTrue(same.suppressed.isEmpty())
    }

    test("publication leaves admission atomically; drain isolates staging and closes only once") {
        for (publish in listOf(true, false)) runTest {
            val sessions = registry()
            val ticket = checkNotNull(sessions.beginHandshakeAdmission(null))
            val live = session(SessionPhase.Staging)
            assertTrue(sessions.stageSession(live))
            assertFalse(live.canDispatch(live, null))
            assertTrue(live.canDispatch(null, live.generation))
            val id = ExecutionCallId("queued")
            val handle = PendingCallHandle(live, id, live.generation)
            live.pendingCalls[id] = handle
            live.outgoing.enqueuePriorityControl(EnvironmentControlFrame.DispatchCall(id, live.generation, operation = EnvironmentOperation.ProbeShells))
            val frame = EnvironmentControlFrame.CallResult(id, live.generation, EnvironmentCallOutcome.Cancelled("late"))
            assertEquals(CallResultResolution.Dropped(CallResultDropReason.SessionInactive, null), resolveCallResult(sessions, live, frame))
            if (publish) assertTrue(sessions.tryPublishAdmittedSession(ticket, live))
            repeat(2) { sessions.closeAdmission() }
            assertEquals(publish, ticket.handshakeJob.isActive)
            assertEquals(publish, live.canDispatch(live, null))
            assertNull(sessions.beginHandshakeAdmission(null))
            assertFalse(sessions.stageSession(session(SessionPhase.Staging)))
            assertFalse(sessions.tryPublishAdmittedSession(ticket, live))
            sessions.finishHandshakeAdmission(ticket)
            val disconnect = EnvironmentDisconnect(DisconnectReason.SocketClosed)
            repeat(2) {
                sessions.drain { current ->
                    checkNotNull(sessions.detach(current, disconnect)).settle(current) { _, _, first -> assertTrue(first) }
                }
            }
            assertTrue(live.closed && sessions.liveSessions.isEmpty())
            assertNull(sessions.detach(live, disconnect))
            assertIs<RemoteCallState.FailedNotDispatched>(handle.deferred.await())
        }
    }

    test("drain waits for a late claim to release exactly the detached session, not its successor") {
        runTest {
            val sessions = registry()
            val ticket = checkNotNull(sessions.beginHandshakeAdmission(null))
            val staged = session(SessionPhase.Staging)
            assertTrue(sessions.stageSession(staged))
            val commit = CompletableDeferred<Unit>()
            val released = CompletableDeferred<LiveAgentSession>()
            val claim = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    staged.claimOwner({ commit.await(); true }, { released.complete(it) })
                } finally {
                    sessions.finishHandshakeAdmission(ticket)
                }
            }
            val drain = async(start = CoroutineStart.UNDISPATCHED) {
                sessions.drain { sessions.detach(it, EnvironmentDisconnect(DisconnectReason.SocketClosed)) }
            }
            assertTrue(staged.closed)
            assertFalse(drain.isCompleted)
            val successor = session()
            sessions.liveSessions[staged.environmentId] = successor
            commit.complete(Unit)
            drain.await()
            claim.join()
            assertEquals(0L, testScheduler.currentTime)
            assertSame(staged, released.await())
            assertSame(successor, sessions.liveSessions[staged.environmentId])
        }
    }

    test("heartbeat deadlines use elapsed time; incoming activity moves death but never the independent send cadence") {
        // (timeout, incoming ping, watchdog startup lag) -> (send instants, death instant).
        val cases = listOf(
            Triple(40_000L, 0L, 0L) to listOf(15_000L, 30_000L),
            Triple(16_000L, 0L, 0L) to listOf(15_000L),
            Triple(40_000L, 5_000L, 0L) to listOf(15_000L, 30_000L),
            Triple(40_000L, 8_000L, 0L) to listOf(15_000L, 30_000L, 45_000L),
            Triple(40_000L, 0L, 31_000L) to listOf(31_000L),
            Triple(40_000L, 0L, 40_000L) to emptyList(),
        )
        for ((input, expected) in cases) runTest {
            val (timeout, pingAt, lag) = input
            val wall = object : Clock {
                override fun now(): Instant {
                    val t = testScheduler.currentTime
                    return Instant.fromEpochMilliseconds(if (t < 30_000) 180_000 else 60_000)
                }
            }
            val config = EnvironmentHubConfig(deadTimeoutMillis = timeout)
            val start = testScheduler.timeSource.markNow()
            val live = session().apply { lastActivityMark = start }
            val observed = mutableListOf<Pair<Long, Long>>()
            launch {
                while (true) {
                    val item = live.outgoing.nextItemOrNull() ?: break
                    val beat = assertIs<EnvironmentControlFrame.Heartbeat>(assertIs<OutboundWsItem.Control>(item).frame)
                    observed.add(testScheduler.currentTime to beat.timestampEpochMillis)
                }
            }
            advanceTimeBy(lag)
            val watchdog = launch {
                sessionHeartbeatWatchdog(live, config, testScheduler.timeSource, wall, start) {
                    assertEquals(timeout, it)
                    live.outgoing.close()
                }
            }
            if (pingAt > 0) {
                advanceTimeBy(pingAt)
                live.lastActivityMark = testScheduler.timeSource.markNow()
            }
            val death = timeout + pingAt
            advanceTimeBy(death - testScheduler.currentTime)
            assertFalse(watchdog.isCompleted)
            runCurrent()
            assertTrue(watchdog.isCompleted)
            assertEquals(expected.map { it to if (it < 30_000) 180_000L else 60_000L }, observed)
        }
    }

    test("wall jumps do not trigger death or alter the 30s persistence window; stored Instants remain wall timestamps") {
        runTest {
            var epoch = 120_000L
            val wall = object : Clock { override fun now() = Instant.fromEpochMilliseconds(epoch) }
            val live = session().apply { lastActivityMark = testScheduler.timeSource.markNow() }
            val window = HeartbeatWindow(live.lastActivityMark)
            val persisted = mutableListOf<Instant>()
            val watchdog = launch {
                sessionHeartbeatWatchdog(live, EnvironmentHubConfig(), testScheduler.timeSource, wall) { assertEquals(40_000L, it) }
            }
            runCurrent()
            suspend fun beat(delta: Long, wallDelta: Long) {
                epoch += wallDelta
                advanceTimeBy(delta)
                live.lastActivityMark = testScheduler.timeSource.markNow()
                window.sample(live.lastActivityMark, wall.now())?.let(persisted::add)
                runCurrent()
            }
            beat(29_999, 60_000)
            assertTrue(persisted.isEmpty())
            beat(1, -60_000)
            beat(30_000, -60_000)
            assertEquals(listOf(120_000L, 60_000L).map(Instant::fromEpochMilliseconds), persisted)
            advanceTimeBy(40_000)
            assertFalse(watchdog.isCompleted)
            runCurrent()
            assertTrue(watchdog.isCompleted)
        }
    }

    test("a daemon lease allows only the bound user or members of its shared tenant") {
        val user = UserContext(UserId("alice"), tenantOwner.tenantId, TenantRole.Member)
        val peer = user.copy(userId = UserId("bob"), role = TenantRole.Owner)
        val outside = user.copy(tenantId = TenantId("other"))
        val shared = session().owner("replica")
        val privateLease = shared.copy(envOwner = ResourceOwner.User(user.userId, user.tenantId))
        assertTrue(privateLease.permits(user))
        assertFalse(privateLease.permits(peer))
        assertFalse(privateLease.permits(outside))
        assertTrue(shared.permits(user))
        assertTrue(shared.permits(peer))
        assertFalse(shared.permits(outside))
        assertFailsWith<IllegalArgumentException> { shared.copy(envOwner = ResourceOwner.Platform) }
    }

    test("owner encoding leads with the exact decimal generation required by the lease script") {
        val special = "\"generation\":999"
        fun encode(n: Long, replica: String) = Json.encodeToString(EnvironmentOwner(ConnectionGeneration(n), replica, special, tenantOwner))
        for (n in listOf(1L, 9L, 1L shl 53, Long.MAX_VALUE - 1)) {
            val low = encode(n, "a")
            val high = encode(n + 1, special)
            assertTrue(low.startsWith("""{"generation":$n,"""))
            assertTrue(high.startsWith("""{"generation":${n + 1},"""))
            assertEquals(EnvironmentOwner(ConnectionGeneration(n + 1), special, special, tenantOwner), Json.decodeFromString<EnvironmentOwner>(high))
        }
    }

    test("remote call failure classification, diagnostic sanitization, config bounds, and AgentHello version precheck") {
        for (reason in NotDispatchedReason.entries) {
            val state = RemoteCallState.FailedNotDispatched(reason = reason, message = "reason=$reason")
            assertFalse(state.sideEffectsPossible)
        }
        for (reason in DisconnectReason.entries) {
            val state = RemoteCallState.FailedDisconnectedUnknownOutcome(ConnectionGeneration(3L), reason, "dropped")
            assertTrue(state.sideEffectsPossible)
        }

        val rawSecret = "sk-proj-secret12345678901234567890"
        val token = "kdx_${"a".repeat(43)}"
        val safe = ExecutionCallId("call-1\nBearer $rawSecret\t$token").safeDiagnosticId()
        assertFalse(safe.any { it.isISOControl() } || rawSecret in safe || token in safe)
        assertEquals("a\nb", Json.decodeFromString<String>("\"${ExecutionCallId("a\nb").safeDiagnosticId()}\""))

        assertFailsWith<IllegalArgumentException> { EnvironmentHubConfig(heartbeatIntervalMillis = 0L) }
        assertFailsWith<IllegalArgumentException> { EnvironmentHubConfig(heartbeatIntervalMillis = 500L, deadTimeoutMillis = 500L) }
        assertFailsWith<IllegalArgumentException> { EnvironmentHubConfig(agentCliTokenTtlSeconds = -1L) }

        assertEquals(
            "0.14.2",
            mismatchedAgentHelloProtocolVersion("""{"frame_type":"agent_hello","protocolVersion":"0.14.2","capabilities":{}}""", "0.15.0"),
        )
        assertEquals(
            "5",
            mismatchedAgentHelloProtocolVersion("""{"frame_type":"agent_hello","protocolVersion":5}""", "0.15.0"),
        )
        assertNull(mismatchedAgentHelloProtocolVersion("""{"frame_type":"agent_hello","protocolVersion":"0.15.0"}""", "0.15.0"))
        assertNull(mismatchedAgentHelloProtocolVersion("""{"frame_type":"heartbeat","protocolVersion":"0.14.2"}""", "0.15.0"))
        assertNull(mismatchedAgentHelloProtocolVersion("not-json", "0.15.0"))
    }

    test("AgentSessionOutgoing enforces heartbeat preemption, config sync coalescing, ACP backpressure/barriers/sealing, anti-starvation, and close quota reclamation") {
        val gen = ConnectionGeneration(7L)
        val outgoing = AgentSessionOutgoing(gen, controlMaxBytes = 1024L, acpDataMaxFrames = 2, acpDataMaxBytes = 1024L)

        // Heartbeat coalescing preempts control & ACP data.
        val dispatch1 = EnvironmentControlFrame.DispatchCall(ExecutionCallId("c-1"), gen, operation = EnvironmentOperation.StatFile("/work"))
        val first = outgoing.openAcpBridge("b-1")
        val acpWire1 = encodeAcpBinaryFrame(gen, "b-1", AcpBinaryEncoding.Identity, "aaa".encodeToByteArray())
        assertEquals(ControlEnqueueResult.Enqueued, outgoing.tryEnqueueControl(dispatch1))
        assertTrue(first.sendBinaryFrame(acpWire1))
        outgoing.requestHeartbeat(100L)
        outgoing.requestHeartbeat(250L)
        assertEquals(OutboundWsItem.Control(EnvironmentControlFrame.Heartbeat(gen, 250L)), outgoing.nextItemOrNull())
        assertEquals(OutboundWsItem.Control(dispatch1), outgoing.nextItemOrNull())
        assertContentEquals(acpWire1, assertIs<OutboundWsItem.AcpData>(outgoing.nextItemOrNull()).frame.data)
        assertEquals(0L, outgoing.acpDataQueuedBytesForTest())

        // Config sync coalescing stays ordered ahead of subsequent McpCallTool even when control lane is saturated.
        val large = EnvironmentControlFrame.DispatchCall(ExecutionCallId("c-large"), gen, operation = EnvironmentOperation.ApplyPatch("/work", "p".repeat(1200)))
        assertEquals(ControlEnqueueResult.Enqueued, outgoing.tryEnqueueControl(large))
        assertTrue(outgoing.enqueueConfigSync(EnvironmentControlFrame.McpStdioConfigSync(gen, 2L, mapOf("s" to StdioMcpSpec("old")))))
        assertTrue(outgoing.enqueueConfigSync(EnvironmentControlFrame.McpStdioConfigSync(gen, 3L, mapOf("s" to StdioMcpSpec("new")))))
        assertEquals(OutboundWsItem.Control(large), outgoing.nextItemOrNull())
        val mcpCall = EnvironmentControlFrame.DispatchCall(ExecutionCallId("c-mcp"), gen, operation = EnvironmentOperation.McpCallTool("s", "echo", buildJsonObject {}))
        assertEquals(ControlEnqueueResult.Enqueued, outgoing.tryEnqueueControl(mcpCall))
        assertEquals(3L, assertIs<EnvironmentControlFrame.McpStdioConfigSync>(assertIs<OutboundWsItem.Control>(outgoing.nextItemOrNull()).frame).revision)
        assertEquals(OutboundWsItem.Control(mcpCall), outgoing.nextItemOrNull())

        // Bounded ACP backpressure, tail close barrier sealing, anti-starvation after 8 controls, and urgent close preemption.
        withContext(Dispatchers.Default.limitedParallelism(1)) {
            val normal = outgoing.openAcpBridge("b-2")
            val chunkA = encodeAcpBinaryFrame(gen, "b-2", AcpBinaryEncoding.Identity, "A".encodeToByteArray())
            val chunkB = encodeAcpBinaryFrame(gen, "b-2", AcpBinaryEncoding.Identity, "B".encodeToByteArray())
            val chunkC = encodeAcpBinaryFrame(gen, "b-2", AcpBinaryEncoding.Identity, "C".encodeToByteArray())
            assertTrue(normal.sendBinaryFrame(chunkA))
            assertTrue(normal.sendBinaryFrame(chunkB))
            val blocked = async(start = CoroutineStart.UNDISPATCHED) { normal.sendBinaryFrame(chunkC) }
            assertFalse(blocked.isCompleted)
            assertContentEquals(chunkA, assertIs<OutboundWsItem.AcpData>(outgoing.nextItemOrNull()).frame.data)
            assertTrue(blocked.await())

            val late = encodeAcpBinaryFrame(gen, "b-2", AcpBinaryEncoding.Identity, "LATE".encodeToByteArray())
            val retry = async(start = CoroutineStart.UNDISPATCHED) { normal.sendBinaryFrame(late) }
            assertFalse(retry.isCompleted)
            val normalClose = EnvironmentControlFrame.AcpBridgeClose(gen, "b-2")
            val beforeBarrier = outgoing.acpDataQueuedBytesForTest()
            assertEquals(chunkB.size.toLong() + chunkC.size.toLong(), beforeBarrier)
            assertFailsWith<IllegalArgumentException> { outgoing.enqueuePriorityControl(normalClose) }
            assertTrue(normal.enqueueCloseBarrier())
            assertFalse(normal.enqueueCloseBarrier())
            assertFalse(normal.enqueueUrgentClose())
            assertFalse(normal.seal())
            val barrierBytes = outgoing.acpDataQueuedBytesForTest() - beforeBarrier
            assertFalse(normal.sendBinaryFrame(late))

            val burst = List(9) { i -> EnvironmentControlFrame.DispatchCall(ExecutionCallId("burst-$i"), gen, operation = EnvironmentOperation.StatFile("/w/$i")) }
            burst.forEach { assertTrue(outgoing.enqueuePriorityControl(it)) }
            val drained = List(12) { checkNotNull(outgoing.nextItemOrNull()) }
            for (i in 0 until 8) assertEquals(OutboundWsItem.Control(burst[i]), drained[i])
            assertContentEquals(chunkB, assertIs<OutboundWsItem.AcpData>(drained[8]).frame.data)
            assertEquals(OutboundWsItem.Control(burst[8]), drained[9])
            assertContentEquals(chunkC, assertIs<OutboundWsItem.AcpData>(drained[10]).frame.data)
            val barrier = assertIs<OutboundWsItem.AcpCloseBarrier>(drained[11])
            assertEquals(normalClose, barrier.controlFrame)
            assertEquals(barrier.frame.data.size.toLong(), barrierBytes)
            assertEquals(0, outgoing.acpDataQueuedFramesForTest())
            assertFalse(retry.await())
            assertFalse(normal.enqueueAck(1L))
            assertFalse(normal.sendBinaryFrame(late))
            assertEquals(0, outgoing.pendingAcpAckCountForTest())
            assertEquals(0, outgoing.acpDataQueuedFramesForTest())
            assertEquals(0L, outgoing.acpDataQueuedBytesForTest())

            val failed = outgoing.openAcpBridge("b-3")
            val sibling = outgoing.openAcpBridge("b-4")
            val failedChunk = encodeAcpBinaryFrame(gen, "b-3", AcpBinaryEncoding.Identity, "D".encodeToByteArray())
            val siblingChunk = encodeAcpBinaryFrame(gen, "b-4", AcpBinaryEncoding.Identity, "E".encodeToByteArray())
            val urgentClose = EnvironmentControlFrame.AcpBridgeClose(gen, "b-3")
            assertTrue(failed.sendBinaryFrame(failedChunk))
            assertTrue(sibling.sendBinaryFrame(siblingChunk))
            assertTrue(failed.enqueueUrgentClose())
            assertFalse(failed.enqueueUrgentClose())
            assertEquals(siblingChunk.size.toLong(), outgoing.acpDataQueuedBytesForTest())
            assertEquals(OutboundWsItem.Control(urgentClose), outgoing.nextItemOrNull())

            assertTrue(first.sendBinaryFrame(acpWire1))
            assertTrue(first.enqueueAck(1L))
            assertTrue(first.seal())
            assertFalse(first.seal())
            assertFalse(first.enqueueCloseBarrier())
            assertFalse(first.enqueueUrgentClose())
            assertEquals(0, outgoing.pendingAcpAckCountForTest())
            assertNull(outgoing.pollControlForTest())
            assertEquals(siblingChunk.size.toLong(), outgoing.acpDataQueuedBytesForTest())
            assertContentEquals(siblingChunk, assertIs<OutboundWsItem.AcpData>(outgoing.nextItemOrNull()).frame.data)
        }

        // closeAndCollectUnsentCallIds returns only still-queued DispatchCalls and zeroes quotas.
        val popped = EnvironmentControlFrame.DispatchCall(ExecutionCallId("c-pop"), gen, operation = EnvironmentOperation.StatFile("/a"))
        val unsent = EnvironmentControlFrame.DispatchCall(ExecutionCallId("c-unsent"), gen, operation = EnvironmentOperation.StatFile("/b"))
        assertTrue(outgoing.enqueuePriorityControl(popped))
        assertTrue(outgoing.enqueuePriorityControl(unsent))
        assertEquals(OutboundWsItem.Control(popped), outgoing.nextItemOrNull())
        assertEquals(setOf(unsent.callId), outgoing.closeAndCollectUnsentCallIds())
        assertEquals(0L, outgoing.acpDataQueuedBytesForTest())
        assertNull(outgoing.nextItemOrNull())
    }

    test("AgentSessionOutgoing merges monotonic AcpBridgeAck, bypasses saturated control lane, prevents starvation, and cleans up on close") {
        val gen = ConnectionGeneration(9L)
        val outgoing = AgentSessionOutgoing(gen, controlMaxBytes = 512L, acpDataMaxFrames = 8, acpDataMaxBytes = 4096L)

        assertFailsWith<IllegalArgumentException> { outgoing.openAcpBridge(" ") }
        val first = outgoing.openAcpBridge("b-1")
        val second = outgoing.openAcpBridge("b-2")
        assertFailsWith<IllegalArgumentException> { first.enqueueAck(0L) }
        assertTrue(first.enqueueAck(5L))
        assertTrue(second.enqueueAck(2L))
        assertTrue(first.enqueueAck(3L))
        assertTrue(first.enqueueAck(12L))
        assertEquals(OutboundWsItem.Control(EnvironmentControlFrame.AcpBridgeAck(gen, "b-1", 12L)), outgoing.nextItemOrNull())
        assertEquals(OutboundWsItem.Control(EnvironmentControlFrame.AcpBridgeAck(gen, "b-2", 2L)), outgoing.nextItemOrNull())

        val sat = EnvironmentControlFrame.DispatchCall(ExecutionCallId("sat-1"), gen, operation = EnvironmentOperation.ApplyPatch("/w", "x".repeat(600)))
        assertEquals(ControlEnqueueResult.Enqueued, outgoing.tryEnqueueControl(sat))
        assertEquals(ControlEnqueueResult.NeedSpace, outgoing.tryEnqueueControl(sat.copy(callId = ExecutionCallId("sat-2"))))
        assertTrue(outgoing.openAcpBridge("b-sat").enqueueAck(7L))
        assertEquals(OutboundWsItem.Control(EnvironmentControlFrame.AcpBridgeAck(gen, "b-sat", 7L)), outgoing.nextItemOrNull())
        assertEquals(OutboundWsItem.Control(sat), outgoing.nextItemOrNull())

        // Continuous acks cannot starve control or ACP data.
        val dataBridge = outgoing.openAcpBridge("b-data")
        val ackBridge = outgoing.openAcpBridge("b-a")
        repeat(10) { i -> outgoing.enqueuePriorityControl(EnvironmentControlFrame.DispatchCall(ExecutionCallId("f-$i"), gen, operation = EnvironmentOperation.StatFile("/$i"))) }
        repeat(3) { i -> dataBridge.sendBinaryFrame(encodeAcpBinaryFrame(gen, "b-data", AcpBinaryEncoding.Identity, "d$i".encodeToByteArray())) }
        ackBridge.enqueueAck(1L)
        var acks = 0; var controls = 0; var data = 0; var nextW = 2L
        repeat(20) {
            when (val item = checkNotNull(outgoing.nextItemOrNull())) {
                is OutboundWsItem.Control -> if (item.frame is EnvironmentControlFrame.AcpBridgeAck) {
                    acks++; ackBridge.enqueueAck(nextW++)
                } else controls++
                is OutboundWsItem.AcpData -> data++
                is OutboundWsItem.AcpCloseBarrier -> error("unexpected")
            }
        }
        assertTrue(acks > 0 && controls >= 8 && data >= 1)

        val barrier = outgoing.openAcpBridge("b-barrier")
        val urgent = outgoing.openAcpBridge("b-urgent")
        assertTrue(barrier.enqueueAck(4L))
        assertTrue(urgent.enqueueAck(5L))
        assertTrue(outgoing.openAcpBridge("b-keep").enqueueAck(6L))
        assertTrue(barrier.enqueueCloseBarrier())
        assertFalse(barrier.enqueueAck(8L))
        assertTrue(urgent.enqueueUrgentClose())
        assertFalse(urgent.enqueueAck(9L))
        val seen = mutableSetOf<String>()
        while (outgoing.pendingAcpAckCountForTest() > 0) {
            ((outgoing.nextItemOrNull() as? OutboundWsItem.Control)?.frame as? EnvironmentControlFrame.AcpBridgeAck)?.let { seen += it.bridgeId }
        }
        assertEquals(setOf("b-keep"), seen - setOf("b-a"))
        val closing = outgoing.openAcpBridge("b-close")
        assertTrue(closing.enqueueAck(10L))
        outgoing.closeAndCollectUnsentCallIds()
        assertEquals(0, outgoing.pendingAcpAckCountForTest())
        assertFalse(closing.enqueueAck(11L))
        assertFalse(closing.seal())
    }

    test("EnvironmentAcpTransport enforces monotonic notifyAcked, HandoffFull fuse, and post-close cleanup") {
        val gen = ConnectionGeneration(11L)
        val outgoing = AgentSessionOutgoing(gen)
        val live = LiveAgentSession(EnvironmentId("env-acp"), "tok-1", gen, "/tmp/kodex", NoopFrameSession, tenantOwner, outgoing)
        var released = false
        val transport = EnvironmentAcpTransport(maxChunks = 2, bridgeId = "b-fuse", live = live, release = { released = true })

        assertFailsWith<IllegalArgumentException> { transport.notifyAcked(0L) }
        transport.notifyAcked(2L); transport.notifyAcked(1L); transport.notifyAcked(5L)
        assertEquals(OutboundWsItem.Control(EnvironmentControlFrame.AcpBridgeAck(gen, "b-fuse", 5L)), outgoing.nextItemOrNull())

        assertNull(transport.acceptChunk("c1".encodeToByteArray()))
        assertNull(transport.acceptChunk("c2".encodeToByteArray()))
        assertEquals(AcpBridgeCloseCause.HandoffFull, transport.acceptChunk("c3".encodeToByteArray()))

        transport.notifyAcked(6L)
        assertTrue(transport.end(AcpBridgeCloseCause.HandoffFull))
        assertTrue(released && !transport.isOpen)
        assertEquals(AcpBridgeCloseCause.HandoffFull, transport.closed.await())
        assertEquals(0, outgoing.pendingAcpAckCountForTest())
        assertEquals(OutboundWsItem.Control(EnvironmentControlFrame.AcpBridgeClose(gen, "b-fuse")), outgoing.nextItemOrNull())
        transport.notifyAcked(7L)
        assertEquals(0, outgoing.pendingAcpAckCountForTest())
    }

    test("resolveCallResult and detachSession enforce single delivery, generation/handle/session fencing, and unsent vs unknown-outcome classification") {
        val hub = registry()
        val envId = EnvironmentId("env-fence")
        val gen1 = ConnectionGeneration(1L)
        val gen2 = ConnectionGeneration(2L)
        val live1 = LiveAgentSession(envId, "tok-1", gen1, "/tmp/k", NoopFrameSession, tenantOwner)
        val live2 = LiveAgentSession(envId, "tok-2", gen2, "/tmp/k", NoopFrameSession, tenantOwner)
        hub.liveSessions[envId] = live1

        val okId = ExecutionCallId("c-ok")
        val wrongGenId = ExecutionCallId("c-wrong-gen")
        val wrongOwnerId = ExecutionCallId("c-wrong-owner")
        val okHandle = PendingCallHandle(live1, okId, gen1)
        val wrongGenHandle = PendingCallHandle(live1, wrongGenId, ConnectionGeneration(99L))
        val wrongOwnerHandle = PendingCallHandle(live2, wrongOwnerId, gen1)
        live1.pendingCalls[okId] = okHandle
        live1.pendingCalls[wrongGenId] = wrongGenHandle
        live1.pendingCalls[wrongOwnerId] = wrongOwnerHandle

        val okOutcome = EnvironmentCallOutcome.Succeeded(EnvironmentOperationResult.FileDeleted(existed = true))

        // Generation mismatch and handle mismatch drop without mutating handles.
        assertEquals(
            CallResultResolution.Dropped(CallResultDropReason.GenerationMismatch, gen1),
            resolveCallResult(hub, live1, EnvironmentControlFrame.CallResult(okId, gen2, okOutcome)),
        )
        assertEquals(
            CallResultResolution.Dropped(CallResultDropReason.HandleMismatch, gen1),
            resolveCallResult(hub, live1, EnvironmentControlFrame.CallResult(wrongGenId, gen1, okOutcome)),
        )
        assertEquals(
            CallResultResolution.Dropped(CallResultDropReason.HandleMismatch, gen1),
            resolveCallResult(hub, live1, EnvironmentControlFrame.CallResult(wrongOwnerId, gen1, okOutcome)),
        )
        assertTrue(okId in live1.pendingCalls)

        // Exact match accepts once; duplicate drops as NoPendingCall.
        val accepted = assertIs<CallResultResolution.Accepted>(
            resolveCallResult(hub, live1, EnvironmentControlFrame.CallResult(okId, gen1, okOutcome)),
        )
        assertEquals(okHandle, accepted.handle)
        assertEquals(
            CallResultResolution.Dropped(CallResultDropReason.NoPendingCall, gen1),
            resolveCallResult(hub, live1, EnvironmentControlFrame.CallResult(okId, gen1, okOutcome)),
        )

        // detachSession classifies queued DispatchCalls as FailedNotDispatched and already-sent ones as FailedDisconnectedUnknownOutcome.
        val sentId = ExecutionCallId("c-sent")
        val queuedId = ExecutionCallId("c-queued")
        val sentHandle = PendingCallHandle(live1, sentId, gen1)
        val queuedHandle = PendingCallHandle(live1, queuedId, gen1)
        live1.pendingCalls.clear()
        live1.pendingCalls[sentId] = sentHandle
        live1.pendingCalls[queuedId] = queuedHandle
        live1.outgoing.enqueuePriorityControl(EnvironmentControlFrame.DispatchCall(queuedId, gen1, operation = EnvironmentOperation.ProbeShells))

        checkNotNull(hub.detach(live1, EnvironmentDisconnect(DisconnectReason.HeartbeatTimeout, "idle")))
            .settle(live1) { _, _, first -> assertTrue(first) }
        assertIs<RemoteCallState.FailedDisconnectedUnknownOutcome>(sentHandle.deferred.await())
        assertIs<RemoteCallState.FailedNotDispatched>(queuedHandle.deferred.await())

        // Detached session reports SessionInactive with activeGeneration=null, and activeGeneration=gen2 once superseded.
        assertEquals(
            CallResultResolution.Dropped(CallResultDropReason.SessionInactive, activeGeneration = null),
            resolveCallResult(hub, live1, EnvironmentControlFrame.CallResult(sentId, gen1, okOutcome)),
        )
        hub.liveSessions[envId] = live2
        assertEquals(
            CallResultResolution.Dropped(CallResultDropReason.SessionInactive, activeGeneration = gen2),
            resolveCallResult(hub, live1, EnvironmentControlFrame.CallResult(sentId, gen1, okOutcome)),
        )
    }
}
