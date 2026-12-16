package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.utils.redis.RedisConnectionConfig
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

val cloudDeviceAuthTestRevocation by testSuite(compartment = { CloudStorageConcurrentCompartment }) {
    test("a peer observes committed browser, device and environment revocations before the periodic checks") {
        exerciseRevocation(publish = true)
    }
    test("PG-only revocation closes daemon and SSE readers even when no hint is published") {
        exerciseRevocation(publish = false)
    }
}

private suspend fun exerciseRevocation(publish: Boolean) = withContext(Dispatchers.IO) {
    withIsolatedCloudStorage(prefix = "revocation", maxAppPoolSize = 1) { lease ->
        val namespace = lease.commandAdmissionNamespace
        val writer = if (publish) {
            PostgresDeviceTokenStore(lease.database, onRevoked = authRevocationPublisher(lease.redis, namespace))
        } else {
            PostgresDeviceTokenStore(lease.database)
        }
        val reader = PostgresDeviceTokenStore(lease.database)
        val environment = EnvironmentId("connected-host")
        val (agent, client) = writer.createEnrolledEnvironmentTokens(environment, "Host")
        val deviceId = client.record.tokenId
        val session = writer.createBrowserSession(deviceId, 60)
        val cookie = BusinessCredential(BusinessCredentialKey.Browser(sha256Hex(session)), deviceId, null) {
            reader.verifyBrowserSession(session) != null
        }
        val device = BusinessCredential(BusinessCredentialKey.Device(deviceId), deviceId, null) {
            reader.isTokenActive(deviceId)
        }
        val subscriptions = CloudBusinessSubscriptions(this, lease.namespaces.serverConfig())
        SharedRedisClient.open(RedisConnectionConfig(lease.redisUri)).use { peer ->
            subscriptions.registered(cookie, 3.seconds) { browserLease ->
                subscriptions.registered(device, 3.seconds) { deviceLease ->
                    val wsReady = CompletableDeferred<Unit>()
                    val sseReady = CompletableDeferred<Unit>()
                    val disconnected = CompletableDeferred<Unit>()
                    val monitor = launch {
                        monitorCloudAuthRevocations(peer.bus, namespace, 60_000, reverifyConnections = {
                            if (!reader.isTokenActive(agent.record.tokenId)) disconnected.complete(Unit)
                            wsReady.complete(Unit)
                        }) {
                            subscriptions.reverifyActive()
                            sseReady.complete(Unit)
                        }
                    }
                    try {
                        withTimeout(4.seconds) {
                            wsReady.await()
                            sseReady.await()
                        }
                        if (publish) {
                            withTimeout(3.seconds) {
                                assertTrue(writer.revokeBrowserSession(session))
                                assertEquals(BusinessSubscriptionEnd.Revoked, browserLease.ended.await().reason)
                                assertFalse(deviceLease.ended.isCompleted)
                                assertTrue(writer.revokeToken(deviceId))
                                assertEquals(BusinessSubscriptionEnd.Revoked, deviceLease.ended.await().reason)
                                assertFalse(disconnected.isCompleted)
                                assertTrue(writer.revokeEnvironment(environment))
                                disconnected.await()
                            }
                        } else {
                            assertTrue(writer.revokeEnvironment(environment))
                            withTimeout(16.seconds) {
                                withTimeout(6.seconds) { disconnected.await() }
                                assertEquals(BusinessSubscriptionEnd.Revoked, browserLease.ended.await().reason)
                                assertEquals(BusinessSubscriptionEnd.Revoked, deviceLease.ended.await().reason)
                            }
                        }
                    } finally {
                        monitor.cancelAndJoin()
                    }
                    assertEquals(0, peer.bus.activeSubscriberCount)
                }
            }
        }
        assertEquals(0, subscriptions.snapshot().pending)
    }
}
