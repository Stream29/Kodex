package io.github.stream29.kodex.agentstorage.postgres.eventrouter

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.postgres.withIsolatedPostgresDatabaseSuspend
import io.github.stream29.kodex.scheduler.postgres.schedulerDeadLetterChannel
import io.github.stream29.kodex.scheduler.postgres.schedulerWakeupChannel
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import java.sql.Connection
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private fun Connection.listeningChannels(): Set<String> = createStatement().use { stmt ->
    stmt.executeQuery("SELECT * FROM pg_listening_channels()").use { rs ->
        buildSet { while (rs.next()) add(rs.getString(1)) }
    }
}

val postgresListenHubTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("PostgresListenHub multiplexes all 6 channels on a single JDBC connection and UNLISTENs cleanly on close") {
        withIsolatedPostgresDatabaseSuspend(maxPoolSize = 4) { db ->
            val schema = db.config.schema
            val expectedChannels = allSharedListenChannels(schema).toSet()
            assertEquals(6, expectedChannels.size)

            coroutineScope {
                val hub = PostgresListenHub(
                    database = db,
                    scope = this,
                    reconnectDelay = 100.milliseconds,
                    pollFallbackInterval = 200.milliseconds,
                )
                try {
                    withTimeout(5.seconds) {
                        hub.status.first { it == PostgresListenStatus.Listening }
                    }

                    // Exactly 1 active Hikari connection is borrowed for all 6 channels.
                    assertEquals(1, db.appDataSource.hikariPoolMXBean.activeConnections)

                    // Subscribe before NOTIFY (UNDISPATCHED enters SharedFlow.collect immediately) and verify per-topic dispatch.
                    suspend fun assertChannelPulse(channel: String, awaitFlow: suspend () -> Unit) {
                        val waiter = async(start = CoroutineStart.UNDISPATCHED) { awaitFlow() }
                        db.transaction { pgNotifyChannel(channel) }
                        withTimeout(5.seconds) { waiter.await() }
                    }

                    assertChannelPulse(schedulerWakeupChannel(schema)) { hub.schedulerWakeups.first() }
                    assertChannelPulse(outboxReadyChannel(schema)) { hub.outboxWakeups.first() }
                    assertChannelPulse(dynamicEventsChannel(schema)) { hub.dynamicEventWakeups.first() }
                    assertChannelPulse(schedulesChangedChannel(schema)) { hub.scheduleWakeups.first() }
                    assertChannelPulse(sessionCatalogChannel(schema)) { hub.catalogWakeups.first() }

                    // schedulerDeadLetterChannel wakes BOTH schedulerDeadLetters and schedulerWakeups.
                    val deadWaiter = async(start = CoroutineStart.UNDISPATCHED) { hub.schedulerDeadLetters.first() }
                    val wakeWaiter = async(start = CoroutineStart.UNDISPATCHED) { hub.schedulerWakeups.first() }
                    db.transaction { pgNotifyChannel(schedulerDeadLetterChannel(schema)) }
                    withTimeout(5.seconds) {
                        deadWaiter.await()
                        wakeWaiter.await()
                    }
                    // Still borrowing only the single multiplexed LISTEN connection.
                    assertEquals(1, db.appDataSource.hikariPoolMXBean.activeConnections)
                } finally {
                    hub.closeAndJoin()
                }
                assertEquals(PostgresListenStatus.Stopped, hub.status.value)
            }

            // After closeAndJoin, zero connections remain borrowed and no pooled slot retains a LISTEN subscription.
            assertEquals(0, db.appDataSource.hikariPoolMXBean.activeConnections)
            val borrowed = mutableListOf<Connection>()
            try {
                repeat(db.appDataSource.maximumPoolSize) { borrowed += db.jdbcDataSource.connection }
                for (conn in borrowed) {
                    assertEquals(emptySet(), conn.listeningChannels(), "Pooled connection retained LISTEN after hub close")
                }
            } finally {
                borrowed.asReversed().forEach(Connection::close)
            }
        }
    }

    test("PostgresListenHub degrades to Polling on small pools (<= 2) with zero borrowed connections") {
        withIsolatedPostgresDatabaseSuspend(maxPoolSize = 2) { db ->
            coroutineScope {
                val hub = PostgresListenHub(
                    database = db,
                    scope = this,
                    pollFallbackInterval = 80.milliseconds,
                )
                try {
                    withTimeout(5.seconds) {
                        hub.status.first { it == PostgresListenStatus.Polling }
                    }
                    assertEquals(0, db.appDataSource.hikariPoolMXBean.activeConnections)
                    // Periodic fallback pulses still drive every topic.
                    withTimeout(5.seconds) { hub.dynamicEventWakeups.first() }
                    withTimeout(5.seconds) { hub.outboxWakeups.first() }
                    assertEquals(0, db.appDataSource.hikariPoolMXBean.activeConnections)
                } finally {
                    hub.closeAndJoin()
                }
                assertEquals(PostgresListenStatus.Stopped, hub.status.value)
            }
            assertEquals(0, db.appDataSource.hikariPoolMXBean.activeConnections)
        }
    }
}
