package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.identity.UserContext
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import kotlin.time.Instant
import org.jetbrains.exposed.v1.core.CustomFunction
import org.jetbrains.exposed.v1.core.QueryBuilder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.innerJoin
import org.jetbrains.exposed.v1.jdbc.select

public class PushMaterial(public val endpoint: String, public val p256dh: String, public val authSecret: String)

public class PushBinding(public val id: String, public val version: Long)

public class PushSubscription(
    public val binding: PushBinding,
    public val scopeUrl: String,
    public val material: PushMaterial?,
)

// Render only fixed expressions and enum values here. Caller values remain JDBC parameters.
private val Eligible: String
    get() = with(AuthSessions) {
        val now = CustomFunction<Instant>("statement_timestamp", expiresAt.columnType)
        withToken().innerJoin(AuthUsers, { AuthSessions.userId }, { userId })
            .select(sessionIdHash, userId, AuthUsers.tenantId)
            .where { eligibleAt(now, now) and AuthUsers.isActive() }
            .prepareSQL(QueryBuilder(false))
    }

private val Subscriptions: String
    get() = "FROM user_web_push_subscriptions p JOIN ($Eligible) e USING (session_id_hash, user_id)"
private const val CallerBinding = "p.session_id_hash = ? AND p.scope_url = ? AND p.user_id = ? AND e.tenant_id = ?"
private const val OwnsRoot = """
    EXISTS (SELECT FROM agents a WHERE a.agent_id = ? AND a.parent_agent_id IS NULL
            AND (a.owner_user_id, a.tenant_id) = (p.user_id, e.tenant_id))
"""
private const val PushSubscriptionColumns =
    "p.binding_id, p.version, p.scope_url, p.enabled, p.endpoint, p.p256dh, p.auth_secret"
private const val ClearBinding = """
    UPDATE user_web_push_subscriptions p SET enabled = false, endpoint = NULL, p256dh = NULL, auth_secret = NULL,
        version = version + 1, updated_at = statement_timestamp()
"""

public class PostgresWebPushSubscriptionStore(private val database: PostgresDatabase) {
    private suspend fun <T> transaction(block: Connection.() -> T): T = database.suspendTransaction {
        (connection.connection as Connection).block()
    }

    private fun PreparedStatement.caller(start: Int, user: UserContext, sessionHash: String, scopeUrl: String) {
        setString(start, sessionHash)
        setString(start + 1, scopeUrl)
        setString(start + 2, user.userId.value)
        setString(start + 3, user.tenantId.value)
    }

    /** A click can only read an existing binding for the caller's own root. */
    public suspend fun current(
        user: UserContext, sessionHash: String, scopeUrl: String, root: Int?,
    ): PushSubscription? = transaction {
        fun readSubscription(): PushSubscription? = prepareStatement(
            "SELECT $PushSubscriptionColumns $Subscriptions WHERE $CallerBinding AND (?::int IS NULL OR $OwnsRoot)",
        ).use {
            it.caller(1, user, sessionHash, scopeUrl)
            it.setObject(5, root)
            it.setObject(6, root)
            it.executeQuery().use { rows -> rows.subscription() }
        }

        val existing = readSubscription()
        if (existing != null || root != null) return@transaction existing

        prepareStatement(
            """INSERT INTO user_web_push_subscriptions(session_id_hash, scope_url, user_id)
               SELECT session_id_hash, ?, user_id FROM ($Eligible) e
               WHERE session_id_hash = ? AND user_id = ? AND tenant_id = ?
               ON CONFLICT (session_id_hash, scope_url) DO NOTHING""",
        ).use {
            it.setString(1, scopeUrl)
            it.setString(2, sessionHash)
            it.setString(3, user.userId.value)
            it.setString(4, user.tenantId.value)
            it.executeUpdate()
        }
        readSubscription()
    }

    public suspend fun change(
        user: UserContext, sessionHash: String, scopeUrl: String, expected: PushBinding, material: PushMaterial?,
    ): PushSubscription? = transaction {
        val target = "p.binding_id = ? AND p.version = ? AND $CallerBinding"
        val updateTarget = """FROM ($Eligible) e WHERE (e.session_id_hash, e.user_id) = (p.session_id_hash, p.user_id)
                              AND $target"""
        fun PreparedStatement.bindTarget(start: Int) {
            setString(start, expected.id)
            setLong(start + 1, expected.version)
            caller(start + 2, user, sessionHash, scopeUrl)
        }

        if (material == null) {
            return@transaction prepareStatement("$ClearBinding $updateTarget RETURNING $PushSubscriptionColumns").use {
                it.bindTarget(1)
                it.executeQuery().use { rows -> rows.subscription() }
            }
        }

        // Only enabling can transfer an endpoint. Check the target under the lock before evicting anyone.
        createStatement().use { it.execute("LOCK TABLE user_web_push_subscriptions IN SHARE ROW EXCLUSIVE MODE") }
        prepareStatement("SELECT 1 $Subscriptions WHERE $target").use {
            it.bindTarget(1)
            if (!it.executeQuery().use(ResultSet::next)) return@transaction null
        }
        prepareStatement(
            """$ClearBinding WHERE enabled AND endpoint = ? AND binding_id <> ?
               AND NOT EXISTS (SELECT FROM ($Eligible) e WHERE e.session_id_hash = p.session_id_hash)""",
        ).use {
            it.setString(1, material.endpoint)
            it.setString(2, expected.id)
            it.executeUpdate()
        }
        prepareStatement(
            """UPDATE user_web_push_subscriptions p SET endpoint = ?, p256dh = ?, auth_secret = ?, enabled = true,
                   version = version + 1, updated_at = statement_timestamp()
               $updateTarget
               AND NOT EXISTS (SELECT FROM user_web_push_subscriptions other
                               WHERE other.enabled AND other.endpoint = ? AND other.binding_id <> p.binding_id)
               RETURNING $PushSubscriptionColumns""",
        ).use {
            it.setString(1, material.endpoint)
            it.setString(2, material.p256dh)
            it.setString(3, material.authSecret)
            it.bindTarget(4)
            it.setString(10, material.endpoint)
            it.executeQuery().use { rows -> rows.subscription() }
        }
    }

    public suspend fun candidates(root: AgentId): List<PushBinding> = transaction {
        prepareStatement("SELECT p.binding_id, p.version $Subscriptions WHERE p.enabled AND $OwnsRoot").use {
            it.setInt(1, root.value)
            it.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.binding()) } }
        }
    }

    public suspend fun eligible(root: AgentId, binding: PushBinding): PushSubscription? = transaction {
        prepareStatement(
            "SELECT $PushSubscriptionColumns $Subscriptions WHERE p.binding_id = ? AND p.version = ? AND p.enabled AND $OwnsRoot",
        ).use {
            it.setString(1, binding.id)
            it.setLong(2, binding.version)
            it.setInt(3, root.value)
            it.executeQuery().use { rows -> rows.subscription() }
        }
    }

    public suspend fun expire(binding: PushBinding): Unit = transaction {
        prepareStatement("$ClearBinding WHERE p.binding_id = ? AND p.version = ? AND p.enabled").use {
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
