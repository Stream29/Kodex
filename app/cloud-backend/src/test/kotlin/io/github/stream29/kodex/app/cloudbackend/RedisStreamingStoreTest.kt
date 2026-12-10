package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.contract.TurnStream
import io.github.stream29.kodex.agentturn.redis.RedisTurnStore
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.rpc.models.StreamingContentFrame
import io.github.stream29.kodex.rpc.models.StreamingDelta
import io.github.stream29.kodex.rpc.models.streamingCursor
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.utils.redis.RedisConnectionConfig
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withTimeout
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

// Keep the existing Gradle storage-integration slice until T18c renames the suite selector.
val activeTextDomainTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("independent subscribers replay typed frames, follow live and reconnect from any offset") {
        withStreamingRedis {
            val stream = activate()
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
            assertFalse(store.append(agent, cursor.copy(offset = 1uL), frames[0]))
            assertTrue(store.append(agent, cursor, frames[0]))
            assertTrue(store.append(agent, cursor, frames[0]))
            assertFalse(store.append(agent, cursor, frames[1]))
            assertTrue(store.append(agent, cursor.copy(offset = 1uL), frames[1]))
            coroutineScope {
                val a = CompletableDeferred<Unit>()
                val b = CompletableDeferred<Unit>()
                val first = async { collect(stream, frames.size + 1, a) }
                val second = async { collect(stream, frames.size, b, offset = 1uL) }
                a.await()
                b.await()
                frames.drop(2).forEachIndexed { i, frame ->
                    assertTrue(store.append(agent, cursor.copy(offset = (i + 2).toULong()), frame))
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
        withStreamingRedis {
            val stream = activate()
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
                assertTrue(store.append(agent, stream.streamingCursor(1uL), final))
                assertEquals(listOf(frame, final), collect(stream, 3).filterIsInstance<StreamingContentFrame.Delta>().map { it.delta })
            }
        }
    }

    test("a missing retained offset cannot be skipped to a later frame") {
        withStreamingRedis {
            val stream = activate()
            assertTrue(store.append(agent, stream.streamingCursor(), StreamingDelta.PartStarted(0u)))
            assertTrue(store.append(agent, stream.streamingCursor(1uL), StreamingDelta.PartEnded(0u)))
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
        withStreamingRedis(retention = 1.seconds) {
            val stream = activate()
            redis.connectStrings().use { raw ->
                val commands = raw.async()
                commands.pexpire(key(stream), 100).awaitRedisCancellable()
                assertTrue(store.renew(agent, stream))
                assertTrue(commands.pttl(key(stream)).awaitRedisCancellable() > 100L)
                withTimeout(3.seconds) {
                    while (commands.exists(key(stream)).awaitRedisCancellable() != 0L) delay(25.milliseconds)
                }
                assertEquals(
                    BusinessErrorCode.STREAM_NOT_RETAINED,
                    assertFailsWith<BusinessRejected> { store.follow(agent, stream.streamingCursor()).first() }.code,
                )
                assertFalse(store.append(agent, stream.streamingCursor(), StreamingDelta.PartStarted(0u)))
                val old = turns.getTurnState(agent) as TurnState.Active
                assertTrue(turns.transitionTurnState(agent, old, old.copy(phase = TurnPhase.Running)))
                assertFalse(store.renew(agent, stream))
                assertEquals(
                    BusinessErrorCode.STREAM_NOT_CURRENT,
                    assertFailsWith<BusinessRejected> { store.follow(agent, stream.streamingCursor()).first() }.code,
                )
            }
        }
    }

    test("parallel createAskUser, O-track and provider pending writes preserve output until history handoff") {
        withIsolatedTurnPostgres { database ->
            val pgWriter = database.seedTurnTestAgent(AgentId(1))
            val pgAsk = PostgresAgentStorage.open(database, pgWriter.agentId)
            withStreamingRedis(agent = pgWriter.agentId) {
                val now = Clock.System.now()
                val epoch = pgWriter.currentHead().revertClock
                pgWriter.commitInitial(epoch, listOf(StableUserMessage(listOf(ContentItem.InputText("start")))), now)
                val (_, frontier) = pgWriter.beginTurn()
                val active = bindTurn(frontier.turnClock)
                lateinit var stream: TurnStream
                val frame = StreamingDelta.PartStarted(0u)
                val body = StreamingDelta.MessageDelta(0u, MessagePhase.FinalAnswer, "still live")
                store.withCloudStreamingOutput(turns, agent, active, frontier) { append ->
                    val published = turns.getTurnState(agent) as TurnState.Active
                    stream = checkNotNull((published.phase as TurnPhase.RequestLlm).stream)
                    append(frame)
                    coroutineScope {
                        val seen = CompletableDeferred<Unit>()
                        val reader = async { collect(stream, 3, seen) }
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
                        append(body)
                        assertEquals(listOf(frame, body), reader.await().filterIsInstance<StreamingContentFrame.Delta>().map { it.delta })
                    }
                    val latest = pgWriter.currentMainTrackFrontier()
                    pgWriter.commitIfAt(epoch, frontier.turnClock, latest.mainTrackIndex,
                        listOf(StableAssistantMessage(listOf(ContentItem.OutputText("done")), phase = MessagePhase.FinalAnswer)), now)
                    assertTrue(pgWriter.currentMainTrackFrontier().mainTrackIndex > latest.mainTrackIndex)
                }
                assertEquals(active, turns.getTurnState(agent))
                assertFalse(store.append(agent, stream.streamingCursor(2uL), StreamingDelta.PartEnded(0u)))
                assertEquals(
                    BusinessErrorCode.STREAM_NOT_CURRENT,
                    assertFailsWith<BusinessRejected> { store.follow(agent, stream.streamingCursor()).first() }.code,
                )
            }
        }
    }
}

private class StreamingRedisFixture(
    val redis: SharedRedisClient,
    val turns: TurnStore,
    val store: RedisStreamingStore,
    val agent: AgentId,
    private val prefix: String,
) {
    suspend fun bindTurn(clock: TurnClock): TurnState.Active {
        val initial = TurnState.Active(TurnLeaseId("lease"))
        turns.startTurn(agent, initial.leaseId)
        return initial.copy(turnClock = clock).also { assertTrue(turns.transitionTurnState(agent, initial, it)) }
    }

    suspend fun activate(): TurnStream {
        val active = bindTurn(TurnClock(1))
        val stream = TurnStream(RevertClock(1), TurnClock(1), "flow", -1)
        assertTrue(store.initialize(agent, stream))
        assertTrue(turns.transitionTurnState(agent, active, active.copy(phase = TurnPhase.RequestLlm(stream))))
        return stream
    }

    fun key(stream: TurnStream): String =
        "$prefix:output:${agent.value}:${stream.revertClock.value}:${stream.turnClock.value}:${stream.flowId}"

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
    retention: Duration = 2.minutes,
    agent: AgentId = AgentId(1),
    test: suspend StreamingRedisFixture.() -> Unit,
) {
    val prefix = "t16c:${UUID.randomUUID()}"
    SharedRedisClient.open(RedisConnectionConfig(requireCloudTestRedis())).use { redis ->
        try {
            RedisTurnStore(redis, keyPrefix = "$prefix:turn", wakeupStreamKey = "$prefix:wake", leaseTtlMs = 60_000L).use { turns ->
                RedisStreamingStore(redis, turns, "$prefix:output", retention, 80.milliseconds).use { store ->
                    StreamingRedisFixture(redis, turns, store, agent, prefix).test()
                }
            }
        } finally {
            redis.cleanupLegacyStreamKeys("$prefix:")
        }
    }
}
