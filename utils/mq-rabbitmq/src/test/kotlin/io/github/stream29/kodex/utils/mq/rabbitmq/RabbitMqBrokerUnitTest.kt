package io.github.stream29.kodex.utils.mq.rabbitmq

import com.rabbitmq.client.AMQP
import com.rabbitmq.client.CancelCallback
import com.rabbitmq.client.Channel
import com.rabbitmq.client.Connection
import com.rabbitmq.client.DeliverCallback
import com.rabbitmq.client.Delivery
import com.rabbitmq.client.Envelope
import com.rabbitmq.client.Method
import com.rabbitmq.client.Recoverable
import com.rabbitmq.client.RecoveryListener
import com.rabbitmq.client.ShutdownListener
import com.rabbitmq.client.ShutdownSignalException
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.utils.mq.MqDelivery
import io.github.stream29.kodex.utils.mq.MqHeaders
import io.github.stream29.kodex.utils.mq.MqMessage
import io.github.stream29.kodex.utils.mq.MqResyncReason
import io.github.stream29.kodex.utils.mq.MqTopicSignal
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel as CoroutineChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private const val TestDirectReplyQueue = "amq.rabbitmq.reply-to"
private const val TestServerPseudoReplyQueue = "amq.rabbitmq.reply-to.g1h2serverpseudo"

private class FakeAmqpHarness {
    val connectionOpen = AtomicBoolean(true)
    val connectionRecoveryListeners = CopyOnWriteArrayList<RecoveryListener>()
    val connectionShutdownListeners = CopyOnWriteArrayList<ShutdownListener>()

    val channelsCreated = AtomicInteger(0)
    val queueDeclareCalls = AtomicInteger(0)
    val queueDeclarePassiveCalls = AtomicInteger(0)
    val directReplyConsumes = AtomicInteger(0)
    val rpcChannelCloses = AtomicInteger(0)

    val ackedTags = CopyOnWriteArrayList<Long>()
    val nackedTags = CopyOnWriteArrayList<Pair<Long, Boolean>>()

    private val queueConsumers = java.util.concurrent.ConcurrentHashMap<String, DeliverCallback>()
    private val consumerChannels = CopyOnWriteArrayList<FakeChannelState>()
    @Volatile
    private var directReplyCallback: DeliverCallback? = null
    @Volatile
    private var rpcChannelState: FakeChannelState? = null
    private val nextDeliveryTag = AtomicLong(0L)

    inner class FakeChannelState {
        val open = AtomicBoolean(true)
        val isRpcChannel = AtomicBoolean(false)
        val recoveryListeners = CopyOnWriteArrayList<RecoveryListener>()
        val shutdownListeners = CopyOnWriteArrayList<ShutdownListener>()
        lateinit var proxy: Channel
    }

    val connection: Connection = Proxy.newProxyInstance(
        FakeAmqpHarness::class.java.classLoader,
        arrayOf(Connection::class.java, Recoverable::class.java),
    ) { proxyObj, method, args ->
        when (method.name) {
            "createChannel" -> {
                channelsCreated.incrementAndGet()
                createChannelProxy()
            }
            "isOpen" -> connectionOpen.get()
            "close" -> {
                connectionOpen.set(false)
                null
            }
            "addShutdownListener" -> {
                connectionShutdownListeners += args[0] as ShutdownListener
                null
            }
            "removeShutdownListener" -> {
                connectionShutdownListeners -= args[0] as ShutdownListener
                null
            }
            "addRecoveryListener" -> {
                connectionRecoveryListeners += args[0] as RecoveryListener
                null
            }
            "removeRecoveryListener" -> {
                connectionRecoveryListeners -= args[0] as RecoveryListener
                null
            }
            "toString" -> "FakeAmqpConnection"
            "hashCode" -> System.identityHashCode(proxyObj)
            "equals" -> proxyObj === args?.getOrNull(0)
            else -> error("Unexpected Connection call: ${method.name}")
        }
    } as Connection

