package io.github.stream29.kodex.utils.redis

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.lettuce.core.Consumer
import io.lettuce.core.Limit
import io.lettuce.core.Range
import io.lettuce.core.ScriptOutputType
import io.lettuce.core.XReadArgs.StreamOffset
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

val redisUtilsTest by testSuite(compartment = { TestCompartment.Concurrent }) {
    test("redactRedisUri redacts credentials in userinfo and query params") {
        assertEquals(
            "redis://***@localhost:6379/0",
            redactRedisUri("redis://user:secret@localhost:6379/0"),
        )
        assertEquals(
            "rediss://***@redis.example.com:6380?password=***&timeout=5s",
            redactRedisUri("rediss://admin:pw@redis.example.com:6380?password=topsecret&timeout=5s"),
        )
        val cfg = RedisConnectionConfig(
            uri = "rediss://user:superpass@host:6380",
            username = "alice",
            password = "secret",
            tls = RedisTlsConfig(trustStorePassword = "store-secret"),
        )
        val text = cfg.toString()
        assertFalse(text.contains("superpass"))
        assertFalse(text.contains("alice"))
        assertFalse(text.contains("secret"))
        assertFalse(text.contains("store-secret"))
    }

    // Independent fixed digests for exactly these UTF-8 bytes (no trailing newline).
    test("RedisLuaScript agrees with the ASCII SHA-1 vector") {
        assertEquals("e0e1f9fabfc9d4800c877a703b823ac0578ff8db", RedisLuaScript("return 1").sha1)
    }

    test("RedisLuaScript agrees with the Unicode UTF-8 SHA-1 vector") {
        assertEquals("8bf0b9c25445d0c9e09e354378f9640b22da991e", RedisLuaScript("return \"你好🙂\"").sha1)
    }
}

// The reconnect signal is consumed on the bus's Dispatchers.IO supervisor.
val redisPubSubBusTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("RedisPubSubBus reference-counts subscribe/unsubscribe on a single connection") {
        val fake = FakePubSubHandle()
        val openCalls = AtomicInteger(0)
        val bus = RedisPubSubBus(
            openConnection = {
                openCalls.incrementAndGet()
                fake
            },
            wireConfirmTimeoutMs = 500L,
        )
        try {
            val firstEntered = CompletableDeferred<Unit>()
            val releaseFirst = CompletableDeferred<Unit>()
            val firstReceived = CompletableDeferred<RedisPubSubEvent>()
            val secondEntered = CompletableDeferred<Unit>()
            val secondReceived = CompletableDeferred<RedisPubSubEvent>()

            val first = async {
                bus.withSubscription("ch:a") { ch ->
                    firstEntered.complete(Unit)
                    firstReceived.complete(ch.receive())
                    releaseFirst.await()
                }
            }
            firstEntered.await()
            assertEquals(1, openCalls.get())
            assertEquals(listOf(listOf("ch:a")), fake.subscribeCalls)
            assertEquals(1, bus.activeConnectionCount)
            assertEquals(1, bus.activeChannelCount)
            assertEquals(1, bus.activeSubscriberCount)

            val second = async {
                bus.withSubscription("ch:a") { ch ->
                    secondEntered.complete(Unit)
                    secondReceived.complete(ch.receive())
                }
            }
            secondEntered.await()
            assertEquals(2, bus.activeSubscriberCount)
            assertEquals(1, fake.subscribeCalls.size)

            fake.emitMessage("ch:a", "hello")
            assertEquals(RedisPubSubEvent.Message("hello"), firstReceived.await())
            assertEquals(RedisPubSubEvent.Message("hello"), secondReceived.await())

            second.await()
            // First subscriber still active -> no wire UNSUBSCRIBE yet.
            assertTrue(fake.unsubscribeCalls.isEmpty())

            releaseFirst.complete(Unit)
            first.await()
            assertEquals(listOf(listOf("ch:a")), fake.unsubscribeCalls)
            assertEquals(0, bus.activeChannelCount)
            assertEquals(0, bus.activeSubscriberCount)
        } finally {
            bus.close()
        }
    }

    test("RedisPubSubBus reconnect re-confirms active channels and emits dirty Reconnected signal") {
        val fake = FakePubSubHandle()
        val bus = RedisPubSubBus(
            openConnection = { fake },
            wireConfirmTimeoutMs = 500L,
        )
        try {
            val entered = CompletableDeferred<Unit>()
            val eventDeferred = CompletableDeferred<RedisPubSubEvent>()
            val sub = async {
                bus.withSubscription("ch:dirty") { ch ->
                    entered.complete(Unit)
                    eventDeferred.complete(ch.receive())
                }
            }
            entered.await()
            assertEquals(1, fake.subscribeCalls.size)

            fake.triggerReconnected()
            assertEquals(RedisPubSubEvent.Reconnected, withTimeout(1_000L) { eventDeferred.await() })
            assertEquals(2, fake.subscribeCalls.size)
            assertEquals(listOf("ch:dirty"), fake.subscribeCalls[1])
            sub.await()
        } finally {
            bus.close()
        }
    }

}

