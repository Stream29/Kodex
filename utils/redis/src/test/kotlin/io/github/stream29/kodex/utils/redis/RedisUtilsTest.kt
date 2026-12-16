package io.github.stream29.kodex.utils.redis

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.lettuce.core.Consumer
import io.lettuce.core.KillArgs
import io.lettuce.core.Limit
import io.lettuce.core.Range
import io.lettuce.core.RedisCommandExecutionException
import io.lettuce.core.RedisURI
import io.lettuce.core.ScriptOutputType
import io.lettuce.core.XReadArgs.StreamOffset
import io.lettuce.core.api.async.RedisAsyncCommands
import io.lettuce.core.event.command.CommandListener
import io.lettuce.core.event.command.CommandStartedEvent
import io.lettuce.core.protocol.CommandType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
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
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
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
                    assertEquals(RedisPubSubEvent.Reconnected, subscriber.tryReceive().getOrThrow())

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
    val uri by lazy {
        checkNotNull(System.getenv("KODEX_TEST_REDIS_URI")?.takeIf { it.isNotBlank() }) {
            "Set KODEX_TEST_REDIS_URI to run Redis integration tests."
        }
    }

    test("concurrent requests borrow one connection per codec and cancellation leaves both usable") {
        SharedRedisClient.open(RedisConnectionConfig(uri)).use { client ->
            val first = launch(start = CoroutineStart.UNDISPATCHED) { client.connectStrings() }
            val borrowers = List(16) { async(Dispatchers.IO) { client.connectStrings() to client.connectBytes() } }
            first.cancelAndJoin()
            val strings = client.connectStrings()
            val bytes = client.connectBytes()
            borrowers.forEach {
                val (text, binary) = it.await()
                assertSame(strings, text)
                assertSame(bytes, binary)
            }
            assertTrue(client.ping())
            val key = "kodex:test:${UUID.randomUUID()}".encodeToByteArray()
            val payload = byteArrayOf(0, -1, -2, 1)
            bytes.async().psetex(key, 5_000L, payload).awaitRedisCancellable()
            assertTrue(payload.contentEquals(bytes.async().getdel(key).awaitRedisCancellable()))
            client.bus.withSubscription("shutdown:${UUID.randomUUID()}") { incoming ->
                client.close()
                assertTrue(incoming.receiveCatching().isClosed)
                assertFalse(strings.isOpen)
                assertFalse(bytes.isOpen)
                assertFailsWith<IllegalStateException> { client.connectStrings() }
                assertFailsWith<IllegalStateException> { client.connectBytes() }
            }
        }
    }

    test("a reclaimed in-flight wakeup is not dispatched again and prefetch bounds the PEL") {
        SharedRedisClient.open(RedisConnectionConfig(uri)).use { client ->
            client.connectStrings().let { connection ->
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
            client.connectStrings().let { connection ->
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

    test("runConsumer creates the group once in steady state and recovers once after XGROUP DESTROY and DEL") {
        SharedRedisClient.open(RedisConnectionConfig(uri)).use { client ->
            val calls = WakeupCalls().also(client::addCommandListener)
            client.connectStrings().let { connection ->
                val commands = connection.async()
                val stream = "kodex:turn:test:${UUID.randomUUID()}"
                RedisTurnWakeups(
                    sharedClient = client,
                    streamKey = stream,
                    blockTimeoutMs = 30L,
                    minIdleTimeForClaimMs = 1_000L,
                    autoclaimIntervalMs = 50L,
                ).use { wakeups ->
                    val group = wakeups.consumerGroup
                    val received = CopyOnWriteArrayList<String>()
                    val job = launch {
                        wakeups.runConsumer(prefetch = 2) { agent ->
                            received.add(agent)
                            true
                        }
                    }
                    try {
                        withTimeout(5_000L) {
                            while (!wakeups.isReady || calls.reads < 2L) {
                                delay(10L)
                            }
                        }
                        assertTrue(group in commands.groupNames(stream))
                        wakeups.publish("steady-1")
                        withTimeout(5_000L) {
                            while (
                                "steady-1" !in received ||
                                commands.xpending(stream, group).awaitRedisCancellable().count != 0L
                            ) {
                                delay(10L)
                            }
                        }
                        calls.awaitThreeMoreReads()
                        assertTrue(calls.reads >= 3L)
                        assertEquals(1L, calls.creates)

                        // Destroy the group while the consumer is alive; expect a single automatic recreation.
                        val createsBeforeDestroy = calls.creates
                        assertTrue(commands.xgroupDestroy(stream, group).awaitRedisCancellable())
                        withTimeout(5_000L) {
                            while (
                                calls.creates < createsBeforeDestroy + 1L ||
                                group !in commands.groupNames(stream) ||
                                !wakeups.isReady
                            ) {
                                delay(10L)
                            }
                        }
                        assertEquals(1L, calls.creates - createsBeforeDestroy)
                        assertTrue(group in commands.groupNames(stream))
                        wakeups.publish("after-destroy")
                        withTimeout(5_000L) {
                            while (
                                "after-destroy" !in received ||
                                commands.xpending(stream, group).awaitRedisCancellable().count != 0L
                            ) {
                                delay(10L)
                            }
                        }
                        assertTrue(wakeups.isReady)
                        assertTrue(received.count { it == "steady-1" } >= 2)
                        assertEquals(1, received.count { it == "after-destroy" })
                        calls.awaitThreeMoreReads()
                        assertEquals(1L, calls.creates - createsBeforeDestroy)
                        assertEquals(0L, commands.xpending(stream, group).awaitRedisCancellable().count)

                        // Delete the entire stream while the consumer is alive; expect a single recreation via MKSTREAM.
                        val createsBeforeDel = calls.creates
                        assertEquals(1L, commands.del(stream).awaitRedisCancellable())
                        withTimeout(5_000L) {
                            while (
                                calls.creates < createsBeforeDel + 1L ||
                                group !in commands.groupNames(stream) ||
                                !wakeups.isReady
                            ) {
                                delay(10L)
                            }
                        }
                        assertEquals(1L, calls.creates - createsBeforeDel)
                        assertTrue(group in commands.groupNames(stream))
                        assertEquals(0L, commands.xlen(stream).awaitRedisCancellable())
                        wakeups.publish("after-del")
                        withTimeout(5_000L) {
                            while (
                                "after-del" !in received ||
                                commands.xpending(stream, group).awaitRedisCancellable().count != 0L
                            ) {
                                delay(10L)
                            }
                        }
                        assertTrue(wakeups.isReady)
                        assertEquals(1, received.count { it == "after-destroy" })
                        assertEquals(1, received.count { it == "after-del" })
                        calls.awaitThreeMoreReads()
                        assertEquals(1L, calls.creates - createsBeforeDel)
                        assertEquals(0L, commands.xpending(stream, group).awaitRedisCancellable().count)
                    } finally {
                        job.cancelAndJoin()
                        commands.del(stream).awaitRedisCancellable()
                    }
                    assertFalse(wakeups.isReady)
                }
            }
        }
    }

    test("runConsumer recovers from connection interruption, cancels blocked reads promptly, and stays unready after close") {
        val owner = "wakeups-test-${UUID.randomUUID()}"
        val namedUri = RedisURI.create(uri).apply { clientName = owner }.toURI().toString()
        SharedRedisClient.open(RedisConnectionConfig(namedUri)).use { client ->
            val calls = WakeupCalls().also(client::addCommandListener)
            client.connectDedicatedStrings().use { connection ->
                val commands = connection.async()
                val reconnectStream = "kodex:turn:test:${UUID.randomUUID()}"
                val cancelStream = "kodex:turn:test:${UUID.randomUUID()}"
                val closeStream = "kodex:turn:test:${UUID.randomUUID()}"
                suspend fun awaitReaderReleased(wakeups: RedisTurnWakeups) {
                    val retained = setOf(
                        commands.clientId().awaitRedisCancellable(),
                        client.connectStrings().async().clientId().awaitRedisCancellable(),
                    )
                    withTimeout(2_000L) {
                        while (commands.ownerConnectionIds(owner) != retained) delay(10L)
                    }
                    assertTrue(commands.xinfoConsumers(wakeups.streamKey, wakeups.consumerGroup).awaitRedisCancellable().isEmpty())
                }

                suspend fun assertStopped(wakeups: RedisTurnWakeups) {
                    val creates = calls.creates
                    val reads = calls.reads
                    awaitReaderReleased(wakeups)
                    delay(700L)
                    assertFalse(wakeups.isReady)
                    assertEquals(0L, calls.creates - creates)
                    assertEquals(0L, calls.reads - reads)
                    assertEquals(null, commands.blockedReaderId(owner))
                }
                try {
                    // 1) Forced connection drop recovers cleanly and continues consuming and ACKing wakeups.
                    RedisTurnWakeups(
                        sharedClient = client,
                        streamKey = reconnectStream,
                        blockTimeoutMs = 50L,
                        minIdleTimeForClaimMs = 150L,
                        autoclaimIntervalMs = 50L,
                    ).use { wakeups ->
                        val group = wakeups.consumerGroup
                        val received = CopyOnWriteArrayList<String>()
                        val job = launch {
                            wakeups.runConsumer(prefetch = 2) { agent ->
                                received.add(agent)
                                true
                            }
                        }
                        try {
                            withTimeout(5_000L) {
                                while (!wakeups.isReady) delay(10L)
                            }
                            commands.xadd(reconnectStream, mapOf(RedisTurnWakeups.FIELD_AGENT_ID to "before-drop"))
                                .awaitRedisCancellable()
                            withTimeout(5_000L) {
                                while (
                                    "before-drop" !in received ||
                                    commands.xpending(reconnectStream, group).awaitRedisCancellable().count != 0L
                                ) {
                                    delay(10L)
                                }
                            }

                            val commandId = client.connectStrings().async().clientId().awaitRedisCancellable()
                            val readerId = withTimeout(5_000L) {
                                var id = commands.blockedReaderId(owner)
                                while (id == null) {
                                    delay(10L)
                                    id = commands.blockedReaderId(owner)
                                }
                                id
                            }
                            assertTrue(readerId != commandId)
                            for (id in listOf(commandId, readerId)) {
                                assertEquals(1L, commands.clientKill(KillArgs.Builder.id(id)).awaitRedisCancellable())
                            }

                            commands.xadd(reconnectStream, mapOf(RedisTurnWakeups.FIELD_AGENT_ID to "after-drop"))
                                .awaitRedisCancellable()
                            withTimeout(5_000L) {
                                while (
                                    !wakeups.isReady ||
                                    "after-drop" !in received ||
                                    commands.xpending(reconnectStream, group).awaitRedisCancellable().count != 0L
                                ) {
                                    delay(10L)
                                }
                            }
                            val createsAfterReconnect = calls.creates
                            assertTrue(createsAfterReconnect > 0L)
                            calls.awaitThreeMoreReads()
                            assertEquals(0L, calls.creates - createsAfterReconnect)
                        } finally {
                            job.cancelAndJoin()
                        }
                        assertFalse(wakeups.isReady)
                        awaitReaderReleased(wakeups)
                    }

                    // 2) Cancelling a consumer while blocked in XREADGROUP returns promptly without waiting for blockTimeoutMs.
                    RedisTurnWakeups(
                        sharedClient = client,
                        streamKey = cancelStream,
                        blockTimeoutMs = 10_000L,
                        minIdleTimeForClaimMs = 60_000L,
                        autoclaimIntervalMs = 60_000L,
                    ).use { wakeups ->
                        val job = launch { wakeups.runConsumer { true } }
                        try {
                            withTimeout(5_000L) {
                                while (!wakeups.isReady || commands.blockedReaderId(owner) == null) {
                                    delay(10L)
                                }
                            }
                            withTimeout(2_000L) {
                                job.cancelAndJoin()
                            }
                        } finally {
                            job.cancelAndJoin()
                        }
                        assertFalse(wakeups.isReady)
                        assertStopped(wakeups)
                    }

                    // 3) Closing a running consumer clears readiness immediately, exits the loop, and never retries.
                    RedisTurnWakeups(
                        sharedClient = client,
                        streamKey = closeStream,
                        blockTimeoutMs = 10_000L,
                        minIdleTimeForClaimMs = 60_000L,
                        autoclaimIntervalMs = 60_000L,
                    ).use { wakeups ->
                        val job = launch { wakeups.runConsumer { true } }
                        try {
                            withTimeout(5_000L) {
                                while (!wakeups.isReady || commands.blockedReaderId(owner) == null) {
                                    delay(10L)
                                }
                            }
                            wakeups.close()
                            assertFalse(wakeups.isReady)
                            withTimeout(2_000L) {
                                job.join()
                            }
                        } finally {
                            job.cancelAndJoin()
                        }
                        assertFalse(wakeups.isReady)
                        assertFailsWith<IllegalStateException> { wakeups.ensureGroup() }
                        assertFailsWith<IllegalStateException> { wakeups.runConsumer { true } }
                        assertStopped(wakeups)
                    }
                } finally {
                    commands.del(reconnectStream, cancelStream, closeStream).awaitRedisCancellable()
                }
            }
        }
    }
}

// INFO commandstats includes every other client, even on other Redis databases.
private class WakeupCalls : CommandListener {
    private val readCount = AtomicLong()
    private val createCount = AtomicLong()
    val reads get() = readCount.get()
    val creates get() = createCount.get()

    override fun commandStarted(event: CommandStartedEvent) {
        val command = event.command
        when (command.type) {
            CommandType.XREADGROUP -> readCount.incrementAndGet()
            CommandType.XGROUP -> if (command.args.toCommandString().startsWith("CREATE ")) createCount.incrementAndGet()
        }
    }

    suspend fun awaitThreeMoreReads() {
        val previous = reads
        withTimeout(5_000L) {
            while (reads - previous < 3L) delay(10L)
        }
    }
}

private suspend fun RedisAsyncCommands<String, String>.ownerConnectionIds(owner: String): Set<Long> =
    clientList().awaitRedisCancellable().lineSequence()
        .filter { " name=$owner " in it }
        .map { it.substringAfter("id=").substringBefore(' ').toLong() }
        .toSet()

private suspend fun RedisAsyncCommands<String, String>.groupNames(stream: String): Set<String> =
    try {
        xinfoGroups(stream).awaitRedisCancellable().map { info ->
            val fields = info as List<*>
            fields[fields.indexOf("name") + 1] as String
        }.toSet()
    } catch (e: RedisCommandExecutionException) {
        if (e.message?.contains("no such key", ignoreCase = true) == true) {
            emptySet()
        } else {
            throw e
        }
    }

private suspend fun RedisAsyncCommands<String, String>.blockedReaderId(owner: String): Long? =
    clientList().awaitRedisCancellable().lineSequence().firstOrNull { line ->
        val flags = line.substringAfter("flags=", "").substringBefore(' ')
        'b' in flags && " name=$owner " in line && line.contains("cmd=xreadgroup", ignoreCase = true)
    }?.substringAfter("id=")?.substringBefore(' ')?.toLong()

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