    private fun createChannelProxy(): Channel {
        val state = FakeChannelState()
        val channelProxy = Proxy.newProxyInstance(
            FakeAmqpHarness::class.java.classLoader,
            arrayOf(Channel::class.java, Recoverable::class.java),
        ) { proxyObj, method, args ->
            when (method.name) {
                "isOpen" -> state.open.get()
                "close" -> {
                    if (state.open.compareAndSet(true, false) && state.isRpcChannel.get()) {
                        rpcChannelCloses.incrementAndGet()
                    }
                    null
                }
                "addShutdownListener" -> {
                    state.shutdownListeners += args[0] as ShutdownListener
                    null
                }
                "removeShutdownListener" -> {
                    state.shutdownListeners -= args[0] as ShutdownListener
                    null
                }
                "addRecoveryListener" -> {
                    state.recoveryListeners += args[0] as RecoveryListener
                    null
                }
                "removeRecoveryListener" -> {
                    state.recoveryListeners -= args[0] as RecoveryListener
                    null
                }
                "queueDeclare" -> {
                    queueDeclareCalls.incrementAndGet()
                    AMQP.Queue.DeclareOk.Builder().queue(args[0] as String).messageCount(0).consumerCount(0).build()
                }
                "queueDeclarePassive" -> {
                    queueDeclarePassiveCalls.incrementAndGet()
                    AMQP.Queue.DeclareOk.Builder().queue(args[0] as String).messageCount(0).consumerCount(0).build()
                }
                "basicQos" -> null
                "basicConsume" -> {
                    val queue = args[0] as String
                    val deliver = args[2] as DeliverCallback
                    if (queue == TestDirectReplyQueue) {
                        state.isRpcChannel.set(true)
                        rpcChannelState = state
                        directReplyConsumes.incrementAndGet()
                        directReplyCallback = deliver
                    } else {
                        consumerChannels += state
                        queueConsumers[queue] = deliver
                    }
                    "ctag-${queue}"
                }
                "basicPublish" -> {
                    val exchange = args[0] as String
                    val routingKey = args[1] as String
                    val props = (args[3] as? AMQP.BasicProperties) ?: AMQP.BasicProperties()
                    val body = (args[4] as ByteArray).copyOf()
                    if (exchange.isEmpty() && routingKey == TestServerPseudoReplyQueue) {
                        val cb = directReplyCallback
                        if (cb != null) {
                            val tag = nextDeliveryTag.incrementAndGet()
                            cb.handle(
                                "ctag-reply",
                                Delivery(Envelope(tag, false, "", TestServerPseudoReplyQueue), props, body),
                            )
                        }
                    } else if (exchange.isEmpty()) {
                        val rewrittenProps = if (props.replyTo == TestDirectReplyQueue) {
                            props.builder().replyTo(TestServerPseudoReplyQueue).build()
                        } else {
                            props
                        }
                        val cb = queueConsumers[routingKey]
                        if (cb != null) {
                            val tag = nextDeliveryTag.incrementAndGet()
                            cb.handle(
                                "ctag-$routingKey",
                                Delivery(Envelope(tag, false, "", routingKey), rewrittenProps, body),
                            )
                        }
                    }
                    null
                }
                "basicAck" -> {
                    ackedTags += args[0] as Long
                    null
                }
                "basicNack" -> {
                    nackedTags += (args[0] as Long) to (args[2] as Boolean)
                    null
                }
                "toString" -> "FakeAmqpChannel"
                "hashCode" -> System.identityHashCode(proxyObj)
                "equals" -> proxyObj === args?.getOrNull(0)
                else -> error("Unexpected Channel call: ${method.name}")
            }
        } as Channel
        state.proxy = channelProxy
        return channelProxy
    }

