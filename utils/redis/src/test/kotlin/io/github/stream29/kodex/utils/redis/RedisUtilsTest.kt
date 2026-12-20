package io.github.stream29.kodex.utils.redis

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.disable
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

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

private val testRedisUrl = System.getenv("KODEX_TEST_REDIS_URL")?.takeIf { it.isNotBlank() }

private suspend fun withRedisByteStreamNamespace(
    block: suspend (client: SharedRedisClient, namespace: String) -> Unit,
) {
    val namespace = "test:byte-stream:${UUID.randomUUID()}"
    SharedRedisClient.open(RedisConnectionConfig(checkNotNull(testRedisUrl))).use { client ->
        val commands = client.connectStrings().async()
        try {
            block(client, namespace)
        } finally {
            val keys = commands.keys("$namespace:*").awaitRedisCancellable()
            if (keys.isNotEmpty()) commands.del(*keys.toTypedArray()).awaitRedisCancellable()
        }
    }
}

val redisBoundedByteStreamAckedTest by testSuite(
    testConfig = if (testRedisUrl == null) TestConfig.disable() else TestConfig.testScope(isEnabled = false),
) {
    test("Lua initializes acked=0, increments only on XDEL==1 without duplicate read double-count, and enforces generation/role/closed/gone") {
        withRedisByteStreamNamespace { client, namespace ->
            val streams = RedisBoundedByteStream(client, client.bus, namespace, "replica-1")
            val strings = client.connectStrings().async()
            val reader = streams.create(
                id = "stream-lua",
                owner = "env-1",
                direction = "d2c",
                generation = 7L,
                creatorWrites = false,
                ttl = 30.seconds,
            )
            assertEquals("0", strings.hget("$namespace:bytes:stream-lua", "acked").awaitRedisCancellable())

            val writer = assertIs<RedisBoundedByteStream.Claim.Accepted>(
                streams.claim("stream-lua", "env-1", "d2c", generation = 7L),
            ).endpoint
            writer.send("chunk-1".encodeToByteArray())
            writer.send("chunk-2".encodeToByteArray())

            // Before any XDEL, acked remains 0 and op=='acked' returns wait.
            val waitBeforeRead = writer.rawCommandForTest("acked", "0".encodeToByteArray())
            assertEquals("wait", waitBeforeRead[0].decodeToString())

            // Initial read with empty accepted id returns chunk 1 without deleting or incrementing acked.
            val readFirst = reader.rawCommandForTest("read", byteArrayOf())
            assertEquals("data", readFirst[0].decodeToString())
            val firstId = readFirst[1].decodeToString()
            assertEquals("1-0", firstId)
            assertEquals("chunk-1", readFirst[2].decodeToString())
            assertEquals("0", strings.hget("$namespace:bytes:stream-lua", "acked").awaitRedisCancellable())

            // Read acknowledging 1-0 triggers XDEL==1 and increments acked to 1.
            val readSecond = reader.rawCommandForTest("read", firstId.encodeToByteArray())
            assertEquals("data", readSecond[0].decodeToString())
            val secondId = readSecond[1].decodeToString()
            assertEquals("2-0", secondId)
            assertEquals("chunk-2", readSecond[2].decodeToString())
            assertEquals("1", strings.hget("$namespace:bytes:stream-lua", "acked").awaitRedisCancellable())

            // Duplicate read with already-deleted 1-0 does NOT increment acked again.
            val duplicateRead = reader.rawCommandForTest("read", firstId.encodeToByteArray())
            assertEquals("data", duplicateRead[0].decodeToString())
            assertEquals("2-0", duplicateRead[1].decodeToString())
            assertEquals("1", strings.hget("$namespace:bytes:stream-lua", "acked").awaitRedisCancellable())

            // Generation fencing, role check, and positive progress query.
            val wrongGen = writer.rawCommandForTest("acked", "0".encodeToByteArray(), generationOverride = 6L)
            assertEquals("gone", wrongGen[0].decodeToString())
            val wrongRole = reader.rawCommandForTest("acked", "0".encodeToByteArray())
            assertEquals("wrong-role", wrongRole[0].decodeToString())
            val invalidAfter = writer.rawCommandForTest("acked", "-1".encodeToByteArray())
            assertEquals("invalid", invalidAfter[0].decodeToString())
            val acked1 = writer.rawCommandForTest("acked", "0".encodeToByteArray())
            assertEquals("ok", acked1[0].decodeToString())
            assertEquals("1", acked1[1].decodeToString())
            val waitAt1 = writer.rawCommandForTest("acked", "1".encodeToByteArray())
            assertEquals("wait", waitAt1[0].decodeToString())

            // Delete second chunk so acked becomes 2, then finish() -> pending acked > after still returned once, then closed.
            val afterSecond = reader.rawCommandForTest("read", secondId.encodeToByteArray())
            assertEquals("wait", afterSecond[0].decodeToString())
            assertEquals("2", strings.hget("$namespace:bytes:stream-lua", "acked").awaitRedisCancellable())

            writer.finish()
            val pendingAfterFinish = writer.rawCommandForTest("acked", "1".encodeToByteArray())
            assertEquals("ok", pendingAfterFinish[0].decodeToString())
            assertEquals("2", pendingAfterFinish[1].decodeToString())
            val closedAt2 = writer.rawCommandForTest("acked", "2".encodeToByteArray())
            assertEquals("closed", closedAt2[0].decodeToString())

            // Cancelled stream returns gone.
            val reader2 = streams.create("stream-gone", "env-1", "d2c", 8L, creatorWrites = false, ttl = 30.seconds)
            val writer2 = assertIs<RedisBoundedByteStream.Claim.Accepted>(
                streams.claim("stream-gone", "env-1", "d2c", generation = 8L),
            ).endpoint
            reader2.cancel()
            val gone = writer2.rawCommandForTest("acked", "0".encodeToByteArray())
            assertEquals("gone", gone[0].decodeToString())
        }
    }

    test("observeAcked tracks monotonic XDEL progress, recovers when space PubSub hints are dropped, and exits cleanly on closed/gone") {
        withRedisByteStreamNamespace { client, namespace ->
            // 1. Live Pub/Sub path + clean exit on finish() + wrong-role rejection.
            val streams = RedisBoundedByteStream(client, client.bus, namespace, "replica-1")
            val reader = streams.create("stream-obs", "env-1", "d2c", 10L, creatorWrites = false, ttl = 30.seconds)
            val writer = assertIs<RedisBoundedByteStream.Claim.Accepted>(
                streams.claim("stream-obs", "env-1", "d2c", generation = 10L),
            ).endpoint
            assertFailsWith<IOException> { reader.observeAcked { } }

            coroutineScope {
                val ackedEvents = Channel<Long>(16)
                val observer = launch {
                    writer.observeAcked { ackedEvents.trySend(it) }
                }
                val consumed = mutableListOf<String>()
                val allowConsume = Channel<Unit>(16)
                val consumer = launch {
                    reader.consume { chunk ->
                        allowConsume.receive()
                        consumed += chunk.decodeToString()
                    }
                }
                writer.send("p1".encodeToByteArray())
                writer.send("p2".encodeToByteArray())
                writer.send("p3".encodeToByteArray())

                repeat(3) { allowConsume.send(Unit) }
                var latest = 0L
                withTimeout(5.seconds) {
                    while (latest < 3L) {
                        val next = ackedEvents.receive()
                        assertTrue(next > latest, "Expected strictly monotonic acked > $latest, got $next")
                        latest = next
                    }
                }
                assertEquals(listOf("p1", "p2", "p3"), consumed)
                writer.finish()
                withTimeout(5.seconds) {
                    observer.join()
                    consumer.join()
                }
            }

            // 2. Dropped space Pub/Sub notifications: timeout fallback (<= 1s) self-heals with zero new writes,
            //    and cancel() exits observeAcked cleanly without throwing.
            val droppingHandle = object : RedisPubSubConnectionHandle {
                private val open = AtomicBoolean(true)
                override val isOpen: Boolean get() = open.get()
                override suspend fun subscribe(vararg channels: String) = Unit
                override suspend fun unsubscribe(vararg channels: String) = Unit
                override fun setCallbacks(
                    onMessage: (channel: String, message: String) -> Unit,
                    onReconnected: () -> Unit,
                ) = Unit
                override fun closeAsync() {
                    open.set(false)
                }
            }
            val droppingBus = RedisPubSubBus(openConnection = { droppingHandle })
            try {
                val fallbackStreams = RedisBoundedByteStream(client, droppingBus, namespace, "replica-drop")
                val r2 = fallbackStreams.create("stream-drop", "env-1", "d2c", 11L, creatorWrites = false, ttl = 30.seconds)
                val w2 = assertIs<RedisBoundedByteStream.Claim.Accepted>(
                    fallbackStreams.claim("stream-drop", "env-1", "d2c", generation = 11L),
                ).endpoint
                w2.send("d1".encodeToByteArray())
                w2.send("d2".encodeToByteArray())

                coroutineScope {
                    val reachedTwo = CompletableDeferred<Long>()
                    val observer = launch {
                        w2.observeAcked { acked ->
                            if (acked >= 2L) reachedTwo.complete(acked)
                        }
                    }
                    // Give observeAcked time to enter events.awaitChange(wait) with no Pub/Sub delivery.
                    delay(150L)
                    // Consume both chunks with ZERO new writes from writer.
                    val read1 = r2.rawCommandForTest("read", byteArrayOf())
                    val read2 = r2.rawCommandForTest("read", read1[1])
                    val read3 = r2.rawCommandForTest("read", read2[1])
                    assertEquals("wait", read3[0].decodeToString())

                    assertEquals(2L, withTimeout(4.seconds) { reachedTwo.await() })
                    r2.cancel()
                    withTimeout(4.seconds) { observer.join() }
                }
            } finally {
                droppingBus.close()
            }
        }
    }
}
