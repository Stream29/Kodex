package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.cloudbackend.RedisBoundedByteStream.Claim
import io.github.stream29.kodex.app.cloudbackend.RedisBoundedByteStream.Companion.ChunkBytes
import io.github.stream29.kodex.app.cloudbackend.RedisBoundedByteStream.Companion.MaxChunks
import io.github.stream29.kodex.app.cloudbackend.RedisBoundedByteStream.Companion.WindowBytes
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import io.lettuce.core.api.async.RedisAsyncCommands
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import java.io.IOException
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

val redisBoundedByteStreamTest by testSuite(compartment = { CloudStorageConcurrentCompartment }) {

    test("one atomic claim; old endpoints cannot write, acknowledge or retire a replacement") {
        withStreams {
            val creator = a.create(id, "env", "put", 41, false, 30.seconds, "call")
            assertFalse(creator.isClaimed())
            assertEquals(Claim.Forbidden, b.claim(id, "other", "put"))
            assertEquals(Claim.WrongDirection, b.claim(id, "env", "get"))
            assertEquals(Claim.Gone, b.claim(id, "env", "put", 42))
            withTimeout(10.seconds) {
                val pending = async { creator.awaitClaimed() }
                val claims = List(8) { async { b.claim(id, "env", "put", 41) } }.awaitAll()
                assertEquals(7, claims.count { it == Claim.Gone })
                val peer = claims.filterIsInstance<Claim.Accepted>().single().endpoint
                pending.await()
                assertEquals("call", peer.metadata)
                assertEquals(41L, peer.generation)
                assertFailsWith<IOException> { creator.send(byteArrayOf(1)) }
                assertFailsWith<IOException> { peer.complete("fake") }
                peer.send(byteArrayOf(7))
                val insideSink = CompletableDeferred<Unit>()
                val resume = CompletableDeferred<Unit>()
                val consuming = async {
                    assertFailsWith<IOException> {
                        creator.consume {
                            insideSink.complete(Unit)
                            resume.await()
                        }
                    }
                }
                insideSink.await()
                peer.cancel()
                val current = a.create(id, "env", "put", 42, false, 30.seconds)
                val writer = assertIs<Claim.Accepted>(b.claim(id, "env", "put", 42)).endpoint
                writer.send(byteArrayOf(8))
                resume.complete(Unit)
                consuming.await()
                assertFailsWith<IOException> { peer.send(byteArrayOf(9)) }
                assertFailsWith<IOException> { peer.finish() }
                creator.cancel()
                writer.finish()
                assertEquals(1L, queued())
                current.consume { assertContentEquals(byteArrayOf(8), it) }
                current.cancel()
                val retry = a.create(id, "env", "put", 42, false, 30.seconds)
                writer.cancel()
                assertFalse(retry.isClaimed())
                retry.cancel()
                assertEquals(Claim.Gone, b.claim(id, "env", "put"))
            }
        }
    }

    test("binary full window retains the head through sink suspension and orders terminal EOF and receipt") {
        withStreams {
            val (writer, reader) = open()
            val chunk = ByteArray(ChunkBytes) { it.toByte() }
            repeat(MaxChunks) { writer.send(chunk) }
            withTimeout(10.seconds) {
                writer.finish("digest")
                assertFailsWith<IOException> { writer.fail("too late") }
                assertFailsWith<IOException> { writer.send(chunk) }
                assertFailsWith<IOException> { reader.complete("too early") }
                val entered = CompletableDeferred<Unit>()
                val resume = CompletableDeferred<Unit>()
                var count = 0
                val draining = async {
                    reader.consume {
                        assertContentEquals(chunk, it)
                        if (++count == 1) {
                            entered.complete(Unit)
                            resume.await()
                        }
                    }
                }
                entered.await()
                assertEquals(WindowBytes, bytesInFlight())
                assertEquals(MaxChunks.toLong(), queued())
                assertFailsWith<IllegalStateException> { reader.consume {} }
                resume.complete(Unit)
                assertEquals("digest", draining.await())
                assertEquals(MaxChunks, count)
                assertEquals(0L, queued())
                assertEquals(0, bytesInFlight())
                reader.complete("flushed")
                assertEquals("flushed", writer.awaitCompletion())
                assertFailsWith<IOException> { reader.complete("again") }
                writer.cancel()
                assertRetired()
            }
        }
    }

    test("tiny chunks exhaust slots; full window error waits behind all unacknowledged bytes") {
        withStreams {
            val (writer, reader) = open()
            repeat(MaxChunks) { writer.send(byteArrayOf(it.toByte())) }
            withTimeout(10.seconds) {
                val overflow = async { writer.send(byteArrayOf(100)) }
                awaitSubscription()
                assertFalse(overflow.isCompleted)
                assertEquals(MaxChunks, bytesInFlight())
                val second = CompletableDeferred<Unit>()
                val resume = CompletableDeferred<Unit>()
                var count = 0
                val draining = async {
                    assertFailsWith<IOException> {
                        reader.consume {
                            assertEquals(if (count < MaxChunks) count else 100, it.single().toInt())
                            if (++count == 2) {
                                second.complete(Unit)
                                resume.await()
                            }
                        }
                    }
                }
                second.await()
                overflow.await()
                assertEquals(MaxChunks.toLong(), queued())
                writer.fail("upstream failed")
                assertFalse(draining.isCompleted)
                resume.complete(Unit)
                assertEquals("upstream failed", draining.await().message)
                assertEquals(MaxChunks + 1, count)
                assertEquals(0, bytesInFlight())
                writer.cancel()
            }
        }
    }

    test("cancel wakes blocked data, space and receipt waiters and late commands cannot recreate either key") {
        withStreams {
            withTimeout(10.seconds) {
                val (writer, reader) = open()
                val starved = async { assertFailsWith<IOException> { reader.consume {} } }
                awaitSubscription()
                writer.cancel()
                starved.await()
                assertRetired()
                val (nextWriter, nextReader) = open()
                nextWriter.send(ByteArray(WindowBytes))
                val blocked = async { assertFailsWith<IOException> { nextWriter.send(byteArrayOf(1)) } }
                val receipt = async { assertFailsWith<IOException> { nextWriter.awaitCompletion() } }
                val watcher = async { assertFailsWith<IOException> { nextWriter.awaitCancellation() } }
                awaitSubscription(3)
                assertEquals(WindowBytes, bytesInFlight())
                assertFalse(blocked.isCompleted)
                nextReader.cancel()
                awaitAll(blocked, receipt, watcher)
                assertFailsWith<IOException> { nextWriter.finish() }
                assertRetired()
            }
        }
    }

    test("lost data and space notifications recheck Redis; repeated acknowledgements never refund twice") {
        withStreams {
            val (writer, reader) = open()
            withTimeout(10.seconds) {
                writer.send(byteArrayOf(1))
                val draining = async { reader.consume { assertEquals(1, it.single().toInt()) } }
                while (queued() != 0L) delay(10)
                // The next empty read repeats the accepted ID. No new head may be deleted for it.
                commands.publish("$meta:data", "dirty").awaitRedisCancellable()
                writer.send(byteArrayOf(1))
                while (queued() != 0L) delay(10)
                assertEquals(0, bytesInFlight())
                // Simulate a lost publication: change canonical state without publishing any hint.
                commands.hset(meta, mapOf("end" to "eof", "result" to "finished")).awaitRedisCancellable()
                assertEquals("finished", draining.await())
                reader.cancel()
                val (next, _) = open()
                repeat(MaxChunks) { next.send(byteArrayOf(1)) }
                val blocked = async { next.send(byteArrayOf(2)) }
                awaitSubscription()
                commands.xdel(queue, "1-0").awaitRedisCancellable()
                commands.hincrby(meta, "bytes", -1L).awaitRedisCancellable()
                blocked.await()
                assertEquals(MaxChunks, bytesInFlight())
                assertEquals(MaxChunks.toLong(), queued())
                next.cancel()
            }
        }
    }

    test("only the current creator may renew both leases; renewal never creates missing or retired keys") {
        withStreams {
            val creator = a.create(id, "env", "put", 7, false, 30.seconds)
            creator.renew(60.seconds)
            assertTrue(commands.pttl(meta).awaitRedisCancellable() > 30_000L)
            assertEquals(-2L, commands.pttl(queue).awaitRedisCancellable())
            val writer = assertIs<Claim.Accepted>(b.claim(id, "env", "put", 7)).endpoint
            writer.send(byteArrayOf(42))
            assertFailsWith<IOException> { writer.renew(120.seconds) }
            creator.renew(90.seconds)
            for (key in listOf(meta, queue)) {
                assertTrue(commands.pttl(key).awaitRedisCancellable() in 60_001L..90_000L)
            }
            commands.hset(meta, "gen", "8").awaitRedisCancellable()
            assertFailsWith<IOException> { creator.renew(120.seconds) }
            commands.hset(meta, "gen", "7").awaitRedisCancellable()
            writer.finish()
            assertFailsWith<IOException> { creator.renew(120.seconds) }
            creator.consume { assertContentEquals(byteArrayOf(42), it) }
            creator.cancel()
            assertFailsWith<IOException> { creator.renew(120.seconds) }
            assertRetired()
            val next = a.create(id, "env", "put", 7, false, 30.seconds)
            assertFailsWith<IOException> { creator.renew(120.seconds) }
            assertTrue(commands.pttl(meta).awaitRedisCancellable() in 1L..30_000L)
            next.cancel()
        }
    }

    test("expiry without pubsub wakes a pending claim and an idle reader and reclaims queued bytes") {
        withStreams {
            withTimeout(10.seconds) {
                val pending = a.create(id, "env", "put", 1, true, 1.seconds)
                assertFailsWith<IOException> { pending.awaitClaimed() }
                assertFailsWith<IOException> { pending.renew(30.seconds) }
                assertRetired()
                val writer = a.create(id, "env", "put", 2, true, 1.seconds)
                val reader = assertIs<Claim.Accepted>(b.claim(id, "env", "put")).endpoint
                assertFailsWith<IOException> { reader.consume {} }
                assertFailsWith<IOException> { writer.finish() }
                assertRetired()
                val queued = a.create(id, "env", "put", 3, true, 1.seconds)
                assertIs<Claim.Accepted>(b.claim(id, "env", "put"))
                queued.send(byteArrayOf(1))
                assertFailsWith<IOException> { queued.awaitCancellation() }
                assertRetired()
            }
        }
    }
}

