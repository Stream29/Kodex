package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.auth.BrowserAuthMethod
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.eventbus.postgres.instantWithTimeZone
import io.github.stream29.kodex.identity.TenantRole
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
}

internal object AuthEnvironments : Table("cloud_environments") {
    val environmentId = text("environment_id")
    val tenantId = text("tenant_id")
    val userId = text("user_id").nullable()
    val ownerKind = text("owner_kind")
    val revokedAt = instantWithTimeZone("revoked_at").nullable()
    override val primaryKey = PrimaryKey(environmentId)
}
