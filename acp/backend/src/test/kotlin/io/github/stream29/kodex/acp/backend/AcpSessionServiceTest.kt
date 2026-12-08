@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.acp.contract.AcpAskUserAnswer
import io.github.stream29.kodex.acp.contract.AcpAskUserArgs
import io.github.stream29.kodex.acp.contract.AcpAskUserEntry
import io.github.stream29.kodex.acp.contract.AcpAskUserQuestion
import io.github.stream29.kodex.acp.contract.AcpAskUserQuestionAnswer
import io.github.stream29.kodex.acp.contract.AcpAskUserQuestionOption
import io.github.stream29.kodex.acp.contract.AcpAskUserSnapshot
import io.github.stream29.kodex.acp.contract.AcpAskUserSource
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpCommitDirection
import io.github.stream29.kodex.acp.contract.AcpCommitType
import io.github.stream29.kodex.acp.contract.AcpContractJson
import io.github.stream29.kodex.acp.contract.AcpDetachReason
import io.github.stream29.kodex.acp.contract.AcpPromptPart
import io.github.stream29.kodex.acp.contract.AcpReadView
import io.github.stream29.kodex.acp.contract.AcpRunningPhase
import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.acp.contract.AcpSessionStateValue
import io.github.stream29.kodex.acp.contract.AcpSessionStreamEvent
import io.github.stream29.kodex.acp.contract.AcpStopEvent
import io.github.stream29.kodex.acp.contract.AcpSubmitReceipt
import io.github.stream29.kodex.acp.contract.AcpTransport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.TestScope
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class AcpSessionServiceTest {
    private fun TestScope.recoveryService(
        store: AcpStore, hot: AcpHotStateBacking, provider: FakeAcpBridgeProvider,
        backoff: List<Long> = listOf(10, 30, 60, 120), settle: Long = 8, interval: Long = 1,
        clock: () -> Long = { testScheduler.currentTime },
    ) = AcpSessionService(
        backgroundScope, store, hot, provider, watchdogIntervalMs = interval, watchdogBackoffMs = backoff,
        reconnectSettleMs = settle, nowMs = clock,
    )

    private fun TestScope.tick(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    @Test
    fun newPromptCancelsAfterSendWithoutClearingScheduleOrWritingStopped() = runTest {
        val provider = FakeAcpBridgeProvider(promptBlockGate = CompletableDeferred())
        val store = InMemoryAcpStore()
        val hot = InMemoryAcpHotStateBacking()
        AcpSessionService(backgroundScope, store, hot, provider, enableWatchdog = false).use { service ->
            val sid = service.spawnSession(service.registerAgyFixture().id, "/work").sessionId
            val peer = assertNotNull(provider.lastTransport).apply { deferCancelResponse = true }
            val receipt = service.submitPrompt(sid, prompt("old"), "old")
            assertEquals(AcpSubmitReceipt(sid, "old", accepted = true), receipt)
            runCurrent()
            val old = assertIs<AcpSessionStateValue.Running>(service.getSessionSummary(sid)?.state)
            assertEquals(AcpRunningPhase.Started, old.phase)
            assertNull(hot.getInflightControl(sid))
            assertEquals(receipt, service.submitPrompt(sid, prompt("not a new input"), "old"))
            assertTrue(service.deliverSystemEvent(sid, "tick", 1, "scheduled"))
            runCurrent()
            assertFalse("session/cancel" in peer.methods)

            assertTrue(service.submitPrompt(sid, prompt("replace"), "replace").accepted)
            runCurrent()
            assertEquals(old.copy(phase = AcpRunningPhase.Cancelling), service.getSessionSummary(sid)?.state)
            assertEquals(listOf("schedule:tick", "replace"), hot.listControls(sid).map { it.control.commandId })
            assertEquals(listOf("old"), peer.promptsReceived)
            peer.finishActivePrompt("cancelled")
            runCurrent()
            assertEquals(listOf("old", "[Scheduled event #1]\nscheduled", "replace"), peer.promptsReceived)
            assertEquals(1, peer.methods.count { it == "session/cancel" })
            assertTrue(hot.listControls(sid).isEmpty())
            val history = store.readEvents(sid).records
            assertTrue(history.none { it.type == AcpCommitType.Stopped })
            assertEquals(listOf("old", "schedule:tick", "replace"), history.filter { it.type == AcpCommitType.UserMessage }
                .map { it.parsePayload()?.stringField("control_command_id") })
            assertEquals("cancelled", history.first { it.type == AcpCommitType.TurnFinished }.parsePayload()?.stringField("stopReason"))
        }
    }

    @Test
    fun closedBeforeSendLeavesTheControlUnsentAcrossRestart() = runTest {
        val provider = FakeAcpBridgeProvider()
        val store = InMemoryAcpStore()
        val backing = InMemoryAcpHotStateBacking { testScheduler.currentTime }
        var closeBeforeSend = true
        val hot = object : AcpHotStateBacking by backing {
            override suspend fun commitState(sessionId: AcpSessionId, snapshot: AcpHotSnapshot, expireAfterDetachMs: Long?) {
                backing.commitState(sessionId, snapshot, expireAfterDetachMs)
                if (snapshot.state is AcpSessionStateValue.Running && closeBeforeSend) {
                    closeBeforeSend = false
                    assertNotNull(provider.lastTransport).close()
                }
            }
        }
        val sid = recoveryService(store, hot, provider).use { service ->
            val sid = service.spawnSession(service.registerAgyFixture().id, "/work").sessionId
            service.submitPrompt(sid, prompt("unsent"), "unsent")
            runCurrent()
            assertEquals("unsent", hot.peekControl(sid)?.control?.commandId)
            assertNull(hot.getInflightControl(sid))
            assertTrue(store.readEvents(sid).records.isEmpty())
            assertTrue(provider.transports.single().promptsReceived.isEmpty())
            sid
        }
        provider.generation++
        recoveryService(store, hot, provider).use { restarted ->
            restarted.onEnvironmentConnected("env-1")
            tick(7)
            assertEquals(1, provider.transports.size)
            tick(1)
            assertEquals(listOf("unsent"), provider.transports.last().promptsReceived)
            assertEquals(AcpCommitType.UserMessage, store.readEvents(sid).records.first().type)
            assertNull(hot.peekControl(sid))
        }
    }

    @Test
    fun partialWriteClosesBridgeAndNeverReplaysTheCommand() = runTest {
        val provider = FakeAcpBridgeProvider()
        val store = InMemoryAcpStore()
        val hot = InMemoryAcpHotStateBacking { testScheduler.currentTime }
        val sid = recoveryService(store, hot, provider).use { service ->
            val sid = service.spawnSession(service.registerAgyFixture().id, "/work").sessionId
            val peer = provider.transports.single().apply { failAfterPromptWrite = "ambiguous" }
            service.submitPrompt(sid, prompt("ambiguous"), "ambiguous")
            runCurrent()
            assertEquals(listOf("ambiguous"), peer.promptsReceived)
            assertFalse(peer.isOpen)
            assertNull(hot.peekControl(sid))
            assertNull(hot.getInflightControl(sid))
            assertUnknownDelivery(store, sid)
            sid
        }
        recoveryService(store, hot, provider).use { service ->
            assertTrue(service.submitPrompt(sid, prompt("ambiguous"), "ambiguous").accepted)
            service.onEnvironmentConnected("env-1")
            tick(300)
            assertEquals(1, provider.transports.size)
            assertUnknownDelivery(store, sid)
        }
    }

    @Test
    fun postFenceCrashWithoutPgCommitIsUnknownEvenWithNoRunningSnapshot() = runTest {
        val store = InMemoryAcpStore()
        val hot = InMemoryAcpHotStateBacking { testScheduler.currentTime }
        val provider = FakeAcpBridgeProvider()
        val sid = store.createSession(store.registerAgyFixture(), "ext-sess-1", "/work", "").sessionId
        hot.enqueueControl(sid, AcpControl.Prompt("crashed", prompt("never replay"), 0L))
        assertTrue(hot.claimControlForSend(sid, assertNotNull(hot.peekControl(sid)).raw, "dead-turn", "dead-bridge"))
        recoveryService(store, hot, provider).use { service ->
            tick(10)
            assertNull(hot.getInflightControl(sid))
            assertUnknownDelivery(store, sid)
            assertTrue(service.submitPrompt(sid, prompt("never replay"), "crashed").accepted)
            tick(300)
            assertTrue(provider.transports.isEmpty())
            assertUnknownDelivery(store, sid)
        }
    }

    @Test
    fun unknownFenceDoesNotPreventRecoveryOfOtherUnsentControls() = runTest {
        val store = InMemoryAcpStore()
        val hot = InMemoryAcpHotStateBacking { testScheduler.currentTime }
        val provider = FakeAcpBridgeProvider().apply { online = false }
        val sid = store.createSession(store.registerAgyFixture(), "ext-sess-1", "/work", "").sessionId
        hot.enqueueControl(sid, AcpControl.Prompt("unknown", prompt("never replay"), 0L))
        assertTrue(hot.claimControlForSend(sid, assertNotNull(hot.peekControl(sid)).raw, "dead-turn", "dead-bridge"))
        hot.enqueueControl(sid, AcpControl.Prompt("safe", prompt("still unsent"), 1L))
        recoveryService(store, hot, provider).use { service ->
            tick(40)
            assertNull(hot.getInflightControl(sid))
            assertEquals("safe", hot.peekControl(sid)?.control?.commandId)
            assertUnknownDelivery(store, sid)
            provider.online = true
            service.onEnvironmentConnected("env-1")
            tick(8)
            assertEquals(listOf("still unsent"), provider.transports.single().promptsReceived)
            assertEquals(listOf("safe"), store.readEvents(sid).records.filter { it.type == AcpCommitType.UserMessage }
                .map { it.parsePayload()?.stringField("control_command_id") })
        }
    }

    @Test
    fun postPgCrashRecoversContinuationAndHonorsAnAcknowledgedCommandId() = runTest {
        val store = InMemoryAcpStore()
        val hot = InMemoryAcpHotStateBacking { testScheduler.currentTime }
        val provider = FakeAcpBridgeProvider()
        val sid = store.createSession(store.registerAgyFixture(), "ext-sess-1", "/work", "").sessionId
        hot.enqueueControl(sid, AcpControl.Prompt("committed", prompt("do not resend"), 0L))
        assertTrue(hot.claimControlForSend(sid, assertNotNull(hot.peekControl(sid)).raw, "dead-turn", "dead-bridge"))
        store.appendCommit(sid, AcpCommitType.UserMessage, """{"control_command_id":"committed"}""")
        repeat(40) { store.appendCommit(sid, AcpCommitType.Reasoning, "{}") }
        hot.commitState(sid, AcpHotSnapshot(
            AcpSessionStateValue.Running("dead-turn", AcpRunningPhase.Started), -1, "env-1", 1, "dead-bridge",
        ))
        assertTrue(hot.acquireTurnLease(sid, "dead-turn", 12L))
        recoveryService(store, hot, provider).use { service ->
            tick(10)
            assertNotNull(hot.getInflightControl(sid))
            assertTrue(provider.transports.isEmpty())
            tick(2)
            assertNull(hot.getInflightControl(sid))
            assertEquals(listOf(Continuation), provider.transports.single().promptsReceived)
            val lastMessage = store.readEvents(sid).records.last { it.type == AcpCommitType.UserMessage }
            assertEquals(JsonPrimitive(true), lastMessage.parsePayload()?.get("auto_continuation"))
            assertTrue(lastMessage.parsePayload()?.stringField("control_command_id").orEmpty().startsWith("resume:"))
            assertTrue(service.submitPrompt(sid, prompt("still do not resend"), "committed").accepted)
            tick(300)
            assertEquals(listOf(Continuation), provider.transports.single().promptsReceived)
        }
    }

    private suspend fun assertUnknownDelivery(store: AcpStore, sid: AcpSessionId) {
        val record = store.readEvents(sid).records.single()
        assertEquals(AcpCommitType.Error, record.type)
        assertEquals("Prompt delivery outcome is unknown; check session history before retrying.", record.parsePayload()?.stringField("message"))
        assertNull(record.parsePayload()?.get("interrupted"))
        assertFalse(store.deriveTailState(sid).interrupted)
    }

    @Test
    fun backendThenDaemonRestartUsesCappedRetriesAndReconnectReset() = runTest {
        val provider = FakeAcpBridgeProvider(promptBlockGate = CompletableDeferred())
        val store = InMemoryAcpStore()
        val hot = InMemoryAcpHotStateBacking { testScheduler.currentTime }
        val backoff = listOf(5_000L, 15_000L, 30_000L, 60_000L)
        val sid = recoveryService(store, hot, provider, backoff, 4_000, 1_000).use { backend ->
            val sid = backend.spawnSession(backend.registerAgyFixture().id, "/work").sessionId
            backend.submitPrompt(sid, prompt("original"), "original")
            runCurrent()
            val state = assertIs<AcpSessionStateValue.Running>(backend.getSessionSummary(sid)?.state)
            assertEquals(AcpRunningPhase.Started, state.phase)
            sid
        }
        runCurrent()
        recoveryService(store, hot, provider, backoff, 4_000, 1_000).use { restarted ->
            restarted.onEnvironmentConnected("env-1")
            tick(4_000)
            assertEquals(listOf(Continuation), provider.transports.last().promptsReceived)
            tick(1_000)
            provider.online = false
            restarted.onEnvironmentDisconnected("env-1", 1L)
            provider.generation++
            provider.failResume = true
            provider.online = true
            val interruptedSeq = store.latestSeq(sid)
            // Deliberately delay the reconnect notification while transient attach failures persist.
            for (gap in listOf(5_000L, 15_000L, 30_000L, 60_000L, 60_000L)) {
                val launches = provider.transports.size
                tick(gap - 1)
                assertEquals(launches, provider.transports.size)
                tick(1)
                assertEquals(launches + 1, provider.transports.size)
                assertTrue(provider.transports.last().promptsReceived.isEmpty())
                assertEquals(interruptedSeq, store.latestSeq(sid))
            }
            provider.failResume = false
            restarted.onEnvironmentConnected("env-1")
            val launches = provider.transports.size
            tick(3_999)
            assertEquals(launches, provider.transports.size)
            tick(1)
            assertEquals(listOf(Continuation), provider.transports.last().promptsReceived)
            // No progress: another disconnect now uses the first delay, not the old 60s cap.
            provider.transports.last().close()
            runCurrent()
            tick(5_000)
            val peer = provider.transports.last()
            assertEquals(launches + 2, provider.transports.size)
            assertEquals(listOf(Continuation), peer.promptsReceived)
            peer.finishActivePrompt("end_turn")
            runCurrent()
            assertEquals(AcpSessionStateValue.Idle, restarted.getSessionSummary(sid)?.state)
        }
    }

    @Test
    fun offlineForMoreThan72HoursStillRecoversButArchivedNeverContinues() = runTest {
        var clockOffset = 0L
        val clock = { clockOffset + testScheduler.currentTime }
        val hot = InMemoryAcpHotStateBacking(clock)
        val provider = FakeAcpBridgeProvider().apply { online = false }
        val store = InMemoryAcpStore()
        val profile = store.registerAgyFixture()
        val active = store.createSession(profile, "active", "/", "").sessionId
        val archived = store.createSession(profile, "archived", "/", "").sessionId
        for (sid in listOf(active, archived)) {
            store.appendCommit(sid, AcpCommitType.UserMessage, "{}", kotlin.time.Instant.fromEpochMilliseconds(0))
        }
        store.setArchived(archived, true)
        hot.scheduleWatchdog(archived, 0)
        recoveryService(store, hot, provider, clock = clock).use { service ->
            tick(75)
            clockOffset = 73 * 60 * 60 * 1_000L
            tick(100)
            assertTrue(provider.transports.isEmpty())
            assertTrue(assertNotNull(service.getSessionSummary(active)).awaitingRecovery)
            assertFalse(assertNotNull(service.getSessionSummary(archived)).awaitingRecovery)
            provider.online = true
            service.onEnvironmentConnected("env-1")
            tick(8)
            assertEquals(listOf(active), provider.sessionIds.filterNotNull())
            assertEquals(listOf(Continuation), provider.transports.single().promptsReceived)
            assertEquals(1, store.readEvents(archived).records.size)
        }
    }

    @Test
    fun explicitStopIsDurableFromRunningDetachedOfflineAndAwaitingRecovery() = runTest {
        for (case in listOf("running", "detached", "offline", "recovery", "idle")) {
            val provider = FakeAcpBridgeProvider(promptBlockGate = CompletableDeferred())
            val store = InMemoryAcpStore()
            val hot = InMemoryAcpHotStateBacking { testScheduler.currentTime }
            val sid = recoveryService(store, hot, provider).use { service ->
                val sid = service.spawnSession(service.registerAgyFixture().id, "/work").sessionId
                when (case) {
                    "running" -> {
                        provider.transports.single().deferCancelResponse = true
                        service.submitPrompt(sid, prompt("start"), "start")
                        runCurrent()
                        assertIs<AcpSessionStateValue.Running>(service.getSessionSummary(sid)?.state)
                    }
                    "detached" -> service.detachSession(sid)
                    "offline" -> provider.online = false
                    "recovery" -> {
                        service.detachSession(sid)
                        store.appendCommit(sid, AcpCommitType.UserMessage, "{}")
                        assertTrue(assertNotNull(service.getSessionSummary(sid)).awaitingRecovery)
                    }
                }
                hot.enqueueControl(sid, AcpControl.Prompt("drop", prompt("drop"), 0L))
                hot.scheduleWatchdog(sid, 0L)
                assertEquals(AcpSessionStateValue.Stopped, service.stopSession(sid), case)
                assertEquals(AcpSessionStateValue.Stopped, hot.getSnapshot(sid)?.state, case)
                assertTrue(store.deriveTailState(sid).stopped, case)
                runCurrent()
                assertEquals(AcpSessionStateValue.Stopped, service.stopSession(sid), case)
                assertTrue(hot.listControls(sid).isEmpty(), case)
                assertTrue(hot.claimDueWatchdog(Long.MAX_VALUE, 1).isEmpty(), case)
                assertEquals(1, store.readEvents(sid).records.count { it.type == AcpCommitType.Stopped }, case)
                if (case == "running") assertEquals(1, provider.transports.single().methods.count { it == "session/cancel" })
                sid
            }
            provider.online = true
            provider.generation++
            val launches = provider.transports.size
            val restartedHot = InMemoryAcpHotStateBacking { testScheduler.currentTime }
            if (case == "running") {
                // Crash after the PG Stop, before Redis left Running.
                restartedHot.commitState(sid, AcpHotSnapshot(AcpSessionStateValue.Running("dead-turn", AcpRunningPhase.Cancelling)))
            }
            recoveryService(store, restartedHot, provider).use { restarted ->
                assertEquals(AcpSessionStateValue.Stopped, restarted.getSessionSummary(sid)?.state, case)
                restarted.onEnvironmentConnected("env-1")
                tick(300)
                assertEquals(launches, provider.transports.size, case)
                assertEquals(AcpSessionStateValue.Stopped, restarted.getSessionSummary(sid)?.state, case)
                if (case == "idle") {
                    assertTrue(restarted.submitPrompt(sid, prompt("reopen explicitly"), "reopen").accepted)
                    runCurrent()
                    assertEquals(listOf("reopen explicitly"), provider.transports.last().promptsReceived)
                    assertFalse(store.deriveTailState(sid).stopped)
                }
            }
        }
    }

    @Test
    fun stopPreservesPendingAskWhileRunningDetachedAndOffline() = runTest {
        val provider = FakeAcpBridgeProvider(promptBlockGate = CompletableDeferred())
        val store = InMemoryAcpStore()
        val hot = InMemoryAcpHotStateBacking { testScheduler.currentTime }
        val sid = recoveryService(store, hot, provider).use { service ->
            val sid = service.spawnSession(service.registerAgyFixture().id, "/work").sessionId
            service.submitPrompt(sid, prompt("start"), "start")
            runCurrent()
            val ask = service.createAcpAskUser(sid, ContinueArgs)
            service.submitPrompt(sid, prompt("queued"), "queued")
            runCurrent()
            val peer = assertNotNull(provider.lastTransport)
            assertFalse("session/cancel" in peer.methods)
            assertEquals(AcpSessionStateValue.AwaitingAnswer, service.stopSession(sid))
            runCurrent()
            assertTrue(hot.listControls(sid).isEmpty())
            assertEquals(1, peer.methods.count { it == "session/cancel" })
            assertEquals(ask, service.getSessionSummary(sid)?.pendingAsk)
            assertEquals(AcpSessionStateValue.AwaitingAnswer, service.getSessionSummary(sid)?.state)
            service.detachSession(sid)
            provider.online = false
            service.submitPrompt(sid, prompt("queued offline"), "queued-offline")
            assertEquals(AcpSessionStateValue.AwaitingAnswer, service.stopSession(sid))
            assertTrue(hot.listControls(sid).isEmpty())
            assertEquals(ask, store.deriveTailState(sid).pendingAsk)
            assertFalse(store.readEvents(sid).records.any { it.type == AcpCommitType.Stopped })
            sid
        }
        provider.online = true
        recoveryService(store, hot, provider).use { restarted ->
            restarted.onEnvironmentConnected("env-1")
            tick(300)
            assertEquals(1, provider.transports.size)
            assertEquals(AcpSessionStateValue.AwaitingAnswer, restarted.getSessionSummary(sid)?.state)
            assertNotNull(restarted.getSessionSummary(sid)?.pendingAsk)
        }
    }

    @Test
    fun stoppedTailIsDurableAndANewUserMessageReopensIt() = runTest {
        val store = InMemoryAcpStore()
        val sid = store.createSession(store.registerAgyFixture(), "stopped-tail", "/work", "Work").sessionId
        store.appendCommit(sid, AcpCommitType.UserMessage, "{}")
        assertTrue(store.deriveTailState(sid).interrupted)
        store.appendCommit(sid, AcpCommitType.Stopped, """{"reason":"user_stop"}""")
        val stopped = store.deriveTailState(sid)
        assertTrue(stopped.stopped)
        assertFalse(stopped.interrupted)
        assertTrue(store.readEvents(sid, view = AcpReadView.Summary).records.any { it.type == AcpCommitType.Stopped })
        store.appendCommit(sid, AcpCommitType.UserMessage, "{}")
        val reopened = store.deriveTailState(sid)
        assertFalse(reopened.stopped)
        assertTrue(reopened.interrupted)
    }

    @Test
    fun simultaneousSessionsOwnSeparateBridgesAndFailedSpawnClosesItsBridge() = runTest {
        val provider = FakeAcpBridgeProvider()
        val store = InMemoryAcpStore()
        AcpSessionService(backgroundScope, store, InMemoryAcpHotStateBacking(), provider, enableWatchdog = false).use { service ->
            val profile = service.registerAgyFixture()
            val a = async { service.spawnSession(profile.id, "/a").sessionId }
            val b = async { service.spawnSession(profile.id, "/b").sessionId }
            val first = a.await()
            val second = b.await()
            val bySession = provider.sessionIds.zip(provider.transports).toMap()
            assertEquals(setOf(first, second), bySession.keys)
            service.submitPrompt(first, prompt("only A"), "only-a")
            service.submitPrompt(second, prompt("only B"), "only-b")
            runCurrent()
            assertEquals(listOf("only A"), bySession[first]?.promptsReceived.orEmpty().toList())
            assertEquals(listOf("only B"), bySession[second]?.promptsReceived.orEmpty().toList())
            service.detachSession(first)
            assertFalse(checkNotNull(bySession[first]).isOpen)
            assertTrue(checkNotNull(bySession[second]).isOpen)

            provider.failNew = true
            assertFailsWith<AcpRpcException> { service.spawnSession(profile.id, "/failed") }
            assertFalse(checkNotNull(provider.lastTransport).isOpen)
            assertEquals(setOf(first, second), store.listSessions().map { it.sessionId }.toSet())
        }
    }

    @Test
    fun scheduleQueuesDuringRunningAndAwaitingAnswerAndCannotAnswerTheQuestion() = runTest {
        val gate = CompletableDeferred<Unit>()
        val provider = FakeAcpBridgeProvider(emitAskQuestionOnFirstPrompt = true, promptBlockGate = gate)
        val hot = InMemoryAcpHotStateBacking()
        AcpSessionService(backgroundScope, InMemoryAcpStore(), hot, provider, enableWatchdog = false).use { service ->
            val sid = service.spawnSession(service.registerAgyFixture().id, "/work").sessionId
            service.submitPrompt(sid, prompt("ask"), "ask")
            runCurrent()
            assertTrue(service.deliverSystemEvent(sid, "first", 1, "due while running"))
            assertEquals(1, hot.listControls(sid).size)
            assertFalse("session/cancel" in assertNotNull(provider.lastTransport).methods)
            gate.complete(Unit)
            runCurrent()
            assertIs<AcpSessionStateValue.AwaitingAnswer>(service.getSessionSummary(sid)?.state)
            assertTrue(service.deliverSystemEvent(sid, "second", 2, "due while awaiting"))
            assertTrue(service.deliverSystemEvent(sid, "second", 2, "duplicate"))
            runCurrent()
            assertEquals(2, hot.listControls(sid).size)
            assertEquals(listOf("ask"), provider.lastTransport?.promptsReceived.orEmpty().toList())

            val pending = assertNotNull(service.getSessionSummary(sid)?.pendingAsk)
            service.submitAcpAskUserAnswer(sid, pending.askId, answer(pending.arguments.questions.single().id, "human answer"))
            runCurrent()
            val prompts = provider.lastTransport?.promptsReceived.orEmpty()
            assertEquals(4, prompts.size)
            assertEquals("ask", prompts[0])
            assertTrue(prompts[1].contains("\"answers\":[\"human answer\"]"))
            assertEquals(listOf("[Scheduled event #1]\ndue while running", "[Scheduled event #2]\ndue while awaiting"), prompts.drop(2))
        }
    }

    @Test
    fun scheduleAttachesOnlineButSettlesOfflineOnceAndReportsDeletedTarget() = runTest {
        val provider = FakeAcpBridgeProvider()
        val stopEvents = mutableListOf<AcpStopEvent>()
        val deleted = mutableListOf<AcpSessionId>()
        AcpSessionService(
            backgroundScope, InMemoryAcpStore(), InMemoryAcpHotStateBacking(), provider,
            enableWatchdog = false, onStopEvent = { event, _ -> stopEvents += event }, onDeleteSession = { deleted += it },
        ).use { service ->
            val sid = service.spawnSession(service.registerAgyFixture().id, "/work").sessionId
            service.detachSession(sid)
            assertTrue(service.deliverSystemEvent(sid, "online", 1, "wake"))
            runCurrent()
            assertEquals(2, provider.transports.size)
            assertEquals(listOf("[Scheduled event #1]\nwake"), provider.lastTransport?.promptsReceived.orEmpty().toList())
            service.detachSession(sid)
            provider.online = false
            assertTrue(service.deliverSystemEvent(sid, "offline", 2, "offline occurrence"))
            assertTrue(service.deliverSystemEvent(sid, "offline", 2, "offline duplicate"))
            val error = service.readEvents(sid).records.single { it.type == AcpCommitType.Error }
            assertTrue("\"schedule_id\":2" in error.payloadJson)
            assertTrue("offline occurrence" in error.payloadJson)
            assertEquals(1, stopEvents.filterIsInstance<AcpStopEvent.TurnFailed>().size)
            assertEquals(2, provider.transports.size)

            assertTrue(service.deleteSession(sid))
            assertEquals(listOf(sid), deleted)
            assertFalse(service.deliverSystemEvent(sid, "missing", 3, "orphan"))
        }
    }

    @Test
    fun appendsTheSamePromptOnNewAndDetachedResumeUnlessDisabled() = runTest {
        for (enabled in listOf(true, false)) {
            val provider = FakeAcpBridgeProvider(advertisePromptAppend = true)
            AcpSessionService(
                backgroundScope, InMemoryAcpStore(), InMemoryAcpHotStateBacking(), provider,
                enableWatchdog = false, injectKodexSystemPrompt = enabled,
            ).use { service ->
                val sid = service.spawnSession(service.registerAgyFixture().id, "/work").sessionId
                val first = checkNotNull(provider.lastTransport)
                provider.online = false
                service.onEnvironmentDisconnected("env-1", 1L)
                provider.generation = 2L
                provider.online = true
                service.setConfigOption(sid, "model", "quality")
                val second = checkNotNull(provider.lastTransport)
                val expected = if (enabled) renderAcpSystemPromptAppend() else null
                assertEquals(listOf("session/new" to expected), first.sessionOpenPrompts)
                assertEquals(listOf("session/resume" to expected), second.sessionOpenPrompts)
            }
        }
    }

    @Test
    fun catalogNonceInvalidatesOnCrudMetadataTurnAndConnectivityChanges() = runTest {
        val provider = FakeAcpBridgeProvider()
        AcpSessionService(backgroundScope, InMemoryAcpStore(), InMemoryAcpHotStateBacking(), provider, enableWatchdog = false)
            .use { service ->
                val stream = service.streamCatalogNonce()
                var previous = stream.first()
                assertEquals(1L, previous)
                suspend fun changed() {
                    val current = stream.first()
                    assertTrue(current > previous, "Expected nonce after $previous, got $current")
                    previous = current
                }
                val profile = service.upsertClientConfig(null, "Custom", "env-1", CustomFixtureCommand, emptyList(), emptyMap())
                changed()
                val sid = service.spawnSession(profile.id, "/work").sessionId
                changed()
                service.renameSession(sid, "Renamed")
                changed()
                service.setConfigOption(sid, "model", "quality")
                changed()
                val next = async { stream.first { it > previous } }
                runCurrent()
                service.submitPrompt(sid, prompt("hello"), "hello")
                assertTrue(next.await() > previous)
                runCurrent()
                changed()
                service.setArchived(sid, true)
                changed()
                provider.online = false
                service.onEnvironmentDisconnected("env-1", 1L)
                changed()
                provider.online = true
                service.onEnvironmentConnected("env-1")
                changed()
                assertTrue(service.deleteSession(sid))
                changed()
                assertTrue(service.deleteClientConfig(profile.id))
                changed()
            }
    }

    @Test
    fun detachedQuestionIsTheInitialSnapshotAndAnAnswerAttachesBeforeBypassingTheQueue() = runTest {
        val store = InMemoryAcpStore()
        val hot = InMemoryAcpHotStateBacking()
        val provider = FakeAcpBridgeProvider()
        AcpSessionService(backgroundScope, store, hot, provider, watchdogIntervalMs = 20L).use { service ->
            val sid = store.createSession(store.registerAgyFixture(), "ext-sess-1", "/work", "Work").sessionId
            store.appendCommit(sid, AcpCommitType.UserMessage, "{}")
            val ask = service.createAcpAskUser(sid, ContinueArgs)
            store.appendCommit(sid, AcpCommitType.TurnFinished, "{}")
            hot.enqueueScheduleControl(sid, "queued-later", AcpControl.SchedulePrompt("later", "queued-later", 1L, prompt("later"), 0L))
            service.onEnvironmentConnected("env-1")
            advanceTimeBy(100L)
            assertTrue(provider.transports.isEmpty())
            val snapshot = assertIs<AcpSessionStreamEvent.Snapshot>(service.streamSession(sid).first())
            assertIs<AcpSessionStateValue.Detached>(hot.getSnapshot(sid)?.state)
            assertEquals(AcpSessionStateValue.AwaitingAnswer, snapshot.summary.state)
            assertEquals(ask, snapshot.summary.pendingAsk)
            assertEquals(1, snapshot.summary.pendingInputCount)
            assertEquals(listOf(AcpPromptPart.Text("later")), snapshot.summary.pendingInputs.single().parts)
            service.submitAcpAskUserAnswer(sid, ask.askId, answer("continue", "answer"))
            runCurrent()
            val transport = assertNotNull(provider.lastTransport)
            assertEquals(listOf("session/resume", "session/prompt", "session/prompt"), transport.methods.drop(1))
            assertEquals(2, transport.promptsReceived.size)
            assertTrue(transport.promptsReceived.first().contains("\"answers\":[\"answer\"]"))
            assertEquals("later", transport.promptsReceived.last())
        }
    }

    @Test
    fun watchdogClearsExpiredAndUnleasedZombieTurnsAndContinuesOnlyAnOpenTail() = runTest {
        val store = InMemoryAcpStore()
        val hot = InMemoryAcpHotStateBacking { testScheduler.currentTime }
        val provider = FakeAcpBridgeProvider()
        recoveryService(store, hot, provider).use {
            val profile = store.registerAgyFixture()
            val open = store.createSession(profile, "ext-sess-1", "/work", "Open").sessionId
            val finished = store.createSession(profile, "finished", "/work", "Finished").sessionId
            store.appendCommit(open, AcpCommitType.UserMessage, "{}")
            repeat(64) { store.appendCommit(open, AcpCommitType.Reasoning, """{"text":"partial"}""") }
            store.appendCommit(finished, AcpCommitType.UserMessage, "{}")
            store.appendCommit(finished, AcpCommitType.TurnFinished, "{}")
            for ((sid, turnId) in listOf(open to "expired", finished to "no-lease")) {
                hot.commitState(sid, AcpHotSnapshot(
                    AcpSessionStateValue.Running(turnId, AcpRunningPhase.Streaming), store.latestSeq(sid),
                    "env-1", 1L, "stale-bridge",
                ))
            }
            assertTrue(hot.acquireTurnLease(open, "expired", 0L))
            assertEquals(listOf(open), hot.listExpiredTurnLeases(testScheduler.currentTime))
            advanceTimeBy(100L)
            assertEquals(listOf(Continuation), provider.lastTransport?.promptsReceived?.toList())
            assertEquals(1, provider.lastTransport?.methods?.count { it == "session/resume" })
            assertEquals(AcpSessionStateValue.Idle, hot.getSnapshot(open)?.state)
            assertIs<AcpSessionStateValue.Detached>(hot.getSnapshot(finished)?.state)
            assertTrue(hot.listExpiredTurnLeases(Long.MAX_VALUE).isEmpty())
        }
    }

    @Test
    fun disconnectedContinuationRetriesAndRealProgressResetsBackoff() = runTest {
        val store = InMemoryAcpStore()
        val hot = InMemoryAcpHotStateBacking { testScheduler.currentTime }
        val provider = FakeAcpBridgeProvider(promptBlockGate = CompletableDeferred())
        recoveryService(store, hot, provider).use {
            val sid = store.createSession(store.registerAgyFixture(), "ext-sess-1", "/work", "Work").sessionId
            store.appendCommit(sid, AcpCommitType.UserMessage, "{}")
            tick(10)
            assertEquals(listOf(Continuation), provider.transports.single().promptsReceived)
            provider.transports.last().close()
            runCurrent()
            tick(10)
            assertEquals(2, provider.transports.size)
            provider.transports.last().close()
            runCurrent()
            tick(29)
            assertEquals(2, provider.transports.size)
            tick(1)
            assertEquals(3, provider.transports.size)
            provider.transports.last().pushUpdate("""{"sessionUpdate":"plan","entries":[]}""")
            runCurrent()
            assertEquals(AcpCommitType.Plan, store.readEvents(sid).records.last().type)
            provider.transports.last().close()
            runCurrent()
            tick(10)
            assertEquals(4, provider.transports.size)
            assertTrue(provider.transports.all { it.promptsReceived == listOf(Continuation) })
        }
    }

    @Test
    fun aLiveTurnRenewsItsLeaseAndStopReleasesIt() = runTest {
        val backing = InMemoryAcpHotStateBacking()
        val renewals = mutableListOf<String>()
        val hot = object : AcpHotStateBacking by backing {
            override suspend fun renewTurnLease(sessionId: AcpSessionId, turnId: String, ttlMs: Long): Boolean {
                assertEquals(15_000L, ttlMs)
                renewals += turnId
                return backing.renewTurnLease(sessionId, turnId, ttlMs)
            }
        }
        val provider = FakeAcpBridgeProvider(promptBlockGate = CompletableDeferred())
        AcpSessionService(backgroundScope, InMemoryAcpStore(), hot, provider, enableWatchdog = false).use { service ->
            val sid = service.spawnSession(service.registerAgyFixture().id, "/work").sessionId
            assertTrue(service.submitPrompt(sid, prompt("long"), "long").accepted)
            runCurrent()
            val running = assertIs<AcpSessionStateValue.Running>(service.getSessionSummary(sid)?.state)
            advanceTimeBy(10_001L)
            assertEquals(listOf(running.turnId, running.turnId), renewals)
            assertFalse(hot.renewTurnLease(sid, "stale-owner", 15_000L))
            hot.releaseTurnLease(sid, "stale-owner")
            assertFalse(hot.acquireTurnLease(sid, "competing-owner", 15_000L))
            service.stopSession(sid)
            runCurrent()
            assertTrue(hot.listExpiredTurnLeases(Long.MAX_VALUE).isEmpty())
            assertEquals(AcpSessionStateValue.Stopped, service.getSessionSummary(sid)?.state)
        }
    }

    @Test
    fun reconnectDrainsPreservedQueueWithoutInventingAnExtraTurn() = runTest {
        val store = InMemoryAcpStore()
        val hot = InMemoryAcpHotStateBacking { testScheduler.currentTime }
        val provider = FakeAcpBridgeProvider(promptBlockGate = CompletableDeferred(), blockFirstBridgeOnly = true)
        recoveryService(store, hot, provider).use { service ->
            val sid = service.spawnSession(service.registerAgyFixture().id, "/work").sessionId
            assertTrue(service.deliverSystemEvent(sid, "original", 1, "original"))
            runCurrent()
            assertIs<AcpSessionStateValue.Running>(service.getSessionSummary(sid)?.state)
            for ((id, text) in listOf(2L to "first", 3L to "second")) {
                assertTrue(service.deliverSystemEvent(sid, text, id, text))
            }
            provider.online = false
            service.onEnvironmentDisconnected("env-1", 1L)
            runCurrent()
            assertIs<AcpSessionStateValue.Detached>(hot.getSnapshot(sid)?.state)
            assertEquals(2, hot.listControls(sid).size)
            assertTrue(store.deriveTailInterrupted(sid))
            provider.online = true
            provider.generation = 2L
            service.onEnvironmentConnected("env-1")
            tick(8)
            assertEquals(2, provider.transports.size)
            assertEquals(
                listOf("[Scheduled event #2]\nfirst", "[Scheduled event #3]\nsecond"),
                provider.lastTransport?.promptsReceived?.toList(),
            )
            assertTrue(hot.listControls(sid).isEmpty())
            assertEquals(AcpSessionStateValue.Idle, service.getSessionSummary(sid)?.state)
        }
    }

    @Test
    fun theWatchdogDrainsAnIdleEvictedQueueWithoutInventingAContinuation() = runTest {
        val hot = InMemoryAcpHotStateBacking { testScheduler.currentTime }
        val provider = FakeAcpBridgeProvider()
        val store = InMemoryAcpStore()
        AcpSessionService(
            backgroundScope, store, hot, provider, idleDetachTimeoutMs = 20L, watchdogIntervalMs = 1L,
            watchdogBackoffMs = listOf(10L), reconnectSettleMs = 8, nowMs = { testScheduler.currentTime },
        ).use { service ->
            val sid = service.spawnSession(service.registerAgyFixture().id, "/work").sessionId
            advanceTimeBy(25L)
            assertEquals(AcpSessionStateValue.Detached(AcpDetachReason.IdleEvicted), hot.getSnapshot(sid)?.state)
            hot.enqueueControl(sid, AcpControl.Prompt("later", prompt("later"), 0L))
            service.onEnvironmentConnected("env-1")
            tick(8)
            assertEquals(listOf("later"), provider.lastTransport?.promptsReceived?.toList())
            assertTrue("session/resume" in provider.lastTransport!!.methods)
            assertTrue(hot.listControls(sid).isEmpty())
        }
    }

    @Test
    fun liveThoughtAndMessageFollowersReceiveSnapshotDeltasAndEofAndToolsUpdateInPlace() = runTest {
        val hot = InMemoryAcpHotStateBacking()
        val provider = FakeAcpBridgeProvider(promptBlockGate = CompletableDeferred())
        AcpSessionService(backgroundScope, InMemoryAcpStore(), hot, provider, enableWatchdog = false).use { service ->
            val sid = service.spawnSession(service.registerAgyFixture().id, "/work").sessionId
            val states = mutableListOf<AcpSessionStateValue.Running>()
            var latestSeq = -1
            backgroundScope.launch {
                service.streamSession(sid).collect { event ->
                    if (event is AcpSessionStreamEvent.StateChanged) {
                        latestSeq = event.latestSeq
                        (event.state as? AcpSessionStateValue.Running)?.let(states::add)
                    }
                }
            }
            runCurrent()
            service.submitPrompt(sid, prompt("start"), "start")
            runCurrent()
            val peer = assertNotNull(provider.lastTransport)
            val initialNonce = service.streamCatalogNonce().first()
            peer.pushUpdate("""{"sessionUpdate":"session_info_update","title":"Live title"}""")
            runCurrent()
            assertEquals("Live title", service.getSessionSummary(sid)?.title)
            assertTrue(service.streamCatalogNonce().first() > initialNonce)
            service.renameSession(sid, "Manual title")
            val nonceAfterManualRename = service.streamCatalogNonce().first()
            peer.pushUpdate("""{"sessionUpdate":"session_info_update","title":"Live title"}""")
            peer.pushUpdate("""{"sessionUpdate":"session_info_update","title":"Another client title"}""")
            runCurrent()
            assertEquals("Manual title", service.getSessionSummary(sid)?.title)
            assertEquals(nonceAfterManualRename, service.streamCatalogNonce().first())
            peer.pushUpdate("""{"sessionUpdate":"agent_thought_chunk","content":{"text":"first "}}""")
            peer.pushUpdate("""{"sessionUpdate":"agent_thought_chunk","content":{"text":"thought"}}""")
            runCurrent()
            val thoughtKey = assertNotNull(states.last().activeThoughtKey)
            assertNull(states.last().activeTextKey)
            val thought = async { service.followActiveText(thoughtKey).toList() }
            runCurrent()
            peer.pushUpdate("""{"sessionUpdate":"agent_thought_chunk","content":{"text":"!"}}""")
            peer.pushUpdate("""{"sessionUpdate":"agent_message_chunk","content":{"text":"reply"}}""")
            runCurrent()
            assertEquals(listOf("first thought", "!"), thought.await())
            assertNull(states.last().activeThoughtKey)
            val messageKey = assertNotNull(states.last().activeTextKey)
            val message = async { service.followActiveText(messageKey).toList() }
            runCurrent()
            peer.pushUpdate("""{"sessionUpdate":"agent_message_chunk","content":{"text":"!"}}""")
            peer.pushUpdate("""{"sessionUpdate":"tool_call","toolCallId":"lookup","title":"Lookup","kind":"read","status":"pending","inputSummary":"sample"}""")
            runCurrent()
            val tool = states.last().activeToolCalls.single()
            assertEquals(listOf("reply", "!"), message.await())
            assertEquals(listOf("lookup", "Lookup", "read", "sample", "pending"), listOf(tool.toolCallId, tool.title, tool.kind, tool.inputSummary, tool.status))
            peer.pushUpdate("""{"sessionUpdate":"tool_call_update","toolCallId":"lookup","status":"running"}""")
            runCurrent()
            assertEquals(tool.copy(status = "running"), states.last().activeToolCalls.single())
            peer.pushUpdate("""{"sessionUpdate":"tool_call_update","toolCallId":"lookup","status":"completed"}""")
            runCurrent()
            assertTrue(states.last().activeToolCalls.isEmpty())
            assertTrue(service.followActiveText(messageKey).toList().isEmpty())
            val page = service.readEvents(sid)
            assertEquals(3, latestSeq)
            assertEquals(latestSeq, page.latestSeq)
            assertEquals(
                listOf(AcpCommitType.UserMessage, AcpCommitType.Reasoning, AcpCommitType.AssistantMessage, AcpCommitType.ToolCall),
                page.records.map { it.type },
            )
        }
    }

    @Test
    fun interruptedTailRequiresAnOpenUserTurnAndNoPendingQuestion() = runTest {
        val store = InMemoryAcpStore()
        val sid = store.createSession(store.registerAgyFixture(), "tail", "/work", "Work").sessionId
        store.appendCommit(sid, AcpCommitType.AssistantMessage, "{}")
        assertFalse(store.deriveTailInterrupted(sid))
        store.appendCommit(sid, AcpCommitType.UserMessage, "{}")
        assertTrue(store.deriveTailInterrupted(sid))
        val ask = AcpAskUserEntry(1, ContinueArgs, source = AcpAskUserSource.AcpNative, createdAt = kotlin.time.Clock.System.now())
        suspend fun snapshot(entry: AcpAskUserEntry) {
            store.appendCommit(sid, AcpCommitType.AskUserSnapshot, AcpContractJson.encodeToString(
                AcpAskUserSnapshot.serializer(), AcpAskUserSnapshot(listOf(entry)),
            ))
        }
        snapshot(ask)
        repeat(64) { store.appendCommit(sid, AcpCommitType.Reasoning, "{}") }
        assertFalse(store.deriveTailInterrupted(sid))
        snapshot(ask.copy(answer = answer("continue", "yes")))
        assertTrue(store.deriveTailInterrupted(sid))
        store.appendCommit(sid, AcpCommitType.TurnFinished, "{}")
        store.appendCommit(sid, AcpCommitType.Plan, "{}")
        assertFalse(store.deriveTailInterrupted(sid))
        store.appendCommit(sid, AcpCommitType.UserMessage, "{}")
        store.appendCommit(sid, AcpCommitType.Error, """{"message":"failed"}""")
        assertFalse(store.deriveTailInterrupted(sid))
    }

    @Test
    fun commitRangesFilterBeforeLimitingAndKeepBothDirectionsAscending() = runTest {
        val store = InMemoryAcpStore()
        val sid = store.createSession(store.registerAgyFixture(), "paged", "/work", "Work").sessionId
        store.appendCommit(sid, AcpCommitType.UserMessage, "{}")
        repeat(320) { index ->
            val type = if (index % 2 == 0) AcpCommitType.Reasoning else AcpCommitType.ToolCall
            store.appendCommit(sid, type, "intentionally not JSON")
        }
        store.appendCommit(sid, AcpCommitType.AssistantMessage, """{"text":"done"}""")
        assertEquals(4, store.countCommitsIn(sid, 7, 13, setOf(AcpCommitType.Reasoning)))
        assertEquals(0, store.countCommitsIn(sid, 7, 13, emptySet()))
        assertEquals(0, store.countCommitsIn(sid, 13, 7, AcpCommitType.WorkTypes))
        val oldest = store.queryCommits(sid, 7, 13, setOf(AcpCommitType.Reasoning), AcpCommitDirection.Asc, 2)
        val newest = store.queryCommits(sid, 7, 13, setOf(AcpCommitType.Reasoning), AcpCommitDirection.Desc, 2)
        assertEquals(listOf(7, 9), oldest.records.map { it.commitIndex })
        assertEquals(listOf(11, 13), newest.records.map { it.commitIndex })
        assertEquals(listOf(0, 321), store.queryCommits(
            sid, 0, 321, AcpCommitType.IndexTypes, AcpCommitDirection.Desc, 10,
        ).records.map { it.commitIndex })
        assertEquals(listOf(AcpCommitType.UserMessage, AcpCommitType.Reasoning), store.readEvents(sid, limit = 2).records.map { it.type })
        val previous = store.readEvents(sid, beforeSeq = 321, limit = 2)
        assertEquals(listOf(319, 320), previous.records.map { it.commitIndex })
        assertTrue(previous.hasMore)
        assertEquals(AcpCommitType.AssistantMessage, store.readEvents(sid, afterSeq = 320).records.single().type)
        val summary = store.readEvents(sid, limit = 2, view = AcpReadView.Summary)
        assertEquals(listOf(0, 321), summary.records.map { it.commitIndex })
        assertEquals(321, summary.latestSeq)
        assertFalse(summary.hasMore)
    }

    @Test
    fun waitIntentPreventsPromptBetweenCreateAndAwaitAndSnapshotsAreCumulative() = runTest {
        val store = InMemoryAcpStore()
        val provider = FakeAcpBridgeProvider()
        val notifications = mutableListOf<AcpAskUserEntry>()
        AcpSessionService(
            backgroundScope, store, InMemoryAcpHotStateBacking(), provider, enableWatchdog = false,
            onAskCreated = { _, entry, _ -> notifications += entry },
        ).use { service ->
            val sid = store.createSession(store.registerAgyFixture(), "sync", "/work", "Work").sessionId
            val events = mutableListOf<AcpSessionStreamEvent>()
            val live = backgroundScope.launch { service.streamSession(sid).collect { events += it } }
            runCurrent()
            assertEquals(-1, assertIs<AcpSessionStreamEvent.Snapshot>(events.single()).summary.latestSeq)
            val first = service.createAcpAskUser(sid, ContinueArgs, waitForAnswer = true)
            runCurrent()
            assertEquals(0, assertIs<AcpSessionStreamEvent.StateChanged>(events.last()).latestSeq)
            val second = service.createAcpAskUser(sid, ContinueArgs, waitForAnswer = true)
            runCurrent()
            assertEquals(listOf(first, second), notifications)
            val latest = assertIs<AcpSessionStreamEvent.StateChanged>(events.last())
            assertEquals(1, latest.latestSeq)
            assertEquals(first, latest.pendingAsk)
            live.cancel()
            val response = answer("continue", "yes")
            assertFailsWith<IllegalArgumentException> { service.submitAcpAskUserAnswer(sid, first.askId, answer("other", "yes")) }
            val firstAnswered = service.submitAcpAskUserAnswer(sid, first.askId, response)
            assertFailsWith<AcpAskAlreadyAnswered> { service.submitAcpAskUserAnswer(sid, first.askId, response) }
            assertFailsWith<AcpAskNotFound> { service.awaitAcpAskUserAnswer(sid, 999) }
            assertEquals(response, service.awaitAcpAskUserAnswer(sid, first.askId))
            assertEquals(second, service.getSessionSummary(sid)?.pendingAsk)
            val awaiting = async { service.awaitAcpAskUserAnswer(sid, second.askId) }
            runCurrent()
            val secondAnswered = service.submitAcpAskUserAnswer(sid, second.askId, response)
            assertEquals(response, awaiting.await())
            runCurrent()
            assertTrue(provider.transports.isEmpty())
            assertNull(service.getSessionSummary(sid)?.pendingAsk)
            val reconnected = assertIs<AcpSessionStreamEvent.Snapshot>(service.streamSession(sid).first()).summary
            assertEquals(3, reconnected.latestSeq)
            assertNull(reconnected.pendingAsk)
            val missing = service.readEvents(sid, afterSeq = latest.latestSeq, limit = 1)
            assertEquals(reconnected.latestSeq, missing.latestSeq)
            assertEquals(2, missing.records.single().commitIndex)
            assertTrue(missing.hasMore)
            val rest = service.readEvents(sid, afterSeq = missing.records.single().commitIndex, limit = 1)
            assertEquals(reconnected.latestSeq, rest.records.single().commitIndex)
            assertFalse(rest.hasMore)
            val rows = service.queryCommits(
                sid, 0, Int.MAX_VALUE, setOf(AcpCommitType.AskUserSnapshot), AcpCommitDirection.Asc, 10,
            ).records
            assertEquals(rows.drop(2), missing.records + rest.records)
            val history = rows.map { AcpContractJson.decodeFromString(AcpAskUserSnapshot.serializer(), it.payloadJson).entries }
            assertEquals(listOf(listOf(first), listOf(first, second), listOf(firstAnswered, second), listOf(firstAnswered, secondAnswered)), history)
        }
    }

    @Test
    fun answeredAsyncAskResumesOnceWhenEnvironmentReconnectsAfterRuntimeRestart() = runTest {
        val store = InMemoryAcpStore()
        val provider = FakeAcpBridgeProvider().apply { online = false }
        val sid = store.createSession(store.registerAgyFixture(), "offline", "/work", "Work").sessionId
        val args = ContinueArgs.copy(questions = listOf(
            ContinueArgs.questions.single().copy(options = listOf(AcpAskUserQuestionOption("Yes", ""))),
        ))
        val customAnswer = answer("continue", "After review")
        AcpSessionService(backgroundScope, store, InMemoryAcpHotStateBacking(), provider, enableWatchdog = false).use { service ->
            val ask = service.createAcpAskUser(sid, args)
            val pending = assertNotNull(store.deriveTailAwaitingAnswer(sid))
            assertEquals(ask, pending)
            assertFalse(pending.arguments.questions.single().isOther)
            assertEquals(AcpSessionStateValue.AwaitingAnswer, service.getSessionSummary(sid)?.state)
            service.submitAcpAskUserAnswer(sid, ask.askId, customAnswer)
            assertEquals(customAnswer, store.readAskLedger(sid).entries.single().answer)
            runCurrent()
            assertTrue(provider.transports.isEmpty())
        }
        recoveryService(store, InMemoryAcpHotStateBacking { testScheduler.currentTime }, provider).use { service ->
            provider.online = true
            service.onEnvironmentConnected("env-1")
            tick(100L)
            val transport = assertNotNull(provider.lastTransport)
            assertTrue(transport.promptsReceived.single().contains("\"answers\":[\"After review\"]"))
            assertEquals(1, provider.transports.size)
            assertEquals(AcpSessionStateValue.Idle, service.getSessionSummary(sid)?.state)
            assertNull(service.getSessionSummary(sid)?.pendingAsk)
        }
    }

    @Test
    fun invalidClientBindingsAreRejectedBeforeAllocatingAnIdOrOpeningABridge() = runTest {
        val provider = FakeAcpBridgeProvider()
        val backing = InMemoryAcpStore()
        val store = object : AcpStore by backing {
            override suspend fun allocateSessionId(): AcpSessionId = error("Invalid binding allocated a session ID")
        }
        val absentEnvironment = store.upsertClientConfig("absent-env", "Absent", "missing", "agy", emptyList(), emptyMap())
        val offline = store.registerAgyFixture()
        provider.online = false
        AcpSessionService(backgroundScope, store, InMemoryAcpHotStateBacking(), provider, enableWatchdog = false).use { service ->
            for (id in listOf("", "unknown-client", absentEnvironment.id, offline.id)) {
                assertFailsWith<IllegalArgumentException> { service.spawnSession(id, "/work") }
            }
            assertTrue(provider.transports.isEmpty())
            assertTrue(service.listSessions().isEmpty())
        }
    }

    @Test
    fun deletingClientDuringSpawnClosesTheBridgeWithoutPublishingAnUnboundSession() = runTest {
        val gate = CompletableDeferred<Unit>()
        val provider = FakeAcpBridgeProvider(newSessionGate = gate)
        val store = InMemoryAcpStore()
        AcpSessionService(backgroundScope, store, InMemoryAcpHotStateBacking(), provider, enableWatchdog = false).use { service ->
            val profile = service.registerAgyFixture()
            val spawn = async {
                assertFailsWith<AcpClientConfigConflict> { service.spawnSession(profile.id, "/work") }
            }
            try {
                runCurrent()
                val peer = provider.transports.single()
                assertEquals(listOf("initialize", "session/new"), peer.methods.toList())
                assertTrue(service.listSessions().isEmpty())
                assertTrue(service.deleteClientConfig(profile.id))
                gate.complete(Unit)
                spawn.await()
                assertFalse(peer.isOpen)
                assertTrue(service.listSessions(includeArchived = true).isEmpty())
            } finally {
                gate.complete(Unit)
            }
        }
    }

    @Test
    fun profilesProbeAndSpawnOnIndependentBridgesWithoutAgy() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val store = InMemoryAcpStore()
            val provider = FakeAcpBridgeProvider(agyAcp = false)
            AcpSessionService(scope, store, InMemoryAcpHotStateBacking(), provider).use { service ->
                val args = listOf("--acp", "two words")
                val defaults = mapOf("model" to "fast", "mode" to "review")
                val profile = service.upsertClientConfig(null, "Custom", "env-1", CustomFixtureCommand, args, defaults)
                assertEquals(profile.id, UUID.fromString(profile.id).toString())
                assertEquals("dev-box", profile.environmentName)
                assertTrue(profile.online)
                val discovered = service.probeClientConfigOptions(profile.id)
                val probe = provider.transports.single()
                assertEquals(listOf("initialize", "session/new", "session/close"), probe.methods)
                assertEquals(listOf("/tmp"), probe.newDirectories)
                assertFalse(probe.isOpen)
                assertTrue(service.listSessions().isEmpty())
                assertEquals(listOf("fast", "quality"), discovered.cachedConfigOptions.single().options.map { it.value })

                val renamed = service.upsertClientConfig(profile.id, "Renamed", "env-1", profile.command, args, defaults)
                assertEquals(discovered.cachedConfigOptions, renamed.cachedConfigOptions)
                val created = service.spawnSession(
                    clientConfigId = profile.id, cwd = "/project",
                    configOverrides = mapOf("model" to "quality"),
                )
                val firstBridge = provider.transports.last()
                assertEquals(listOf("model" to "quality", "mode" to "review"), firstBridge.setConfigCalls)
                assertEquals(profile.id, assertNotNull(store.getSession(created.sessionId)).clientConfigId)
                assertEquals(profile.id, created.clientConfigId)
                assertEquals("Renamed", created.clientName)
                assertEquals("quality", service.listClientConfigs().single().cachedConfigOptions.single().currentValue)

                val second = service.upsertClientConfig("other", "Other", "env-1", profile.command, listOf("--alternative"), emptyMap())
                val other = service.spawnSession(second.id, "/another")
                val otherBridge = provider.transports.last()
                assertEquals(
                    listOf(profile.command to args, profile.command to args, profile.command to second.args),
                    provider.launches,
                )
                for (summary in listOf(created, other)) {
                    assertEquals("ext-sess-1", store.getSession(summary.sessionId)?.externalSessionId)
                }
                service.setConfigOption(created.sessionId, "model", "fast")
                assertEquals("model" to "fast", firstBridge.setConfigCalls.last())
                assertTrue(otherBridge.setConfigCalls.isEmpty())

                for (changed in listOf(
                    profile.copy(environmentId = "another-env"),
                    profile.copy(command = "replacement"),
                    profile.copy(args = args.reversed()),
                )) {
                    assertFailsWith<AcpClientConfigConflict> {
                        store.upsertClientConfig(changed.id, changed.name, changed.environmentId, changed.command, changed.args, defaults)
                    }
                    assertNull(store.cacheClientConfigOptions(changed, discovered.cachedConfigOptions))
                    assertFailsWith<AcpClientConfigConflict> {
                        store.createSession(changed, "unexpected", "/work", "Unexpected")
                    }
                }
                assertFailsWith<AcpClientConfigConflict> { service.deleteClientConfig(profile.id) }
                val updatedDefaults = mapOf("model" to "quality")
                val edited = service.upsertClientConfig(profile.id, "Current name", "env-1", profile.command, args, updatedDefaults)
                assertEquals(updatedDefaults, edited.defaults)
                val catalogRow = service.listSessions().single { it.sessionId == created.sessionId }
                assertEquals(profile.id, catalogRow.clientConfigId)
                assertEquals(edited.name, catalogRow.clientName)

                service.onEnvironmentDisconnected("env-1", 1, firstBridge.bridgeId)
                assertIs<AcpSessionStateValue.Detached>(service.getSessionSummary(created.sessionId)?.state)
                assertIs<AcpSessionStateValue.Idle>(service.getSessionSummary(other.sessionId)?.state)
                assertTrue(otherBridge.isOpen)
                service.setConfigOption(created.sessionId, "model", "quality")
                assertEquals(profile.command to args, provider.launches.last())
                assertEquals(listOf("ext-sess-1"), provider.transports.last().resumedExternalSessionIds)
                service.setArchived(created.sessionId, true)
                assertFailsWith<AcpClientConfigConflict> { service.deleteClientConfig(profile.id) }
                assertTrue(service.deleteSession(created.sessionId))
                assertTrue(service.deleteClientConfig(profile.id))
                assertFalse(service.deleteClientConfig(profile.id))
                assertEquals(listOf(second.id), service.listClientConfigs().map { it.id })
                assertFailsWith<IllegalArgumentException> { service.probeClientConfigOptions(profile.id) }
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun streamLineDecoderReassemblesSplitUtf8AndCrlf() {
        val decoder = AcpStreamLineDecoder()
        val line1 = "{\"text\":\"你好世界\"}\r\n"
        val line2 = "{\"ok\":true}\n"
        val allBytes = (line1 + line2).encodeToByteArray()

        val emitted = mutableListOf<String>()
        for (b in allBytes) {
            emitted += decoder.feed(byteArrayOf(b))
        }
        assertEquals(listOf("{\"text\":\"你好世界\"}", "{\"ok\":true}"), emitted)
    }

    @Test
    fun spawnStreamsEventsAppliesConfigDefaultsAndEmitsStopEvent() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val store = InMemoryAcpStore()
            val hot = InMemoryAcpHotStateBacking()
            val stops = CopyOnWriteArrayList<AcpStopEvent>()
            val fakeProvider = FakeAcpBridgeProvider()
            val service = AcpSessionService(
                scope = scope,
                store = store,
                hotState = hot,
                envProvider = fakeProvider,
                onStopEvent = { event, _ -> stops += event },
            )

            val profile = service.registerAgyFixture(defaults = mapOf("model" to "gemini-2.5-pro", "mode" to "code"))
            val created = service.spawnSession(
                clientConfigId = profile.id,
                cwd = "/tmp/work",
                configOverrides = emptyMap(),
                initialParts = listOf(AcpPromptPart.Text("hello")),
            )

            assertEquals("work", created.title)
            assertEquals("dev-box", created.environmentName)
            assertEquals(profile.id, created.clientConfigId)
            assertEquals(profile.name, created.clientName)
            assertTrue(fakeProvider.lastTransport!!.setConfigCalls.any { it == ("model" to "gemini-2.5-pro") })
            assertTrue(fakeProvider.lastTransport!!.setConfigCalls.any { it == ("mode" to "accept-edits") })
            assertTrue(created.configOptions.none { it.id == "mode" })

            awaitCondition { service.getSessionSummary(created.sessionId)?.state is AcpSessionStateValue.Idle && stops.isNotEmpty() }

            val page = service.readEvents(created.sessionId, afterSeq = -1, limit = 50, view = AcpReadView.Full)
            assertTrue(page.records.any { it.type == AcpCommitType.AssistantMessage })
            assertTrue(page.records.any { it.type == AcpCommitType.TurnFinished })
            assertTrue(stops.any { it is AcpStopEvent.TurnCompleted && it.sessionId == created.sessionId })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun awaitingAnswerPausesQueueAllowsDirectBypassAndRecoversFromPgTail() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val store = InMemoryAcpStore()
            val hot = InMemoryAcpHotStateBacking()
            val fakeProvider = FakeAcpBridgeProvider(emitAskQuestionOnFirstPrompt = true)
            val stopped = CompletableDeferred<AcpStopEvent.AwaitingAnswer>()
            val service = AcpSessionService(
                scope = scope,
                store = store,
                hotState = hot,
                envProvider = fakeProvider,
                onStopEvent = { event, _ -> if (event is AcpStopEvent.AwaitingAnswer) stopped.complete(event) },
            )

            val created = service.spawnSession(
                clientConfigId = service.registerAgyFixture().id,
                cwd = "/tmp/work",
            )
            assertTrue(service.submitPrompt(created.sessionId, prompt("ask me something"), "ask-native").accepted)
            val event = withTimeout(3_000L) { stopped.await() }
            val summary = assertNotNull(service.getSessionSummary(created.sessionId))
            assertEquals(AcpSessionStateValue.AwaitingAnswer, summary.state)
            val pending = assertNotNull(summary.pendingAsk)
            assertEquals(created.sessionId, assertIs<AcpStopEvent.AwaitingAnswer>(event).sessionId)
            assertEquals(pending, event.ask)
            assertEquals(AcpAskUserSource.AcpNative, pending.source)
            val question = pending.arguments.questions.single()
            assertEquals("Which branch?", question.question)
            assertTrue(question.isOther)
            assertEquals(listOf("main", "dev"), question.options?.map { it.label })
            val queued = service.submitPrompt(created.sessionId, prompt("later"), "later")
            assertTrue(queued.accepted)
            assertEquals(listOf(AcpPromptPart.Text("later")), service.getSessionSummary(created.sessionId)?.pendingInputs?.single()?.parts)
            service.submitAcpAskUserAnswer(created.sessionId, pending.askId, answer(question.id, "main"))

            awaitCondition {
                val s = service.getSessionSummary(created.sessionId)
                s?.state is AcpSessionStateValue.Idle && s.pendingInputCount == 0
            }
            val prompts = fakeProvider.lastTransport!!.promptsReceived
            assertEquals(3, prompts.size)
            assertEquals("ask me something", prompts.first())
            assertTrue(prompts[1].contains("\"answers\":[\"main\"]"))
            assertEquals("later", prompts.last())
            val page = store.readEvents(created.sessionId, afterSeq = -1, limit = 100, view = AcpReadView.Full)
            assertFalse(page.records.any { it.type == AcpCommitType.ToolCall && "call-ask-1" in it.payloadJson })
            assertTrue(page.records.any { it.type == AcpCommitType.AssistantMessage && "Which branch? main / dev" in it.payloadJson })
            assertEquals(2, page.records.count { it.type == AcpCommitType.AskUserSnapshot })
            assertNull(store.deriveTailAwaitingAnswer(created.sessionId))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun reattachedTurnSuppressesOnlyCompletedNativeAskWithValidQuestions() = runTest {
        val store = InMemoryAcpStore()
        val sid = store.createSession(store.registerAgyFixture(), "reattach", "/work", "Work").sessionId
        val provider = FakeAcpBridgeProvider(promptBlockGate = CompletableDeferred())
        AcpSessionService(backgroundScope, store, InMemoryAcpHotStateBacking(), provider, enableWatchdog = false).use { service ->
            service.submitPrompt(sid, prompt("resume"), "resume")
            runCurrent()
            val peer = assertNotNull(provider.lastTransport)
            assertTrue("session/resume" in peer.methods)
            val questions = """{"questions":[{"question":"Which branch?","options":["main","dev"]}]}"""
            peer.pushUpdate("""{"sessionUpdate":"tool_call","toolCallId":"replay","name":"ask_question","status":"in_progress","rawInput":$questions}""")
            runCurrent()
            val streaming = assertIs<AcpSessionStateValue.Running>(service.getSessionSummary(sid)?.state)
            assertEquals(listOf("replay"), streaming.activeToolCalls.map { it.toolCallId })
            peer.pushUpdate("""{"sessionUpdate":"tool_call_update","toolCallId":"replay","status":"completed"}""")
            peer.pushUpdate("""{"sessionUpdate":"tool_call","toolCallId":"error","name":"ask_question","status":"failed","rawInput":$questions}""")
            peer.pushUpdate("""{"sessionUpdate":"tool_call","toolCallId":"unknown","name":"ask_question","status":"completed"}""")
            runCurrent()
            val running = assertIs<AcpSessionStateValue.Running>(service.getSessionSummary(sid)?.state)
            assertTrue(running.activeToolCalls.isEmpty())
            peer.finishActivePrompt("end_turn")
            runCurrent()

            val records = store.readEvents(sid, afterSeq = -1, limit = 50, view = AcpReadView.Full).records
            assertEquals(listOf("error", "unknown"), records.filter { it.type == AcpCommitType.ToolCall }.map {
                it.parsePayload()?.stringField("toolCallId")
            })
            assertFalse(records.any { it.type == AcpCommitType.AskUserSnapshot })
        }
    }

    @Test
    fun stopClearsQueueStaysStoppedOnDisconnectAndWakesWaiters() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val store = InMemoryAcpStore()
            val hot = InMemoryAcpHotStateBacking()
            val promptGate = CompletableDeferred<Unit>()
            val fakeProvider = FakeAcpBridgeProvider(promptBlockGate = promptGate)
            val wokeWaiters = CopyOnWriteArrayList<Pair<AcpSessionId, Int>>()
            val service = AcpSessionService(
                scope = scope,
                store = store,
                hotState = hot,
                envProvider = fakeProvider,
                onStopEvent = { event, waiters ->
                    for (agentId in waiters) {
                        wokeWaiters += (event.sessionId to agentId)
                    }
                },
            )

            val created = service.spawnSession(
                clientConfigId = service.registerAgyFixture().id,
                cwd = "/tmp/work",
            )
            val receipt = service.submitPrompt(created.sessionId, prompt("long-running"), "long-running")
            awaitCondition { service.getSessionSummary(created.sessionId)?.state is AcpSessionStateValue.Running }
            val runningState = assertIs<AcpSessionStateValue.Running>(
                service.getSessionSummary(created.sessionId)!!.state,
            )
            assertTrue(receipt.accepted)

            // Cannot delete while running.
            assertFailsWith<IllegalStateException> {
                service.deleteSession(created.sessionId)
            }

            // Enqueue another prompt while running.
            assertTrue(service.deliverSystemEvent(created.sessionId, "second", 2, "second"))
            assertEquals(1, service.getSessionSummary(created.sessionId)!!.pendingInputCount)

            // Register built-in agent waiter while Running on this turnId.
            val alreadyReadyWhileRunning = service.registerAwaitOrCheckReady(
                sessionId = created.sessionId,
                expectedTurnId = runningState.turnId,
                agentId = 42,
            )
            assertFalse(alreadyReadyWhileRunning)

            // Stop clears the queue and wakes the turn's waiters.
            service.stopSession(created.sessionId)
            awaitCondition { service.getSessionSummary(created.sessionId)?.state == AcpSessionStateValue.Stopped && wokeWaiters.isNotEmpty() }
            assertEquals(0, service.getSessionSummary(created.sessionId)!!.pendingInputCount)
            assertTrue(wokeWaiters.any { it == (created.sessionId to 42) })

            // The stale turn ID is now ready.
            val readyNow = service.registerAwaitOrCheckReady(
                sessionId = created.sessionId,
                expectedTurnId = runningState.turnId,
                agentId = 42,
            )
            assertTrue(readyNow)

            // Rename and archive leave the stopped boundary intact.
            val renamed = service.renameSession(created.sessionId, "Renamed")
            assertEquals("Renamed", renamed.title)
            val archived = service.setArchived(created.sessionId, true)
            assertTrue(archived.archived)

            service.onEnvironmentDisconnected("env-1", generation = 1L)
            val afterDisconnect = service.getSessionSummary(created.sessionId)!!
            assertEquals(AcpSessionStateValue.Stopped, afterDisconnect.state)

            // The stopped session can now be deleted.
            service.deleteSession(created.sessionId)
            assertTrue(service.listSessions(includeArchived = true).isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun keepSessionAlivePrewarmsDetachedSessionRenewsIdleTtlAndSkipsOfflineOrExternalMissing() = runTest {
        val store = InMemoryAcpStore()
        val hot = InMemoryAcpHotStateBacking()
        val provider = FakeAcpBridgeProvider()
        AcpSessionService(
            backgroundScope, store, hot, provider,
            idleDetachTimeoutMs = 100L, enableWatchdog = false,
        ).use { service ->
            assertFailsWith<NoSuchElementException> { service.keepSessionAlive(AcpSessionId(999)) }

            val sid = store.createSession(store.registerAgyFixture(), "ext-sess-1", "/work", "Work").sessionId
            provider.online = false
            service.keepSessionAlive(sid)
            runCurrent()
            assertTrue(provider.transports.isEmpty())

            provider.online = true
            service.keepSessionAlive(sid)
            runCurrent()
            assertEquals(AcpSessionStateValue.Idle, service.getSessionSummary(sid)?.state)
            assertEquals(1, provider.lastTransport?.methods?.count { it == "session/resume" })

            repeat(3) {
                advanceTimeBy(60L)
                runCurrent()
                service.keepSessionAlive(sid)
                runCurrent()
                assertEquals(AcpSessionStateValue.Idle, service.getSessionSummary(sid)?.state)
            }

            advanceTimeBy(120L)
            runCurrent()
            assertEquals(
                AcpSessionStateValue.Detached(AcpDetachReason.IdleEvicted),
                service.getSessionSummary(sid)?.state,
            )
            assertFalse(checkNotNull(provider.lastTransport).isOpen)

            hot.commitState(
                sid,
                AcpHotSnapshot(AcpSessionStateValue.Detached(AcpDetachReason.ExternalMissing), -1, "env-1", 1L, null),
            )
            service.keepSessionAlive(sid)
            runCurrent()
            assertEquals(1, provider.lastTransport?.methods?.count { it == "session/resume" })
        }
    }

    @Test
    fun promptQueuedDuringBackgroundPrewarmDrainsAutomaticallyWhenAttachCompletes() = runTest {
        val resumeGate = CompletableDeferred<Unit>()
        val store = InMemoryAcpStore()
        val hot = InMemoryAcpHotStateBacking()
        val provider = FakeAcpBridgeProvider(resumeGate = resumeGate)
        AcpSessionService(
            backgroundScope, store, hot, provider,
            idleDetachTimeoutMs = 5_000L, enableWatchdog = false,
        ).use { service ->
            val sid = store.createSession(store.registerAgyFixture(), "ext-sess-1", "/work", "Work").sessionId
            service.keepSessionAlive(sid)
            runCurrent()
            assertEquals(AcpSessionStateValue.Attaching, service.getSessionSummary(sid)?.state)

            val receipt = service.submitPrompt(sid, prompt("while-attaching"), "while-attaching")
            assertTrue(receipt.accepted)
            assertEquals(AcpSessionStateValue.Attaching, service.getSessionSummary(sid)?.state)

            resumeGate.complete(Unit)
            runCurrent()
            assertEquals(listOf("while-attaching"), provider.lastTransport?.promptsReceived?.toList())
            assertEquals(AcpSessionStateValue.Idle, service.getSessionSummary(sid)?.state)
            assertEquals(0, service.getSessionSummary(sid)?.pendingInputCount)
        }
    }

    @Test
    fun answerSubmittedDuringBackgroundPrewarmAwaitsAttachAndBypassesQueue() = runTest {
        val resumeGate = CompletableDeferred<Unit>()
        val store = InMemoryAcpStore()
        val hot = InMemoryAcpHotStateBacking()
        val provider = FakeAcpBridgeProvider(resumeGate = resumeGate)
        AcpSessionService(
            backgroundScope, store, hot, provider,
            idleDetachTimeoutMs = 5_000L, enableWatchdog = false,
        ).use { service ->
            val sid = store.createSession(store.registerAgyFixture(), "ext-sess-1", "/work", "Work").sessionId
            store.appendCommit(sid, AcpCommitType.UserMessage, "{}")
            val ask = service.createAcpAskUser(sid, ContinueArgs)
            store.appendCommit(sid, AcpCommitType.TurnFinished, "{}")
            hot.enqueueScheduleControl(sid, "queued-later", AcpControl.SchedulePrompt("later", "queued-later", 1L, prompt("later"), 0L))

            service.keepSessionAlive(sid)
            runCurrent()
            assertEquals(AcpSessionStateValue.Attaching, service.getSessionSummary(sid)?.state)

            service.submitAcpAskUserAnswer(sid, ask.askId, answer("continue", "answer"))
            runCurrent()
            assertTrue(provider.lastTransport?.promptsReceived?.isEmpty() == true)

            resumeGate.complete(Unit)
            runCurrent()
            val prompts = assertNotNull(provider.lastTransport?.promptsReceived)
            assertEquals(2, prompts.size)
            assertTrue(prompts.first().contains("\"answers\":[\"answer\"]"))
            assertEquals("later", prompts.last())
        }
    }

    private suspend fun awaitCondition(timeoutMs: Long = 3_000L, predicate: suspend () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!predicate()) {
                delay(15L)
            }
        }
    }
}

private const val Continuation = "Connection was briefly interrupted; please continue your previous task."
private const val AgyFixtureCommand = "agy"
private const val CustomFixtureCommand = "custom-cli"
private val AgyFixtureArgs = listOf("--acp")
private val ContinueArgs = AcpAskUserArgs(listOf(AcpAskUserQuestion("continue", "Continue", "Continue?")))

private suspend fun AcpStore.registerAgyFixture(): AcpClientConfig =
    upsertClientConfig("fixture-agy", "Fixture agy", "env-1", AgyFixtureCommand, AgyFixtureArgs, emptyMap())

private suspend fun AcpSessionService.registerAgyFixture(defaults: Map<String, String> = emptyMap()): AcpClientConfig =
    upsertClientConfig("fixture-agy", "Fixture agy", "env-1", AgyFixtureCommand, AgyFixtureArgs, defaults)

private fun prompt(text: String): List<AcpPromptPart> = listOf(AcpPromptPart.Text(text))

private fun answer(question: String, value: String) =
    AcpAskUserAnswer(mapOf(question to AcpAskUserQuestionAnswer(listOf(value))))

private class FakeAcpBridgeProvider(
    private val emitAskQuestionOnFirstPrompt: Boolean = false,
    private val promptBlockGate: CompletableDeferred<Unit>? = null,
    private val agyAcp: Boolean = true,
    var failResume: Boolean = false,
    private val blockFirstBridgeOnly: Boolean = false,
    private val resumeGate: CompletableDeferred<Unit>? = null,
    private val advertisePromptAppend: Boolean = false,
    private val newSessionGate: CompletableDeferred<Unit>? = null,
) : AcpEnvironmentBridgeProvider {
    val transports = CopyOnWriteArrayList<FakeAcpTransport>()
    val launches = CopyOnWriteArrayList<Pair<String, List<String>>>()
    val sessionIds = CopyOnWriteArrayList<AcpSessionId?>()
    val lastTransport: FakeAcpTransport? get() = transports.lastOrNull()
    var online = true
    var generation = 1L
    var failNew = false
    private val descriptor get() = AcpEnvironmentDescriptor(
        environmentId = "env-1",
        displayName = "dev-box",
        online = online,
        agyAcp = agyAcp,
        generation = generation,
    )

    override fun listAcpEnvironments(): List<AcpEnvironmentDescriptor> = listOf(descriptor)

    override fun resolveEnvironmentByName(name: String): AcpEnvironmentDescriptor? =
        descriptor.takeIf { it.displayName == name }

    override fun resolveEnvironmentById(environmentId: String): AcpEnvironmentDescriptor? =
        descriptor.takeIf { it.environmentId == environmentId }

    override suspend fun openTransport(
        environmentId: String, command: String, args: List<String>, sessionId: AcpSessionId?,
    ): Pair<Long, AcpTransport> {
        check(environmentId == descriptor.environmentId)
        val externalSessionId = when (command) {
            AgyFixtureCommand -> "ext-sess-${checkNotNull(sessionId).value}"
            CustomFixtureCommand -> "ext-sess-1"
            else -> error("Unknown fixture command: $command")
        }
        val gate = promptBlockGate.takeIf { !blockFirstBridgeOnly || transports.isEmpty() }
        val transport = FakeAcpTransport(
            emitAskQuestionOnFirstPrompt, gate, command == CustomFixtureCommand, failResume, resumeGate,
            externalSessionId, failNew, advertisePromptAppend, newSessionGate,
        )
        launches += command to args
        sessionIds += sessionId
        transports += transport
        return generation to transport
    }
}

private class FakeAcpTransport(
    private val emitAskQuestionOnFirstPrompt: Boolean,
    private val promptBlockGate: CompletableDeferred<Unit>?,
    private val profile: Boolean,
    private val failResume: Boolean,
    private val resumeGate: CompletableDeferred<Unit>? = null,
    private var externalSessionId: String = "ext-sess-1",
    private val failNew: Boolean = false,
    private val advertisePromptAppend: Boolean = false,
    private val newSessionGate: CompletableDeferred<Unit>? = null,
) : AcpTransport {
    private val incoming = Channel<String>(Channel.UNLIMITED)
    private val closed = AtomicBoolean(false)
    private val responses = SupervisorJob()
    val promptsReceived = CopyOnWriteArrayList<String>()
    val setConfigCalls = CopyOnWriteArrayList<Pair<String, String>>()
    val methods = CopyOnWriteArrayList<String>()
    val newDirectories = CopyOnWriteArrayList<String>()
    val resumedExternalSessionIds = CopyOnWriteArrayList<String>()
    val sessionOpenPrompts = CopyOnWriteArrayList<Pair<String, String?>>()
    override val bridgeId: String = UUID.randomUUID().toString()
    private var activePromptId: Int? = null
    var deferCancelResponse = false
    var failAfterPromptWrite: String? = null
    private var model = "fast"

    private fun configOptions() = if (profile) AcpContractJson.parseToJsonElement(
        """[{"id":"model","name":"Model","currentValue":"$model","options":[{"group":"available","name":"Available","options":[{"value":"fast","name":"Fast"},{"value":"quality","name":"Quality"}]}]}]""",
    ) else buildJsonArray {}

    override val isOpen: Boolean
        get() = !closed.get()

    override val incomingLines: Flow<String> = incoming.receiveAsFlow()

    override suspend fun sendLine(jsonRpcLine: String) {
        val line = jsonRpcLine.trim()
        if (line.isEmpty()) return
        val obj = AcpContractJson.parseToJsonElement(line).jsonObject
        val id = obj["id"]?.jsonPrimitive?.intOrNull
        val method = obj["method"]?.jsonPrimitive?.contentOrNull ?: return
        methods += method
        val params = obj["params"]?.jsonObject

        when (method) {
            "initialize" -> {
                if (id != null) {
                    emitJson(
                        buildJsonObject {
                            put("jsonrpc", "2.0")
                            put("id", id)
                            put("result", buildJsonObject {
                                put("protocolVersion", 1)
                                if (advertisePromptAppend) {
                                    put("_meta", AcpContractJson.parseToJsonElement("""{"antigravity":{"systemPrompt":{"append":true}}}"""))
                                }
                            })
                        },
                    )
                }
            }
            "session/new", "session/resume", "session/load" -> {
                val prompt = params?.get("_meta")?.jsonObject?.get("antigravity")?.jsonObject
                    ?.get("systemPrompt")?.jsonObject?.get("append")?.jsonPrimitive?.content
                sessionOpenPrompts += method to prompt
                if (method == "session/new") {
                    newDirectories += params!!.getValue("cwd").jsonPrimitive.content
                    newSessionGate?.await()
                } else {
                    externalSessionId = params!!.getValue("sessionId").jsonPrimitive.content
                    if (method == "session/resume") resumedExternalSessionIds += externalSessionId
                }
                if (method == "session/resume") resumeGate?.await()
                if (id != null) {
                    if ((method == "session/new" && failNew) || (method != "session/new" && failResume)) {
                        emitJson(AcpContractJson.parseToJsonElement(
                            """{"jsonrpc":"2.0","id":$id,"error":{"code":-32000,"message":"session not found"}}""",
                        ).jsonObject)
                        return
                    }
                    emitJson(
                        buildJsonObject {
                            put("jsonrpc", "2.0")
                            put("id", id)
                            put(
                                "result",
                                buildJsonObject {
                                    put("sessionId", externalSessionId)
                                    put("configOptions", configOptions())
                                },
                            )
                        },
                    )
                }
            }
            "session/set_config_option" -> {
                val cid = params?.get("configId")?.jsonPrimitive?.contentOrNull.orEmpty()
                val value = params?.get("value")?.jsonPrimitive?.contentOrNull.orEmpty()
                setConfigCalls += (cid to value)
                if (cid == "model") model = value
                if (id != null) {
                    emitJson(
                        buildJsonObject {
                            put("jsonrpc", "2.0")
                            put("id", id)
                            put("result", buildJsonObject { put("configOptions", configOptions()) })
                        },
                    )
                }
            }
            "session/prompt" -> {
                val extracted = params?.get("prompt")?.jsonArray?.firstOrNull()?.jsonObject
                    ?.get("text")?.jsonPrimitive?.content.orEmpty()
                promptsReceived += extracted
                if (extracted == failAfterPromptWrite) error("Prompt write failed after bytes were accepted.")
                val isFirst = promptsReceived.size == 1
                if (promptBlockGate != null && isFirst) {
                    if (emitAskQuestionOnFirstPrompt) {
                        // The fake gate holds the ACP response, not the transport write.
                        CoroutineScope(currentCoroutineContext().minusKey(Job) + responses).launch {
                            promptBlockGate.await()
                            respondToPrompt(id, extracted, isFirst)
                        }
                    } else {
                        activePromptId = id
                    }
                    return
                }
                respondToPrompt(id, extracted, isFirst)
            }
            "session/cancel" -> {
                if (!deferCancelResponse) finishActivePrompt("cancelled")
            }
            "session/close" -> {
                if (id != null) {
                    emitJson(
                        buildJsonObject {
                            put("jsonrpc", "2.0")
                            put("id", id)
                            put("result", buildJsonObject {})
                        },
                    )
                }
            }
        }
    }

    suspend fun finishActivePrompt(reason: String) {
        val id = activePromptId ?: return
        activePromptId = null
        emitJson(buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("result", buildJsonObject { put("stopReason", reason) })
        })
    }

    private suspend fun respondToPrompt(id: Int?, extracted: String, isFirst: Boolean) {
                emitUpdate(
                    buildJsonObject {
                        put("sessionUpdate", "agent_message_chunk")
                        put("content", buildJsonObject { put("type", "text"); put("text", "reply:$extracted") })
                    },
                )
                if (emitAskQuestionOnFirstPrompt && isFirst) {
                    val nativeAsk = buildJsonObject {
                        put("sessionUpdate", "tool_call_update")
                        put("toolCallId", "call-ask-1")
                        put("name", "ask_question")
                        put("status", "pending")
                        put("args", buildJsonObject {
                            put("questions", buildJsonArray {
                                add(buildJsonObject {
                                    put("question", "Which branch?")
                                    put("options", buildJsonArray {
                                        add(JsonPrimitive("main"))
                                        add(JsonPrimitive("dev"))
                                    })
                                })
                            })
                        })
                    }
                    emitUpdate(nativeAsk)
                    emitUpdate(nativeAsk)
                    emitUpdate(buildJsonObject {
                        put("sessionUpdate", "agent_message_chunk")
                        put("content", buildJsonObject { put("type", "text"); put("text", "Which branch? main / dev") })
                    })
                }
                if (emitAskQuestionOnFirstPrompt && promptsReceived.size == 2) {
                    // The answer continuation can finish the previous call with only its ID and status.
                    pushUpdate("""{"sessionUpdate":"tool_call_update","toolCallId":"call-ask-1","status":"completed"}""")
                }
                if (id != null) {
                    emitJson(
                        buildJsonObject {
                            put("jsonrpc", "2.0")
                            put("id", id)
                            put("result", buildJsonObject { put("stopReason", "end_turn") })
                        },
                    )
                }
    }

    fun pushUpdate(update: String) = emitUpdate(AcpContractJson.parseToJsonElement(update).jsonObject)

    private fun emitUpdate(update: JsonObject) {
        emitJson(
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("method", "session/update")
                put(
                    "params",
                    buildJsonObject {
                        put("sessionId", externalSessionId)
                        put("update", update)
                    },
                )
            },
        )
    }

    private fun emitJson(obj: JsonObject) {
        incoming.trySend(AcpContractJson.encodeToString(JsonObject.serializer(), obj))
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            responses.cancel()
            incoming.close()
        }
    }
}
