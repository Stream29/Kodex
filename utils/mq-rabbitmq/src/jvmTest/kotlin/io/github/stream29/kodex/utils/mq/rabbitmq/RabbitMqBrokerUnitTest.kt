package io.github.stream29.kodex.utils.mq.rabbitmq

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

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
}
