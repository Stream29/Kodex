package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.mcp.contract.McpOAuthConfiguration.Initialized
import io.github.stream29.kodex.mcp.contract.McpRefreshCoordinator
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration.StreamableHttp
import io.github.stream29.kodex.rpc.models.BackendSettings
import java.security.MessageDigest
import java.sql.Connection
import java.util.HexFormat
import java.util.UUID
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json

private const val RefreshLeaseDuration: String = "2 minutes"
private const val RefreshRetentionDays: String = "36500 days"
private const val RefreshCommittedRetention: String = "5 minutes"
private const val RefreshFailedRetention: String = "5 seconds"

private val refreshSettingsJson = Json { encodeDefaults = true }

/** A claim is consumed in the transaction that replaces the old credentials. */
internal class RefreshClaim(
    private val id: String,
    private val claimContextJson: String,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<RefreshClaim>

    var persisted = false

    fun finish(jdbc: Connection, committed: Boolean): Boolean =
        if (committed) finishCommitted(jdbc) else finishFailed(jdbc)

    fun finishCommitted(jdbc: Connection): Boolean = jdbc.prepareStatement(
        """WITH locked AS (
               SELECT attempt_id, expires_at, next_poll_at FROM cloud_oauth_attempts
               WHERE attempt_id = ? AND status = 'EXCHANGING' AND context_json = ? FOR UPDATE
           )
           UPDATE cloud_oauth_attempts AS a
           SET status = 'COMMITTED', next_poll_at = NULL, updated_at = clock_timestamp(),
               expires_at = clock_timestamp() + interval '$RefreshCommittedRetention'
           FROM locked
           WHERE a.attempt_id = locked.attempt_id
             AND COALESCE(locked.next_poll_at, locked.expires_at) > clock_timestamp()""",
    ).use {
        it.setString(1, id)
        it.setString(2, claimContextJson)
        it.executeUpdate() == 1
    }

    fun finishFailed(jdbc: Connection): Boolean = jdbc.prepareStatement(
        """WITH locked AS (
               SELECT attempt_id FROM cloud_oauth_attempts
               WHERE attempt_id = ? AND status = 'EXCHANGING' AND context_json = ? FOR UPDATE
           )
           UPDATE cloud_oauth_attempts AS a
           SET status = 'FAILED', next_poll_at = NULL, updated_at = clock_timestamp(),
               expires_at = clock_timestamp() + interval '$RefreshFailedRetention'
           FROM locked
           WHERE a.attempt_id = locked.attempt_id""",
    ).use {
        it.setString(1, id)
        it.setString(2, claimContextJson)
        it.executeUpdate() == 1
    }

    fun finishUnknown(jdbc: Connection): Boolean = jdbc.prepareStatement(
        """WITH locked AS (
               SELECT attempt_id FROM cloud_oauth_attempts
               WHERE attempt_id = ? AND status = 'EXCHANGING' AND context_json = ? FOR UPDATE
           )
           UPDATE cloud_oauth_attempts AS a
           SET status = 'UNKNOWN', next_poll_at = NULL, updated_at = clock_timestamp(),
               expires_at = clock_timestamp() + interval '$RefreshRetentionDays'
           FROM locked
           WHERE a.attempt_id = locked.attempt_id""",
    ).use {
        it.setString(1, id)
        it.setString(2, claimContextJson)
        it.executeUpdate() == 1
    }
}

public class PostgresMcpRefresh internal constructor(private val settings: SettingsRows) : McpRefreshCoordinator {
    private sealed interface ReconciledOutcome {
        data class Reuse(val credentials: Initialized) : ReconciledOutcome
        data object LoggedOutOrDeleted : ReconciledOutcome
        data object StillOld : ReconciledOutcome
    }

    private data class RefreshRowSnapshot(
        val status: String,
        val contextJson: String,
        val expired: Boolean,
        val leaseExpired: Boolean,
    )

    private data class WaitSnapshot(
        val row: RefreshRowSnapshot?,
        val latest: Initialized?,
    )