private suspend fun withStreams(block: suspend StreamPair.() -> Unit) {
    // Subscriber counts are client-wide: parallel cases must not share this client.
    withIsolatedRedisNamespaces(prefix = "bytes") { redis, ns ->
        StreamPair(redis, ns.turnKeyPrefix, redis.connectStrings().async()).block()
        assertEquals(0, redis.bus.activeSubscriberCount)
    }
}

private class StreamPair(
    redis: SharedRedisClient,
    namespace: String,
    val commands: RedisAsyncCommands<String, String>,
) {
    val bus = redis.bus
    val a = RedisBoundedByteStream(redis, bus, namespace, "a")
    val b = RedisBoundedByteStream(redis, bus, namespace, "b")
    val id = "acp:bridge:c2d"
    val meta = "$namespace:bytes:$id"
    val queue = "$namespace:chunks:$id"
    suspend fun queued() = commands.xlen(queue).awaitRedisCancellable()
    suspend fun bytesInFlight() = commands.hget(meta, "bytes").awaitRedisCancellable().toInt()

    suspend fun open(): Pair<RedisBoundedByteStream.Endpoint, RedisBoundedByteStream.Endpoint> {
        val writer = a.create(id, "env", "put", 1L, true, 30.seconds)
        val reader = assertIs<Claim.Accepted>(b.claim(id, "env", "put")).endpoint
        return writer to reader
    }

    suspend fun awaitSubscription(count: Int = 1) {
        while (bus.activeSubscriberCount < count) delay(10)
    }

    suspend fun assertRetired() {
        // Redis may still report EXISTS during the final millisecond (PTTL == 0).
        if (commands.pttl(meta).awaitRedisCancellable() == 0L) delay(2)
        assertEquals(0L, commands.exists(meta, queue).awaitRedisCancellable())
    }
}
