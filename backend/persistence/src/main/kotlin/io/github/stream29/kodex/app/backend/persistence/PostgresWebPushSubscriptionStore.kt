package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import java.sql.Connection
import java.sql.ResultSet

public class PushMaterial(public val endpoint: String, public val p256dh: String, public val authSecret: String)

public class PushBinding(public val id: String, public val version: Long)

public class PushSubscription(
    public val binding: PushBinding,
    public val scopeUrl: String,
    public val material: PushMaterial?,
)

// One operator per backend. Keep this predicate aligned with lookupBrowserSession, without touching either clock.
private const val Eligible = """
    SELECT s.session_id_hash FROM cloud_browser_sessions s
    LEFT JOIN cloud_device_tokens t ON t.token_id = s.token_id
    WHERE s.revoked_at IS NULL AND s.expires_at > statement_timestamp() AND (
        (s.auth_method IN ('password', 'passkey') AND s.token_id IS NULL) OR
        (s.auth_method = 'device_token' AND lower(btrim(t.role)) = 'frontendclient'
            AND t.revoked_at IS NULL AND (t.expires_at IS NULL OR t.expires_at > statement_timestamp()))
    )
"""
private const val ClearBinding = """
    UPDATE cloud_web_push_subscriptions SET enabled = false, endpoint = NULL, p256dh = NULL, auth_secret = NULL,
        version = version + 1, updated_at = statement_timestamp()
"""

public class PostgresWebPushSubscriptionStore(private val database: PostgresDatabase) {
    private suspend fun <T> transaction(block: Connection.() -> T): T = database.suspendTransaction {
        (connection.connection as Connection).block()
    }

    /** A click only reads an existing binding and requires a readable root in this backend. */
    public suspend fun current(sessionHash: String, scopeUrl: String, root: Int?): PushSubscription? = transaction {
        if (root == null) {
            prepareStatement(
                """INSERT INTO cloud_web_push_subscriptions(session_id_hash, scope_url)
                   SELECT ?, ? WHERE ? IN ($Eligible) ON CONFLICT (session_id_hash, scope_url) DO NOTHING""",
            ).use {
                it.setString(1, sessionHash)
                it.setString(2, scopeUrl)
                it.setString(3, sessionHash)
                it.executeUpdate()
            }
        }
        prepareStatement(
            """SELECT * FROM cloud_web_push_subscriptions
               WHERE session_id_hash = ? AND scope_url = ? AND session_id_hash IN ($Eligible)
               AND (?::int IS NULL OR EXISTS (SELECT FROM agents WHERE agent_id = ? AND parent_agent_id IS NULL))""",
        ).use {
            it.setString(1, sessionHash)
            it.setString(2, scopeUrl)
            it.setObject(3, root)
            it.setObject(4, root)
            it.executeQuery().use { rows -> rows.subscription() }
        }
    }

    public suspend fun change(
        sessionHash: String, scopeUrl: String, expected: PushBinding, material: PushMaterial?,
    ): PushSubscription? = transaction {
        // Serialize infrequent endpoint transfers, not reads or network I/O. A stale CAS must not evict anyone.
        createStatement().use { it.execute("LOCK TABLE cloud_web_push_subscriptions IN SHARE ROW EXCLUSIVE MODE") }
        prepareStatement(
            """SELECT FROM cloud_web_push_subscriptions WHERE binding_id = ? AND version = ?
               AND session_id_hash = ? AND scope_url = ? AND session_id_hash IN ($Eligible)""",
        ).use {
            it.setString(1, expected.id)
            it.setLong(2, expected.version)
            it.setString(3, sessionHash)
            it.setString(4, scopeUrl)
            if (!it.executeQuery().use(ResultSet::next)) return@transaction null
        }
        if (material != null) {
            prepareStatement("$ClearBinding WHERE enabled AND endpoint = ? AND binding_id <> ? AND session_id_hash NOT IN ($Eligible)").use {
                it.setString(1, material.endpoint)
                it.setString(2, expected.id)
                it.executeUpdate()
            }
        }
        prepareStatement(
            """UPDATE cloud_web_push_subscriptions SET endpoint = ?, p256dh = ?, auth_secret = ?, enabled = ?,
                   version = version + 1, updated_at = statement_timestamp()
               WHERE binding_id = ? AND version = ? AND session_id_hash = ? AND scope_url = ?
               AND NOT EXISTS (SELECT FROM cloud_web_push_subscriptions WHERE enabled AND endpoint = ? AND binding_id <> ?)
               RETURNING *""",
        ).use {
            it.setString(1, material?.endpoint)
            it.setString(2, material?.p256dh)
            it.setString(3, material?.authSecret)
            it.setBoolean(4, material != null)
            it.setString(5, expected.id)
            it.setLong(6, expected.version)
            it.setString(7, sessionHash)
            it.setString(8, scopeUrl)
            it.setString(9, material?.endpoint)
            it.setString(10, expected.id)
            it.executeQuery().use { rows -> rows.subscription() }
        }
    }

    public suspend fun candidates(): List<PushBinding> = transaction {
        createStatement().use { statement ->
            statement.executeQuery(
                "SELECT binding_id, version FROM cloud_web_push_subscriptions WHERE enabled AND session_id_hash IN ($Eligible)",
            ).use { rows -> buildList { while (rows.next()) add(rows.binding()) } }
        }
    }

    public suspend fun eligible(binding: PushBinding): PushSubscription? = transaction {
        prepareStatement(
            """SELECT * FROM cloud_web_push_subscriptions WHERE binding_id = ? AND version = ?
               AND enabled AND session_id_hash IN ($Eligible)""",
        ).use {
            it.setString(1, binding.id)
            it.setLong(2, binding.version)
            it.executeQuery().use { rows -> rows.subscription() }
        }
    }

    public suspend fun expire(binding: PushBinding): Unit = transaction {
        prepareStatement("$ClearBinding WHERE enabled AND binding_id = ? AND version = ?").use {
            it.setString(1, binding.id)
            it.setLong(2, binding.version)
            it.executeUpdate()
        }
    }

    private fun ResultSet.binding(): PushBinding = PushBinding(getString("binding_id"), getLong("version"))

    private fun ResultSet.subscription(): PushSubscription? {
        if (!next()) return null
        val material = if (getBoolean("enabled")) {
            PushMaterial(getString("endpoint"), getString("p256dh"), getString("auth_secret"))
        } else null
        return PushSubscription(binding(), getString("scope_url"), material)
    }
}
