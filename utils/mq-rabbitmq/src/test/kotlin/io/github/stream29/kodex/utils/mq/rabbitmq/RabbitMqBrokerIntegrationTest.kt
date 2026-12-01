package io.github.stream29.kodex.utils.mq.rabbitmq

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.addPermits
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.utils.mq.DefaultMqTopicBufferCapacity
import io.github.stream29.kodex.utils.mq.MqHeaders
import io.github.stream29.kodex.utils.mq.MqResyncReason
import io.github.stream29.kodex.utils.mq.MqTopicSignal
import io.github.stream29.kodex.utils.mq.test.MqBrokerTestFixture
import io.github.stream29.kodex.utils.mq.test.mqBrokerContractTests
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import io.github.stream29.kodex.utils.mq.MqDelivery
import java.io.File
import java.util.UUID
import javax.net.ssl.SSLException
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val testAmqpUri: String? = System.getenv("KODEX_TEST_RABBITMQ_URI")?.takeIf { it.isNotBlank() }
private val testAmqpsUri: String? = System.getenv("KODEX_TEST_RABBITMQ_AMQPS_URI")?.takeIf { it.isNotBlank() }
private val testCaCertPath: String? = System.getenv("KODEX_TEST_RABBITMQ_CA_CERT")?.takeIf { it.isNotBlank() }
private val testWrongCaCertPath: String? = System.getenv("KODEX_TEST_RABBITMQ_WRONG_CA_CERT")?.takeIf { it.isNotBlank() }
private val testContainerName: String? = System.getenv("KODEX_TEST_RABBITMQ_CONTAINER")?.takeIf { it.isNotBlank() }

