@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.agentruntime.impl

import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.modelcatalog.ProviderCatalogConfig
import io.github.stream29.kodex.openai.client.contract.OpenAiModelCatalogFetchResult
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentruntime.contract.TurnNotificationCallbacks
import io.github.stream29.kodex.agentruntime.contract.TurnStreamPublishResult
import io.github.stream29.kodex.agentruntime.contract.TurnStreamSink
import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnLease
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.contract.TurnStream
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.ModelsResponse
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.openai.modelcatalog.ownedProviderModelCatalog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.AbstractLongTimeSource
import kotlin.time.DurationUnit
import kotlin.time.Instant

private class VirtualLongTimeSource(private val nowMs: () -> Long) : AbstractLongTimeSource(DurationUnit.MILLISECONDS) {
    override fun read(): Long = nowMs()
}

val turnStreamAndHeartbeatTest by testSuite(testConfig = TestConfig.testScope(isEnabled = false)) {
    test("D1 hot path does zero per-token PG frontier queries, short-circuits non-visible events, and classifies FencedRejected/GapOrConflict") {
        runTest {
            val backing = InMemoryKodexAgentStorage(testSettings, testAgent)
            val frontierReads = AtomicInteger(0)
            val countingStorage = object : MutableKodexAgentStorage by backing {
                override suspend fun currentMainTrackFrontier(): MainTrackFrontier {
                    frontierReads.incrementAndGet()
                    return backing.currentMainTrackFrontier()
                }
            }
            val publishedEvents = mutableListOf<AgentStreamEvent>()
            val openedStreams = mutableListOf<TurnStream>()
            val closedLeases = mutableListOf<TurnLeaseId>()
            var nextResult: TurnStreamPublishResult = TurnStreamPublishResult.Appended(1uL)
            val sink = object : TurnStreamSink {
                override suspend fun openStream(agentId: AgentId, leaseId: TurnLeaseId, stream: TurnStream) {
                    openedStreams += stream
                }

                override suspend fun publish(
                    agentId: AgentId,
                    leaseId: TurnLeaseId,
                    stream: TurnStream,
                    event: AgentStreamEvent,
                ): TurnStreamPublishResult {
                    publishedEvents += event
                    return nextResult
                }

                override suspend fun renewStream(agentId: AgentId, leaseId: TurnLeaseId, stream: TurnStream): Boolean = true

                override suspend fun closeStream(agentId: AgentId, leaseId: TurnLeaseId) {
                    closedLeases += leaseId
                }
            }

            var readsDuringTokens = -1
            val provider = ScriptedProvider {
                withStreamingOutput {
                    val beforeTokens = frontierReads.get()
                    repeat(20) { i ->
                        nextResult = TurnStreamPublishResult.Appended((i + 1).toULong())
                        emit(AgentStreamEvent.TextDelta(delta = "tok-$i"))
                    }
                    emit(AgentStreamEvent.ToolStatusChanged(status = "running", summary = "ignore"))
                    emit(AgentStreamEvent.UnknownItem(diagnostic = "ignore"))
                    readsDuringTokens = frontierReads.get() - beforeTokens

                    // GapOrConflict reports a structured stream conflict error without killing the turn.
                    nextResult = TurnStreamPublishResult.GapOrConflict("offset_gap")
                    emit(AgentStreamEvent.TextDelta(delta = "conflict-trigger"))

                    // FencedRejected immediately aborts with TurnOwnershipLost (CancellationException).
                    nextResult = TurnStreamPublishResult.FencedRejected
                    assertFailsWith<TurnOwnershipLost> {
                        emit(AgentStreamEvent.TextDelta(delta = "fenced-trigger"))
                    }
                }
                RequestFinish.Finish
            }

            fixture(provider = provider, storage = countingStorage, streamSink = sink) { f ->
                f.store.enqueueControl(testAgent, steer("stream-hot-path"))
                f.runtime.drainControls()
                assertEquals(0, readsDuringTokens, "Hot streaming tokens must perform 0 PG frontier queries")
                assertEquals(1, openedStreams.size)
                assertTrue(closedLeases.isNotEmpty())
                // 20 TextDelta + 1 conflict-trigger + 1 fenced-trigger = 22; ToolStatusChanged & UnknownItem never hit sink.
                assertEquals(22, publishedEvents.size)
                assertTrue(publishedEvents.none { it is AgentStreamEvent.ToolStatusChanged || it is AgentStreamEvent.UnknownItem })
                val streamError = f.errors.single()
                assertEquals("stream", streamError.kind)
                assertEquals("STREAM_CONFLICT", streamError.code)
                assertEquals("offset_gap", streamError.message)
            }
        }
    }

    test("D3 startTurn skips redundant getTurnState RTT before transitionTurnState and catches concurrent Stop via CAS") {
        runTest {
            // Normal startup performs 0 getTurnState calls before onLeaseAcquired.
            run {
                val getTurnStateBeforeAcquired = AtomicInteger(0)
                val acquired = CompletableDeferred<Unit>()
                InMemoryTurnStore().use { backingStore ->
                    val countingStore = object : TurnStore by backingStore {
                        override suspend fun getTurnState(agentId: AgentId): TurnState {
                            if (!acquired.isCompleted) getTurnStateBeforeAcquired.incrementAndGet()
                            return backingStore.getTurnState(agentId)
                        }
                    }
                    mockOpenAiClient { fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(ModelsResponse()) } }.use { client ->
                        ownedProviderModelCatalog(client, config = ProviderCatalogConfig("test", ProviderTarget("https://example.invalid", "test-token"))).use { catalog ->
                            val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
                            val runtime = runtimeForTest(storage, countingStore, catalog, client, ScriptedProvider())
                            runtime.drainControls(onLeaseAcquired = { acquired.complete(Unit) })
                            assertEquals(0, getTurnStateBeforeAcquired.get())
                        }
                    }
                }
            }

            // Concurrent Stop before transitionTurnState is still caught by CAS and throws TurnStopRequested.
            run {
                InMemoryTurnStore().use { backingStore ->
                    val racingStore = object : TurnStore by backingStore {
                        override suspend fun startTurn(agentId: AgentId, leaseId: TurnLeaseId): TurnLease =
                            backingStore.startTurn(agentId, leaseId).also {
                                assertEquals(StopResult.Requested, backingStore.signalCancel(agentId, leaseId))
                            }
                    }
                    mockOpenAiClient { fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(ModelsResponse()) } }.use { client ->
                        ownedProviderModelCatalog(client, config = ProviderCatalogConfig("test", ProviderTarget("https://example.invalid", "test-token"))).use { catalog ->
                            val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
                            val runtime = runtimeForTest(storage, racingStore, catalog, client, ScriptedProvider())
                            assertFailsWith<TurnStopRequested> { runtime.drainControls() }
                            // Level 1 Stop-before-turnClock invariant: retain Cancelling lease with null turnClock for Watchdog.
                            val finalState = assertIs<TurnState.Active>(backingStore.getTurnState(testAgent))
                            assertEquals(TurnPhase.Cancelling, finalState.phase)
                            assertNull(finalState.turnClock)
                        }
                    }
                }
            }
        }
    }

    test("D3 relative ttlMs monotonic heartbeat ignores +-30s wall clock skew, deducts RTT, renews streams, and aborts on pause past TTL") {
        runTest {
            val baseRedisTimeMs = 1_000_000L
            for (wallClockSkewMs in listOf(30_000L, -30_000L)) {
                val leaseTtlMs = 600L // ttlMs / 3 = 200ms
                val extraPauseMs = AtomicLong(0L)
                val monotonicNowMs: () -> Long = { testScheduler.currentTime + extraPauseMs.get() }
                val redisNowMs: () -> Long = { baseRedisTimeMs + monotonicNowMs() }
                val skewedJvmClock = testClock { Instant.fromEpochMilliseconds(redisNowMs() + wallClockSkewMs) }
                val heartbeatTimes = mutableListOf<Long>()
                val streamRenewals = AtomicInteger(0)
                val entered = CompletableDeferred<Unit>()
                val releaseProvider = CompletableDeferred<Unit>()
                val sink = object : TurnStreamSink {
                    override suspend fun openStream(agentId: AgentId, leaseId: TurnLeaseId, stream: TurnStream) = Unit
                    override suspend fun publish(
                        agentId: AgentId,
                        leaseId: TurnLeaseId,
                        stream: TurnStream,
                        event: AgentStreamEvent,
                    ): TurnStreamPublishResult = TurnStreamPublishResult.Appended(1uL)

                    override suspend fun renewStream(agentId: AgentId, leaseId: TurnLeaseId, stream: TurnStream): Boolean {
                        streamRenewals.incrementAndGet()
                        return true
                    }

                    override suspend fun closeStream(agentId: AgentId, leaseId: TurnLeaseId) = Unit
                }

                InMemoryTurnStore(leaseTtlMs = leaseTtlMs, nowMs = redisNowMs).use { rawStore ->
                    val observingStore = object : TurnStore by rawStore {
                        override suspend fun heartbeatTurn(agentId: AgentId, leaseId: TurnLeaseId): TurnLease {
                            val before = monotonicNowMs()
                            heartbeatTimes += before
                            // Simulate 50ms network RTT on each heartbeat.
                            delay(50L)
                            return rawStore.heartbeatTurn(agentId, leaseId)
                        }
                    }
                    mockOpenAiClient { fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(ModelsResponse()) } }.use { client ->
                        ownedProviderModelCatalog(client, config = ProviderCatalogConfig("test", ProviderTarget("https://example.invalid", "test-token"))).use { catalog ->
                            val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
                            val provider = ScriptedProvider {
                                withStreamingOutput {
                                    entered.complete(Unit)
                                    releaseProvider.await()
                                }
                                RequestFinish.Finish
                            }
                            val runtime = runtimeForTest(
                                storage = storage,
                                store = observingStore,
                                catalog = catalog,
                                client = client,
                                provider = provider,
                                clock = skewedJvmClock,
                                streamSink = sink,
                                timeSource = VirtualLongTimeSource(monotonicNowMs),
                            )
                            rawStore.enqueueControl(testAgent, steer("skew-$wallClockSkewMs"))
                            val job = async { runtime.drainControls() }
                            runCurrent()
                            assertTrue(entered.isCompleted)

                            // Advance 1000ms virtual time: heartbeats must fire on ttlMs/3 (~200ms) cadence
                            // with RTT deducted, never a 10ms tight spin loop.
                            advanceTimeBy(1_000L)
                            runCurrent()
                            assertTrue(
                                heartbeatTimes.size in 4..6,
                                "Expected 4..6 heartbeats in 1000ms for ttl=600ms (skew=$wallClockSkewMs), got $heartbeatTimes",
                            )
                            // Verify spacing between heartbeat starts is ~200ms (RTT deducted from next sleep).
                            for (i in 1 until heartbeatTimes.size) {
                                val delta = heartbeatTimes[i] - heartbeatTimes[i - 1]
                                assertEquals(200L, delta, "Expected 200ms cadence with RTT deduction, got $heartbeatTimes")
                            }
                            assertTrue(streamRenewals.get() >= 4, "Expected heartbeat to renew active display stream")
                            assertIs<TurnState.Active>(rawStore.getTurnState(testAgent))

                            // Simulate a GC/long pause exceeding leaseTtlMs (700ms > 600ms): next heartbeat fails with TurnOwnershipLost.
                            extraPauseMs.addAndGet(700L)
                            advanceTimeBy(200L)
                            runCurrent()
                            assertFailsWith<CancellationException> { job.await() }
                        }
                    }
                }
            }
        }
    }

    test("D2 finishTurnIfIdle false->true delays onTurnCompleted until final idle exit; Cancelling and errors never fire fake completion") {
        runTest {
            // Case 1: finishTurnIfIdle returns false once (follow-up Steer arrives), then true -> onTurnCompleted fires once.
            run {
                val events = mutableListOf<String>()
                val callbacks = object : TurnNotificationCallbacks {
                    override fun onCommitsCommitted(
                        agentId: AgentId,
                        leaseId: TurnLeaseId,
                        revertClock: RevertClock,
                        commitIndex: Int,
                        commits: List<AgentCommit>,
                    ) {
                        events += "commit:${commits.map { it.commitType.name }}"
                    }

                    override fun onTurnCompleted(agentId: AgentId, leaseId: TurnLeaseId) {
                        events += "completed:${leaseId.value}"
                    }

                    override fun onTurnTerminated(agentId: AgentId, leaseId: TurnLeaseId) {
                        events += "terminated:${leaseId.value}"
                    }
                }
                var finishAttempts = 0
                InMemoryTurnStore().use { rawStore ->
                    val store = object : TurnStore by rawStore {
                        override suspend fun finishTurnIfIdle(agentId: AgentId, leaseId: TurnLeaseId): Boolean {
                            if (++finishAttempts == 1) {
                                // Inject follow-up work right before first finishTurnIfIdle so it returns false.
                                rawStore.enqueueControl(agentId, steer("second-wave"))
                            }
                            return rawStore.finishTurnIfIdle(agentId, leaseId)
                        }
                    }
                    mockOpenAiClient { fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(ModelsResponse()) } }.use { client ->
                        ownedProviderModelCatalog(client, config = ProviderCatalogConfig("test", ProviderTarget("https://example.invalid", "test-token"))).use { catalog ->
                            val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
                            var sampleCount = 0
                            val provider = ScriptedProvider {
                                sampleCount++
                                append(
                                    listOf(
                                        StableAssistantMessage(
                                            listOf(ContentItem.OutputText("answer-$sampleCount")),
                                            phase = MessagePhase.FinalAnswer,
                                        ),
                                    ),
                                )
                                RequestFinish.Finish
                            }
                            val runtime = runtimeForTest(
                                storage = storage,
                                store = store,
                                catalog = catalog,
                                client = client,
                                provider = provider,
                                turnNotificationCallbacks = callbacks,
                            )
                            rawStore.enqueueControl(testAgent, steer("first-wave"))
                            runtime.drainControls()
                            assertEquals(2, finishAttempts)
                            assertEquals(2, sampleCount)
                            assertEquals(1, events.count { it.startsWith("completed:") })
                            assertEquals(0, events.count { it.startsWith("terminated:") })
                        }
                    }
                }
            }

            // Case 2: signalCancel -> releaseAndWake returns Cancelling -> onTurnTerminated fires, NEVER onTurnCompleted.
            run {
                var completed = 0
                var terminated = 0
                var failed = 0
                val entered = CompletableDeferred<Unit>()
                val callbacks = object : TurnNotificationCallbacks {
                    override fun onTurnCompleted(agentId: AgentId, leaseId: TurnLeaseId) {
                        completed++
                    }

                    override fun onTurnTerminated(agentId: AgentId, leaseId: TurnLeaseId) {
                        terminated++
                    }

                    override fun onTurnFailed(agentId: AgentId, leaseId: TurnLeaseId, revertClock: RevertClock, error: TurnError) {
                        failed++
                    }
                }
                fixture(
                    provider = ScriptedProvider {
                        append(listOf(StableAssistantMessage(listOf(ContentItem.OutputText("partial")), phase = MessagePhase.FinalAnswer)))
                        entered.complete(Unit)
                        awaitCancellation()
                    },
                    turnNotificationCallbacks = callbacks,
                ) { f ->
                    f.store.enqueueControl(testAgent, steer("will-cancel"))
                    val job = async { f.runtime.drainControls() }
                    runCurrent()
                    assertTrue(entered.isCompleted)
                    val active = assertIs<TurnState.Active>(f.store.getTurnState(testAgent))
                    assertEquals(StopResult.Requested, f.store.signalCancel(testAgent, active.leaseId))
                    assertFailsWith<CancellationException> { job.await() }
                    assertEquals(0, completed)
                    assertEquals(1, terminated)
                    assertEquals(1, failed)
                }
            }

            // Case 3: Unhandled provider exception -> onTurnFailed + onTurnTerminated fire, NEVER onTurnCompleted.
            run {
                var completed = 0
                var terminated = 0
                var failed = 0
                val callbacks = object : TurnNotificationCallbacks {
                    override fun onTurnCompleted(agentId: AgentId, leaseId: TurnLeaseId) {
                        completed++
                    }

                    override fun onTurnTerminated(agentId: AgentId, leaseId: TurnLeaseId) {
                        terminated++
                    }

                    override fun onTurnFailed(agentId: AgentId, leaseId: TurnLeaseId, revertClock: RevertClock, error: TurnError) {
                        failed++
                    }
                }
                fixture(
                    provider = ScriptedProvider {
                        append(listOf(StableAssistantMessage(listOf(ContentItem.OutputText("before-crash")), phase = MessagePhase.FinalAnswer)))
                        error("boom")
                    },
                    turnNotificationCallbacks = callbacks,
                ) { f ->
                    f.store.enqueueControl(testAgent, steer("will-fail"))
                    assertFailsWith<IllegalStateException> { f.runtime.drainControls() }
                    assertEquals(0, completed)
                    assertEquals(1, terminated)
                    assertEquals(1, failed)
                }
            }
        }
    }
}
