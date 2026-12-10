package io.github.stream29.kodex.rpc.client.http

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.backend.http.BusinessSse
import io.github.stream29.kodex.backend.http.BusinessSseContentType
import io.github.stream29.kodex.backend.http.BusinessSseEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.rpc.contract.http.AgentBusinessRoutes
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.rpc.contract.http.BusinessParameters
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentRoutes
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.BusinessSubscriptionItem
import io.github.stream29.kodex.rpc.models.OpenSubscriptionStreamRequest
import io.github.stream29.kodex.rpc.models.StreamingContentFrame
import io.github.stream29.kodex.rpc.models.StreamingCursor
import io.github.stream29.kodex.rpc.models.StreamingDelta
import io.github.stream29.kodex.rpc.models.SubscriptionStreamFrame
import io.github.stream29.kodex.rpc.models.SubscriptionStreamRef
import io.github.stream29.kodex.rpc.models.TextKey
import io.github.stream29.kodex.rpc.models.UpdateSubscriptionStreamRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertContains
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class MultiplexedBusinessHttpClientTest {
    private val streamRef = SubscriptionStreamRef("AAAAAAAAAAAAAAAAAAAAAA")
    private val secondRef = SubscriptionStreamRef("AAAAAAAAAAAAAAAAAAAAAQ")
    private val agentId = AgentId(37)
    private val badAgentId = AgentId(99)
    private val textKey = TextKey("AAAAAAAAAAAAAAAAAAAAAg")

    @Test
    fun multiplexedSubEofNamesTheSubscriptionAndTheReason() = runTest {
        val route = AgentBusinessRoutes.getStateFlow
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
        withMultiplexedBusinessHttpClient(transport) { http ->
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
        val route = AgentBusinessRoutes.getStateFlow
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
                    sub.subId, BusinessJson.encodeToElement(route.responseSerializer, AgentStateSnapshot.AssistantFinal),
                )))
                return StreamingReply(200, BusinessSseContentType, request.requestId, frames)
            }
        }
        withMultiplexedBusinessHttpClient(transport) { http ->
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
                GlobalBusinessRoutes.getSessionGroupNonceFlow.id -> emitMux(
                    SubscriptionStreamFrame.Snapshot(
                        item.subId,
                        BusinessJson.encodeToElement(GlobalBusinessRoutes.getSessionGroupNonceFlow.responseSerializer, 42L),
                    ),
                )
                AgentBusinessRoutes.getStateFlow.id -> {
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
                                    AgentBusinessRoutes.getStateFlow.responseSerializer,
                                    AgentStateSnapshot.AssistantFinal,
                                ),
                            ),
                        )
                    }
                }
                AgentBusinessRoutes.followText.id -> {
                    emitMux(SubscriptionStreamFrame.Text(item.subId, "你好"))
                    emitMux(SubscriptionStreamFrame.Text(item.subId, "世界"))
                }
                AgentBusinessRoutes.awaitAskUserAnswer.id -> {
                    if (item.target.path["askId"] == "1") {
                        emitMux(
                            SubscriptionStreamFrame.Snapshot(
                                item.subId,
                                BusinessJson.encodeToElement(
                                    AgentBusinessRoutes.awaitAskUserAnswer.responseSerializer,
                                    RequestUserInputResponse(mapOf("q" to RequestUserInputAnswer(listOf("ok")))),
                                ),
                            ),
                        )
                    }
                    emitMux(SubscriptionStreamFrame.SubEof(item.subId))
                }
                AgentBusinessRoutes.getCacheNonceFlow.id -> {
                    // Rapid burst of 200 snapshots + keepalive to verify O(1) conflation without head-of-line blocking.
                    for (seq in 1L..200L) {
                        emitMux(
                            SubscriptionStreamFrame.Snapshot(
                                item.subId,
                                BusinessJson.encodeToElement(AgentBusinessRoutes.getCacheNonceFlow.responseSerializer, seq),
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

        withMultiplexedBusinessHttpClient(transport) { http ->
            val groupWaiters = (1..8).map { index ->
                async {
                    http.snapshots(
                        GlobalBusinessRoutes.getSessionGroupNonceFlow,
                        Unit,
                        BusinessRequests.SessionGroup("/proj/$index", "env"),
                    ).first()
                }
            }
            val providersWaiter = async { http.snapshots(GlobalBusinessRoutes.getProvidersFlow, Unit, Unit).first() }
            val stateWaiter = async {
                http.snapshots(AgentBusinessRoutes.getStateFlow, BusinessParameters.Agent(agentId), Unit).take(2).toList()
            }

            assertEquals(List(8) { 42L }, groupWaiters.awaitAll())
            assertEquals(emptyList(), providersWaiter.await())

            // Late server frames for already-cancelled .first() subscriptions must never disrupt sibling streams.
            val cancelledGroupSubId = mutex.withLock {
                allSubscribed.first { it.target.routeId == GlobalBusinessRoutes.getSessionGroupNonceFlow.id }.subId
            }
            emitMux(
                SubscriptionStreamFrame.Snapshot(
                    cancelledGroupSubId,
                    BusinessJson.encodeToElement(GlobalBusinessRoutes.getSessionGroupNonceFlow.responseSerializer, 999L),
                ),
            )

            // Isolated SubError on another agent leaves sibling streams healthy.
            val err = assertFailsWith<BusinessCallException> {
                http.snapshots(AgentBusinessRoutes.getStateFlow, BusinessParameters.Agent(badAgentId), Unit).first()
            }
            assertEquals(BusinessErrorCode.AGENT_NOT_FOUND, assertIs<BusinessCallFailure.Reported>(err.failure).error.code)

            // Slow/bursty snapshot consumer conflates 200 updates + keepalive to the latest value (200L).
            assertEquals(
                200L,
                http.snapshots(AgentBusinessRoutes.getCacheNonceFlow, BusinessParameters.Agent(agentId), Unit).first(),
            )

            // Cancel active text explicitly; finite ACP text completes on SubEof.
            val chunks = mutableListOf<Pair<UInt, String>>()
            val receivedText = CompletableDeferred<Unit>()
            val textReader = launch {
                http.followText(BusinessParameters.Output(agentId, 1L, textKey, 0u), { true }) { off, text ->
                    chunks += off to text
                    if (chunks.size == 2) receivedText.complete(Unit)
                }
            }
            receivedText.await()
            textReader.cancelAndJoin()
            assertEquals(listOf(0u to "你好", 6u to "世界"), chunks)
            assertEquals(
                listOf(RequestUserInputResponse(mapOf("q" to RequestUserInputAnswer(listOf("ok"))))),
                http.snapshots(AgentBusinessRoutes.awaitAskUserAnswer, BusinessParameters.Ask(agentId, AskId(1)), Unit).toList(),
            )
            assertEquals(
                emptyList(),
                http.snapshots(AgentBusinessRoutes.awaitAskUserAnswer, BusinessParameters.Ask(agentId, AskId(2)), Unit).toList(),
            )
            val stateless = httpStatelessAgentBusiness(http)
            assertEquals(content, stateless.observeStreamingContent(agentId, cursor).toList())
            assertEquals(turnErrors, stateless.observeTurnErrors(agentId).toList())

            val stateSubId = mutex.withLock {
                allSubscribed.first {
                    it.target.routeId == AgentBusinessRoutes.getStateFlow.id && it.target.path["agentId"] == "${agentId.value}"
                }.subId
            }
            emitMux(
                SubscriptionStreamFrame.Snapshot(
                    stateSubId,
                    BusinessJson.encodeToElement(
                        AgentBusinessRoutes.getStateFlow.responseSerializer,
                        AgentStateSnapshot.UserMessage,
                    ),
                ),
            )
            assertEquals(listOf(AgentStateSnapshot.AssistantFinal, AgentStateSnapshot.UserMessage), stateWaiter.await())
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
                                        BusinessJson.encodeToElement(GlobalBusinessRoutes.getSessionGroupNonceFlow.responseSerializer, value),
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

        withMultiplexedBusinessHttpClient(transport) { http ->
            val jobs = (0 until 6).map { idx ->
                launch {
                    http.snapshots(
                        GlobalBusinessRoutes.getSessionGroupNonceFlow,
                        Unit,
                        BusinessRequests.SessionGroup("/group/$idx", "env"),
                    ).collect { value ->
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
                AgentBusinessRoutes.getCacheNonceFlow.id -> {
                    activeSubId.complete(item.subId)
                    emitMux(
                        SubscriptionStreamFrame.Snapshot(
                            item.subId,
                            BusinessJson.encodeToElement(AgentBusinessRoutes.getCacheNonceFlow.responseSerializer, 0L),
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

        withMultiplexedBusinessHttpClient(transport) { http ->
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
                attempts.observeOnce(AgentBusinessRoutes.getCacheNonceFlow, BusinessParameters.Agent(agentId), Unit) {}.collect {
                    lastActive = it
                    if (it == 7L) activeSeen.complete(it)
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
                            BusinessJson.encodeToElement(AgentBusinessRoutes.getCacheNonceFlow.responseSerializer, seq),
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

        withMultiplexedBusinessHttpClient(transport) { http ->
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
            frames.close()
        }
    }
}
