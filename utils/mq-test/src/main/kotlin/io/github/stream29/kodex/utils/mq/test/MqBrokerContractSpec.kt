package io.github.stream29.kodex.utils.mq.test

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.TestSuiteScope
import de.infix.testBalloon.framework.core.testScope
import io.github.stream29.kodex.utils.mq.DefaultMqTopicBufferCapacity
import io.github.stream29.kodex.utils.mq.MqBroker
import io.github.stream29.kodex.utils.mq.MqDelivery
import io.github.stream29.kodex.utils.mq.MqHeaders
import io.github.stream29.kodex.utils.mq.MqMessage
import io.github.stream29.kodex.utils.mq.MqResyncReason
import io.github.stream29.kodex.utils.mq.MqTopicSignal
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A provisioned [MqBroker] instance together with its isolation prefix and cleanup hook for one contract test. */
public data class MqBrokerTestFixture(
    public val broker: MqBroker,
    public val namePrefix: String = "",
    public val close: suspend () -> Unit = {},
)

/**
 * Registers the shared [MqBroker] contract test suite against a broker provisioned by [createFixture].
 *
 * Each test calls [createFixture] once and always invokes [MqBrokerTestFixture.close] in a `finally`
 * block. Implementations backed by a real network broker should isolate resources per test (for
 * example via a unique [MqBrokerTestFixture.namePrefix] or vhost).
 */
