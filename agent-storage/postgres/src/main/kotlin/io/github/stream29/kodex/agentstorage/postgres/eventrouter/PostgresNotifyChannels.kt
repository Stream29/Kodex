package io.github.stream29.kodex.agentstorage.postgres.eventrouter

import io.github.stream29.kodex.scheduler.postgres.schedulerDeadLetterChannel
import io.github.stream29.kodex.scheduler.postgres.schedulerWakeupChannel
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.security.MessageDigest
import java.sql.Connection
import java.util.HexFormat

private fun schemaHash(schema: String): String =
    HexFormat.of().formatHex(
        MessageDigest.getInstance("SHA-256").digest(schema.encodeToByteArray()),
    ).take(24)

/** Schema-scoped `NOTIFY` channel for committed `pg_wakeup_outbox` rows. */
public fun outboxReadyChannel(schema: String): String =
    "kodex_outbox_ready_${schemaHash(schema)}"

/** Schema-scoped `NOTIFY` channel for occurred or retired `dynamic_events` / resolved waits. */
public fun dynamicEventsChannel(schema: String): String =
    "kodex_events_${schemaHash(schema)}"

/** Schema-scoped `NOTIFY` channel for `schedules` mutations (`changesNonce` invalidation). */
public fun schedulesChangedChannel(schema: String): String =
    "kodex_schedules_${schemaHash(schema)}"

/** Schema-scoped `NOTIFY` channel for `sessions` / catalog invalidations. */
public fun sessionCatalogChannel(schema: String): String =
    "kodex_catalog_${schemaHash(schema)}"

internal fun allSharedListenChannels(schema: String): List<String> = listOf(
    schedulerWakeupChannel(schema),
    schedulerDeadLetterChannel(schema),
    outboxReadyChannel(schema),
    dynamicEventsChannel(schema),
    schedulesChangedChannel(schema),
    sessionCatalogChannel(schema),
)

internal fun Connection.pgNotifyChannel(channel: String) {
    prepareStatement("SELECT pg_catalog.pg_notify(?, '')").use { stmt ->
        stmt.setString(1, channel)
        stmt.executeQuery().close()
    }
}

public fun JdbcTransaction.pgNotifyChannel(channel: String) {
    (connection.connection as Connection).pgNotifyChannel(channel)
}
