package io.github.stream29.kodex.utils.redis

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

val redisUtilsTest by testSuite(compartment = { TestCompartment.RealTime }) {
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

    test("RedisLuaScript computes deterministic 40-char lowercase SHA-1") {
        val script = RedisLuaScript("return 1")
        assertEquals(40, script.sha1.length)
        assertTrue(script.sha1.all { it in '0'..'9' || it in 'a'..'f' })
        assertEquals(script.sha1, RedisLuaScript("return 1").sha1)
    }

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
                    secondReceived.complete(ch.receive())
                }
            }
            // Wait until second subscriber attaches.
            withTimeout(1_000L) {
                while (bus.activeSubscriberCount < 2) delay(5L)
            }
            // Still only 1 wire SUBSCRIBE call.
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

            // Stall next subscribe on handle 0 so a new channel subscribe times out and forces rebuild.
            handles[0].stallSubscribe.set(true)
            assertFailsWith<TimeoutCancellationException> {
                bus.withSubscription("ch:stall") { }
            }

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
}

private class FakePubSubHandle : RedisPubSubConnectionHandle {
    private val open = AtomicBoolean(true)
    val stallSubscribe = AtomicBoolean(false)
    val subscribeCalls = CopyOnWriteArrayList<List<String>>()
    val unsubscribeCalls = CopyOnWriteArrayList<List<String>>()

    @Volatile
    private var onMessageCb: ((String, String) -> Unit)? = null

    @Volatile
    private var onReconnectedCb: (() -> Unit)? = null

    override val isOpen: Boolean
        get() = open.get()

    override suspend fun subscribe(vararg channels: String) {
        if (stallSubscribe.get()) {
            delay(10_000L)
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