    fun deliverToConsumer(queue: String, deliveryTag: Long, body: ByteArray) {
        val cb = checkNotNull(queueConsumers[queue]) { "No consumer registered on $queue" }
        cb.handle(
            "ctag-$queue",
            Delivery(Envelope(deliveryTag, false, "", queue), AMQP.BasicProperties(), body.copyOf()),
        )
    }

    fun simulateNetworkRecovery() {
        val dummyMethod = AMQP.Connection.Close.Builder()
            .replyCode(320)
            .replyText("CONNECTION_FORCED")
            .classId(10)
            .methodId(50)
            .build() as Method
        val remoteCause = ShutdownSignalException(true, false, dummyMethod, connection)
        connectionShutdownListeners.forEach { it.shutdownCompleted(remoteCause) }
        consumerChannels.forEach { ch ->
            ch.shutdownListeners.forEach { it.shutdownCompleted(remoteCause) }
        }
        val connRecoverable = connection as Recoverable
        connectionRecoveryListeners.forEach { it.handleRecoveryStarted(connRecoverable) }
        consumerChannels.forEach { ch ->
            val chRec = ch.proxy as Recoverable
            ch.recoveryListeners.forEach { it.handleRecoveryStarted(chRec) }
            ch.recoveryListeners.forEach { it.handleRecovery(chRec) }
        }
        connectionRecoveryListeners.forEach { it.handleRecovery(connRecoverable) }
    }

    val isRpcChannelOpen: Boolean
        get() = rpcChannelState?.open?.get() == true
}

