package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentruntime.contract.TurnStreamPublishResult
import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.initializeKodexPostgresSchema
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStream
import io.github.stream29.kodex.agentturn.redis.RedisTurnStore
import io.github.stream29.kodex.agentturn.redis.RedisTurnStoreHandle
import io.github.stream29.kodex.agentturn.redis.RedisTurnStreamAppendResult
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.rpc.models.StreamingContentFrame
import io.github.stream29.kodex.rpc.models.StreamingDelta
import io.github.stream29.kodex.rpc.models.streamingCursor
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

// Keep the existing Gradle storage-integration slice until T18c renames the suite selector.
val activeTextDomainTest by testSuite(compartment = { CloudStorageConcurrentCompartment }) {
    val adminPool = testFixture { openCloudPostgresAdminPool() } closeWith { closeAsync() }
    val sharedRedis = testFixture { openCloudSharedRedis() } closeWith { closeAsync() }

    test("independent subscribers replay typed frames, follow live and reconnect from any offset") {
        withStreamingRedis(sharedRedis()) {
            val (lease, stream) = activate()
            val cursor = stream.streamingCursor()
            val frames = listOf(
                StreamingDelta.PartStarted(0u),
                StreamingDelta.ReasoningDelta(0u, "思考 🐈"),
                StreamingDelta.PartEnded(0u),
                StreamingDelta.PartStarted(1u),
                StreamingDelta.MessageDelta(1u, MessagePhase.Commentary, "hello"),
                StreamingDelta.PartEnded(1u),
                StreamingDelta.PartStarted(2u),
                StreamingDelta.ToolCallDelta(2u, "call-1", "search", "{\"query\":"),
                StreamingDelta.ToolCallDelta(2u, "call-1", "search", "\"test\"}"),
                StreamingDelta.PartEnded(2u),
            )
            assertFalse(store.initialize(agent, stream))
            assertIs<RedisTurnStreamAppendResult.GapOrConflict>(store.append(agent, lease, cursor.copy(offset = 1uL), frames[0]))
            assertEquals(RedisTurnStreamAppendResult.Appended(1uL), store.append(agent, lease, cursor, frames[0]))
            assertEquals(RedisTurnStreamAppendResult.DuplicateIdempotent(1uL), store.append(agent, lease, cursor, frames[0]))
            assertIs<RedisTurnStreamAppendResult.GapOrConflict>(store.append(agent, lease, cursor, frames[1]))
            assertEquals(RedisTurnStreamAppendResult.Appended(2uL), store.append(agent, lease, cursor.copy(offset = 1uL), frames[1]))
            coroutineScope {
                val a = CompletableDeferred<Unit>()
                val b = CompletableDeferred<Unit>()
                val first = async { collect(stream, frames.size + 1, a) }
                val second = async { collect(stream, frames.size, b, offset = 1uL) }
                a.await()
                b.await()
                frames.drop(2).forEachIndexed { i, frame ->
                    val offset = (i + 2).toULong()
                    assertEquals(
                        RedisTurnStreamAppendResult.Appended(offset + 1uL),
                        store.append(agent, lease, cursor.copy(offset = offset), frame),
                    )
                }
                val expected = frames.mapIndexed { i, frame ->
                    StreamingContentFrame.Delta(cursor.copy(offset = i.toULong()), frame)
                }
                assertEquals(listOf(StreamingContentFrame.Snapshot(cursor, 2uL)) + expected, first.await())
                val restart = cursor.copy(offset = 1uL)
                assertEquals(listOf(StreamingContentFrame.Snapshot(restart, 2uL)) + expected.drop(1), second.await())
                val reconnect = 5uL
                assertEquals(
                    listOf(StreamingContentFrame.Snapshot(cursor.copy(offset = reconnect), frames.size.toULong())) +
                        expected.drop(reconnect.toInt()),
                    collect(stream, frames.size - reconnect.toInt() + 1, offset = reconnect),
                )
            }
            assertEquals(
                BusinessErrorCode.OFFSET_OUT_OF_RANGE,
                assertFailsWith<BusinessRejected> { store.follow(agent, cursor.copy(offset = ULong.MAX_VALUE)).first() }.code,
            )
        }
    }

    test("missed Pub/Sub wakeups are repaired by rereading canonical offsets") {
        withStreamingRedis(sharedRedis()) {
            val (lease, stream) = activate()
            coroutineScope {
                val ready = CompletableDeferred<Unit>()
                val reader = async { collect(stream, 2, ready) }
                ready.await()
                val frame = StreamingDelta.PartStarted(0u)
                redis.connectStrings().use { raw ->
                    // Append without publishing to simulate a lost notification after the handshake.
                    raw.async().xadd(key(stream), io.lettuce.core.XAddArgs().id("1-1"),
                        mapOf("delta" to BusinessJson.encode(StreamingDelta.serializer(), frame))).awaitRedisCancellable()
                }
                assertEquals(
                    StreamingContentFrame.Delta(stream.streamingCursor(), frame),
                    reader.await().last(),
                )
                val final = StreamingDelta.PartEnded(0u)
                assertEquals(
                    RedisTurnStreamAppendResult.Appended(2uL),
                    store.append(agent, lease, stream.streamingCursor(1uL), final),
                )
                assertEquals(listOf(frame, final), collect(stream, 3).filterIsInstance<StreamingContentFrame.Delta>().map { it.delta })
            }
        }
    }

    test("a missing retained offset cannot be skipped to a later frame") {
        withStreamingRedis(sharedRedis()) {
            val (lease, stream) = activate()
            assertEquals(RedisTurnStreamAppendResult.Appended(1uL), store.append(agent, lease, stream.streamingCursor(), StreamingDelta.PartStarted(0u)))
            assertEquals(RedisTurnStreamAppendResult.Appended(2uL), store.append(agent, lease, stream.streamingCursor(1uL), StreamingDelta.PartEnded(0u)))
            redis.connectStrings().use { raw -> raw.async().xdel(key(stream), "1-1").awaitRedisCancellable() }
            val seen = mutableListOf<StreamingContentFrame>()
            val failure = assertFailsWith<BusinessRejected> {
                store.follow(agent, stream.streamingCursor()).toList(seen)
            }
            assertEquals(BusinessErrorCode.STREAM_NOT_RETAINED, failure.code)
            assertEquals(listOf<StreamingContentFrame>(StreamingContentFrame.Snapshot(stream.streamingCursor(), 2uL)), seen)
        }
    }

    test("active renewal preserves a quiet flow; ownership loss and eviction are distinct") {
        withStreamingRedis(sharedRedis(), retention = 1.seconds) {
            val (lease, stream) = activate()
            redis.connectStrings().use { raw ->
                val commands = raw.async()
                commands.pexpire(key(stream), 100).awaitRedisCancellable()
                assertTrue(store.renew(agent, lease, stream))
                assertTrue(commands.pttl(key(stream)).awaitRedisCancellable() > 100L)
                withTimeout(3.seconds) {
                    while (commands.exists(key(stream)).awaitRedisCancellable() != 0L) delay(25.milliseconds)
                }
                assertEquals(
                    BusinessErrorCode.STREAM_NOT_RETAINED,
                    assertFailsWith<BusinessRejected> { store.follow(agent, stream.streamingCursor()).first() }.code,
                )
                assertIs<RedisTurnStreamAppendResult.GapOrConflict>(
                    store.append(agent, lease, stream.streamingCursor(), StreamingDelta.PartStarted(0u)),
                )
                val old = turns.getTurnState(agent) as TurnState.Active
                assertTrue(turns.transitionTurnState(agent, old, old.copy(phase = TurnPhase.Running)))
                assertFalse(store.renew(agent, lease, stream))
                assertEquals(
                    RedisTurnStreamAppendResult.FencedRejected,
                    store.append(agent, lease, stream.streamingCursor(), StreamingDelta.PartStarted(0u)),
                )
                assertEquals(
                    BusinessErrorCode.STREAM_NOT_CURRENT,
                    assertFailsWith<BusinessRejected> { store.follow(agent, stream.streamingCursor()).first() }.code,
                )
            }
        }
    }

    test("CloudTurnStreaming multi-delta batch uses 1 Lua RTT, survives 64-bit clocks beyond 2^53, and closes cleanly under parallel PG writes") {
        withStreamingRedisAndPostgres(adminPool(), sharedRedis(), agent = AgentId(1)) { database ->
            val pgWriter = database.seedTurnTestAgent(AgentId(1))
            val pgAsk = PostgresAgentStorage.open(database, pgWriter.agentId)
            val now = Clock.System.now()
            val epoch = pgWriter.currentHead().revertClock
            pgWriter.commitInitial(epoch, listOf(seedTurnTestSettings(), StableUserMessage(listOf(ContentItem.InputText("start")))), now)
            val (_, frontier) = pgWriter.beginTurn()
            val active = bindTurn(frontier.turnClock)
            val lease = active.leaseId
            val stream = TurnStream(frontier.revertClock, frontier.turnClock, UUID.randomUUID().toString(), frontier.mainTrackIndex)

            CloudTurnStreaming(store).use { sink ->
                sink.openStream(agent, lease, stream)
                val published = active.copy(phase = TurnPhase.RequestLlm(stream))
                assertTrue(turns.transitionTurnState(agent, active, published))
                assertEquals(
                    TurnStreamPublishResult.Appended(1uL),
                    sink.publish(agent, lease, stream, AgentStreamEvent.MessageStarted(phase = MessagePhase.FinalAnswer)),
                )
                // Non-visible events short-circuit with zero Redis writes.
                assertEquals(TurnStreamPublishResult.NoDelta, sink.publish(agent, lease, stream, AgentStreamEvent.ToolStatusChanged("running")))
                assertEquals(TurnStreamPublishResult.NoDelta, sink.publish(agent, lease, stream, AgentStreamEvent.UnknownItem("noop")))

                coroutineScope {
                    val seen = CompletableDeferred<Unit>()
                    val reader = async { collect(stream, 6, seen) }
                    seen.await()
                    val ask = async {
                        pgAsk.createAskUser(
                            RequestUserInputArgs(listOf(RequestUserInputQuestion("q", "Question", "Continue?"))),
                            now, AskUserDeliveryMode.SynchronousCli, epoch,
                        )
                    }
                    pgWriter.commitIfAt(epoch, frontier.turnClock, frontier.mainTrackIndex,
                        listOf(UnstableSnapshot(emptyList()), LlmRequestMeta.Usage(12)), now)
                    ask.await()
                    assertTrue(pgWriter.currentHead().headIndex > frontier.mainTrackIndex)

                    // Single event producing 3 deltas (PartEnded + PartStarted + ToolCallDelta) executes in exactly 1 atomic Lua batch RTT.
                    val beforeBatches = turnsCounter.appendBatchSizes.size
                    assertEquals(
                        TurnStreamPublishResult.Appended(4uL),
                        sink.publish(
                            agent, lease, stream,
                            AgentStreamEvent.ToolCallStarted(callId = "c1", name = "grep", initialInput = "{}"),
                        ),
                    )
                    assertEquals(
                        listOf(3),
                        turnsCounter.appendBatchSizes.drop(beforeBatches),
                        "Multi-delta event must execute in exactly 1 Redis Lua RTT with all 3 deltas batched",
                    )
                    redis.connectStrings().use { raw ->
                        assertEquals(5L, raw.async().xlen(key(stream)).awaitRedisCancellable())
                    }
                    assertEquals(
                        TurnStreamPublishResult.Appended(5uL),
                        sink.publish(agent, lease, stream, AgentStreamEvent.PartEnded),
                    )
                    val deltas = reader.await().filterIsInstance<StreamingContentFrame.Delta>().map { it.delta }
                    assertEquals(
                        listOf(
                            StreamingDelta.PartStarted(0u),
                            StreamingDelta.PartEnded(0u),
                            StreamingDelta.PartStarted(1u),
                            StreamingDelta.ToolCallDelta(1u, "c1", "grep", "{}"),
                            StreamingDelta.PartEnded(1u),
                        ),
                        deltas,
                    )
                }
                val latest = pgWriter.currentMainTrackFrontier()
                pgWriter.commitIfAt(epoch, frontier.turnClock, latest.mainTrackIndex,
                    listOf(StableAssistantMessage(listOf(ContentItem.OutputText("done")), phase = MessagePhase.FinalAnswer)), now)
                assertTrue(pgWriter.currentMainTrackFrontier().mainTrackIndex > latest.mainTrackIndex)
                assertTrue(turns.transitionTurnState(agent, published, active))
                sink.closeStream(agent, lease)
                assertEquals(0, sink.activeStreamCount())
            }

            assertEquals(active, turns.getTurnState(agent))
            assertEquals(
                RedisTurnStreamAppendResult.FencedRejected,
                store.append(agent, lease, stream.streamingCursor(5uL), StreamingDelta.PartEnded(1u)),
            )
            assertEquals(
                BusinessErrorCode.STREAM_NOT_CURRENT,
                assertFailsWith<BusinessRejected> { store.follow(agent, stream.streamingCursor()).first() }.code,
            )
        }
    }

    test("64-bit clocks beyond 2^53 stream cleanly and fence immediately on signalCancel without truncation") {
        withStreamingRedis(sharedRedis()) {
            val bigEpoch = RevertClock(9_007_199_254_740_993L)
            val bigTurnClock = TurnClock(9_007_199_254_740_994L)
            val active = bindTurn(bigTurnClock)
            val lease = active.leaseId
            val stream = TurnStream(bigEpoch, bigTurnClock, "flow-big-64", 7)

            CloudTurnStreaming(store).use { sink ->
                sink.openStream(agent, lease, stream)
                val published = active.copy(phase = TurnPhase.RequestLlm(stream))
                assertTrue(turns.transitionTurnState(agent, active, published))
                assertEquals(
                    TurnStreamPublishResult.Appended(1uL),
                    sink.publish(agent, lease, stream, AgentStreamEvent.MessageStarted()),
                )
                assertEquals(
                    TurnStreamPublishResult.Appended(2uL),
                    sink.publish(agent, lease, stream, AgentStreamEvent.TextDelta(delta = "64-bit-ok")),
                )
                assertEquals(
                    TurnStreamPublishResult.Appended(3uL),
                    sink.publish(agent, lease, stream, AgentStreamEvent.PartEnded),
                )
                val frames = collect(stream, 4)
                assertEquals(
                    listOf(
                        StreamingDelta.PartStarted(0u),
                        StreamingDelta.MessageDelta(0u, MessagePhase.FinalAnswer, "64-bit-ok"),
                        StreamingDelta.PartEnded(0u),
                    ),
                    frames.filterIsInstance<StreamingContentFrame.Delta>().map { it.delta },
                )

                assertEquals(StopResult.Requested, turns.signalCancel(agent, lease))
                assertEquals(
                    TurnStreamPublishResult.FencedRejected,
                    sink.publish(agent, lease, stream, AgentStreamEvent.MessageStarted()),
                )
                assertEquals(0, sink.activeStreamCount())
            }
        }
    }
}

