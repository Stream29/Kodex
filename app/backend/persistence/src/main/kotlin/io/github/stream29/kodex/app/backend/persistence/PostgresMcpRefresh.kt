package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.mcp.contract.McpOAuthConfiguration.Initialized
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration.StreamableHttp
import io.github.stream29.kodex.mcp.contract.McpRefreshCoordinator
import java.security.MessageDigest
import java.sql.Connection
import java.sql.Timestamp
import java.util.HexFormat
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** A claim is consumed in the transaction that replaces the old credentials. */
internal class RefreshClaim(
    private val id: String,
    private val claimedAt: Timestamp,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<RefreshClaim>

    var persisted = false

    fun finish(jdbc: Connection, committed: Boolean): Boolean = jdbc.prepareStatement(
        """WITH locked AS (
               SELECT attempt_id, expires_at FROM cloud_oauth_attempts
               WHERE attempt_id = ? AND status = 'EXCHANGING' AND updated_at = ? FOR UPDATE
           )
           UPDATE cloud_oauth_attempts AS a SET status = ?, updated_at = clock_timestamp(),
               expires_at = clock_timestamp() + interval '5 minutes'
           FROM locked WHERE a.attempt_id = locked.attempt_id AND locked.expires_at > clock_timestamp()""",
    ).use {
        it.setString(1, id)
        it.setTimestamp(2, claimedAt)
        it.setString(3, if (committed) "COMMITTED" else "FAILED")
        it.executeUpdate() == 1
    }
}

public class PostgresMcpRefresh internal constructor(private val settings: SettingsRows) : McpRefreshCoordinator {
    override suspend fun coordinate(name: String, old: Initialized, exchangeAndSave: suspend () -> Initialized?): Initialized? {
        val id = refreshId(name, old)
        val channel = "${settings.channel}:$id"
        val claim = claim(id) ?: return awaitResult(name, id, channel)
        try {
            // A late request can carry a credential whose previous claim has already aged out.
            val latest = credential(name)
            val result = if (latest != old) latest else withContext(claim) { exchangeAndSave() }
            if (!claim.persisted) {
                settings.database.suspendTransaction {
                    check(result != null && result != old && lockMcpServer(name)?.oauth == result) {
                        "MCP refresh did not persist new credentials."
                    }
                    check(claim.finish(connection.connection as Connection, committed = true)) { "MCP refresh claim expired." }
                }
                claim.persisted = true
            }
            return result
        } finally {
            withContext(NonCancellable) {
                if (!claim.persisted) {
                    settings.database.suspendTransaction { claim.finish(connection.connection as Connection, committed = false) }
                }
                settings.signal(channel, "changed")
            }
        }
    }

    private suspend fun credential(name: String): Initialized? =
        (settings.read()?.backend?.mcpServers?.get(name) as? StreamableHttp)?.oauth as? Initialized

    private suspend fun claim(id: String): RefreshClaim? = settings.database.suspendTransaction {
        val jdbc = connection.connection as Connection
        jdbc.createStatement().use {
            it.executeUpdate("DELETE FROM cloud_oauth_attempts WHERE attempt_id LIKE 'refresh:%' AND expires_at <= clock_timestamp()")
        }
        jdbc.prepareStatement(
            """INSERT INTO cloud_oauth_attempts(attempt_id, target_json, context_json, status, expires_at, updated_at)
               VALUES (?, '{}', '{}', 'EXCHANGING', clock_timestamp() + interval '2 minutes', clock_timestamp())
               ON CONFLICT (attempt_id) DO NOTHING RETURNING updated_at""",
        ).use { statement ->
            statement.setString(1, id)
            statement.executeQuery().use { if (it.next()) RefreshClaim(id, it.getTimestamp(1)) else null }
        }
    }

    private suspend fun awaitResult(name: String, id: String, channel: String): Initialized? {
        suspend fun read(): Pair<Boolean, Initialized?> {
            val status = settings.database.suspendTransaction {
                (connection.connection as Connection).prepareStatement(
                    "SELECT status FROM cloud_oauth_attempts WHERE attempt_id = ? AND expires_at > clock_timestamp()",
                ).use { statement ->
                    statement.setString(1, id)
                    statement.executeQuery().use { if (it.next()) it.getString(1) else null }
                }
            }
            val latest = credential(name)
            return when (status) {
                "EXCHANGING" -> true to latest
                "COMMITTED" -> false to latest
                else -> error("MCP refresh failed or expired.")
            }
        }
        val (pending, latest) = read()
        if (!pending) return latest
        val bus = checkNotNull(settings.bus) { "MCP refresh requires shared notifications." }
        return bus.withSubscription(channel, capacity = 1) { events ->
            // Re-read after SUBSCRIBE so a commit between the initial read and registration cannot be lost.
            var state = read()
            while (state.first) {
                withTimeoutOrNull(5.seconds) { events.receive() }
                state = read()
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
