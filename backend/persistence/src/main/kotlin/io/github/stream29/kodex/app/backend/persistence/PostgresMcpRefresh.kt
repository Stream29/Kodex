package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.mcp.cloud.McpServerRef
import io.github.stream29.kodex.mcp.contract.McpOAuthConfiguration.Initialized
import io.github.stream29.kodex.mcp.contract.McpRefreshCoordinator
import io.github.stream29.kodex.utils.coroutines.StorageHandoff
import io.github.stream29.kodex.utils.coroutines.StorageHandoffObserver
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction

private const val RefreshLeaseDuration: String = "2 minutes"
private const val RefreshRetentionDays: String = "36500 days"
private const val RefreshCommittedRetention: String = "5 minutes"
private const val RefreshFailedRetention: String = "5 seconds"

/** A claim is consumed in the transaction that replaces the old credentials. */
internal class RefreshClaim(
    val server: McpServerRef,
    private val id: String,
    private val claimContextJson: String,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<RefreshClaim>

    var persisted = false

    fun finishCommitted(tx: JdbcTransaction): Boolean = finish(tx, "COMMITTED", RefreshCommittedRetention)
    fun finishFailed(tx: JdbcTransaction): Boolean = finish(tx, "FAILED", RefreshFailedRetention)
    fun finishUnknown(tx: JdbcTransaction): Boolean = finish(tx, "UNKNOWN", RefreshRetentionDays)

    private fun finish(tx: JdbcTransaction, status: String, retention: String): Boolean = tx.statement(
        """WITH locked AS (
               SELECT attempt_id, expires_at, next_poll_at FROM cloud_oauth_attempts
               WHERE $oauthOwnerSql AND attempt_id = ? AND status = 'EXCHANGING' AND context_json = ? FOR UPDATE
           )
           UPDATE cloud_oauth_attempts AS a
           SET status = ?, next_poll_at = NULL, updated_at = clock_timestamp(),
               expires_at = clock_timestamp() + ?::interval
           FROM locked
           WHERE a.attempt_id = locked.attempt_id
             AND (? <> 'COMMITTED' OR COALESCE(locked.next_poll_at, locked.expires_at) > clock_timestamp())""",
        *server.owner.oauthArgs, id, claimContextJson, status, retention, status,
    ) { it.executeUpdate() == 1 }
}

public class PostgresMcpRefresh internal constructor(private val settings: PostgresMcpServerStore) : McpRefreshCoordinator {
    /** Optional observer notified whenever the coordinator transitions or observes an UNKNOWN refresh outcome. */
    @Volatile
    public var onUnknownOutcome: ((String) -> Unit)? = null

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
        val server = settings.runtimeRef(name) ?: return null
        val id = refreshId(server.serverId, old, server)
        val preCheck = credential(server)
        if (preCheck != old) return preCheck