public fun TestSuiteScope.mqBrokerContractTests(
    awaitTimeout: Duration = 10.seconds,
    createFixture: suspend () -> MqBrokerTestFixture,
) {
    val realTimeConfig = TestConfig.testScope(isEnabled = false)

    suspend fun withFixture(block: suspend (MqBroker, (String) -> String) -> Unit) {
        val fixture = createFixture()
        val prefix = fixture.namePrefix
        val scoped: (String) -> String = { name -> if (prefix.isEmpty()) name else "$prefix.$name" }
        try {
            block(fixture.broker, scoped)
        } finally {
            fixture.close()
        }
    }

    test("subscribeTopic fans out matching events, isolates exchanges and keys, and preserves defensive copies", testConfig = realTimeConfig) {
        withFixture { broker, scoped ->
            val eventsEx = scoped("kodex.events")
            val otherEx = scoped("kodex.other")
            val j1Ready = CompletableDeferred<Unit>()
            val j2Ready = CompletableDeferred<Unit>()
            val j3Ready = CompletableDeferred<Unit>()
            val allAgentEvents = Channel<MqMessage>(Channel.UNLIMITED)
            val agent42Timeline = Channel<MqMessage>(Channel.UNLIMITED)
            val otherExchange = Channel<MqMessage>(Channel.UNLIMITED)

            coroutineScope {
                val j1 = launch {
                    broker.subscribeTopic(eventsEx, setOf("agent.#"), DefaultMqTopicBufferCapacity).collect { signal ->
                        val msg = assertIs<MqTopicSignal.Message>(signal).message
                        if (msg.headers["x-probe"] == "1") {
                            j1Ready.complete(Unit)
                        } else {
                            allAgentEvents.send(msg)
                        }
                    }
                }
                val j2 = launch {
                    broker.subscribeTopic(eventsEx, setOf("agent.*.timeline"), DefaultMqTopicBufferCapacity).collect { signal ->
                        val msg = assertIs<MqTopicSignal.Message>(signal).message
                        if (msg.headers["x-probe"] == "1") {
                            j2Ready.complete(Unit)
                        } else {
                            agent42Timeline.send(msg)
                        }
                    }
                }
                val j3 = launch {
                    broker.subscribeTopic(otherEx, setOf("#"), DefaultMqTopicBufferCapacity).collect { signal ->
                        val msg = assertIs<MqTopicSignal.Message>(signal).message
                        if (msg.headers["x-probe"] == "1") {
                            j3Ready.complete(Unit)
                        } else {
                            otherExchange.send(msg)
                        }
                    }
                }

                try {
                    withTimeout(awaitTimeout) {
                        while (!j1Ready.isCompleted || !j2Ready.isCompleted || !j3Ready.isCompleted) {
                            if (!j1Ready.isCompleted || !j2Ready.isCompleted) {
                                broker.publish(eventsEx, "agent.42.timeline", ByteArray(0), mapOf("x-probe" to "1"))
                            }
                            if (!j3Ready.isCompleted) {
                                broker.publish(otherEx, "probe.ready", ByteArray(0), mapOf("x-probe" to "1"))
                            }
                            if (!j1Ready.isCompleted || !j2Ready.isCompleted || !j3Ready.isCompleted) {
                                delay(25.milliseconds)
                            }
                        }
                    }

                    val mutableBody = "t1".encodeToByteArray()
                    val mutableHeaders = mutableMapOf(
                        MqHeaders.ContentType to "text/plain",
                        MqHeaders.OriginId to "node-a",
                        "x-custom" to "v1",
                    )
                    broker.publish(eventsEx, "agent.42.timeline", mutableBody, mutableHeaders)
                    mutableBody[0] = 'X'.code.toByte()
                    mutableHeaders.clear()

                    broker.publish(eventsEx, "agent.99.running", "r1".encodeToByteArray())
                    broker.publish(eventsEx, "agent.42.sub.timeline", "sub".encodeToByteArray())
                    broker.publish(eventsEx, "schedule.invalidated", "s1".encodeToByteArray())
                    broker.publish(eventsEx, "agent.42.timeline", "sentinel".encodeToByteArray())
                    broker.publish(otherEx, "agent.42.timeline", "o1".encodeToByteArray())

                    val j1Received = withTimeout(awaitTimeout) {
                        List(4) { allAgentEvents.receive() }
                    }
                    val j2Received = withTimeout(awaitTimeout) {
                        List(2) { agent42Timeline.receive() }
                    }
                    val j3Received = withTimeout(awaitTimeout) {
                        listOf(otherExchange.receive())
                    }

                    assertEquals(
                        listOf("agent.42.timeline", "agent.99.running", "agent.42.sub.timeline", "agent.42.timeline"),
                        j1Received.map { it.routingKey },
                    )
                    assertContentEquals("t1".encodeToByteArray(), j1Received[0].body)
                    assertEquals(
                        mapOf(
                            MqHeaders.ContentType to "text/plain",
                            MqHeaders.OriginId to "node-a",
                            "x-custom" to "v1",
                        ),
                        j1Received[0].headers,
                    )
                    assertEquals(listOf("agent.42.timeline", "agent.42.timeline"), j2Received.map { it.routingKey })
                    assertContentEquals("t1".encodeToByteArray(), j2Received[0].body)
                    assertEquals("o1", j3Received.single().body.decodeToString())
                    assertEquals(otherEx, j3Received.single().exchange)
                    assertNull(withTimeoutOrNull(150.milliseconds) { allAgentEvents.receive() })
                    assertNull(withTimeoutOrNull(150.milliseconds) { agent42Timeline.receive() })
                } finally {
                    j1.cancelAndJoin()
                    j2.cancelAndJoin()
                    j3.cancelAndJoin()
                }
            }
        }
    }

    test("subscribeTopic emits ResyncRequired(Overflow) to slow subscriber when bounded buffer drops messages", testConfig = realTimeConfig) {
        withFixture { broker, scoped ->
            val eventsEx = scoped("kodex.overflow")
            val slowReady = CompletableDeferred<Unit>()
            val peerReady = CompletableDeferred<Unit>()
            val firstReceived = CompletableDeferred<Unit>()
            val peerSawLast = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            val received = Channel<MqTopicSignal>(Channel.UNLIMITED)

            coroutineScope {
                val slowJob = launch {
                    broker.subscribeTopic(eventsEx, setOf("session.#"), bufferCapacity = 2).collect { signal ->
                        if (signal is MqTopicSignal.Message && signal.message.headers["x-probe"] == "1") {
                            slowReady.complete(Unit)
                            return@collect
                        }
                        received.send(signal)
                        if (signal is MqTopicSignal.Message && signal.message.routingKey == "session.1") {
                            firstReceived.complete(Unit)
                            gate.await()
                        }
                    }
                }
                val peerJob = launch {
                    broker.subscribeTopic(eventsEx, setOf("session.#"), bufferCapacity = 32).collect { signal ->
                        val msg = (signal as? MqTopicSignal.Message)?.message ?: return@collect
                        if (msg.headers["x-probe"] == "1") {
                            peerReady.complete(Unit)
                        } else if (msg.routingKey == "session.5") {
                            peerSawLast.complete(Unit)
                        }
                    }
                }

                try {
                    withTimeout(awaitTimeout) {
                        while (!slowReady.isCompleted || !peerReady.isCompleted) {
                            broker.publish(eventsEx, "session.probe", ByteArray(0), mapOf("x-probe" to "1"))
                            if (!slowReady.isCompleted || !peerReady.isCompleted) delay(25.milliseconds)
                        }
                    }

                    broker.publish(eventsEx, "session.1", "m1".encodeToByteArray())
                    withTimeout(awaitTimeout) { firstReceived.await() }

                    // Subscriber is suspended inside collect while m2..m5 arrive into a capacity-2 ring buffer.
                    broker.publish(eventsEx, "session.2", "m2".encodeToByteArray())
                    broker.publish(eventsEx, "session.3", "m3".encodeToByteArray())
                    broker.publish(eventsEx, "session.4", "m4".encodeToByteArray())
                    broker.publish(eventsEx, "session.5", "m5".encodeToByteArray())

                    withTimeout(awaitTimeout) { peerSawLast.await() }
                    delay(100.milliseconds)
                    gate.complete(Unit)

                    val signals = mutableListOf<MqTopicSignal>()
                    withTimeout(awaitTimeout) {
                        while (true) {
                            val next = received.receive()
                            signals += next
                            if (next is MqTopicSignal.Message && next.message.routingKey == "session.5") break
                        }
                    }

                    assertEquals("session.1", assertIs<MqTopicSignal.Message>(signals.first()).message.routingKey)
                    val overflowIdx = signals.indexOfFirst {
                        it is MqTopicSignal.ResyncRequired && it.reason == MqResyncReason.Overflow
                    }
                    assertTrue(overflowIdx in 1 until signals.lastIndex, "Expected Overflow resync before trailing messages, got $signals")

                    val messageKeys = signals.filterIsInstance<MqTopicSignal.Message>().map { it.message.routingKey }
                    assertTrue(messageKeys.size < 5, "Expected at least one older message to be dropped, got $messageKeys")
                    assertEquals("session.5", messageKeys.last())

                    // Verify every skipped message gap is preceded immediately by ResyncRequired(Overflow).
                    var lastSeq = 0
                    var sawOverflowSinceLastMessage = false
                    for (signal in signals) {
                        when (signal) {
                            is MqTopicSignal.ResyncRequired -> {
                                assertEquals(MqResyncReason.Overflow, signal.reason)
                                sawOverflowSinceLastMessage = true
                            }
                            is MqTopicSignal.Message -> {
                                val seq = signal.message.routingKey.substringAfter("session.").toInt()
                                if (lastSeq > 0 && seq > lastSeq + 1) {
                                    assertTrue(sawOverflowSinceLastMessage, "Gap $lastSeq -> $seq missed Overflow resync in $signals")
                                }
                                lastSeq = seq
                                sawOverflowSinceLastMessage = false
                            }
                        }
                    }
                } finally {
                    gate.complete(Unit)
                    slowJob.cancelAndJoin()
                    peerJob.cancelAndJoin()
                }
            }
        }
    }

    test("default exchange routes to exact declared names without topic fan-out and validates errors", testConfig = realTimeConfig) {
        withFixture { broker, scoped ->
            val qStar = scoped("work.*")
            val q1 = scoped("work.1")
            val qAbsent = scoped("absent")
            val topicEx = scoped("topic")

            broker.declareQueue(qStar)
            broker.declareQueue(q1)
            broker.declareQueue(q1) // idempotent

            assertFalse(broker.tryPublish("", qAbsent, byteArrayOf(0)))
            broker.publish("", qAbsent, byteArrayOf(0)) // non-mandatory discard
            assertFailsWith<IllegalStateException> { broker.consumeQueue(qAbsent, prefetch = 1).first() }
            assertFailsWith<IllegalArgumentException> { broker.consumeQueue(q1, prefetch = -1).first() }
            broker.declareQueue(qAbsent)

            val topicReady = CompletableDeferred<Unit>()
            val unexpectedTopic = CompletableDeferred<MqTopicSignal>()
            coroutineScope {
                val topic = launch {
                    broker.subscribeTopic(topicEx, setOf("#"), DefaultMqTopicBufferCapacity).collect { signal ->
                        if (signal is MqTopicSignal.Message && signal.message.headers["x-probe"] == "1") {
                            topicReady.complete(Unit)
                        } else {
                            unexpectedTopic.complete(signal)
                        }
                    }
                }

                try {
                    withTimeout(awaitTimeout) {
                        while (!topicReady.isCompleted) {
                            broker.publish(topicEx, "probe", ByteArray(0), mapOf("x-probe" to "1"))
                            if (!topicReady.isCompleted) delay(25.milliseconds)
                        }
                    }

                    val body = byteArrayOf(1)
                    val headers = mutableMapOf(
                        MqHeaders.ContentType to "application/octet-stream",
                        MqHeaders.OriginId to "origin-1",
                    )
                    broker.publish("", q1, body, headers)
                    body[0] = 9
                    headers.clear()
                    assertTrue(broker.tryPublish("", q1, byteArrayOf(2)))
                    broker.publish("", qStar, byteArrayOf(3))

                    val deliveries = mutableListOf<MqMessage>()
                    withTimeout(awaitTimeout) {
                        broker.consumeQueue(q1, prefetch = 1).take(2).collect {
                            deliveries += it.message
                            it.ack()
                        }
                    }
                    assertEquals(
                        listOf(
                            MqMessage(
                                "",
                                q1,
                                byteArrayOf(1),
                                mapOf(
                                    MqHeaders.ContentType to "application/octet-stream",
                                    MqHeaders.OriginId to "origin-1",
                                ),
                            ),
                            MqMessage("", q1, byteArrayOf(2)),
                        ),
                        deliveries,
                    )
                    val starMessage = withTimeout(awaitTimeout) {
                        broker.consumeQueue(qStar, prefetch = 1).first {
                            it.ack()
                            true
                        }.message
                    }
                    assertEquals(MqMessage("", qStar, byteArrayOf(3)), starMessage)

                    val absentDelivery = withTimeoutOrNull(200.milliseconds) {
                        broker.consumeQueue(qAbsent, prefetch = 1).first()
                    }
                    assertNull(absentDelivery)
                    assertFalse(unexpectedTopic.isCompleted)
                } finally {
                    topic.cancelAndJoin()
                }
            }
        }
    }

    test("consumeQueue distributes across competing consumers, honors ack/nack idempotency, and requeues on cancel", testConfig = realTimeConfig) {
        withFixture { broker, scoped ->
            val workQ = scoped("work")
            val dlqQ = scoped("dlq-test")
            broker.declareQueue(workQ)

            // Publish before any consumer attaches to verify named queue buffering.
            broker.publish("", workQ, "job-1".encodeToByteArray())
            broker.publish("", workQ, "job-2".encodeToByteArray())

            val c1Hold = CompletableDeferred<Unit>()
            val c1GotFirst = CompletableDeferred<String>()
            val c2Events = Channel<String>(Channel.UNLIMITED)

            coroutineScope {
                val consumer1 = launch {
                    broker.consumeQueue(workQ, prefetch = 1).collect { delivery ->
                        val body = delivery.message.body.decodeToString()
                        c1GotFirst.complete(body)
                        // Hold unacked until cancelled to verify auto-requeue on cancel.
                        c1Hold.await()
                        delivery.ack()
                    }
                }

                val c1Body = withTimeout(awaitTimeout) { c1GotFirst.await() }
                assertEquals("job-1", c1Body)

                val consumer2 = launch {
                    var nackedOnce = false
                    broker.consumeQueue(workQ, prefetch = 1).collect { delivery ->
                        val body = delivery.message.body.decodeToString()
                        c2Events.send(body)
                        if (body == "job-2" && !nackedOnce) {
                            nackedOnce = true
                            delivery.nack(requeue = true)
                            delivery.ack() // idempotent no-op after nack
                        } else {
                            delivery.ack()
                            delivery.nack(requeue = true) // idempotent no-op after ack
                        }
                    }
                }

                try {
                    val firstTwo = withTimeout(awaitTimeout) {
                        listOf(c2Events.receive(), c2Events.receive())
                    }
                    assertEquals(listOf("job-2", "job-2"), firstTwo)

                    // Cancelling consumer1 must requeue unacked job-1 so consumer2 processes it.
                    consumer1.cancelAndJoin()
                    val redelivered = withTimeout(awaitTimeout) { c2Events.receive() }
                    assertEquals("job-1", redelivered)

                    // Verify nack(requeue = false) drops the message permanently and ignores subsequent nack(requeue = true).
                    broker.declareQueue(dlqQ)
                    broker.publish("", dlqQ, "poison".encodeToByteArray())
                    val rejected = withTimeout(awaitTimeout) {
                        broker.consumeQueue(dlqQ, prefetch = 1).first {
                            it.nack(requeue = false)
                            it.nack(requeue = true)
                            true
                        }
                    }
                    assertContentEquals("poison".encodeToByteArray(), rejected.message.body)
                    val leftover = withTimeoutOrNull(250.milliseconds) {
                        broker.consumeQueue(dlqQ, prefetch = 1).first()
                    }
                    assertNull(leftover)
                } finally {
                    c1Hold.complete(Unit)
                    consumer1.cancelAndJoin()
                    consumer2.cancelAndJoin()
                }
            }
        }
    }

    test("prefetch bounds unsettled deliveries and cancellation restores original payloads in order", testConfig = realTimeConfig) {
        withFixture { broker, scoped ->
            val workQ = scoped("prefetch-work")
            broker.declareQueue(workQ)
            for (id in 1..4) broker.publish("", workQ, byteArrayOf(id.toByte()))

            val heldChannel = Channel<MqDelivery>(Channel.UNLIMITED)
            coroutineScope {
                val consumer = launch {
                    broker.consumeQueue(workQ, prefetch = 2).collect { heldChannel.send(it) }
                }
                val held = mutableListOf<MqDelivery>()
                try {
                    withTimeout(awaitTimeout) {
                        held += heldChannel.receive()
                        held += heldChannel.receive()
                    }
                    assertEquals(listOf<Byte>(1, 2), held.map { it.message.body.single() })
                    assertNull(withTimeoutOrNull(200.milliseconds) { heldChannel.receive() })

                    held[0].ack()
                    held[0].nack(requeue = true) // idempotent no-op
                    held += withTimeout(awaitTimeout) { heldChannel.receive() }
                    assertEquals(listOf<Byte>(1, 2, 3), held.map { it.message.body.single() })
                    assertNull(withTimeoutOrNull(200.milliseconds) { heldChannel.receive() })

                    // Mutate local delivery payload before cancelling; redelivered copy must be intact.
                    held[1].message.body[0] = 99
                } finally {
                    consumer.cancelAndJoin()
                }
            }

            val replay = mutableListOf<Byte>()
            withTimeout(awaitTimeout) {
                broker.consumeQueue(workQ, prefetch = 0).take(3).collect {
                    replay += it.message.body.single()
                    it.ack()
                }
            }
            assertEquals(listOf<Byte>(2, 3, 4), replay)
        }
    }

    test("cancelling a waiting competitor does not lose the wake-up for another consumer", testConfig = realTimeConfig) {
        withFixture { broker, scoped ->
            val workQ = scoped("competitor-cancel")
            broker.declareQueue(workQ)
            coroutineScope {
                val first = async(start = CoroutineStart.UNDISPATCHED) {
                    broker.consumeQueue(workQ, prefetch = 1).first()
                }
                val second = async(start = CoroutineStart.UNDISPATCHED) {
                    broker.consumeQueue(workQ, prefetch = 1).first {
                        it.ack()
                        true
                    }
                }
                delay(50.milliseconds)
                broker.publish("", workQ, byteArrayOf(1))
                first.cancelAndJoin()
                val received = withTimeout(awaitTimeout) { second.await() }
                assertContentEquals(byteArrayOf(1), received.message.body)
            }
        }
    }

    test("Direct Reply-To routes concurrent requests independently and accepts only one correlated reply", testConfig = realTimeConfig) {
        withFixture { broker, scoped ->
            val workQ = scoped("rpc-work")
            val absentQ = scoped("rpc-absent")
            broker.declareQueue(workQ)
            assertFailsWith<IllegalStateException> { broker.requestQueue(absentQ, byteArrayOf()) }

            val headers = mapOf(
                MqHeaders.CorrelationId to "shared",
                MqHeaders.ReplyTo to "ignored",
                MqHeaders.OriginId to "caller-1",
            )
            coroutineScope {
                val first = async { broker.requestQueue(workQ, byteArrayOf(1), headers) }
                val second = async { broker.requestQueue(workQ, byteArrayOf(2), headers) }

                val requests = mutableListOf<MqMessage>()
                withTimeout(awaitTimeout) {
                    broker.consumeQueue(workQ, prefetch = 1).take(2).collect {
                        requests += it.message
                        it.ack()
                    }
                }

                val req1 = requests.single { it.body.single() == 1.toByte() }
                val req2 = requests.single { it.body.single() == 2.toByte() }
                assertTrue(requests.all { it.exchange == "" && it.routingKey == workQ })
                assertEquals("caller-1", req1.headers[MqHeaders.OriginId])
                assertEquals("shared", req1.headers[MqHeaders.CorrelationId])

                val firstAddress = req1.headers.getValue(MqHeaders.ReplyTo)
                val secondAddress = req2.headers.getValue(MqHeaders.ReplyTo)
                assertTrue(firstAddress != secondAddress && firstAddress != "ignored" && secondAddress != "ignored")

                // Unknown reply address is rejected.
                assertFalse(broker.replyTo("amq.rabbitmq.reply-to.nonexistent-route", byteArrayOf(0)))

                // Mismatched correlation ID is rejected without consuming the route.
                assertFalse(broker.replyTo(firstAddress, byteArrayOf(9), mapOf(MqHeaders.CorrelationId to "wrong")))

                // Omitted correlation ID inherits the request's correlation ID; second reply is rejected (one-use).
                assertTrue(broker.replyTo(secondAddress, byteArrayOf(22)))
                assertFalse(broker.replyTo(secondAddress, byteArrayOf(9)))

                // tryPublish("", replyTo, ...) also routes a correlated reply with defensive copy.
                val body = byteArrayOf(11)
                assertTrue(broker.tryPublish("", firstAddress, body))
                body[0] = 9

                val firstReply = withTimeout(awaitTimeout) { first.await() }
                val secondReply = withTimeout(awaitTimeout) { second.await() }
                assertEquals(
                    MqMessage("", firstAddress, byteArrayOf(11), mapOf(MqHeaders.CorrelationId to "shared")),
                    firstReply,
                )
                assertEquals(
                    MqMessage("", secondAddress, byteArrayOf(22), mapOf(MqHeaders.CorrelationId to "shared")),
                    secondReply,
                )
            }
        }
    }

    test("Direct Reply-To cancellation drops the reply route but not the queued request", testConfig = realTimeConfig) {
        withFixture { broker, scoped ->
            val workQ = scoped("rpc-cancel")
            broker.declareQueue(workQ)
            coroutineScope {
                val requester = async { broker.requestQueue(workQ, byteArrayOf(1)) }
                val request = withTimeout(awaitTimeout) {
                    broker.consumeQueue(workQ, prefetch = 1).first {
                        it.ack()
                        true
                    }.message
                }
                requester.cancelAndJoin()
                assertContentEquals(byteArrayOf(1), request.body)
                assertTrue(request.headers.getValue(MqHeaders.CorrelationId).isNotEmpty())
                assertFalse(broker.replyTo(request.headers.getValue(MqHeaders.ReplyTo), byteArrayOf(2)))
            }
        }
    }
}