val rabbitMqBrokerIntegrationTest by testSuite(
    testConfig = TestConfig.testScope(isEnabled = false, timeout = 60.seconds)
        .addPermits(TestConfig.Permit.SuiteWithoutChildren),
) {
    val amqpUri = testAmqpUri
    if (amqpUri != null) {
        mqBrokerContractTests(awaitTimeout = 15.seconds) {
            val prefix = "t-${UUID.randomUUID().toString().take(8)}"
            val broker = RabbitMqBroker(
                RabbitMqConfig(
                    uri = amqpUri,
                    networkRecoveryInterval = 250.milliseconds,
                ),
            )
            MqBrokerTestFixture(
                broker = broker,
                namePrefix = prefix,
                close = { broker.close() },
            )
        }

        test("cross-broker Direct Reply-To and kodex.broadcast topic exchange work across separate connections") {
            val prefix = "cross-${UUID.randomUUID().toString().take(8)}"
            val queue = "$prefix.rpc"
            RabbitMqBroker(RabbitMqConfig(uri = amqpUri)).use { requester ->
                RabbitMqBroker(RabbitMqConfig(uri = amqpUri)).use { responder ->
                    requester.declareQueue(queue)
                    coroutineScope {
                        val ready = CompletableDeferred<Unit>()
                        val received = Channel<String>(Channel.UNLIMITED)
                        val sub = launch {
                            responder.subscribeTopic("kodex.broadcast", setOf("$prefix.*.ping"), DefaultMqTopicBufferCapacity)
                                .collect { signal ->
                                    val msg = assertIs<MqTopicSignal.Message>(signal).message
                                    if (msg.headers["x-probe"] == "1") {
                                        ready.complete(Unit)
                                    } else {
                                        received.send(msg.body.decodeToString())
                                    }
                                }
                        }
                        try {
                            withTimeout(10.seconds) {
                                while (!ready.isCompleted) {
                                    requester.publish("kodex.broadcast", "$prefix.node1.ping", ByteArray(0), mapOf("x-probe" to "1"))
                                    if (!ready.isCompleted) delay(25.milliseconds)
                                }
                            }
                            requester.publish("kodex.broadcast", "$prefix.node2.ping", "hello-broadcast".encodeToByteArray())
                            assertEquals("hello-broadcast", withTimeout(10.seconds) { received.receive() })
                        } finally {
                            sub.cancelAndJoin()
                        }

                        val rpcJob = async {
                            requester.requestQueue(
                                queue = queue,
                                body = "ping".encodeToByteArray(),
                                headers = mapOf(MqHeaders.CorrelationId to "cross-corr-1", MqHeaders.OriginId to "jvm-a"),
                            )
                        }
                        val reqDelivery = withTimeout(10.seconds) {
                            responder.consumeQueue(queue, prefetch = 1).first {
                                it.ack()
                                true
                            }
                        }
                        assertEquals("ping", reqDelivery.message.body.decodeToString())
                        assertEquals("jvm-a", reqDelivery.message.headers[MqHeaders.OriginId])
                        val replyAddr = reqDelivery.message.headers.getValue(MqHeaders.ReplyTo)
                        assertTrue(responder.replyTo(replyAddr, "pong".encodeToByteArray()))

                        val reply = withTimeout(10.seconds) { rpcJob.await() }
                        assertContentEquals("pong".encodeToByteArray(), reply.body)
                        assertEquals("cross-corr-1", reply.headers[MqHeaders.CorrelationId])
                    }
                }
            }
        }

        test("tryPublish and replyTo stay non-blocking with small outbound buffer and return false after close") {
            val broker = RabbitMqBroker(
                RabbitMqConfig(
                    uri = amqpUri,
                    outboundBufferCapacity = 2,
                ),
            )
            val ex = "cap-${UUID.randomUUID().toString().take(8)}"
            var accepted = 0
            var rejected = 0
            repeat(500) { idx ->
                if (broker.tryPublish(ex, "k.$idx", ByteArray(1024))) {
                    accepted++
                } else {
                    rejected++
                }
            }
            assertEquals(500, accepted + rejected)
            assertTrue(accepted > 0, "Expected at least one tryPublish to be accepted")
            broker.close()
            assertFalse(broker.tryPublish(ex, "k.after", byteArrayOf(1)))
            assertFalse(broker.replyTo("amq.rabbitmq.reply-to.any", byteArrayOf(1)))
        }

        test("concurrent requestQueue calls multiplex cleanly over shared Direct Reply-To channel against RabbitMQ") {
            val prefix = "mux-${UUID.randomUUID().toString().take(8)}"
            val queue = "$prefix.rpc"
            RabbitMqBroker(RabbitMqConfig(uri = amqpUri)).use { requester ->
                RabbitMqBroker(RabbitMqConfig(uri = amqpUri)).use { responder ->
                    repeat(10) { requester.declareQueue(queue) }
                    coroutineScope {
                        val worker = launch {
                            responder.consumeQueue(queue, prefetch = 8).collect { delivery ->
                                val reqText = delivery.message.body.decodeToString()
                                val replyTo = delivery.message.headers.getValue(MqHeaders.ReplyTo)
                                assertTrue(responder.replyTo(replyTo, "echo:$reqText".encodeToByteArray()))
                                delivery.ack()
                            }
                        }
                        try {
                            val results = withTimeout(15.seconds) {
                                (0 until 32).map { idx ->
                                    async {
                                        val headers = if (idx % 3 == 0) {
                                            mapOf(MqHeaders.CorrelationId to "shared-group")
                                        } else {
                                            emptyMap()
                                        }
                                        val reply = requester.requestQueue(queue, "payload-$idx".encodeToByteArray(), headers)
                                        idx to reply
                                    }
                                }.awaitAll()
                            }
                            for ((idx, reply) in results) {
                                assertEquals("echo:payload-$idx", reply.body.decodeToString())
                                if (idx % 3 == 0) {
                                    assertEquals("shared-group", reply.headers[MqHeaders.CorrelationId])
                                }
                            }
                        } finally {
                            worker.cancelAndJoin()
                        }
                    }
                }
            }
        }
    }

    val amqpsUri = testAmqpsUri
    val caCertPath = testCaCertPath
    val wrongCaCertPath = testWrongCaCertPath
    if (amqpsUri != null && caCertPath != null && wrongCaCertPath != null) {
        test("amqps TLS connects with trusted CA file and inline PEM with hostname verification") {
            val caPem = File(caCertPath).readText()
            val configs = listOf(
                RabbitMqConfig(
                    uri = amqpsUri,
                    tls = RabbitMqTlsConfig(caCertPath = caCertPath, verifyHostname = true),
                ),
                RabbitMqConfig(
                    uri = amqpsUri,
                    tls = RabbitMqTlsConfig(caCertPem = caPem, verifyHostname = true),
                ),
            )
            for ((index, config) in configs.withIndex()) {
                val queue = "tls-${index}-${UUID.randomUUID().toString().take(8)}"
                RabbitMqBroker(config).use { broker ->
                    broker.declareQueue(queue)
                    coroutineScope {
                        val responseJob = async {
                            broker.requestQueue(queue, "tls-req-$index".encodeToByteArray())
                        }
                        val delivery = withTimeout(10.seconds) {
                            broker.consumeQueue(queue, prefetch = 1).first {
                                it.ack()
                                true
                            }
                        }
                        assertEquals("tls-req-$index", delivery.message.body.decodeToString())
                        val replyTo = delivery.message.headers.getValue(MqHeaders.ReplyTo)
                        assertTrue(broker.replyTo(replyTo, "tls-ok-$index".encodeToByteArray()))
                        val reply = withTimeout(10.seconds) { responseJob.await() }
                        assertEquals("tls-ok-$index", reply.body.decodeToString())
                    }
                }
            }
        }

        test("amqps TLS rejects untrusted CA certificate") {
            assertFailsWith<SSLException> {
                RabbitMqBroker(
                    RabbitMqConfig(
                        uri = amqpsUri,
                        tls = RabbitMqTlsConfig(caCertPath = wrongCaCertPath, verifyHostname = true),
                        connectionTimeout = 5.seconds,
                    ),
                ).close()
            }
        }
    }

    val containerName = testContainerName
    if (amqpUri != null && containerName != null) {
        test("subscribeTopic emits ResyncRequired(BrokerReconnected) after broker drops connection and recovers") {
            val exchange = "reconnect-${UUID.randomUUID().toString().take(8)}"
            RabbitMqBroker(
                RabbitMqConfig(
                    uri = amqpUri,
                    networkRecoveryInterval = 250.milliseconds,
                ),
            ).use { broker ->
                val ready = CompletableDeferred<Unit>()
                val signals = Channel<MqTopicSignal>(Channel.UNLIMITED)
                coroutineScope {
                    val sub = launch {
                        broker.subscribeTopic(exchange, setOf("reconnect.#"), DefaultMqTopicBufferCapacity).collect { signal ->
                            if (signal is MqTopicSignal.Message && signal.message.headers["x-probe"] == "1") {
                                ready.complete(Unit)
                            } else {
                                signals.send(signal)
                            }
                        }
                    }
                    try {
                        withTimeout(10.seconds) {
                            while (!ready.isCompleted) {
                                broker.publish(exchange, "reconnect.probe", ByteArray(0), mapOf("x-probe" to "1"))
                                if (!ready.isCompleted) delay(25.milliseconds)
                            }
                        }

                        broker.publish(exchange, "reconnect.before", "before".encodeToByteArray())
                        val first = assertIs<MqTopicSignal.Message>(withTimeout(10.seconds) { signals.receive() })
                        assertEquals("before", first.message.body.decodeToString())

                        // Force RabbitMQ to sever client connections, destroying the exclusive auto-delete queue.
                        val proc = ProcessBuilder(
                            "docker",
                            "exec",
                            "-u",
                            "rabbitmq",
                            containerName,
                            "rabbitmqctl",
                            "close_all_connections",
                            "kodex-reconnect-test",
                        ).redirectErrorStream(true).start()
                        val exitCode = proc.waitFor()
                        assertEquals(0, exitCode, "rabbitmqctl close_all_connections failed: ${proc.inputStream.bufferedReader().readText()}")

                        // Wait for automatic topology recovery and BrokerReconnected resync signal.
                        val resync = assertIs<MqTopicSignal.ResyncRequired>(withTimeout(15.seconds) { signals.receive() })
                        assertEquals(MqResyncReason.BrokerReconnected, resync.reason)

                        // Publish after recovery (retry briefly if outbound publish channel is still finishing recovery).
                        withTimeout(15.seconds) {
                            var published = false
                            while (!published) {
                                try {
                                    broker.publish(exchange, "reconnect.after", "after".encodeToByteArray())
                                    published = true
                                } catch (_: Throwable) {
                                    delay(100.milliseconds)
                                }
                            }
                        }

                        val after = assertIs<MqTopicSignal.Message>(withTimeout(10.seconds) { signals.receive() })
                        assertEquals("after", after.message.body.decodeToString())
                    } finally {
                        sub.cancelAndJoin()
                    }
                }
            }
        }

        test("stale pre-recovery ack and nack are ignored without 406 PRECONDITION_FAILED channel crash") {
            val queue = "epoch-${UUID.randomUUID().toString().take(8)}"
            RabbitMqBroker(
                RabbitMqConfig(
                    uri = amqpUri,
                    networkRecoveryInterval = 250.milliseconds,
                ),
            ).use { broker ->
                broker.declareQueue(queue)
                broker.publish("", queue, "m1".encodeToByteArray())
                broker.publish("", queue, "m2".encodeToByteArray())

                val deliveries = Channel<MqDelivery>(Channel.UNLIMITED)
                coroutineScope {
                    val consumer = launch {
                        broker.consumeQueue(queue, prefetch = 2).collect { delivery ->
                            deliveries.send(delivery)
                        }
                    }
                    try {
                        val stale1 = withTimeout(10.seconds) { deliveries.receive() }
                        val stale2 = withTimeout(10.seconds) { deliveries.receive() }
                        assertEquals(setOf("m1", "m2"), setOf(stale1.message.body.decodeToString(), stale2.message.body.decodeToString()))

                        // Sever broker connections while stale1 and stale2 are still unacknowledged.
                        val proc = ProcessBuilder(
                            "docker",
                            "exec",
                            "-u",
                            "rabbitmq",
                            containerName,
                            "rabbitmqctl",
                            "close_all_connections",
                            "kodex-epoch-guard-test",
                        ).redirectErrorStream(true).start()
                        val exitCode = proc.waitFor()
                        assertEquals(0, exitCode, "rabbitmqctl close_all_connections failed: ${proc.inputStream.bufferedReader().readText()}")

                        // Wait for redelivered messages on the recovered channel.
                        val redelivered1 = withTimeout(15.seconds) { deliveries.receive() }
                        val redelivered2 = withTimeout(15.seconds) { deliveries.receive() }
                        assertEquals(
                            setOf("m1", "m2"),
                            setOf(redelivered1.message.body.decodeToString(), redelivered2.message.body.decodeToString()),
                        )

                        // Settling stale pre-recovery deliveries must NOT falsely ack redelivered1/2 or kill the channel!
                        stale1.ack()
                        stale2.nack(requeue = false)

                        redelivered1.ack()
                        redelivered2.ack()

                        // Verify the recovered consumer channel is still open and healthy for subsequent messages.
                        withTimeout(15.seconds) {
                            var published = false
                            while (!published) {
                                try {
                                    broker.declareQueue(queue)
                                    broker.publish("", queue, "m3-after-recovery".encodeToByteArray())
                                    published = true
                                } catch (_: Throwable) {
                                    delay(100.milliseconds)
                                }
                            }
                        }
                        val fresh = withTimeout(10.seconds) { deliveries.receive() }
                        assertEquals("m3-after-recovery", fresh.message.body.decodeToString())
                        fresh.ack()
                    } finally {
                        consumer.cancelAndJoin()
                    }
                }
            }
        }
    }
}