        val channel = "${settings.channel}:$id"
        val claim = claim(server, old, id) ?: return awaitResult(server, old, id, channel)
        val parentHandoffObserver = currentCoroutineContext()[StorageHandoffObserver]
        val handoffObserver = StorageHandoffObserver()
        var enteredExchange = false
        var settled = false
        try {
            // A late request can carry a credential whose previous claim has already aged out.
            val result = withContext(handoffObserver) {
                val latest = credential(server)
                if (latest != old) {
                    latest
                } else {
                    enteredExchange = true
                    withContext(claim) { exchangeAndSave() }
                }
            }
            if (handoffObserver.observed) {
                settled = true
                throw StorageHandoff()
            }
            if (claim.persisted) {
                settled = true
                return result
            }
            return when (val outcome = withContext(handoffObserver) { reconcileUnpersisted(old, claim, enteredExchange) }) {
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
        } catch (handoff: StorageHandoff) {
            settled = true
            parentHandoffObserver?.markObserved()
            throw handoff
        } catch (failure: Throwable) {
            if (handoffObserver.observed) {
                settled = true
                parentHandoffObserver?.markObserved()
                throw StorageHandoff()
            }
            if (settled) {
                throw failure
            }
            val outcome = try {
                withContext(handoffObserver) { reconcileUnpersisted(old, claim, enteredExchange) }
            } catch (reconcileCancelled: CancellationException) {
                throw reconcileCancelled
            } catch (reconcileHandoff: StorageHandoff) {
                settled = true
                parentHandoffObserver?.markObserved()
                throw reconcileHandoff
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
            if (handoffObserver.observed) {
                parentHandoffObserver?.markObserved()
            }
            withContext(NonCancellable) {
                if (!claim.persisted && !settled && !handoffObserver.observed) {
                    runCatching { reconcileUnpersisted(old, claim, enteredExchange) }
                }
                settings.signal(channel, "changed")
            }
        }
    }

    private suspend fun reconcileUnpersisted(
        old: Initialized,
        claim: RefreshClaim,
        enteredExchange: Boolean,
    ): ReconciledOutcome = settings.database.suspendTransaction {
        val persisted = mcpById(claim.server.owner, claim.server.serverId, lock = true)?.http?.oauth as? Initialized
        when {
            persisted == null -> {
                claim.finishFailed(this)
                ReconciledOutcome.LoggedOutOrDeleted
            }
            persisted != old -> {
                claim.finishCommitted(this)
                ReconciledOutcome.Reuse(persisted)
            }
            else -> {
                if (enteredExchange) claim.finishUnknown(this) else claim.finishFailed(this)
                ReconciledOutcome.StillOld
            }
        }
    }

    private suspend fun credential(server: McpServerRef): Initialized? = settings.database.suspendTransaction {
        mcpById(server.owner, server.serverId, requireActiveTenant = true)?.http?.oauth as? Initialized
    }

    private suspend fun claim(server: McpServerRef, old: Initialized, id: String): RefreshClaim? {
        val claimContextJson = """{"claim":"${UUID.randomUUID()}"}"""
        return settings.database.suspendTransaction {
            val current = mcpById(server.owner, server.serverId, lock = true, requireActiveTenant = true)
            if (current?.http?.oauth != old) return@suspendTransaction null
            statement(
                """DELETE FROM cloud_oauth_attempts WHERE $oauthOwnerSql AND attempt_id LIKE 'refresh:%'
                     AND attempt_id NOT LIKE 'refresh:provider:%' AND expires_at <= clock_timestamp()""",
                *server.owner.oauthArgs,
            ) { it.executeUpdate() }
            // Offline v21 migration assigned ownership but retained the old name-based claim IDs.
            statement(
                "UPDATE cloud_oauth_attempts SET attempt_id=? WHERE $oauthOwnerSql AND attempt_id=?",
                id, *server.owner.oauthArgs, refreshId(server.name, old),
            ) { it.executeUpdate() }
            statement(
                """INSERT INTO cloud_oauth_attempts(owner_kind,tenant_id,user_id,attempt_id, target_json, context_json, status, next_poll_at, expires_at, updated_at)
                   VALUES (?, ?, ?, ?, '{}', ?, 'EXCHANGING',
                           clock_timestamp() + interval '$RefreshLeaseDuration',
                           clock_timestamp() + interval '$RefreshRetentionDays',
                           clock_timestamp())
                   ON CONFLICT (attempt_id) DO NOTHING RETURNING attempt_id""",
                *server.owner.oauthArgs, id, claimContextJson,
            ) { statement ->
                statement.executeQuery().use { if (it.next()) RefreshClaim(server, id, claimContextJson) else null }
            }
        }
    }

    private suspend fun readWaitSnapshot(server: McpServerRef, id: String): WaitSnapshot =
        settings.database.suspendTransaction {
            val row = statement(
                """SELECT status, context_json,
                          expires_at <= clock_timestamp(),
                          COALESCE(next_poll_at, expires_at) <= clock_timestamp()
                   FROM cloud_oauth_attempts
                   WHERE $oauthOwnerSql AND attempt_id = ?""", *server.owner.oauthArgs, id,
            ) { statement ->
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
            val latest = mcpById(server.owner, server.serverId, requireActiveTenant = true)?.http?.oauth as? Initialized
            WaitSnapshot(row, latest)
        }

    private suspend fun settleExpiredLease(
        server: McpServerRef,
        old: Initialized,
        id: String,
        expectedContextJson: String,
        channel: String,
    ): Initialized? {
        val (persisted, transitioned) = settings.database.suspendTransaction {
            val current = mcpById(server.owner, server.serverId, lock = true)?.http?.oauth as? Initialized
            if (current != old) return@suspendTransaction current to false
            val updated = statement(
                """WITH locked AS (
                       SELECT attempt_id, expires_at, next_poll_at
                       FROM cloud_oauth_attempts
                       WHERE $oauthOwnerSql AND attempt_id = ? AND status = 'EXCHANGING' AND context_json = ?
                       FOR UPDATE
                   )
                   UPDATE cloud_oauth_attempts AS a
                   SET status = 'UNKNOWN', next_poll_at = NULL, updated_at = clock_timestamp(),
                       expires_at = clock_timestamp() + interval '$RefreshRetentionDays'
                   FROM locked
                   WHERE a.attempt_id = locked.attempt_id
                     AND COALESCE(locked.next_poll_at, locked.expires_at) <= clock_timestamp()""",
                *server.owner.oauthArgs, id, expectedContextJson,
            ) { statement ->
                statement.executeUpdate() == 1
            }
            current to updated
        }
        if (persisted != old) {
            if (transitioned) {
                withContext(NonCancellable) { settings.signal(channel, "changed") }
            }
            return persisted
        }
        // Record unknown outcome unconditionally for BOTH the CAS winner and losing waiters
        // before signaling or throwing so no observer reports zero unknown responsibility (P1-4).
        onUnknownOutcome?.invoke("mcp_oauth_refresh_lease_expired_unknown")
        if (transitioned) {
            withContext(NonCancellable) { settings.signal(channel, "changed") }
        }
        error("MCP refresh lease expired with unknown outcome; automatic replay is disabled until credentials change or you reauthorize.")
    }

    private suspend fun awaitResult(
        server: McpServerRef,
        old: Initialized,
        id: String,
        channel: String,
    ): Initialized? {
        var observedClaim: String? = null

        suspend fun evaluate(): Pair<Boolean, Initialized?> {
            val snapshot = readWaitSnapshot(server, id)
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
                        false to settleExpiredLease(server, old, id, row.contextJson, channel)
                    } else {
                        if (observedClaim == null) observedClaim = row.contextJson
                        true to null
                    }
                }
                "COMMITTED" -> error("MCP refresh was marked committed, but persisted credentials did not change.")
                "FAILED" -> error("MCP refresh failed before token exchange; retry the operation.")
                "UNKNOWN" -> {
                    onUnknownOutcome?.invoke("mcp_oauth_refresh_coordinator_unknown")
                    error("MCP refresh outcome is unknown; automatic replay is disabled until credentials change or you reauthorize.")
                }
                else -> error("MCP refresh entered unexpected state '${row.status}'.")
            }
        }

        val initial = evaluate()
        if (!initial.first) return initial.second
        return settings.bus.withSubscription(channel, capacity = 1) { events ->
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

private fun refreshId(name: String, old: Initialized, server: McpServerRef? = null): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val scope = server?.owner?.oauthArgs?.map { it.orEmpty() }.orEmpty()
    for (field in scope + listOf(name, old.resolvedTokenEndpoint, checkNotNull(old.client.clientId),
        old.accessToken.value, checkNotNull(old.refreshToken).value)) {
        val bytes = field.encodeToByteArray()
        digest.update("${bytes.size}:".encodeToByteArray())
        digest.update(bytes)
    }
    return "refresh:${HexFormat.of().formatHex(digest.digest())}"
}
