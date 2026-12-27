package io.github.stream29.kodex.eventbus.postgres

import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.scheduler.postgres.CommitHint
import java.security.MessageDigest
import java.util.HexFormat

private fun routingHash(value: String): String =
    HexFormat.of().formatHex(
        MessageDigest.getInstance("SHA-256").digest(value.encodeToByteArray()),
    ).take(24)

public data object OutboxReady : CommitHint

/** A routing hint only. Every consumer must still read its own tenant's ledger. */
public fun pendingEventKey(tenantId: TenantId, eventId: String): String =
    "${routingHash(tenantId.value)}:${routingHash(eventId)}"