private class CountingRedisTurnStoreHandle(
    private val delegate: RedisTurnStoreHandle,
) : RedisTurnStoreHandle by delegate {
    val appendBatchSizes: CopyOnWriteArrayList<Int> = CopyOnWriteArrayList()

    override suspend fun appendTurnStreamBatch(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        flowId: String,
        streamKey: String,
        wakeupChannel: String,
        startOffset: ULong,
        payloads: List<String>,
        retentionMs: Long,
    ): RedisTurnStreamAppendResult {
        appendBatchSizes.add(payloads.size)
        return delegate.appendTurnStreamBatch(
            agentId = agentId,
            leaseId = leaseId,
            flowId = flowId,
            streamKey = streamKey,
            wakeupChannel = wakeupChannel,
            startOffset = startOffset,
            payloads = payloads,
            retentionMs = retentionMs,
        )
    }
}

private class StreamingRedisFixture(
    val redis: SharedRedisClient,
    val turns: RedisTurnStoreHandle,
    val turnsCounter: CountingRedisTurnStoreHandle,
    val store: RedisStreamingStore,
    val agent: AgentId,
    private val streamingKeyPrefix: String,
) {
    suspend fun bindTurn(clock: TurnClock): TurnState.Active {
        val initial = TurnState.Active(TurnLeaseId("lease"))
        turns.startTurn(agent, initial.leaseId)
        return initial.copy(turnClock = clock).also { assertTrue(turns.transitionTurnState(agent, initial, it)) }
    }

    suspend fun activate(): Pair<TurnLeaseId, TurnStream> {
        val active = bindTurn(TurnClock(1))
        val stream = TurnStream(RevertClock(1), TurnClock(1), "flow", -1)
        assertTrue(store.initialize(agent, stream))
        assertTrue(turns.transitionTurnState(agent, active, active.copy(phase = TurnPhase.RequestLlm(stream))))
        return active.leaseId to stream
    }

    fun key(stream: TurnStream): String =
        "$streamingKeyPrefix:${agent.value}:${stream.revertClock.value}:${stream.turnClock.value}:${stream.flowId}"

    suspend fun collect(
        stream: TurnStream,
        count: Int,
        ready: CompletableDeferred<Unit>? = null,
        offset: ULong = 0uL,
    ): List<StreamingContentFrame> = withTimeout(7.seconds) {
        store.follow(agent, stream.streamingCursor(offset))
            .onEach { if (it is StreamingContentFrame.Snapshot) ready?.complete(Unit) }
            .take(count).toList()
    }
}

