@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.agentsession.postgres

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.utils.redis.RedisConnectionConfig
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import io.lettuce.core.KillArgs
import io.lettuce.core.RedisURI
import io.lettuce.core.api.async.RedisServerAsyncCommands
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull

val postgresSessionGroupNoncesTest by testSuite {
    test("no Redis: initial refresh and publishes are delivered only within the same instance") {
        runTest {
            val notifier = SessionGroupNonces()
            val unrelated = SessionGroupNonces()
            var signals = 0
            var unrelatedSignals = 0
            backgroundScope.launch { notifier.subscribeChanges().collect { signals++ } }
            backgroundScope.launch { unrelated.subscribeChanges().collect { unrelatedSignals++ } }
            runCurrent()
            assertEquals(1, signals)
            assertEquals(1, unrelatedSignals)

            notifier.publishChange()
            runCurrent()
            assertEquals(2, signals)
            assertEquals(1, unrelatedSignals)
        }
    }
}

val postgresSessionGroupNoncesRedisTest by testSuite(compartment = { TestCompartment.RealTime }) {
    val uri = System.getenv("KODEX_TEST_REDIS_URI")?.takeIf(String::isNotBlank) ?: return@testSuite
    val config = RedisConnectionConfig(uri, password = System.getenv("KODEX_TEST_REDIS_PASSWORD"))

    test("independent clients receive catalog invalidations and refresh on confirmed resubscribe") {
        val subscriberName = "t12-catalog-${UUID.randomUUID()}"
        val subscriberUri = RedisURI.create(uri).apply { clientName = subscriberName }.toURI().toString()
        SharedRedisClient.open(config).use { publisher ->
            SharedRedisClient.open(config.copy(uri = subscriberUri)).use { subscriber ->
                publisher.connectStrings().let { admin ->
                    val commands = admin.async()
                    coroutineScope {
                        val signals = Channel<Unit>(Channel.UNLIMITED)
                        val publishingTransport = SessionGroupNonces(publisher)
                        val subscribingTransport = SessionGroupNonces(subscriber)
                        val watch = launch { subscribingTransport.subscribeChanges().collect { signals.send(Unit) } }
                        try {
                            withTimeout(10_000) {
                                signals.receive()
                                val initialId = assertNotNull(commands.catalogSubscriberId(subscriberName))

                                val publisherId = commands.clientId().awaitRedisCancellable()
                                val second = launch { subscribingTransport.subscribeChanges().collect { signals.send(Unit) } }
                                try {
                                    signals.receive()
                                    assertEquals(2, subscriber.bus.activeSubscriberCount)
                                    assertEquals(1, subscriber.bus.activeChannelCount)
                                    repeat(10) {
                                        publishingTransport.publishChange()
                                        signals.receive()
                                        signals.receive()
                                    }
                                    assertEquals(publisherId, publisher.connectStrings().async().clientId().awaitRedisCancellable())
                                    assertEquals(initialId, commands.catalogSubscriberId(subscriberName))
                                } finally {
                                    second.cancelAndJoin()
                                }

                                // Drop only this subscription, without restarting Redis or touching other tests.
                                assertEquals(1L, commands.clientKill(KillArgs.Builder.id(initialId)).awaitRedisCancellable())
                                signals.receive() // No publish is needed to refresh after resubscribing.
                                val reconnectedId = assertNotNull(commands.catalogSubscriberId(subscriberName))
                                assertNotEquals(initialId, reconnectedId)

                                publishingTransport.publishChange()
                                signals.receive()
                            }
                        } finally {
                            watch.cancelAndJoin()
                            signals.cancel()
                        }
                        withTimeout(5_000) {
                            while (commands.catalogSubscriberId(subscriberName) != null) delay(10)
                        }
                    }
                }
            }
        }
    }
}

private suspend fun RedisServerAsyncCommands<*, *>.catalogSubscriberId(name: String): Long? =
    clientList().awaitRedisCancellable().lineSequence()
        .map { it.split(' ') }
        .firstOrNull { "name=$name" in it && "sub=1" in it }
        ?.first { it.startsWith("id=") }
        ?.substringAfter('=')
        ?.toLong()
