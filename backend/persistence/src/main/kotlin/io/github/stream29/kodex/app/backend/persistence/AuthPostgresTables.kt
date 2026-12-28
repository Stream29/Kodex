package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.auth.BrowserAuthMethod
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.eventbus.postgres.instantWithTimeZone
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.identity.UserId
import java.sql.Connection
import kotlin.time.Instant
import org.jetbrains.exposed.v1.core.Expression
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.leftJoin
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction

internal fun tenantRole(value: String): TenantRole = when (value) {
    "owner" -> TenantRole.Owner
    "admin" -> TenantRole.Admin
    "member" -> TenantRole.Member
    else -> error("Invalid tenant role")
}

internal object AuthTenants : Table("tenants") {
    val tenantId = text("tenant_id")
    val name = text("name")
    val createdAt = instantWithTimeZone("created_at")
    val updatedAt = instantWithTimeZone("updated_at")
    val deletingAt = instantWithTimeZone("deleting_at").nullable()
    override val primaryKey = PrimaryKey(tenantId)
}

internal object AuthUsers : Table("users") {
    val userId = text("user_id")
    val tenantId = text("tenant_id")
    val username = text("username")
    val email = text("email").nullable()
    val emailVerifiedAt = instantWithTimeZone("email_verified_at").nullable()
    val displayName = text("display_name")
    val passwordHash = text("password_hash")
    val passwordUpdatedAt = instantWithTimeZone("password_updated_at")
    val role = text("tenant_role")
    val deletingAt = instantWithTimeZone("deleting_at").nullable()
    val createdAt = instantWithTimeZone("created_at")
    override val primaryKey = PrimaryKey(userId)

    fun isActive() = deletingAt.isNull()
}

internal object AuthInvitations : Table("tenant_invitations") {
    val inviteId = text("invite_id")
    val tenantId = text("tenant_id")
    val role = text("role")
    val tokenHash = text("token_hash")
    val invitedBy = text("invited_by").nullable()
    val expiresAt = instantWithTimeZone("expires_at")
    val acceptedAt = instantWithTimeZone("accepted_at").nullable()
    val acceptedUserId = text("accepted_user_id").nullable()
    val createdAt = instantWithTimeZone("created_at")
    override val primaryKey = PrimaryKey(inviteId)
}

internal object AuthPasskeys : Table("cloud_webauthn_credentials") {
    val credentialId = text("credential_id")
    val userId = text("user_id")
    val userHandle = binary("user_handle")
    val label = text("label")
    val publicKeyCose = binary("public_key_cose")
    val signCount = long("sign_count")
    val transportsJson = text("transports_json")
    val aaguid = text("aaguid").nullable()
    val createdAt = instantWithTimeZone("created_at")
    val lastUsedAt = instantWithTimeZone("last_used_at").nullable()
    override val primaryKey = PrimaryKey(credentialId)
}

internal object AuthTokens : Table("cloud_device_tokens") {
    val tokenId = text("token_id")
    val label = text("label")
    val tokenHash = text("token_hash")
    val role = text("role")
    val userId = text("user_id").nullable()
    val boundEnvironmentId = text("bound_environment_id").nullable()
    val createdAt = instantWithTimeZone("created_at")
    val expiresAt = instantWithTimeZone("expires_at").nullable()
    val revokedAt = instantWithTimeZone("revoked_at").nullable()
    val lastUsedAt = instantWithTimeZone("last_used_at").nullable()
    override val primaryKey = PrimaryKey(tokenId)
}

internal object AuthSessions : Table("cloud_browser_sessions") {
    val sessionIdHash = text("session_id_hash")
    val tokenId = text("token_id").nullable()
    val userId = text("user_id")
    val authMethod = text("auth_method")
    val createdAt = instantWithTimeZone("created_at")
    val expiresAt = instantWithTimeZone("expires_at")
    val revokedAt = instantWithTimeZone("revoked_at").nullable()
    val lastSeenAt = instantWithTimeZone("last_seen_at").nullable()
    override val primaryKey = PrimaryKey(sessionIdHash)

    private val tokenlessMethods = BrowserAuthMethod.entries
        .filterNot { it == BrowserAuthMethod.DeviceToken }.map { it.wireName }

    fun withToken() = leftJoin(AuthTokens, { tokenId }, { tokenId })

    fun eligibleAt(sessionNow: Expression<Instant>, tokenNow: Expression<Instant>): Op<Boolean> {
        val tokenless = (authMethod inList tokenlessMethods) and tokenId.isNull()
        val device = (authMethod eq BrowserAuthMethod.DeviceToken.wireName) and
            (AuthTokens.userId eq userId) and (AuthTokens.role eq TokenRole.FrontendClient.name) and
            AuthTokens.revokedAt.isNull() and (AuthTokens.expiresAt.isNull() or (AuthTokens.expiresAt greater tokenNow))
        return revokedAt.isNull() and (expiresAt greater sessionNow) and (tokenless or device)
    }

