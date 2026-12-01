package io.github.stream29.kodex.utils.stream.test

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.TestSuiteScope
import de.infix.testBalloon.framework.core.testScope
import io.github.stream29.kodex.utils.stream.StreamEntry
import io.github.stream29.kodex.utils.stream.StreamNotFoundException
import io.github.stream29.kodex.utils.stream.StreamService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A fresh [StreamService] instance and its cleanup callback for one contract test.
 */
public data class StreamServiceTestFixture(
    public val service: StreamService,
    public val close: suspend () -> Unit = {},
)

/**
 * Registers the shared [StreamService] contract tests in the receiving TestBalloon suite.
 *
 * Each test invokes [createFixture] to obtain an isolated [StreamService] and invokes
 * [StreamServiceTestFixture.close] in a `finally` block after the test finishes.
 */
public fun TestSuiteScope.streamServiceContractTests(
    createFixture: suspend () -> StreamServiceTestFixture,
) {
    val realTimeConfig = TestConfig.testScope(isEnabled = false)

    test("append creates a stream and completed history replays with defensive payload copies", testConfig = realTimeConfig) {
        withFixture(createFixture) { service ->
            val payload = byteArrayOf(0, 1, 2, -1, 127, -128)
            assertFalse(service.exists("history"))
            assertNull(service.latest("history"))

            val first = service.append("history", payload)
            payload[0] = 99
            val second = service.append("history", byteArrayOf(3))
            val third = service.append("history", byteArrayOf())
            service.complete("history")
            service.complete("history")
            service.complete("absent")

            assertTrue(service.exists("history"))
            assertFalse(service.exists("absent"))

            val expected = listOf(
                StreamEntry(first, byteArrayOf(0, 1, 2, -1, 127, -128)),
                StreamEntry(second, byteArrayOf(3)),
                StreamEntry(third, byteArrayOf()),
            )
            val latest = assertNotNull(service.latest("history"))
            assertEquals(expected.last(), latest)
            assertEquals(expected.last().hashCode(), latest.hashCode())

            val replay = service.read("history").toList()
            assertEquals(expected, replay)
            replay.first().payload[0] = 99
            replay[1].payload[0] = 99
            assertEquals(expected, service.read("history").toList())

            assertFailsWith<IllegalStateException> { service.append("history", byteArrayOf(4)) }
            assertFailsWith<IllegalStateException> { service.append("history", byteArrayOf(4), maxLen = 1) }
            assertEquals(expected, service.read("history").toList())
        }
    }

    test("latest returns defensive payload copies on open and completed streams", testConfig = realTimeConfig) {
        withFixture(createFixture) { service ->
            val id = service.append("copy-check", byteArrayOf(7, 8))
            val openLatest = assertNotNull(service.latest("copy-check"))
            assertEquals(StreamEntry(id, byteArrayOf(7, 8)), openLatest)
            openLatest.payload[0] = 42
            assertEquals(StreamEntry(id, byteArrayOf(7, 8)), service.latest("copy-check"))

            service.complete("copy-check")
            val completedLatest = assertNotNull(service.latest("copy-check"))
            assertEquals(StreamEntry(id, byteArrayOf(7, 8)), completedLatest)
            completedLatest.payload[1] = 42
            assertEquals(StreamEntry(id, byteArrayOf(7, 8)), service.latest("copy-check"))
        }
    }

    test("append MAXLEN keeps only the intended entries", testConfig = realTimeConfig) {
        withFixture(createFixture) { service ->
            assertFailsWith<IllegalArgumentException> { service.append("snapshot", byteArrayOf(), maxLen = 0) }
            assertFailsWith<IllegalArgumentException> { service.append("snapshot", byteArrayOf(), maxLen = -1) }
            assertFalse(service.exists("snapshot"))

            service.create("snapshot")
            assertTrue(service.exists("snapshot"))
            assertNull(service.latest("snapshot"))

            val trimmed = service.append("snapshot", byteArrayOf(1), maxLen = 1)
            service.append("snapshot", byteArrayOf(2), maxLen = 2)
            val retained = service.append("snapshot", byteArrayOf(3), maxLen = 1)
            service.complete("snapshot")
            assertEquals(StreamEntry(retained, byteArrayOf(3)), service.latest("snapshot"))
            assertEquals(listOf(StreamEntry(retained, byteArrayOf(3))), service.read("snapshot", trimmed).toList())
            assertEquals(listOf(StreamEntry(retained, byteArrayOf(3))), service.read("snapshot").toList())

            service.append("implicit", byteArrayOf(1), maxLen = 1)
            val latest = service.append("implicit", byteArrayOf(2), maxLen = 1)
            assertEquals(StreamEntry(latest, byteArrayOf(2)), service.latest("implicit"))
            service.complete("implicit")
            assertEquals(listOf(StreamEntry(latest, byteArrayOf(2))), service.read("implicit").toList())
        }
    }

    test("afterId and tail cursors start at collection and use numerical order", testConfig = realTimeConfig) {
        withFixture(createFixture) { service ->
            val tail = service.read("events", "$")
            val ids = (1..9).map { service.append("events", byteArrayOf(it.toByte())) }

            val probeReceived = CompletableDeferred<Unit>()
            val tailReceived = mutableListOf<StreamEntry>()
            val tailReader = async {
                tail.collect { entry ->
                    tailReceived += entry
                    if (entry.payload.contentEquals(byteArrayOf(100))) {
                        probeReceived.complete(Unit)
                    }
                }
            }

            // Append probe entries until the live tail collector observes one, guaranteeing
            // the collector resolved "$" after entries 1..9 and is actively tailing.
            val probeIds = mutableListOf<String>()
            while (!probeReceived.isCompleted) {
                probeIds += service.append("events", byteArrayOf(100))
                if (!probeReceived.isCompleted) {
                    delay(10)
                }
            }

            val id10 = service.append("events", byteArrayOf(10))
            val id11 = service.append("events", byteArrayOf(11))
            service.complete("events")
            tailReader.await()

            assertTrue(tailReceived.none { it.id in ids.toSet() })
            val expectedTailSuffix = listOf(
                StreamEntry(id10, byteArrayOf(10)),
                StreamEntry(id11, byteArrayOf(11)),
            )
            assertEquals(expectedTailSuffix, tailReceived.takeLast(2))

            val fullReplay = service.read("events").toList()
            assertTrue(fullReplay.zipWithNext().all { (a, b) -> compareStreamIds(a.id, b.id) < 0 })

            val afterNinth = fullReplay.filter { compareStreamIds(it.id, ids.last()) > 0 }
            assertEquals(afterNinth, service.read("events", ids.last()).toList())

            val prefix = ids.first().substringBefore('-')
            val afterPrefix = fullReplay.filter { compareStreamIds(it.id, "$prefix-0") > 0 }
            assertEquals(afterPrefix, service.read("events", prefix).toList())

            assertEquals(listOf(StreamEntry(id11, byteArrayOf(11))), service.read("events", id10).toList())
            assertTrue(service.read("events", id11).toList().isEmpty())
            assertTrue(tail.toList().isEmpty())

            for (invalid in listOf("9-invalid", "", "-1", "abc", "1-2-3", "1-", "-0")) {
                assertFailsWith<IllegalArgumentException> { service.read("events", invalid).toList() }
            }
        }
    }

    test("complete drains remaining entries for both slow and late readers and handles empty streams", testConfig = realTimeConfig) {
        withFixture(createFixture) { service ->
            service.create("empty")
            service.complete("empty")
            assertTrue(service.exists("empty"))
            assertNull(service.latest("empty"))
            assertTrue(service.read("empty").toList().isEmpty())

            service.create("events")
            val first = service.append("events", byteArrayOf(1))
            val firstReceived = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val received = mutableListOf<StreamEntry>()
            val reader = async {
                service.read("events").collect {
                    received += it
                    if (it.id == first) {
                        firstReceived.complete(Unit)
                        release.await()
                    }
                }
            }
            firstReceived.await()
            val second = service.append("events", byteArrayOf(2))
            service.complete("events")
            assertEquals(listOf(StreamEntry(first, byteArrayOf(1))), received)

            release.complete(Unit)
            reader.await()

            val expected = listOf(StreamEntry(first, byteArrayOf(1)), StreamEntry(second, byteArrayOf(2)))
            assertEquals(expected, received)
            assertEquals(expected, service.read("events").toList())
        }
    }

    test("delete wakes idle readers and stops slow readers without draining or following a new stream", testConfig = realTimeConfig) {
        withFixture(createFixture) { service ->
            val first = service.append("events", byteArrayOf(1))
            val second = service.append("events", byteArrayOf(2))
            val slowReady = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val received = mutableListOf<StreamEntry>()
            val slow = async {
                service.read("events").collect {
                    received += it
                    slowReady.complete(Unit)
                    release.await()
                }
            }

            val waitingReady = CompletableDeferred<Unit>()
            val waitingReceived = mutableListOf<StreamEntry>()
            val waiting = async {
                service.read("events", first).collect {
                    waitingReceived += it
                    if (it.id == second) waitingReady.complete(Unit)
                }
            }

            slowReady.await()
            waitingReady.await()

            service.delete("events")
            service.delete("events")
            waiting.await()
            assertEquals(listOf(StreamEntry(second, byteArrayOf(2))), waitingReceived)
            assertFalse(service.exists("events"))
            assertNull(service.latest("events"))

            val missing = assertFailsWith<StreamNotFoundException> { service.read("events").toList() }
            assertEquals("events", missing.key)

            val third = service.append("events", byteArrayOf(3))
            service.complete("events")
            release.complete(Unit)
            slow.await()

            assertEquals(listOf(StreamEntry(first, byteArrayOf(1))), received)
            assertEquals(listOf(StreamEntry(third, byteArrayOf(3))), service.read("events").toList())
        }
    }

    test("create resets the old generation and a cancelled reader does not affect other readers", testConfig = realTimeConfig) {
        withFixture(createFixture) { service ->
            val first = service.append("events", byteArrayOf(1))
            val resetReady = CompletableDeferred<Unit>()
            val resetReceived = mutableListOf<StreamEntry>()
            val reset = async {
                service.read("events").collect {
                    resetReceived += it
                    if (it.id == first) resetReady.complete(Unit)
                }
            }
            resetReady.await()

            service.create("events")
            reset.await()
            assertEquals(listOf(StreamEntry(first, byteArrayOf(1))), resetReceived)
            assertTrue(service.exists("events"))
            assertNull(service.latest("events"))

            val cancelled = async { service.read("events").toList() }
            val readerReceivedFirst = CompletableDeferred<Unit>()
            val readerEntries = mutableListOf<StreamEntry>()
            val reader = async {
                service.read("events").collect {
                    readerEntries += it
                    readerReceivedFirst.complete(Unit)
                }
            }

            delay(20)
            cancelled.cancelAndJoin()

            val id = service.append("events", byteArrayOf(2))
            readerReceivedFirst.await()
            assertFalse(reader.isCompleted)

            service.complete("events")
            reader.await()
            assertEquals(listOf(StreamEntry(id, byteArrayOf(2))), readerEntries)
            assertEquals(listOf(StreamEntry(first, byteArrayOf(1))), resetReceived)
        }
    }

    test("concurrent append assigns unique ordered IDs and publishes every entry", testConfig = realTimeConfig) {
        withFixture(createFixture) { service ->
            val ids = withContext(Dispatchers.Default) {
                (1..32).map { value -> async { service.append("events", byteArrayOf(value.toByte())) } }.awaitAll()
            }
            service.complete("events")
            val replay = service.read("events").toList()
            assertEquals(ids.toSet(), replay.map { it.id }.toSet())
            assertEquals(32, replay.size)
            assertTrue(replay.zipWithNext().all { (a, b) -> compareStreamIds(a.id, b.id) < 0 })
            assertContentEquals(
                ByteArray(32) { (it + 1).toByte() },
                replay.map { it.payload.single() }.sorted().toByteArray(),
            )
        }
    }

    test("concurrent live readers receive identical entries with isolated payload copies", testConfig = realTimeConfig) {
        withFixture(createFixture) { service ->
            service.create("fanout")
            val reader1 = async {
                service.read("fanout").toList().also { entries ->
                    entries.forEach { it.payload[0] = 99 }
                }
            }
            val reader2 = async { service.read("fanout").toList() }

            val expected = (1..8).map { index ->
                val payload = byteArrayOf(index.toByte(), (index * 2).toByte())
                val id = service.append("fanout", payload)
                StreamEntry(id, payload.copyOf())
            }
            service.complete("fanout")

            val result1 = reader1.await()
            val result2 = reader2.await()
            assertEquals(expected.map { it.id }, result1.map { it.id })
            assertEquals(expected, result2)
        }
    }
}

private suspend fun withFixture(
    createFixture: suspend () -> StreamServiceTestFixture,
    block: suspend kotlinx.coroutines.CoroutineScope.(StreamService) -> Unit,
) {
    withTimeout(30.seconds) {
        val fixture = createFixture()
        try {
            coroutineScope {
                block(fixture.service)
            }
        } finally {
            withContext(NonCancellable) {
                fixture.close()
            }
        }
    }
}

private fun compareStreamIds(left: String, right: String): Int {
    val leftTime = left.substringBefore('-').toULong()
    val rightTime = right.substringBefore('-').toULong()
    val timeCompare = leftTime.compareTo(rightTime)
    if (timeCompare != 0) return timeCompare
    val leftSeq = left.substringAfter('-', "0").toULong()
    val rightSeq = right.substringAfter('-', "0").toULong()
    return leftSeq.compareTo(rightSeq)
}
