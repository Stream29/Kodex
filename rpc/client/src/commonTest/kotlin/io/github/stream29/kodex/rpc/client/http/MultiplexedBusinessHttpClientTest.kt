package io.github.stream29.kodex.rpc.client.http

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessHttpClientDeadlineGrace
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.backend.http.BusinessJsonContentType
import io.github.stream29.kodex.backend.http.BusinessSse
import io.github.stream29.kodex.backend.http.BusinessSseContentType
import io.github.stream29.kodex.backend.http.BusinessSseEvent
import io.github.stream29.kodex.backend.http.BusinessSseKeepalive
import io.github.stream29.kodex.backend.http.BusinessSseKeepaliveInterval
import io.github.stream29.kodex.backend.http.BusinessSseMaxBackoff
import io.github.stream29.kodex.backend.http.BusinessSseMaxConsecutiveFailures
import io.github.stream29.kodex.app.settings.contract.SettingsAccountUsageState
import io.github.stream29.kodex.rpc.contract.http.BusinessBudget
import io.github.stream29.kodex.rpc.contract.http.BusinessFamily
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpResponse
import io.github.stream29.kodex.rpc.contract.http.BusinessOperation
import io.github.stream29.kodex.rpc.contract.http.BusinessParameters
import io.github.stream29.kodex.rpc.contract.http.BusinessScope
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentRoutes
import io.github.stream29.kodex.rpc.contract.http.get
import io.github.stream29.kodex.rpc.contract.http.noUrl
import io.github.stream29.kodex.rpc.models.BusinessSubscriptionItem
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalOutputFrame
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.OpenSubscriptionStreamRequest
import io.github.stream29.kodex.rpc.models.StreamingContentFrame
import io.github.stream29.kodex.rpc.models.StreamingCursor
import io.github.stream29.kodex.rpc.models.StreamingDelta
import io.github.stream29.kodex.rpc.models.SubscriptionStreamFrame
import io.github.stream29.kodex.rpc.models.SubscriptionStreamRef
import io.github.stream29.kodex.rpc.models.TerminalLifecycle
import io.github.stream29.kodex.rpc.models.UpdateSubscriptionStreamRequest
import io.github.stream29.kodex.utils.shellclient.StdoutSlice
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.retry
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.builtins.serializer
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class MultiplexedBusinessHttpClientTest {
    private val streamRef = SubscriptionStreamRef("AAAAAAAAAAAAAAAAAAAAAA")
    private val secondRef = SubscriptionStreamRef("AAAAAAAAAAAAAAAAAAAAAQ")
    private val agentId = AgentId(37)
    private val badAgentId = AgentId(99)
    private val headChanges = StatelessAgentRoutes.headChanges
    private val initialHead = TimelineHead(RevertClock(0), -1)

    @Test
    fun multiplexedSubEofNamesTheSubscriptionAndTheReason() = runTest {
        val route = headChanges
        val transport = object : BusinessHttpTransport {
            override suspend fun open(owner: CoroutineScope, request: BusinessHttpRequest): BusinessHttpReply {
                val sub = BusinessJson.decode(OpenSubscriptionStreamRequest.serializer(), checkNotNull(request.body))
                    .subscriptions.single()
                val frames = Channel<String>(2)
                frames.trySend(frame(SubscriptionStreamFrame.Opened(streamRef)))
                frames.trySend(frame(SubscriptionStreamFrame.SubEof(sub.subId)))
                return StreamingReply(200, BusinessSseContentType, request.requestId, frames)
            }
        }
        withMultiplexedBusinessHttpClient(TestBusinessProtocolVersion, transport) { http ->
            val failure = assertFailsWith<BusinessCallException> {
                (http as SessionHttpAttempts).observeOnce(route, BusinessParameters.Agent(agentId), Unit) {}.toList()
            }
            assertEquals(BusinessCallFailure.Transient, failure.failure)
            assertContains(failure.message.orEmpty(), "[${route.id}]")
            assertContains(failure.message.orEmpty(), "Multiplexed stream closed unexpectedly (EOF)")
        }
    }

    @Test
    fun failedSubscriptionUpdatePreservesPhysicalFailureAndUnderlyingCause() = runTest {
        val route = headChanges
        val coreReady = CompletableDeferred<Unit>()
        val rootCause = IllegalStateException("write to subscription socket failed")
        val transport = object : BusinessHttpTransport {
            override suspend fun open(owner: CoroutineScope, request: BusinessHttpRequest): BusinessHttpReply {
                if (request.target.endsWith("/update")) throw BusinessTransportUnavailable("connection reset", rootCause)
                val sub = BusinessJson.decode(OpenSubscriptionStreamRequest.serializer(), checkNotNull(request.body))
                    .subscriptions.single()
                val frames = Channel<String>(2)
                frames.trySend(frame(SubscriptionStreamFrame.Opened(streamRef)))
                frames.trySend(frame(SubscriptionStreamFrame.Snapshot(
                    sub.subId, BusinessJson.encodeToElement(route.responseSerializer, initialHead),
                )))
                return StreamingReply(200, BusinessSseContentType, request.requestId, frames)
            }
        }
        withMultiplexedBusinessHttpClient(TestBusinessProtocolVersion, transport) { http ->
            val attempts = http as SessionHttpAttempts
            val first = async {
                assertFailsWith<BusinessCallException> {
                    attempts.observeOnce(route, BusinessParameters.Agent(agentId), Unit) {}.collect {
                        coreReady.complete(Unit)
                    }
                }
            }
            coreReady.await()
            val second = assertFailsWith<BusinessCallException> {
                attempts.observeOnce(route, BusinessParameters.Agent(badAgentId), Unit) {}.toList()
            }
            for (failure in listOf(first.await(), second)) {
                assertContains(failure.message.orEmpty(), "[${route.id}]")
                assertContains(failure.message.orEmpty(), "Multiplexed stream reset after subscription update failed")
                assertContains(failure.message.orEmpty(), "write to subscription socket failed")
                assertTrue(generateSequence<Throwable>(failure) { it.cause }.any { it === rootCause })
            }
        }
    }

    private fun frame(value: SubscriptionStreamFrame) =
        BusinessSse.frame(BusinessSseEvent.Snapshot, SubscriptionStreamFrame.serializer(), value)

    @Test
    fun terminalOutputKeepsOrderedFramesAndTheCallerResumesAfterTransportLoss() = runTest {
        val transport = ControlledMux()
        val route = GlobalBusinessRoutes.followEnvironmentTerminalOutput
        val ref = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA")
        fun output(offset: ULong, lifecycle: TerminalLifecycle) = EnvironmentTerminalOutputFrame(
            ref, lifecycle, StdoutSlice(byteArrayOf(offset.toByte()), byteArrayOf(), 0uL, offset, offset + 1uL, 4uL),
        )
        fun ControlledStream.output(item: BusinessSubscriptionItem, value: EnvironmentTerminalOutputFrame) {
            emit(SubscriptionStreamFrame.Snapshot(item.subId, BusinessJson.encodeToElement(route.responseSerializer, value)))
        }

        val first = output(1uL, TerminalLifecycle.Running)
        val second = output(2uL, TerminalLifecycle.Running)
        val last = output(3uL, TerminalLifecycle.Exited(7))
        withMultiplexedBusinessHttpClient(TestBusinessProtocolVersion, transport, testScheduler.timeSource) { http ->
            val seen = mutableListOf<EnvironmentTerminalOutputFrame>()
            val interrupted = async {
                assertFailsWith<BusinessCallException> {
                    http.snapshots(route, BusinessParameters.TerminalFollow(ref, 1uL), Unit).collect { seen += it }
                }
            }
            val initial = transport.nextOpen()
            val item = initial.item(route.id)
            assertEquals(mapOf("ref" to ref.value), item.target.path)
            assertEquals(mapOf("offset" to "1"), item.target.query)
            initial.output(item, first)
            runCurrent()
            initial.disconnect()
            assertEquals(BusinessCallFailure.Transient, interrupted.await().failure)
            assertEquals(listOf(first), seen)
            assertEquals(1, transport.streams.size, "Do not replay the interrupted subscription")

            val resumed = async {
                http.snapshots(route, BusinessParameters.TerminalFollow(ref, seen.last().slice.nextOffset), Unit).toList()
            }
            val replacement = transport.nextOpen()
            val resumedItem = replacement.item(route.id)
            assertEquals(mapOf("offset" to "2"), resumedItem.target.query)
            replacement.output(resumedItem, second)
            replacement.output(resumedItem, last)
            replacement.emit(SubscriptionStreamFrame.SubEof(resumedItem.subId))
            assertEquals(listOf(second, last), resumed.await())
        }
        assertEquals(2, transport.streams.size)
    }

    @Test
    fun multiplexesConcurrentSubscriptionsIsolatesSubErrorAndConflatesSlowSnapshots() = runTest {
        val sseFrames = Channel<String>(Channel.UNLIMITED)
        val seenTargets = mutableListOf<String>()
        val allSubscribed = mutableListOf<BusinessSubscriptionItem>()
        val mutex = Mutex()
        val cursor = StreamingCursor(RevertClock(4), TurnClock(8), "mux-flow", 5uL)
        val content = listOf(
            StreamingContentFrame.Snapshot(cursor, 7uL),
            StreamingContentFrame.Delta(cursor, StreamingDelta.ReasoningDelta(0u, "a")),
            StreamingContentFrame.Delta(cursor.copy(offset = 6uL), StreamingDelta.PartEnded(0u)),
        )
        val turnErrors = listOf(
            TurnError("first", "resume", "turn_busy", "First error"),
            TurnError("second", "compact", "turn_busy", "Second error"),
        )

        suspend fun emitMux(frame: SubscriptionStreamFrame) {
            sseFrames.send(BusinessSse.frame(BusinessSseEvent.Snapshot, SubscriptionStreamFrame.serializer(), frame))
        }

        suspend fun handleItem(item: BusinessSubscriptionItem) {
            when (val routeId = item.target.routeId) {
                StatelessAgentRoutes.streamingContent.id -> {
                    assertEquals(cursor, BusinessJson.decode(StreamingCursor.serializer(), checkNotNull(item.target.body)))
                    for (value in content) {
                        val payload = BusinessJson.encodeToElement(StatelessAgentRoutes.streamingContent.responseSerializer, value)
                        emitMux(SubscriptionStreamFrame.Snapshot(item.subId, payload))
                    }
                    emitMux(SubscriptionStreamFrame.SubEof(item.subId))
                }
                StatelessAgentRoutes.turnErrors.id -> {
                    for (value in turnErrors) {
                        val payload = BusinessJson.encodeToElement(StatelessAgentRoutes.turnErrors.responseSerializer, value)
                        emitMux(SubscriptionStreamFrame.Snapshot(item.subId, payload))
                    }
                    emitMux(SubscriptionStreamFrame.SubEof(item.subId))
                }
                GlobalBusinessRoutes.getProvidersFlow.id -> emitMux(
                    SubscriptionStreamFrame.Snapshot(
                        item.subId,
                        BusinessJson.encodeToElement(GlobalBusinessRoutes.getProvidersFlow.responseSerializer, emptyList()),
                    ),
                )
                GlobalBusinessRoutes.unifiedSessionCatalogNonce.id -> emitMux(
                    SubscriptionStreamFrame.Snapshot(
                        item.subId,
                        BusinessJson.encodeToElement(GlobalBusinessRoutes.unifiedSessionCatalogNonce.responseSerializer, 42L),
                    ),
                )
                StatelessAgentRoutes.turnState.id -> {
                    val requestedAgent = item.target.path["agentId"]?.toInt()
                    if (requestedAgent == badAgentId.value) {
                        emitMux(
                            SubscriptionStreamFrame.SubError(
                                item.subId,
                                BusinessError(BusinessErrorCode.AGENT_NOT_FOUND, item.requestId),
                            ),
                        )
                    } else {
                        emitMux(
                            SubscriptionStreamFrame.Snapshot(
                                item.subId,
                                BusinessJson.encodeToElement(
                                    StatelessAgentRoutes.turnState.responseSerializer,
                                    io.github.stream29.kodex.agentturn.contract.TurnState.NotActive,
                                ),
                            ),
                        )
                    }
                }
                headChanges.id -> {
                    // Rapid burst of 200 snapshots + keepalive to verify O(1) conflation without head-of-line blocking.
                    for (seq in 1L..200L) {
                        emitMux(
                            SubscriptionStreamFrame.Snapshot(
                                item.subId,
                                BusinessJson.encodeToElement(headChanges.responseSerializer, TimelineHead(RevertClock(seq), -1)),
                            ),
                        )
                    }
                    sseFrames.send(": keepalive\n\n")
                }
                else -> error("Unexpected routeId: $routeId")
            }
        }

        val transport = object : BusinessHttpTransport {
            override suspend fun open(owner: CoroutineScope, request: BusinessHttpRequest): BusinessHttpReply {
                mutex.withLock { seenTargets += request.target }
                return when (request.target) {
                    "/api/subscriptions/streams" -> {
                        val openReq = BusinessJson.decode(OpenSubscriptionStreamRequest.serializer(), checkNotNull(request.body))
                        mutex.withLock { allSubscribed += openReq.subscriptions }
                        emitMux(SubscriptionStreamFrame.Opened(streamRef))
                        for (item in openReq.subscriptions) handleItem(item)
                        StreamingReply(200, BusinessSseContentType, request.requestId, sseFrames)
                    }
                    "/api/subscriptions/streams/${streamRef.value}/update" -> {
                        val upd = BusinessJson.decode(UpdateSubscriptionStreamRequest.serializer(), checkNotNull(request.body))
                        mutex.withLock { allSubscribed += upd.subscribe }
                        for (item in upd.subscribe) handleItem(item)
                        StaticReply(204, null, request.requestId, ByteArray(0))
                    }
                    else -> error("Unexpected target: ${request.target}")
                }
            }
        }

        withMultiplexedBusinessHttpClient(TestBusinessProtocolVersion, transport) { http ->
            val groupWaiters = (1..8).map {
                async {
                    http.snapshots(
                        GlobalBusinessRoutes.unifiedSessionCatalogNonce,
                        Unit,
                        Unit,
                    ).first()
                }
            }
            val providersWaiter = async { http.snapshots(GlobalBusinessRoutes.getProvidersFlow, Unit, Unit).first() }
            val stateWaiter = async {
                http.snapshots(StatelessAgentRoutes.turnState, BusinessParameters.Agent(agentId), Unit).take(2).toList()
            }

            assertEquals(List(8) { 42L }, groupWaiters.awaitAll())
            assertEquals(emptyList(), providersWaiter.await())

            // Late server frames for already-cancelled .first() subscriptions must never disrupt sibling streams.
            val cancelledGroupSubId = mutex.withLock {
                allSubscribed.first { it.target.routeId == GlobalBusinessRoutes.unifiedSessionCatalogNonce.id }.subId
            }
            emitMux(
                SubscriptionStreamFrame.Snapshot(
                    cancelledGroupSubId,
                    BusinessJson.encodeToElement(GlobalBusinessRoutes.unifiedSessionCatalogNonce.responseSerializer, 999L),
                ),
            )

            // Isolated SubError on another agent leaves sibling streams healthy.
            val err = assertFailsWith<BusinessCallException> {
                http.snapshots(StatelessAgentRoutes.turnState, BusinessParameters.Agent(badAgentId), Unit).first()
            }
            assertEquals(BusinessErrorCode.AGENT_NOT_FOUND, assertIs<BusinessCallFailure.Reported>(err.failure).error.code)

            // Slow/bursty snapshot consumer conflates 200 updates + keepalive to the latest value (200L).
            assertEquals(
                200L,
                http.snapshots(headChanges, BusinessParameters.Agent(agentId), Unit).first().revertClock.value,
            )

            val stateless = httpStatelessAgentBusiness(http)
            assertEquals(content, stateless.observeStreamingContent(agentId, cursor).toList())
            assertEquals(turnErrors, stateless.observeTurnErrors(agentId).toList())

            val stateSubId = mutex.withLock {
                allSubscribed.first {
                    it.target.routeId == StatelessAgentRoutes.turnState.id && it.target.path["agentId"] == "${agentId.value}"
                }.subId
            }
            emitMux(
                SubscriptionStreamFrame.Snapshot(
                    stateSubId,
                    BusinessJson.encodeToElement(
                        StatelessAgentRoutes.turnState.responseSerializer,
                        io.github.stream29.kodex.agentturn.contract.TurnState.NotActive,
                    ),
                ),
            )
            assertEquals(List(2) { io.github.stream29.kodex.agentturn.contract.TurnState.NotActive }, stateWaiter.await())
        }

        val streamOpens = seenTargets.count { it == "/api/subscriptions/streams" }
        assertEquals(1, streamOpens, "Expected exactly 1 SSE stream connection for all subscriptions")
    }

    @Test
    fun batchesAllActiveSubscriptionsIntoSingleG82OpenOnReconnectWithoutG83Storm() = runTest {
        var openCount = 0
        var updateCount = 0
        var currentFrames = Channel<String>(Channel.UNLIMITED)
        val firstWaveReady = List(6) { CompletableDeferred<Unit>() }
        val secondWaveValues = List(6) { CompletableDeferred<Long>() }

        val transport = object : BusinessHttpTransport {
            override suspend fun open(owner: CoroutineScope, request: BusinessHttpRequest): BusinessHttpReply {
                return when (request.target) {
                    "/api/subscriptions/streams" -> {
                        val attempt = ++openCount
                        val frames = Channel<String>(Channel.UNLIMITED)
                        currentFrames = frames
                        val ref = if (attempt == 1) streamRef else secondRef
                        val openReq = BusinessJson.decode(OpenSubscriptionStreamRequest.serializer(), checkNotNull(request.body))
                        frames.trySend(
                            BusinessSse.frame(
                                BusinessSseEvent.Snapshot,
                                SubscriptionStreamFrame.serializer(),
                                SubscriptionStreamFrame.Opened(ref),
                            ),
                        )
                        for (item in openReq.subscriptions) {
                            val value = if (attempt == 1) 10L else 20L
                            frames.trySend(
                                BusinessSse.frame(
                                    BusinessSseEvent.Snapshot,
                                    SubscriptionStreamFrame.serializer(),
                                    SubscriptionStreamFrame.Snapshot(
                                        item.subId,
                                        BusinessJson.encodeToElement(GlobalBusinessRoutes.unifiedSessionCatalogNonce.responseSerializer, value),
                                    ),
                                ),
                            )
                        }
                        StreamingReply(200, BusinessSseContentType, request.requestId, frames)
                    }
                    else -> {
                        if (request.target.endsWith("/update")) updateCount++
                        StaticReply(204, null, request.requestId, ByteArray(0))
                    }
                }
            }
        }

        withMultiplexedBusinessHttpClient(TestBusinessProtocolVersion, transport) { http ->
            val jobs = (0 until 6).map { idx ->
                launch {
                    http.snapshots(
                        GlobalBusinessRoutes.unifiedSessionCatalogNonce,
                        Unit,
                        Unit,
                    ).retry(1) { (it as? BusinessCallException)?.failure == BusinessCallFailure.Transient }.collect { value ->
                        if (value == 10L) firstWaveReady[idx].complete(Unit)
                        if (value == 20L) secondWaveValues[idx].complete(value)
                    }
                }
            }
            try {
                firstWaveReady.awaitAll()
                assertEquals(1, openCount)
                assertEquals(0, updateCount)

                // Drop the physical SSE connection; all 6 subscriptions must coalesce into a single G82 open.
                currentFrames.close()
                assertEquals(List(6) { 20L }, secondWaveValues.awaitAll())
                assertEquals(2, openCount)
                assertEquals(0, updateCount, "Reconnect of existing subscriptions must coalesce into G82 without G83 storm")
            } finally {
                jobs.forEach { it.cancel() }
            }
        }
    }

    @Test
    fun idleSiblingSurvivesActiveSiblingTrafficBeyondStreamIdleTimeoutWithoutKeepalive() = runTest {
        val sseFrames = Channel<String>(Channel.UNLIMITED)
        var openCount = 0
        var updateCount = 0
        val idleSubId = CompletableDeferred<Long>()
        val activeSubId = CompletableDeferred<Long>()

        suspend fun emitMux(frame: SubscriptionStreamFrame) {
            sseFrames.send(frame(frame))
        }

        suspend fun register(item: BusinessSubscriptionItem) {
            when (item.target.routeId) {
                GlobalBusinessRoutes.getProvidersFlow.id -> {
                    idleSubId.complete(item.subId)
                    emitMux(
                        SubscriptionStreamFrame.Snapshot(
                            item.subId,
                            BusinessJson.encodeToElement(GlobalBusinessRoutes.getProvidersFlow.responseSerializer, emptyList()),
                        ),
                    )
                }
                headChanges.id -> {
                    activeSubId.complete(item.subId)
                    emitMux(
                        SubscriptionStreamFrame.Snapshot(
                            item.subId,
                            BusinessJson.encodeToElement(headChanges.responseSerializer, initialHead),
                        ),
                    )
                }
                else -> error("Unexpected routeId: ${item.target.routeId}")
            }
        }

        val transport = object : BusinessHttpTransport {
            override suspend fun open(owner: CoroutineScope, request: BusinessHttpRequest): BusinessHttpReply {
                return when (request.target) {
                    "/api/subscriptions/streams" -> {
                        openCount++
                        val openReq = BusinessJson.decode(OpenSubscriptionStreamRequest.serializer(), checkNotNull(request.body))
                        emitMux(SubscriptionStreamFrame.Opened(streamRef))
                        for (item in openReq.subscriptions) register(item)
                        StreamingReply(200, BusinessSseContentType, request.requestId, sseFrames)
                    }
                    "/api/subscriptions/streams/${streamRef.value}/update" -> {
                        updateCount++
                        val upd = BusinessJson.decode(UpdateSubscriptionStreamRequest.serializer(), checkNotNull(request.body))
                        for (item in upd.subscribe) register(item)
                        StaticReply(204, null, request.requestId, ByteArray(0))
                    }
                    else -> error("Unexpected target: ${request.target}")
                }
            }
        }

        withMultiplexedBusinessHttpClient(TestBusinessProtocolVersion, transport) { http ->
            val attempts = http as SessionHttpAttempts
            val idleFirst = CompletableDeferred<Unit>()
            val idleSecond = CompletableDeferred<Unit>()
            var idleEmissionCount = 0
            val idleJob = launch {
                attempts.observeOnce(GlobalBusinessRoutes.getProvidersFlow, Unit, Unit) {}.collect {
                    idleEmissionCount++
                    if (idleEmissionCount == 1) idleFirst.complete(Unit)
                    if (idleEmissionCount == 2) idleSecond.complete(Unit)
                }
            }
            val activeSeen = CompletableDeferred<Long>()
            var lastActive = -1L
            val activeJob = launch {
                attempts.observeOnce(headChanges, BusinessParameters.Agent(agentId), Unit) {}.collect {
                    lastActive = it.revertClock.value
                    if (lastActive == 7L) activeSeen.complete(lastActive)
                }
            }
            try {
                idleFirst.await()
                val activeId = activeSubId.await()
                val idleId = idleSubId.await()
                // Drive the active sibling every 10s for 70s (> 45s streamIdleTimeout) with ZERO keepalives.
                for (seq in 1L..7L) {
                    delay(10.seconds)
                    emitMux(
                        SubscriptionStreamFrame.Snapshot(
                            activeId,
                            BusinessJson.encodeToElement(headChanges.responseSerializer, TimelineHead(RevertClock(seq), -1)),
                        ),
                    )
                }
                assertEquals(7L, activeSeen.await())
                assertTrue(idleJob.isActive, "Idle sibling must not time out while physical G82 stream is active")
                // Verify the idle sibling still receives frames on the original stream with zero reconnects.
                emitMux(
                    SubscriptionStreamFrame.Snapshot(
                        idleId,
                        BusinessJson.encodeToElement(GlobalBusinessRoutes.getProvidersFlow.responseSerializer, emptyList()),
                    ),
                )
                idleSecond.await()
                assertEquals(1, openCount)
                assertTrue(updateCount <= 1, "Expected at most 1 initial G83 update, got $updateCount")
            } finally {
                idleJob.cancelAndJoin()
                activeJob.cancelAndJoin()
            }
        }
    }

    @Test
    fun stalledPhysicalStreamStillTimesOutReadyMultiplexedSubscription() = runTest {
        val sseFrames = Channel<String>(Channel.UNLIMITED)
        val transport = object : BusinessHttpTransport {
            override suspend fun open(owner: CoroutineScope, request: BusinessHttpRequest): BusinessHttpReply {
                val openReq = BusinessJson.decode(OpenSubscriptionStreamRequest.serializer(), checkNotNull(request.body))
                val sub = openReq.subscriptions.single()
                sseFrames.trySend(frame(SubscriptionStreamFrame.Opened(streamRef)))
                sseFrames.trySend(
                    frame(
                        SubscriptionStreamFrame.Snapshot(
                            sub.subId,
                            BusinessJson.encodeToElement(GlobalBusinessRoutes.getProvidersFlow.responseSerializer, emptyList()),
                        ),
                    ),
                )
                return StreamingReply(200, BusinessSseContentType, request.requestId, sseFrames)
            }
        }

        withMultiplexedBusinessHttpClient(TestBusinessProtocolVersion, transport) { http ->
            val attempts = http as SessionHttpAttempts
            val received = mutableListOf<Int>()
            val failure = assertFailsWith<BusinessCallException> {
                attempts.observeOnce(GlobalBusinessRoutes.getProvidersFlow, Unit, Unit) {}.collect {
                    received += it.size
                }
            }
            assertEquals(listOf(0), received)
            assertEquals(BusinessCallFailure.Transient, failure.failure)
            assertContains(failure.message.orEmpty(), "Timed out after")
        }
    }

    @Test
    fun siblingActivityEstablishesHealthOnlyAfterTheIntervalAndOwnDecodedValue() = runTest {
        val transport = ControlledMux()
        val attempts = mutableListOf<Long>()
        var healthy = 0
        var missingHealthy = 0
        withMultiplexedBusinessHttpClient(TestBusinessProtocolVersion, transport, testScheduler.timeSource) { http ->
            val ready = launch {
                (http as SessionHttpAttempts).observeOnce(headChanges, BusinessParameters.Agent(agentId), Unit) {
                    healthy++
                }.collect { attempts += it.revertClock.value }
            }
            val missing = async {
                assertFailsWith<BusinessCallException> {
                    (http as SessionHttpAttempts).observeOnce(headChanges, BusinessParameters.Agent(badAgentId), Unit) {
                        missingHealthy++
                    }.collect { error("A sibling snapshot is not an initial value") }
                }
            }
            val active = launch {
                http.snapshots(GlobalBusinessRoutes.unifiedSessionCatalogNonce, Unit, Unit).collect {}
            }
            runCurrent()
            val stream = transport.streams.single()
            val state = stream.item(headChanges.id, agentId)
            val traffic = stream.item(GlobalBusinessRoutes.unifiedSessionCatalogNonce.id)
            stream.head(state, 1)
            runCurrent()
            assertEquals(listOf(1L), attempts)

            advanceTimeBy(BusinessSseKeepaliveInterval - 1.milliseconds)
            stream.nonce(traffic, 1)
            runCurrent()
            assertEquals(0, healthy, "Valid activity just before the interval is not enough")
            assertFalse(missing.isCompleted)

            advanceTimeBy(1.milliseconds)
            stream.nonce(traffic, 2)
            runCurrent()
            assertEquals(1, healthy, "A sibling's frame can establish health without a heartbeat")
            assertEquals(0, missingHealthy)
            assertFalse(missing.isCompleted)

            val firstDeadline = headChanges.wait + BusinessHttpClientDeadlineGrace
            advanceTimeBy(firstDeadline - BusinessSseKeepaliveInterval - 1.milliseconds)
            stream.nonce(traffic, 3)
            runCurrent()
            assertFalse(missing.isCompleted)
            advanceTimeBy(1.milliseconds)
            runCurrent()
            assertTrue(missing.isCompleted, "Sibling activity must not extend the first-value deadline")
            val failure = missing.await()
            assertEquals(BusinessCallFailure.Transient, failure.failure)
            assertContains(failure.message.orEmpty(), "waiting for multiplexed ${headChanges.id} first value")
            assertEquals(0, missingHealthy)
            assertEquals(1, healthy, "Health is reported once per attempt")

            stream.head(state, 2)
            runCurrent()
            assertEquals(listOf(1L, 2L), attempts)
            assertEquals(1, transport.streams.size)
            ready.cancelAndJoin()
            active.cancelAndJoin()
        }
        assertTrue(transport.streams.single().closed)
    }

    @Test
    fun heartbeatKeepsBothQuietStatesOpenButAnIncompleteFrameDoesNot() = runTest {
        val transport = ControlledMux()
        val states = listOf(agentId, badAgentId)
        val initial = mutableListOf<AgentId>()
        withMultiplexedBusinessHttpClient(TestBusinessProtocolVersion, transport, testScheduler.timeSource) { http ->
            val observations = states.map { id ->
                async {
                    assertFailsWith<BusinessCallException> {
                        (http as SessionHttpAttempts).observeOnce(headChanges, BusinessParameters.Agent(id), Unit) {}
                            .collect { initial += id }
                    }
                }
            }
            runCurrent()
            val stream = transport.streams.single()
            states.forEach { stream.head(stream.item(headChanges.id, it), 1) }
            runCurrent()
            assertEquals(states.toSet(), initial.toSet())
            repeat(4) {
                advanceTimeBy(BusinessSseKeepaliveInterval)
                stream.keepalive()
                runCurrent()
                assertTrue(observations.none { it.isCompleted })
                assertFalse(stream.closed)
            }

            val idle = checkNotNull(GlobalBusinessRoutes.openSubscriptionStream.budget.streamIdleTimeout)
            // A partial frame renews the idle budget once, but still fails if no more bytes arrive.
            advanceTimeBy(idle - 5.seconds)
            stream.raw("event: snapshot\n")
            runCurrent()
            advanceTimeBy(idle - 1.milliseconds)
            runCurrent()
            assertTrue(observations.none { it.isCompleted })
            advanceTimeBy(1.milliseconds)
            runCurrent()
            for (failure in observations.awaitAll()) {
                assertEquals(BusinessCallFailure.Transient, failure.failure)
                assertContains(failure.message.orEmpty(), "reading SSE frame")
                assertContains(failure.message.orEmpty(), "Timed out after")
            }
            assertTrue(stream.closed)
            assertEquals(1, transport.streams.size, "observeOnce must not start a retry loop")
        }
    }

    @Test
    fun openingHeartbeatsDoNotReplaceOpenedOrExtendItsAbsoluteDeadline() = runTest {
        val transport = ControlledMux(sendOpened = false)
        val route = GlobalBusinessRoutes.openSubscriptionStream
        val deadline = route.wait + BusinessHttpClientDeadlineGrace
        withMultiplexedBusinessHttpClient(TestBusinessProtocolVersion, transport, testScheduler.timeSource) { http ->
            val observed = async {
                assertFailsWith<BusinessCallException> {
                    // Finite flow has no first-value deadline of its own to mask the G82 deadline.
                    http.snapshots(StatelessAgentRoutes.turnErrors, BusinessParameters.Agent(agentId), Unit).toList()
                }
            }
            runCurrent()
            val stream = transport.streams.single()
            repeat(3) {
                advanceTimeBy(5.seconds)
                stream.keepalive()
                runCurrent()
                assertFalse(observed.isCompleted)
            }
            advanceTimeBy(deadline - 15.seconds - 1.milliseconds)
            runCurrent()
            assertFalse(observed.isCompleted)
            advanceTimeBy(1.milliseconds)
            runCurrent()
            assertTrue(observed.isCompleted, "Opening must fail at its original deadline")
            val failure = observed.await()
            assertContains(failure.message.orEmpty(), route.id)
            assertContains(failure.message.orEmpty(), "Timed out after")
            assertTrue(stream.closed)
            assertTrue(transport.updates.isEmpty())
        }
    }

    @Test
    fun cancellingTheLastOpeningSubscriptionReleasesItBeforeTheNextGeneration() = runTest {
        val transport = ControlledMux(sendOpened = false)
        val route = GlobalBusinessRoutes.unifiedSessionCatalogNonce
        withMultiplexedBusinessHttpClient(TestBusinessProtocolVersion, transport, testScheduler.timeSource) { http ->
            val first = launch { http.snapshots(route, Unit, Unit).collect {} }
            val opening = transport.nextOpen()
            first.cancelAndJoin()
            runCurrent()
            assertTrue(opening.closed, "Do not leave G82 open waiting for its handshake deadline")
            val next = async { http.snapshots(route, Unit, Unit).first() }
            val replacement = transport.nextOpen()
            val sub = replacement.item(route.id)
            assertNotEquals(opening.item(route.id).subId, sub.subId)
            assertTrue(opening.frames.trySend(frame(SubscriptionStreamFrame.Opened(opening.ref))).isFailure)
            replacement.emit(SubscriptionStreamFrame.Opened(replacement.ref))
            replacement.nonce(sub, 42L)
            assertEquals(42L, next.await())
            runCurrent()
            assertTrue(replacement.closed)
            assertTrue(transport.updates.isEmpty())
        }
    }

    @Test
    fun oneLostUpdateReceiptRecoversOnTheSameStreamAndStartsFirstValueWaitAfterAdmission() = runTest {
        var attempts = 0
        val transport = ControlledMux(updateReply = { request ->
            if (++attempts == 1) StaticReply(503, "text/plain", request.requestId, "proxy unavailable".encodeToByteArray())
            else null
        })
        withMultiplexedBusinessHttpClient(TestBusinessProtocolVersion, transport, testScheduler.timeSource) { http ->
            val original = launch { http.snapshots(headChanges, BusinessParameters.Agent(agentId), Unit).collect {} }
            val stream = transport.nextOpen()
            stream.head(stream.item(headChanges.id, agentId), 1)
            runCurrent()
            val added = async { http.snapshots(headChanges, BusinessParameters.Agent(badAgentId), Unit).first() }
            runCurrent()
            assertEquals(1, transport.updates.size)
            advanceTimeBy(600.milliseconds)
            runCurrent()
            assertEquals(2, transport.updates.size)
            assertEquals(transport.updates.first(), transport.updates.last())
            assertEquals(1, transport.streams.size)
            val firstWait = headChanges.wait + BusinessHttpClientDeadlineGrace
            advanceTimeBy(firstWait - 300.milliseconds)
            runCurrent()
            assertFalse(added.isCompleted)
            stream.head(stream.item(headChanges.id, badAgentId), 2)
            assertEquals(2L, added.await().revertClock.value)
            assertFalse(stream.closed)
            original.cancelAndJoin()
        }
    }

    @Test
    fun missingUpdateReceiptsRetryExactlyOneRevisionBeforeResettingTheGeneration() = runTest {
        val transport = ControlledMux(updateReply = { awaitCancellation() })
        val updateDeadline = GlobalBusinessRoutes.updateSubscriptionStream.wait + BusinessHttpClientDeadlineGrace
        withMultiplexedBusinessHttpClient(TestBusinessProtocolVersion, transport, testScheduler.timeSource) { http ->
            val attempts = http as SessionHttpAttempts
            val seen = CompletableDeferred<TimelineHead>()
            val original = async {
                assertFailsWith<BusinessCallException> {
                    attempts.observeOnce(headChanges, BusinessParameters.Agent(agentId), Unit) {}
                        .collect { seen.complete(it) }
                }
            }
            runCurrent()
            val stream = transport.streams.single()
            stream.head(stream.item(headChanges.id), 1)
            runCurrent()
            assertEquals(1L, seen.await().revertClock.value)

            // Use a finite sibling so its own first-value deadline cannot win the race with G83.
            val added = async {
                assertFailsWith<BusinessCallException> {
                    http.snapshots(StatelessAgentRoutes.turnErrors, BusinessParameters.Agent(badAgentId), Unit).toList()
                }
            }
            runCurrent()
            val update = transport.updates.single()
            assertEquals(stream.ref, update.first)
            assertEquals(1L, update.second.revision)
            assertEquals(StatelessAgentRoutes.turnErrors.id, update.second.subscribe.single().target.routeId)
            advanceTimeBy(updateDeadline - 1.milliseconds)
            runCurrent()
            assertFalse(original.isCompleted)
            assertFalse(added.isCompleted)
            advanceTimeBy(1.milliseconds)
            runCurrent()
            assertEquals(listOf(update), transport.updates, "Do not retry without backoff")
            assertFalse(original.isCompleted)
            advanceTimeBy(updateDeadline + 600.milliseconds)
            runCurrent()
            assertEquals(listOf(update, update), transport.updates, "Retry the exact same desired-state revision once")
            assertTrue(original.isCompleted && added.isCompleted, "G83 timeout must fail the current generation")
            for (failure in listOf(original.await(), added.await())) {
                assertContains(failure.message.orEmpty(), "subscription update failed")
                assertContains(failure.message.orEmpty(), GlobalBusinessRoutes.updateSubscriptionStream.id)
                assertContains(failure.message.orEmpty(), "Timed out after")
            }
            assertEquals(1, transport.streams.size)
            assertTrue(stream.closed)
        }
    }

    @Test
    fun structuredAuthenticationFailureOnUpdateStopsStateRecovery() = runTest {
        val transport = ControlledMux(updateReply = { request ->
            val error = BusinessError(BusinessErrorCode.UNAUTHENTICATED, request.requestId)
            StaticReply(401, BusinessJsonContentType, request.requestId,
                BusinessJson.encode(BusinessError.serializer(), error).encodeToByteArray())
        })
        withMultiplexedBusinessHttpClient(TestBusinessProtocolVersion, transport, testScheduler.timeSource) { http ->
            val original = async {
                assertFailsWith<BusinessCallException> {
                    http.snapshots(headChanges, BusinessParameters.Agent(agentId), Unit).toList()
                }
            }
            val stream = transport.nextOpen()
            stream.head(stream.item(headChanges.id), 1)
            runCurrent()
            val added = async {
                assertFailsWith<BusinessCallException> {
                    http.snapshots(StatelessAgentRoutes.turnErrors, BusinessParameters.Agent(agentId), Unit).toList()
                }
            }
            runCurrent()
            for (failure in listOf(original.await(), added.await())) {
                assertEquals(BusinessErrorCode.UNAUTHENTICATED, failure.reportedError?.code)
                assertContains(failure.message.orEmpty(), GlobalBusinessRoutes.updateSubscriptionStream.id)
            }
            assertEquals(1, transport.streams.size)
            assertEquals(1, transport.updates.size)
            assertTrue(stream.closed)
        }
    }

    @Test
    fun orderedOverflowEvictsOnlyTheSlowSubscription() = runTest {
        val transport = ControlledMux()
        val route = StatelessAgentRoutes.turnErrors
        val enter = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val event = TurnError("one", "resume", "turn_busy", "First error")
        val values = mutableListOf<TurnError>()
        val state = mutableListOf<Long>()
        withMultiplexedBusinessHttpClient(TestBusinessProtocolVersion, transport, testScheduler.timeSource) { http ->
            val slow = async {
                assertFailsWith<BusinessCallException> {
                    http.snapshots(route, BusinessParameters.Agent(agentId), Unit).collect {
                        values += it
                        enter.complete(Unit)
                        resume.await()
                    }
                }
            }
            val sibling = launch {
                http.snapshots(headChanges, BusinessParameters.Agent(agentId), Unit).collect {
                    state += it.revertClock.value
                }
            }
            val stream = transport.nextOpen()
            val ordered = stream.item(route.id)
            val quiet = stream.item(headChanges.id)
            val frame = SubscriptionStreamFrame.Snapshot(
                ordered.subId, BusinessJson.encodeToElement(route.responseSerializer, event),
            )
            stream.head(quiet, 1)
            stream.emit(frame)
            enter.await()
            repeat(257) { stream.emit(frame) }
            stream.head(quiet, 2)
            runCurrent()
            assertEquals(listOf(1L, 2L), state)
            assertEquals(listOf(ordered.subId), transport.updates.single().second.unsubscribe)
            resume.complete(Unit)
            assertContains(slow.await().message.orEmpty(), "exceeded 256 queued frames")
            assertEquals(listOf(event), values)
            assertEquals(1, transport.streams.size)
            assertFalse(stream.closed)
            sibling.cancelAndJoin()
        }
    }

    @Test
    fun finiteStreamsCanBeEmptyOrDeliverOnlyRealEventsAfterLongSilence() = runTest {
        val transport = ControlledMux()
        val route = StatelessAgentRoutes.turnErrors
        val values = mutableListOf<TurnError>()
        val lastState = mutableListOf<Long>()
        val expected = listOf(
            TurnError("one", "resume", "turn_busy", "First error"),
            TurnError("two", "compact", "turn_busy", "Second error"),
        )
        withMultiplexedBusinessHttpClient(TestBusinessProtocolVersion, transport, testScheduler.timeSource) { http ->
            val finite = launch {
                httpStatelessAgentBusiness(http).observeTurnErrors(agentId).collect { values += it }
            }
            val empty = async { httpStatelessAgentBusiness(http).observeTurnErrors(badAgentId).toList() }
            val sibling = launch {
                http.snapshots(headChanges, BusinessParameters.Agent(agentId), Unit).collect {
                    lastState += it.revertClock.value
                }
            }
            runCurrent()
            val stream = transport.streams.single()
            val waiting = stream.item(route.id, agentId)
            val silent = stream.item(route.id, badAgentId)
            val state = stream.item(headChanges.id)
            stream.head(state, 1)
            runCurrent()
            // First keep the connection alive only with sibling traffic; then only with heartbeats.
            repeat(5) { index ->
                advanceTimeBy(10.seconds)
                stream.head(state, index + 2L)
                runCurrent()
            }
            repeat(4) {
                advanceTimeBy(BusinessSseKeepaliveInterval)
                stream.keepalive()
                runCurrent()
            }
            assertTrue(finite.isActive)
            assertFalse(empty.isCompleted)
            assertTrue(values.isEmpty(), "Silence must never synthesize a result")

            for (value in expected) {
                stream.emit(SubscriptionStreamFrame.Snapshot(waiting.subId, BusinessJson.encodeToElement(route.responseSerializer, value)))
            }
            stream.emit(SubscriptionStreamFrame.SubEof(waiting.subId))
            stream.emit(SubscriptionStreamFrame.SubEof(silent.subId))
            finite.join()
            assertEquals(expected, values)
            assertEquals(emptyList(), empty.await())
            stream.head(state, 10)
            runCurrent()
            assertEquals(10L, lastState.last())
            assertEquals(1, transport.streams.size)
            sibling.cancelAndJoin()
        }
        assertTrue(transport.streams.single().closed)
    }

    @Test
    fun textReceivesOrderedValuesIncludingEmptyTextAfterLongSilence() = runTest {
        // BusinessWire currently registers no Text route. Exercise the Hub branch directly, without
        // registering a production route, inferring empty text from silence, or changing the wire.
        val route = BusinessOperation(BusinessFamily.Agent, "TestText", "testText", "/test-text", BusinessScope.ActiveOutput, emptySet())
            .get(noUrl, String.serializer(), BusinessBudget.T, BusinessHttpResponse.Text)
        val transport = ControlledMux()
        val hub = ClientSubscriptionMultiplexer(this, TestBusinessProtocolVersion, transport, testScheduler.timeSource)
        try {
            val values = mutableListOf<String>()
            val observed = async {
                val prepared = prepare(TestBusinessProtocolVersion, route, Unit, Unit)
                assertFailsWith<BusinessTransportUnavailable> {
                    hub.stream(route, prepared, prepared.request().requestId, {}) { text ->
                        values += text
                        true
                    }
                }
            }
            runCurrent()
            val stream = transport.streams.single()
            val sub = stream.item(route.id)
            repeat(4) {
                advanceTimeBy(BusinessSseKeepaliveInterval)
                stream.keepalive()
                runCurrent()
            }
            assertFalse(observed.isCompleted)
            assertTrue(values.isEmpty())
            val expected = listOf("", "a", "é")
            expected.forEach { stream.emit(SubscriptionStreamFrame.Text(sub.subId, it)) }
            stream.emit(SubscriptionStreamFrame.SubEof(sub.subId))
            assertContains(observed.await().message.orEmpty(), "closed unexpectedly (EOF)")
            assertEquals(expected, values)
            assertEquals(1, transport.streams.size)
        } finally {
            hub.closeAndJoin()
        }
        assertTrue(transport.streams.single().closed)
    }

    @Test
    fun aBrokenGenerationRetriesStateOnlyAndIgnoresOldSubscriptionIds() = runTest {
        val transport = ControlledMux()
        val route = StatelessAgentRoutes.turnErrors
        val expected = TurnError("one", "resume", "turn_busy", "First error")
        val finiteValues = mutableListOf<TurnError>()
        val stateValues = mutableListOf<Long>()
        withMultiplexedBusinessHttpClient(TestBusinessProtocolVersion, transport, testScheduler.timeSource) { http ->
            val finite = async {
                assertFailsWith<BusinessCallException> {
                    httpStatelessAgentBusiness(http).observeTurnErrors(agentId).collect { finiteValues += it }
                }
            }
            val state = launch {
                http.snapshots(headChanges, BusinessParameters.Agent(agentId), Unit)
                    .retry(1) { (it as? BusinessCallException)?.failure == BusinessCallFailure.Transient }.collect {
                    stateValues += it.revertClock.value
                }
            }
            val old = transport.nextOpen()
            val oldState = old.item(headChanges.id)
            val oldFinite = old.item(route.id)
            old.head(oldState, 1)
            old.emit(SubscriptionStreamFrame.Snapshot(oldFinite.subId, BusinessJson.encodeToElement(route.responseSerializer, expected)))
            runCurrent()
            assertEquals(listOf(expected), finiteValues)
            assertEquals(listOf(1L), stateValues)
            old.disconnect()
            assertContains(finite.await().message.orEmpty(), "Unexpected EOF")

            val replacement = transport.nextOpen()
            val replacementItem = replacement.initial.single()
            assertEquals(headChanges.id, replacementItem.target.routeId, "Do not replay the finite subscription")
            assertNotEquals(old.ref, replacement.ref)
            assertNotEquals(oldState.subId, replacementItem.subId)
            assertTrue(old.closed)
            assertTrue(old.frames.trySend(BusinessSseKeepalive).isFailure)

            // Even if delayed data is supplied to the current reader, old logical IDs must not
            // deliver values or apply terminal effects to the replacement.
            replacement.head(oldState, 99)
            replacement.emit(SubscriptionStreamFrame.SubEof(oldState.subId))
            replacement.emit(SubscriptionStreamFrame.SubError(oldFinite.subId, BusinessError(BusinessErrorCode.INTERNAL, oldFinite.requestId)))
            runCurrent()
            assertEquals(listOf(1L), stateValues)
            replacement.head(replacementItem, 2)
            runCurrent()
            assertEquals(listOf(1L, 2L), stateValues)
            assertEquals(listOf(expected), finiteValues)
            assertEquals(2, transport.streams.size)
            assertTrue(transport.updates.isEmpty())
            state.cancelAndJoin()
            runCurrent()
            assertTrue(replacement.closed, "Cancelling the last subscription closes the replacement")
            assertTrue(transport.updates.isEmpty(), "Closing the final stream does not require a G83 update")
        }
    }

    @Test
    fun shortLivedGenerationsDoNotResetConsecutiveFailures() = runTest {
        val transport = ControlledMux()
        val route = GlobalBusinessRoutes.getProviderAccountUsageFlow
        val values = mutableListOf<SettingsAccountUsageState>()
        withMultiplexedBusinessHttpClient(TestBusinessProtocolVersion, transport, testScheduler.timeSource) { http ->
            val outcome = async {
                assertFailsWith<BusinessCallException> {
                    http.snapshots(route, BusinessParameters.Provider("p"), Unit).toList(values)
                }
            }
            repeat(BusinessSseMaxConsecutiveFailures) { index ->
                val stream = transport.nextOpen()
                stream.usage(index)
                runCurrent()
                advanceTimeBy(BusinessSseKeepaliveInterval - 1.milliseconds)
                stream.keepalive()
                runCurrent()
                stream.disconnect()
                runCurrent()
            }
            assertTrue(outcome.isCompleted, "Short-lived successes must not prevent retry exhaustion")
            assertContains(outcome.await().message.orEmpty(), "Unexpected EOF")
            assertEquals(List<SettingsAccountUsageState>(BusinessSseMaxConsecutiveFailures) { SettingsAccountUsageState.Failed("$it") }, values)
            assertEquals(BusinessSseMaxConsecutiveFailures, transport.streams.size)
            assertTrue(transport.streams.all { it.closed })
        }
    }

    @Test
    fun quietEstablishedStateDoesNotExhaustRetriesAcrossNonconsecutiveFailures() = runTest {
        val transport = ControlledMux()
        val route = GlobalBusinessRoutes.getProviderAccountUsageFlow
        val values = mutableListOf<SettingsAccountUsageState>()
        withMultiplexedBusinessHttpClient(TestBusinessProtocolVersion, transport, testScheduler.timeSource) { http ->
            val observed = launch {
                http.snapshots(route, BusinessParameters.Provider("p"), Unit).toList(values)
            }
            repeat(BusinessSseMaxConsecutiveFailures + 1) { index ->
                val stream = transport.nextOpen()
                stream.usage(index)
                runCurrent()
                advanceTimeBy(BusinessSseKeepaliveInterval)
                stream.keepalive()
                runCurrent()
                stream.disconnect()
            }
            val recovered = transport.nextOpen()
            recovered.usage(99)
            runCurrent()
            val expected = List<SettingsAccountUsageState>(BusinessSseMaxConsecutiveFailures + 1) { SettingsAccountUsageState.Failed("$it") }
            assertEquals(expected + SettingsAccountUsageState.Failed("99"), values)
            assertTrue(observed.isActive)
            assertEquals(BusinessSseMaxConsecutiveFailures + 2, transport.streams.size)
            assertTrue(transport.updates.isEmpty())
            observed.cancelAndJoin()
        }
        assertTrue(transport.streams.all { it.closed })
    }

    private inner class ControlledMux(
        private val sendOpened: Boolean = true,
        private val updateReply: suspend (BusinessHttpRequest) -> BusinessHttpReply? = { null },
    ) : BusinessHttpTransport {
        val streams = mutableListOf<ControlledStream>()
        val updates = mutableListOf<Pair<SubscriptionStreamRef, UpdateSubscriptionStreamRequest>>()
        private val opens = Channel<ControlledStream>(Channel.UNLIMITED)

        suspend fun nextOpen(): ControlledStream = withTimeout(BusinessSseMaxBackoff + 1.seconds) { opens.receive() }

        override suspend fun open(owner: CoroutineScope, request: BusinessHttpRequest): BusinessHttpReply {
            if (request.target == GlobalBusinessRoutes.openSubscriptionStream.pathTemplate) {
                val body = BusinessJson.decode(OpenSubscriptionStreamRequest.serializer(), checkNotNull(request.body))
                // A 128-bit base64url reference uses only two bits in its last character.
                val encodedRef = streams.size.toString(36).padStart(21, 'A') + "A"
                val stream = ControlledStream(SubscriptionStreamRef(encodedRef), request.requestId, body.subscriptions)
                streams += stream
                if (sendOpened) stream.emit(SubscriptionStreamFrame.Opened(stream.ref))
                check(opens.trySend(stream).isSuccess)
                return stream.reply
            }
            val stream = streams.single { request.target == "/api/subscriptions/streams/${it.ref.value}/update" }
            val body = BusinessJson.decode(UpdateSubscriptionStreamRequest.serializer(), checkNotNull(request.body))
            updates += stream.ref to body
            stream.items += body.subscribe.filterNot { item -> stream.items.any { it.subId == item.subId } }
            return updateReply(request) ?: StaticReply(204, null, request.requestId, ByteArray(0))
        }
    }

    private inner class ControlledStream(
        val ref: SubscriptionStreamRef,
        requestId: String,
        val initial: List<BusinessSubscriptionItem>,
    ) {
        val items = initial.toMutableList()
        val frames = Channel<String>(Channel.UNLIMITED)
        val reply = StreamingReply(200, BusinessSseContentType, requestId, frames)
        val closed: Boolean get() = reply.closed

        fun item(routeId: String, agent: AgentId? = null): BusinessSubscriptionItem =
            items.single { it.target.routeId == routeId && (agent == null || it.target.path["agentId"] == "${agent.value}") }

        fun raw(bytes: String) { check(frames.trySend(bytes).isSuccess) }
        fun emit(value: SubscriptionStreamFrame) = raw(frame(value))
        fun keepalive() = raw(BusinessSseKeepalive)
        fun disconnect() { frames.close() }

        fun usage(index: Int) {
            val route = GlobalBusinessRoutes.getProviderAccountUsageFlow
            emit(SubscriptionStreamFrame.Snapshot(
                item(route.id).subId,
                BusinessJson.encodeToElement(route.responseSerializer, SettingsAccountUsageState.Failed("$index")),
            ))
        }

        fun head(item: BusinessSubscriptionItem, value: Long) = emit(
            SubscriptionStreamFrame.Snapshot(
                item.subId,
                BusinessJson.encodeToElement(headChanges.responseSerializer, TimelineHead(RevertClock(value), -1)),
            ),
        )

        fun nonce(item: BusinessSubscriptionItem, value: Long) = emit(
            SubscriptionStreamFrame.Snapshot(
                item.subId,
                BusinessJson.encodeToElement(GlobalBusinessRoutes.unifiedSessionCatalogNonce.responseSerializer, value),
            ),
        )
    }

    private class StaticReply(
        override val status: Int,
        override val contentType: String?,
        override val requestId: String?,
        private val data: ByteArray,
    ) : BusinessHttpReply {
        private var offset = 0
        override suspend fun read(destination: ByteArray, offset: Int, length: Int): Int {
            if (this.offset >= data.size) return -1
            val count = minOf(length, data.size - this.offset)
            data.copyInto(destination, offset, this.offset, this.offset + count)
            this.offset += count
            return count
        }
        override fun close() = Unit
    }

    private class StreamingReply(
        override val status: Int,
        override val contentType: String?,
        override val requestId: String?,
        private val frames: Channel<String>,
    ) : BusinessHttpReply {
        private var current: ByteArray = ByteArray(0)
        private var cursor = 0
        var closed = false
            private set
        override suspend fun read(destination: ByteArray, offset: Int, length: Int): Int {
            while (cursor >= current.size) {
                val next = frames.receiveCatching().getOrNull() ?: return -1
                current = next.encodeToByteArray()
                cursor = 0
            }
            val count = minOf(length, current.size - cursor)
            current.copyInto(destination, offset, cursor, cursor + count)
            cursor += count
            return count
        }
        override fun close() {
            closed = true
            frames.close()
        }
    }
}