private suspend fun withStreamingRedis(
    sharedRedis: CloudSharedRedisFixture,
    retention: Duration = 2.minutes,
    agent: AgentId = AgentId(1),
    test: suspend StreamingRedisFixture.() -> Unit,
) {
    withIsolatedRedisNamespaces(sharedRedis, prefix = "stream") { redis, namespaces ->
        RedisTurnStore(
            client = redis,
            keyPrefix = namespaces.turnKeyPrefix,
            wakeupStreamKey = namespaces.wakeupStreamKey,
            leaseTtlMs = 60_000L,
        ).use { turns ->
            val countedTurns = CountingRedisTurnStoreHandle(turns)
            RedisStreamingStore(redis, countedTurns, namespaces.streamingKeyPrefix, retention, 80.milliseconds).use { store ->
                StreamingRedisFixture(redis, turns, countedTurns, store, agent, namespaces.streamingKeyPrefix).test()
            }
        }
    }
}

private suspend fun withStreamingRedisAndPostgres(
    adminPool: CloudPostgresAdminPool,
    sharedRedis: CloudSharedRedisFixture,
    retention: Duration = 2.minutes,
    agent: AgentId = AgentId(1),
    test: suspend StreamingRedisFixture.(PostgresDatabase) -> Unit,
) {
    withIsolatedCloudStorage(
        adminPool = adminPool,
        sharedRedis = sharedRedis,
        prefix = "stream_pg",
        enableReadOnlyPool = false,
        maxAppPoolSize = 4,
        initializeCloudSchema = false,
    ) { lease ->
        withContext(Dispatchers.IO) {
            initializeKodexPostgresSchema(lease.database)
        }
        RedisTurnStore(
            client = lease.redis,
            keyPrefix = lease.turnKeyPrefix,
            wakeupStreamKey = lease.wakeupStreamKey,
            leaseTtlMs = 60_000L,
        ).use { turns ->
            val countedTurns = CountingRedisTurnStoreHandle(turns)
            RedisStreamingStore(lease.redis, countedTurns, lease.streamingKeyPrefix, retention, 80.milliseconds).use { store ->
                StreamingRedisFixture(lease.redis, turns, countedTurns, store, agent, lease.streamingKeyPrefix)
                    .test(lease.database)
            }
        }
    }
}