val redisPubSubRecoveryTest by testSuite {
    test("RedisPubSubBus rebuilds connection with new generation and reinstalls active subscriptions on wire timeout") {
        val handles = CopyOnWriteArrayList<FakePubSubHandle>()
        val bus = RedisPubSubBus(
            openConnection = {
                val h = FakePubSubHandle()
                handles.add(h)
                h
            },
            wireConfirmTimeoutMs = 80L,
        )
        try {
            val entered = CompletableDeferred<Unit>()
            val dirtyReceived = CompletableDeferred<RedisPubSubEvent>()
            val msgAfterRebuild = CompletableDeferred<RedisPubSubEvent>()
            val sub1 = async {
                bus.withSubscription("ch:keep") { ch ->
                    entered.complete(Unit)
                    dirtyReceived.complete(ch.receive())
                    msgAfterRebuild.complete(ch.receive())
                }
            }
            entered.await()
            assertEquals(1, handles.size)
            val gen1 = bus.currentGeneration

            // Observe the second wire SUBSCRIBE entering an unconfirmed gate; the bus's virtual
            // wire timeout cancels that wait and forces a new generation.
            val stalled = SubscribeGate()
            handles[0].subscribeGate = stalled
            val timeout = async {
                assertFailsWith<TimeoutCancellationException> {
                    bus.withSubscription("ch:stall") { error("wire SUBSCRIBE never confirmed") }
                }
            }
            assertEquals(listOf("ch:stall"), stalled.entered.await())
            timeout.await()

            // Connection should have been rebuilt with generation incremented and ch:keep reinstalled.
            assertTrue(bus.currentGeneration > gen1)
            assertEquals(2, handles.size)
            assertFalse(handles[0].isOpen)
            assertTrue(handles[1].isOpen)
            assertEquals(listOf(listOf("ch:keep")), handles[1].subscribeCalls)
            assertEquals(RedisPubSubEvent.Reconnected, withTimeout(1_000L) { dirtyReceived.await() })

            handles[1].emitMessage("ch:keep", "after-rebuild")
            assertEquals(RedisPubSubEvent.Message("after-rebuild"), withTimeout(1_000L) { msgAfterRebuild.await() })
            sub1.await()
        } finally {
            bus.close()
        }
    }

    test("a late message callback from the retired generation cannot reach the active subscriber") {
        val old = FakePubSubHandle()
        val current = FakePubSubHandle()
        val connections = listOf(old, current).iterator()
        val bus = RedisPubSubBus(openConnection = { connections.next() })
        try {
            bus.withSubscription("ch:keep") { subscriber ->
                val retiredGeneration = bus.currentGeneration
                old.closeAsync()
                bus.withSubscription("ch:keep") {
                    assertTrue(bus.currentGeneration > retiredGeneration)
                    assertEquals(listOf(listOf("ch:keep")), current.subscribeCalls)

                    // Fake handles retain callbacks to model an event already queued when the
                    // old listener was removed. Delivery to the channel is synchronous.
                    old.emitMessage("ch:keep", "late")
                    assertTrue(subscriber.tryReceive().isFailure, "retired callback delivered a message")
                    current.emitMessage("ch:keep", "current")
                    assertEquals(RedisPubSubEvent.Message("current"), subscriber.tryReceive().getOrThrow())
                }
            }
        } finally {
            bus.close()
        }
    }
}