    /**
     * Verifies and optionally deletes the exact active session matching [userId] and [sessionHash]
     * after the caller has locked the `users` row. Locks `cloud_device_tokens FOR SHARE` (when
     * token-backed) before `cloud_browser_sessions FOR UPDATE` to match existing lock order, then
     * evaluates revocation, ownership, method pairing, and `clock_timestamp()` expiry in a separate
     * statement after all locks complete (so lock-wait rollback cannot bypass expiry).
     * When [delete] is `true`, returns `true` only when `RETURNING session_id_hash` proves that
     * exact row was deleted.
     */
    fun consumeActive(
        tx: JdbcTransaction,
        userId: UserId,
        sessionHash: String,
        delete: Boolean = true,
    ): Boolean {
        if (sessionHash.isBlank()) return false
        val conn = tx.connection.connection as Connection
        val initialTokenId = conn.prepareStatement(
            "SELECT token_id FROM cloud_browser_sessions WHERE session_id_hash = ? AND user_id = ? AND revoked_at IS NULL",
        ).use { stmt ->
            stmt.setString(1, sessionHash)
            stmt.setString(2, userId.value)
            stmt.executeQuery().use { rows ->
                if (!rows.next()) return false
                rows.getString(1)
            }
        }
        if (initialTokenId != null) {
            conn.prepareStatement(
                "SELECT 1 FROM cloud_device_tokens WHERE token_id = ? FOR SHARE",
            ).use { stmt ->
                stmt.setString(1, initialTokenId)
                stmt.executeQuery().use { rows ->
                    if (!rows.next()) return false
                }
            }
        }
        conn.prepareStatement(
            "SELECT 1 FROM cloud_browser_sessions WHERE session_id_hash = ? AND user_id = ? FOR UPDATE",
        ).use { stmt ->
            stmt.setString(1, sessionHash)
            stmt.setString(2, userId.value)
            stmt.executeQuery().use { rows ->
                if (!rows.next()) return false
            }
        }
        val tokenMatch = if (initialTokenId == null) {
            "s.token_id IS NULL AND s.auth_method = ANY(?)"
        } else {
            """s.token_id = ?
               AND s.auth_method = ?
               AND EXISTS (
                   SELECT 1 FROM cloud_device_tokens t
                   WHERE t.token_id = s.token_id
                     AND t.user_id = s.user_id
                     AND t.role = ?
                     AND t.revoked_at IS NULL
                     AND (t.expires_at IS NULL OR t.expires_at > clock_timestamp())
               )"""
        }
        val sql = if (delete) {
            """DELETE FROM cloud_browser_sessions s
               WHERE s.session_id_hash = ?
                 AND s.user_id = ?
                 AND s.revoked_at IS NULL
                 AND s.expires_at > clock_timestamp()
                 AND $tokenMatch
               RETURNING s.session_id_hash"""
        } else {
            """SELECT s.session_id_hash
               FROM cloud_browser_sessions s
               WHERE s.session_id_hash = ?
                 AND s.user_id = ?
                 AND s.revoked_at IS NULL
                 AND s.expires_at > clock_timestamp()
                 AND $tokenMatch"""
        }
        return conn.prepareStatement(sql).use { stmt ->
            stmt.setString(1, sessionHash)
            stmt.setString(2, userId.value)
            if (initialTokenId == null) {
                stmt.setArray(3, conn.createArrayOf("text", tokenlessMethods.toTypedArray()))
            } else {
                stmt.setString(3, initialTokenId)
                stmt.setString(4, BrowserAuthMethod.DeviceToken.wireName)
                stmt.setString(5, TokenRole.FrontendClient.name)
            }
            stmt.executeQuery().use { rows ->
                rows.next() && rows.getString(1) == sessionHash && !rows.next()
            }
        }
    }
}

internal object AuthEnvironments : Table("cloud_environments") {
    val environmentId = text("environment_id")
    val tenantId = text("tenant_id")
    val userId = text("user_id").nullable()
    val ownerKind = text("owner_kind")
    val revokedAt = instantWithTimeZone("revoked_at").nullable()
    override val primaryKey = PrimaryKey(environmentId)
}

internal object AuthEmailChallenges : Table("email_challenges") {
    val inviteId = text("invite_id").nullable()
    val userId = text("user_id").nullable()
    val targetDigest = binary("target_digest")
    val generationSalt = binary("generation_salt")
    val codeMac = binary("code_mac")
    val expiresAt = instantWithTimeZone("expires_at")
    val attemptsLeft = integer("attempts_left")
}

internal object AuthEmailSendLimits : Table("email_send_limits") {
    val dimension = text("dimension")
    val keyDigest = binary("key_digest")
    val windowStart = instantWithTimeZone("window_start")
    val sendCount = integer("send_count")
    val lastSentAt = instantWithTimeZone("last_sent_at")
    override val primaryKey = PrimaryKey(dimension, keyDigest)
}