    override suspend fun coordinate(
        name: String,
        old: Initialized,
        exchangeAndSave: suspend () -> Initialized?,
    ): Initialized? {
        val id = refreshId(name, old)
        val preCheck = credential(name)
        if (preCheck != old) return preCheck

        val channel = "${settings.channel}:$id"
        val claim = claim(id) ?: return awaitResult(name, old, id, channel)
        var enteredExchange = false
        var settled = false
        try {
            // A late request can carry a credential whose previous claim has already aged out.
            val latest = credential(name)
            val result = if (latest != old) {
                latest
            } else {
                enteredExchange = true
                withContext(claim) { exchangeAndSave() }
            }
            if (claim.persisted) {
                settled = true
                return result
            }
            return when (val outcome = reconcileUnpersisted(name, old, claim, enteredExchange)) {
                is ReconciledOutcome.Reuse -> {
                    settled = true
                    outcome.credentials
                }
                ReconciledOutcome.LoggedOutOrDeleted -> {
                    settled = true
                    null
                }
                ReconciledOutcome.StillOld -> {
                    settled = true
                    error(
                        if (enteredExchange) {
                            "MCP refresh did not persist new credentials; refresh outcome is unknown and will not be automatically replayed."
                        } else {
                            "MCP refresh did not persist new credentials."
                        },
                    )
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            if (settled) throw failure
            val outcome = try {
                reconcileUnpersisted(name, old, claim, enteredExchange)
            } catch (reconcileCancelled: CancellationException) {
                throw reconcileCancelled
            } catch (reconcileFailure: Throwable) {
                failure.addSuppressed(reconcileFailure)
                throw failure
            }
            settled = true
            return when (outcome) {
                is ReconciledOutcome.Reuse -> outcome.credentials
                ReconciledOutcome.LoggedOutOrDeleted -> null
                ReconciledOutcome.StillOld -> throw failure
            }
        } finally {
            withContext(NonCancellable) {
                if (!claim.persisted && !settled) {
                    runCatching { reconcileUnpersisted(name, old, claim, enteredExchange) }
                }
                settings.signal(channel, "changed")
            }
        }
    }

    private suspend fun reconcileUnpersisted(
        name: String,
        old: Initialized,
        claim: RefreshClaim,
        enteredExchange: Boolean,
    ): ReconciledOutcome = settings.database.suspendTransaction {
        val jdbc = connection.connection as Connection
        // Fixed lock order across tables: cloud_settings -> cloud_oauth_attempts.
        val persisted = lockMcpServer(name)?.oauth as? Initialized
        when {
            persisted == null -> {
                claim.finishFailed(jdbc)
                ReconciledOutcome.LoggedOutOrDeleted
            }
            persisted != old -> {
                claim.finishCommitted(jdbc)
                ReconciledOutcome.Reuse(persisted)
            }
            else -> {
                if (enteredExchange) claim.finishUnknown(jdbc) else claim.finishFailed(jdbc)
                ReconciledOutcome.StillOld
            }
        }
    }

    private suspend fun credential(name: String): Initialized? =
        (settings.read()?.backend?.mcpServers?.get(name) as? StreamableHttp)?.oauth as? Initialized

    private suspend fun claim(id: String): RefreshClaim? {
        val claimContextJson = """{"claim":"${UUID.randomUUID()}"}"""
        return settings.database.suspendTransaction {
            val jdbc = connection.connection as Connection
            jdbc.createStatement().use {
                it.executeUpdate(
                    """DELETE FROM cloud_oauth_attempts
                       WHERE attempt_id LIKE 'refresh:%'
                         AND attempt_id NOT LIKE 'refresh:provider:%'
                         AND expires_at <= clock_timestamp()""",
                )
            }
            jdbc.prepareStatement(
                """INSERT INTO cloud_oauth_attempts(attempt_id, target_json, context_json, status, next_poll_at, expires_at, updated_at)
                   VALUES (?, '{}', ?, 'EXCHANGING',
                           clock_timestamp() + interval '$RefreshLeaseDuration',
                           clock_timestamp() + interval '$RefreshRetentionDays',
                           clock_timestamp())
                   ON CONFLICT (attempt_id) DO NOTHING RETURNING attempt_id""",
            ).use { statement ->
                statement.setString(1, id)
                statement.setString(2, claimContextJson)
                statement.executeQuery().use { if (it.next()) RefreshClaim(id, claimContextJson) else null }
            }
        }
    }

    private suspend fun readWaitSnapshot(name: String, id: String): WaitSnapshot =
        settings.database.suspendTransaction {
            val jdbc = connection.connection as Connection
            val row = jdbc.prepareStatement(
                """SELECT status, context_json,
                          expires_at <= clock_timestamp(),
                          COALESCE(next_poll_at, expires_at) <= clock_timestamp()
                   FROM cloud_oauth_attempts
                   WHERE attempt_id = ?""",
            ).use { statement ->
                statement.setString(1, id)
                statement.executeQuery().use { rs ->
                    if (rs.next()) {
                        RefreshRowSnapshot(
                            status = rs.getString(1),
                            contextJson = rs.getString(2),
                            expired = rs.getBoolean(3),
                            leaseExpired = rs.getBoolean(4),
                        )
                    } else {
                        null
                    }
                }
            }
            val latest = jdbc.prepareStatement(
                "SELECT backend_json FROM cloud_settings WHERE singleton_key = 1",
            ).use { statement ->
                statement.executeQuery().use { rs ->
                    if (!rs.next()) null
                    else (refreshSettingsJson.decodeFromString<BackendSettings>(rs.getString(1))
                        .mcpServers[name] as? StreamableHttp)?.oauth as? Initialized
                }
            }
            WaitSnapshot(row, latest)
        }

    private suspend fun settleExpiredLease(
        name: String,
        old: Initialized,
        id: String,
        expectedContextJson: String,
        channel: String,
    ): Initialized? {
        val (persisted, transitioned) = settings.database.suspendTransaction {
            val jdbc = connection.connection as Connection
            // Fixed lock order across tables: cloud_settings -> cloud_oauth_attempts.
            val current = lockMcpServer(name)?.oauth as? Initialized
            if (current != old) return@suspendTransaction current to false
            val updated = jdbc.prepareStatement(
                """WITH locked AS (
                       SELECT attempt_id, expires_at, next_poll_at
                       FROM cloud_oauth_attempts
                       WHERE attempt_id = ? AND status = 'EXCHANGING' AND context_json = ?
                       FOR UPDATE
                   )
                   UPDATE cloud_oauth_attempts AS a
                   SET status = 'UNKNOWN', next_poll_at = NULL, updated_at = clock_timestamp(),
                       expires_at = clock_timestamp() + interval '$RefreshRetentionDays'
                   FROM locked
                   WHERE a.attempt_id = locked.attempt_id
                     AND COALESCE(locked.next_poll_at, locked.expires_at) <= clock_timestamp()""",
            ).use { statement ->
                statement.setString(1, id)
                statement.setString(2, expectedContextJson)
                statement.executeUpdate() == 1
            }
            current to updated
        }
        if (transitioned) {
            withContext(NonCancellable) { settings.signal(channel, "changed") }
        }
        if (persisted != old) return persisted
        error("MCP refresh lease expired with unknown outcome; automatic replay is disabled until credentials change or you reauthorize.")
    }

    private suspend fun awaitResult(
        name: String,
        old: Initialized,
        id: String,
        channel: String,
    ): Initialized? {
        var observedClaim: String? = null

        suspend fun evaluate(): Pair<Boolean, Initialized?> {
            val snapshot = readWaitSnapshot(name, id)
            if (snapshot.latest != old) return false to snapshot.latest
            val row = snapshot.row
            if (row == null || row.expired) {
                error("MCP refresh attempt ended without updating credentials.")
            }
            val boundClaim = observedClaim
            if (boundClaim != null && row.contextJson != boundClaim) {
                error("MCP refresh attempt was superseded before updating credentials.")
            }
            return when (row.status) {
                "EXCHANGING" -> {
                    if (row.leaseExpired) {
                        false to settleExpiredLease(name, old, id, row.contextJson, channel)
                    } else {
                        if (observedClaim == null) observedClaim = row.contextJson
                        true to null
                    }
                }
                "COMMITTED" -> error("MCP refresh was marked committed, but persisted credentials did not change.")
                "FAILED" -> error("MCP refresh failed before token exchange; retry the operation.")
                "UNKNOWN" -> error("MCP refresh outcome is unknown; automatic replay is disabled until credentials change or you reauthorize.")
                else -> error("MCP refresh entered unexpected state '${row.status}'.")
            }
        }

        val initial = evaluate()
        if (!initial.first) return initial.second
        val bus = checkNotNull(settings.bus) { "MCP refresh requires shared notifications." }
        return bus.withSubscription(channel, capacity = 1) { events ->
            // Re-read after SUBSCRIBE so a commit or failure between initial read and registration cannot be lost.
            var state = evaluate()
            while (state.first) {
                withTimeoutOrNull(5.seconds) { events.receive() }
                state = evaluate()
            }
            state.second
        }
    }
}

private fun refreshId(name: String, old: Initialized): String {
    val digest = MessageDigest.getInstance("SHA-256")
    for (field in listOf(name, old.resolvedTokenEndpoint, checkNotNull(old.client.clientId),
        old.accessToken.value, checkNotNull(old.refreshToken).value)) {
        val bytes = field.encodeToByteArray()
        digest.update("${bytes.size}:".encodeToByteArray())
        digest.update(bytes)
    }
    return "refresh:${HexFormat.of().formatHex(digest.digest())}"
}