val redisTurnWakeupsTest by testSuite(compartment = { TestCompartment.RealTime }) {
    // The existing Redis integration harness supplies a disposable server via this environment variable.
    val uri = System.getenv("KODEX_TEST_REDIS_URI")?.takeIf { it.isNotBlank() } ?: return@testSuite

    test("a reclaimed in-flight wakeup is not dispatched again and prefetch bounds the PEL") {
        SharedRedisClient.open(RedisConnectionConfig(uri)).use { client ->
            client.connectStrings().use { connection ->
                val commands = connection.async()
                val stream = "kodex:turn:test:${UUID.randomUUID()}"
                RedisTurnWakeups(
                    sharedClient = client,
                    streamKey = stream,
                    blockTimeoutMs = 20L,
                    minIdleTimeForClaimMs = 50L,
                    autoclaimIntervalMs = 10L,
                ).use { wakeups ->
                    val finish = CompletableDeferred<Unit>()
                    val entered = CompletableDeferred<Unit>()
                    val secondEntered = CompletableDeferred<Unit>()
                    val slowCalls = AtomicInteger()
                    val group = wakeups.consumerGroup
                    val messageId = wakeups.publish("slow")
                    val job = launch {
                        wakeups.runConsumer(prefetch = 2) { agent ->
                            if (agent == "slow") {
                                slowCalls.incrementAndGet()
                                entered.complete(Unit)
                            } else {
                                secondEntered.complete(Unit)
                            }
                            finish.await()
                            true
                        }
                    }
                    try {
                        withTimeout(5_000L) {
                            entered.await()
                            // Observe two actual reclaims while the first invocation is still suspended.
                            val range = Range.create(messageId, messageId)
                            while (commands.xpending(stream, group, range, Limit.from(1L)).awaitRedisCancellable()
                                    .single().redeliveryCount < 3L
                            ) delay(10L)
                        }
                        assertEquals(1, slowCalls.get())
                        // Append two entries atomically so XREADGROUP sees both with only one free permit.
                        commands.eval<Long>(
                            """
                            redis.call('XADD', KEYS[1], '*', 'agent_id', 'next')
                            redis.call('XADD', KEYS[1], '*', 'agent_id', 'later')
                            return 1
                            """.trimIndent(),
                            ScriptOutputType.INTEGER,
                            arrayOf(stream),
                        ).awaitRedisCancellable()
                        withTimeout(5_000L) { secondEntered.await() }
                        assertEquals(2L, commands.xpending(stream, group).awaitRedisCancellable().count)

                        wakeups.close()
                        finish.complete(Unit)
                        withTimeout(5_000L) { job.join() }
                        assertEquals(0L, commands.xpending(stream, group).awaitRedisCancellable().count)
                        assertTrue(commands.xinfoConsumers(stream, group).awaitRedisCancellable().isEmpty())
                    } finally {
                        job.cancelAndJoin()
                        commands.del(stream).awaitRedisCancellable()
                    }
                }
            }
        }
    }

    test("the stale sweep deletes only inactive consumers with no pending entries") {
        SharedRedisClient.open(RedisConnectionConfig(uri)).use { client ->
            client.connectStrings().use { connection ->
                val commands = connection.async()
                val stream = "kodex:turn:test:${UUID.randomUUID()}"
                RedisTurnWakeups(
                    sharedClient = client,
                    streamKey = stream,
                    blockTimeoutMs = 20L,
                    minIdleTimeForClaimMs = 60_000L,
                    staleConsumerIdleMs = 1_000L,
                    staleConsumerSweepIntervalMs = 20L,
                ).use { wakeups ->
                    val group = wakeups.consumerGroup
                    val pending = Consumer.from(group, "pending")
                    wakeups.ensureGroup()
                    wakeups.publish("unacked")
                    commands.xreadgroup(pending, StreamOffset.lastConsumed(stream)).awaitRedisCancellable()
                    commands.xgroupCreateconsumer(stream, Consumer.from(group, "zombie")).awaitRedisCancellable()
                    delay(1_050L)
                    commands.xgroupCreateconsumer(stream, Consumer.from(group, "recent")).awaitRedisCancellable()

                    suspend fun consumerNames(): Set<String> =
                        commands.xinfoConsumers(stream, group).awaitRedisCancellable().map { info ->
                            val fields = info as List<*>
                            fields[fields.indexOf("name") + 1] as String
                        }.toSet()

                    val job = launch { wakeups.runConsumer { error("should not reclaim the parked message") } }
                    try {
                        withTimeout(5_000L) {
                            while ("zombie" in consumerNames()) delay(10L)
                        }
                        val survivors = consumerNames()
                        assertTrue("pending" in survivors)
                        assertTrue("recent" in survivors)
                        assertEquals(mapOf("pending" to 1L), commands.xpending(stream, group)
                            .awaitRedisCancellable().consumerMessageCount)
                    } finally {
                        job.cancelAndJoin()
                        commands.del(stream).awaitRedisCancellable()
                    }
                }
            }
        }
    }
}

private class SubscribeGate {
    val entered = CompletableDeferred<List<String>>()
    val confirmation = CompletableDeferred<Unit>()
}

private class FakePubSubHandle : RedisPubSubConnectionHandle {
    private val open = AtomicBoolean(true)
    var subscribeGate: SubscribeGate? = null
    val subscribeCalls = CopyOnWriteArrayList<List<String>>()
    val unsubscribeCalls = CopyOnWriteArrayList<List<String>>()

    @Volatile
    private var onMessageCb: ((String, String) -> Unit)? = null

    @Volatile
    private var onReconnectedCb: (() -> Unit)? = null

    override val isOpen: Boolean
        get() = open.get()

    override suspend fun subscribe(vararg channels: String) {
        subscribeGate?.let { gate ->
            gate.entered.complete(channels.toList())
            gate.confirmation.await()
        }
        subscribeCalls.add(channels.toList())
    }

    override suspend fun unsubscribe(vararg channels: String) {
        unsubscribeCalls.add(channels.toList())
    }

    override fun setCallbacks(
        onMessage: (channel: String, message: String) -> Unit,
        onReconnected: () -> Unit,
    ) {
        onMessageCb = onMessage
        onReconnectedCb = onReconnected
    }

    override fun closeAsync() {
        open.set(false)
    }

    fun emitMessage(channel: String, payload: String) {
        onMessageCb?.invoke(channel, payload)
    }

    fun triggerReconnected() {
        onReconnectedCb?.invoke()
    }
}
