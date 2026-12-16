@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.TokenRole
import org.jetbrains.exposed.v1.jdbc.select
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

val cloudDeviceAuthTestTokenStore by testSuite(compartment = { CloudStorageConcurrentCompartment }) {
    val adminPool = testFixture { openCloudPostgresAdminPool() } closeWith { closeAsync() }

    test("revoking an unregistered environment revokes both enrolled tokens without inventing a host") {
        withIsolatedAuthDatabase(adminPool()) { db ->
            val store = PostgresDeviceTokenStore(db)
            val id = EnvironmentId("pending-host")
            val (agent, client) = store.createEnrolledEnvironmentTokens(id, "Pending")
            val session = store.createBrowserSession(client.record.tokenId, 3600)
            val (changed, revoked) = store.revokeEnvironmentAndCollectTokenIds(id)
            assertTrue(changed)
            assertEquals(setOf(agent.record.tokenId, client.record.tokenId), revoked.toSet())
            assertNull(store.getEnvironment(id))
            assertNull(store.verifyBrowserSession(session))
            assertTrue(assertNotNull(store.verifyTokenContext(agent.plaintextToken)).revoked)
            assertFalse(store.revokeEnvironment(id))
            assertEquals(1, store.pruneExpiredBrowserSessions())
        }
    }

    test("independent stores share token and session touch intervals and leave expiry to background cleanup") {
        withIsolatedAuthDatabase(adminPool()) { db ->
            val start = Instant.parse("2026-12-01T12:00:00Z")
            var time = start
            val clock = object : Clock { override fun now(): Instant = time }
            val first = PostgresDeviceTokenStore(db, clock)
            val second = PostgresDeviceTokenStore(db, clock)
            val token = first.createToken("frontend")
            val session = first.createBrowserSession(token.record.tokenId, 90)
            first.createToken("temporary", TokenRole.AgentCli, expiresAt = start + 90.seconds)
            fun seenAt() = db.transaction {
                CloudBrowserSessionsTable.select(CloudBrowserSessionsTable.lastSeenAt)
                    .single()[CloudBrowserSessionsTable.lastSeenAt]
            }
            assertNotNull(first.verifyTokenContext(token.plaintextToken))
            time += 59.seconds
            assertNotNull(second.verifyBrowserSession(session))
            assertEquals(start, first.listTokens().single().lastUsedAt)
            assertEquals(start, seenAt())
            time += 1.seconds
            assertNotNull(second.verifyBrowserSession(session))
            assertEquals(time, first.listTokens().single().lastUsedAt)
            assertEquals(time, seenAt())
            time += 30.seconds
            assertNull(first.verifyBrowserSession(session))
            assertEquals(start + 60.seconds, seenAt())
            CloudAuthTokenStore(db, clock, DefaultTokenTouchMinIntervalMillis).pruneExpiredRows()
            assertEquals(0, first.pruneExpiredBrowserSessions())
            val ids = db.transaction {
                CloudDeviceTokensTable.select(CloudDeviceTokensTable.tokenId).map { it[CloudDeviceTokensTable.tokenId] }
            }
            assertEquals(listOf(token.record.tokenId), ids)
        }
    }
}
