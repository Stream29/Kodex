@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.OsPlatform
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock

val cloudRemoteDispatchIntegrationTestOwnerDirectory by testSuite(compartment = { CloudStorageConcurrentCompartment }) {
    test("a missed takeover hint cannot keep an old generation alive or let it delete its successor") {
        withIsolatedCloudStorage(prefix = "envowner") { lease ->
            val id = EnvironmentId("shared")
            val offline = EnvironmentId("offline")
            val pg = CloudEnvironmentRepository(lease.database, Clock.System)
            val replica = CloudEnvironmentRepository(lease.database, Clock.System)
            pg.upsertEnvironment(id, "shared", OsPlatform.Linux, "host")
            pg.upsertEnvironment(offline, "offline", OsPlatform.Linux, "other")
            val a = EnvironmentOwnerDirectory(lease.redis, lease.commandAdmissionNamespace, 40_000L)
            val b = EnvironmentOwnerDirectory(lease.redis, lease.commandAdmissionNamespace, 40_000L)
            val original = EnvironmentOwner(checkNotNull(pg.nextConnectionGeneration(id)), "A", "/srv/old")
            assertTrue(a.claim(id, original))
            var successor: EnvironmentOwner? = null
            try {
                val ids = replica.listEnvironments().map { it.environmentId }
                assertEquals(mapOf(id to original), b.snapshot(ids))
                val concurrent = coroutineScope {
                    listOf(pg, replica).map { repository ->
                        async(lease.database.ioDispatcher) { checkNotNull(repository.nextConnectionGeneration(id)) }
                    }.awaitAll().sorted()
                }
                assertEquals(listOf(ConnectionGeneration(2), ConnectionGeneration(3)), concurrent)
                val latest = EnvironmentOwner(concurrent.last(), "B", "/srv/new")
                successor = latest
                assertFalse(b.claim(id, latest))
                // No Pub/Sub message: the old owner's conditional PG heartbeat still fails.
                assertFalse(pg.updateEnvironmentHeartbeat(id, Clock.System.now(), original.generation))
                assertFalse(pg.isCurrentGeneration(id, original.generation))
                assertTrue(a.release(id, original))
                assertTrue(b.claim(id, latest))
                assertFalse(a.renew(id, original))
                assertFalse(a.release(id, original))
                assertTrue(b.renew(id, latest))
                assertTrue(replica.updateEnvironmentHeartbeat(id, Clock.System.now(), latest.generation))
                assertEquals(latest, a.current(id))
                assertTrue(b.release(id, latest))
                assertNull(a.current(id))
                assertFalse(b.renew(id, latest))
            } finally {
                withContext(NonCancellable) {
                    successor?.let { b.release(id, it) }
                    a.release(id, original)
                }
            }
        }
    }
}