val rabbitMqConfigUnitTest by testSuite(
    testConfig = TestConfig.testScope(isEnabled = false),
) {
    test("RabbitMqConfig redacts password and URI credentials in toString") {
        val explicit = RabbitMqConfig(
            host = "mq.example.internal",
            port = 5671,
            username = "kodex",
            password = "super-secret-password",
            useTls = true,
            tls = RabbitMqTlsConfig(
                trustStorePath = "/etc/ssl/trust.p12",
                trustStorePassword = "trust-secret-password",
            ),
        )
        val explicitText = explicit.toString()
        assertFalse(explicitText.contains("super-secret-password"))
        assertFalse(explicitText.contains("trust-secret-password"))
        assertTrue(explicitText.contains("password=***"))
        assertTrue(explicitText.contains("trustStorePassword=***"))

        val withUri = RabbitMqConfig(uri = "amqps://alice:top-secret@mq.example.internal:5671/prod")
        val uriText = withUri.toString()
        assertFalse(uriText.contains("top-secret"))
        assertFalse(uriText.contains("alice:"))
        assertTrue(uriText.contains("amqps://***@mq.example.internal:5671/prod"))

        val noCredsUri = RabbitMqConfig(uri = "amqp://localhost:5672/dev")
        assertTrue(noCredsUri.toString().contains("amqp://localhost:5672/dev"))
    }

    test("RabbitMqConfig validates URI scheme, port, buffer capacity, and intervals") {
        assertFailsWith<IllegalArgumentException> {
            RabbitMqConfig(uri = "http://localhost:5672")
        }
        assertFailsWith<IllegalArgumentException> {
            RabbitMqConfig(outboundBufferCapacity = 0)
        }
        assertFailsWith<IllegalArgumentException> {
            RabbitMqConfig(port = 0)
        }
        assertFailsWith<IllegalArgumentException> {
            RabbitMqConfig(networkRecoveryInterval = 0.milliseconds)
        }
        assertFailsWith<IllegalArgumentException> {
            RabbitMqConfig(connectionTimeout = 0.seconds)
        }
        assertFailsWith<IllegalArgumentException> {
            RabbitMqConfig(requestedHeartbeat = (-1).seconds)
        }
        val defaults = RabbitMqConfig()
        assertTrue(defaults.durableExchanges)
        assertTrue(defaults.durableQueues)
    }

    test("declareQueue caches declared queues without redundant AMQP round-trips and clears cache on recovery") {
        val harness = FakeAmqpHarness()
        RabbitMqBrokerImpl(RabbitMqConfig(), connectionProvider = { harness.connection }).use { broker ->
            coroutineScope {
                List(32) {
                    async { broker.declareQueue("kodex.turn.wakeups") }
                }.awaitAll()
            }
            assertEquals(1, harness.queueDeclareCalls.get())

            // Subsequent calls hit the lock-free ConcurrentHashMap set directly.
            repeat(50) {
                broker.declareQueue("kodex.turn.wakeups")
            }
            assertEquals(1, harness.queueDeclareCalls.get())

            // Recovery clears declaredQueues so the next declareQueue re-verifies topology once.
            harness.simulateNetworkRecovery()
            coroutineScope {
                List(16) {
                    async { broker.declareQueue("kodex.turn.wakeups") }
                }.awaitAll()
            }
            assertEquals(2, harness.queueDeclareCalls.get())
        }
    }

    test("requestQueue multiplexes concurrent RPCs over one long-lived Direct Reply-To channel") {
        val harness = FakeAmqpHarness()
        RabbitMqBrokerImpl(RabbitMqConfig(), connectionProvider = { harness.connection }).use { broker ->
            val rpcQueue = "kodex.rpc.multiplex"
            broker.declareQueue(rpcQueue)

            coroutineScope {
                val responderReady = CompletableDeferred<Unit>()
                val responder = launch {
                    val pendingRequests = mutableListOf<MqDelivery>()
                    broker.consumeQueue(rpcQueue, prefetch = 0).collect { delivery ->
                        if (delivery.message.headers["x-ready-probe"] == "1") {
                            delivery.ack()
                            responderReady.complete(Unit)
                            return@collect
                        }
                        pendingRequests += delivery
                        if (pendingRequests.size == 24) {
                            // Reply in reverse order to prove correlation multiplexing on the shared channel.
                            for (req in pendingRequests.asReversed()) {
                                val idx = req.message.body.decodeToString().removePrefix("req-").toInt()
                                val replyAddr = req.message.headers.getValue(MqHeaders.ReplyTo)
                                assertTrue(broker.replyTo(replyAddr, "resp-$idx".encodeToByteArray()))
                                req.ack()
                            }
                        }
                    }
                }

                try {
                    // Ensure consumer is registered on the fake harness before firing concurrent RPCs.
                    while (!responderReady.isCompleted) {
                        broker.publish("", rpcQueue, ByteArray(0), mapOf("x-ready-probe" to "1"))
                        kotlinx.coroutines.delay(10.milliseconds)
                    }

                    val replies = withTimeout(5.seconds) {
                        (0 until 24).map { idx ->
                            async {
                                val headers = if (idx % 2 == 0) {
                                    mapOf(MqHeaders.CorrelationId to "shared-corr")
                                } else {
                                    emptyMap()
                                }
                                idx to broker.requestQueue(rpcQueue, "req-$idx".encodeToByteArray(), headers)
                            }
                        }.awaitAll()
                    }

                    for ((idx, reply) in replies) {
                        assertEquals("resp-$idx", reply.body.decodeToString())
                        if (idx % 2 == 0) {
                            assertEquals("shared-corr", reply.headers[MqHeaders.CorrelationId])
                        }
                    }

                    assertEquals(1, harness.directReplyConsumes.get(), "Expected a single basicConsume(amq.rabbitmq.reply-to)")
                    assertEquals(0, harness.rpcChannelCloses.get(), "Shared RPC channel must stay open across requests")
                    assertTrue(harness.isRpcChannelOpen)
                } finally {
                    responder.cancelAndJoin()
                }
            }
        }
        assertEquals(1, harness.rpcChannelCloses.get(), "Shared RPC channel must close when broker closes")
    }

    test("RabbitMqDelivery ignores stale-epoch ack and nack after recovery without closing consumer channel") {
        val harness = FakeAmqpHarness()
        RabbitMqBrokerImpl(RabbitMqConfig(), connectionProvider = { harness.connection }).use { broker ->
            val queue = "kodex.epoch.guard"
            broker.declareQueue(queue)
            val received = CoroutineChannel<MqDelivery>(CoroutineChannel.UNLIMITED)

            coroutineScope {
                val consumerRegistered = CompletableDeferred<Unit>()
                val consumer = launch {
                    broker.consumeQueue(queue, prefetch = 4).collect { delivery ->
                        if (delivery.message.headers["x-probe"] == "1") {
                            delivery.ack()
                            consumerRegistered.complete(Unit)
                        } else {
                            received.send(delivery)
                        }
                    }
                }

                try {
                    while (!consumerRegistered.isCompleted) {
                        broker.publish("", queue, ByteArray(0), mapOf("x-probe" to "1"))
                        kotlinx.coroutines.delay(10.milliseconds)
                    }
                    harness.ackedTags.clear()

                    harness.deliverToConsumer(queue, deliveryTag = 10L, body = "pre-1".encodeToByteArray())
                    harness.deliverToConsumer(queue, deliveryTag = 11L, body = "pre-2".encodeToByteArray())
                    val stale1 = withTimeout(5.seconds) { received.receive() }
                    val stale2 = withTimeout(5.seconds) { received.receive() }

                    // Simulate connection drop and automatic channel recovery (delivery tags reset on broker).
                    harness.simulateNetworkRecovery()

                    // Deliver post-recovery message reusing deliveryTag = 1 on the recovered channel.
                    harness.deliverToConsumer(queue, deliveryTag = 1L, body = "post-1".encodeToByteArray())
                    val fresh = withTimeout(5.seconds) { received.receive() }

                    // Stale pre-recovery ack/nack must be ignored and must NEVER touch the recovered channel.
                    stale1.ack()
                    stale2.nack(requeue = true)
                    assertTrue(harness.ackedTags.isEmpty(), "Stale ack must be ignored, got ${harness.ackedTags}")
                    assertTrue(harness.nackedTags.isEmpty(), "Stale nack must be ignored, got ${harness.nackedTags}")

                    // Post-recovery delivery settles normally on the same channel.
                    fresh.ack()
                    assertEquals(listOf(1L), harness.ackedTags.toList())
                } finally {
                    consumer.cancelAndJoin()
                }
            }
        }
    }

    test("TopicSignalBuffer preserves ring-buffer overflow and reconnect priority in O(1) without list copying") {
        val buffer = TopicSignalBuffer(capacity = 4)
        for (i in 0 until 5_000) {
            buffer.enqueue(MqMessage("kodex.broadcast", "seq.$i", byteArrayOf((i and 0xFF).toByte())))
        }

        val first = assertIs<MqTopicSignal.ResyncRequired>(buffer.tryPoll())
        assertEquals(MqResyncReason.Overflow, first.reason)

        val remaining = List(4) {
            assertIs<MqTopicSignal.Message>(buffer.tryPoll()).message.routingKey
        }
        assertEquals(listOf("seq.4996", "seq.4997", "seq.4998", "seq.4999"), remaining)
        assertNull(buffer.tryPoll())

        // Reconnect signal takes precedence over overflow, which takes precedence over buffered messages.
        for (i in 0 until 6) {
            buffer.enqueue(MqMessage("kodex.broadcast", "after.$i", ByteArray(0)))
        }
        buffer.markReconnected()
        assertEquals(
            MqTopicSignal.ResyncRequired(MqResyncReason.BrokerReconnected),
            buffer.tryPoll(),
        )
        assertEquals(
            MqTopicSignal.ResyncRequired(MqResyncReason.Overflow),
            buffer.tryPoll(),
        )
        val after = List(4) {
            assertIs<MqTopicSignal.Message>(buffer.tryPoll()).message.routingKey
        }
        assertEquals(listOf("after.2", "after.3", "after.4", "after.5"), after)
        assertNull(buffer.tryPoll())
        buffer.close()
    }
}
