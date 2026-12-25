package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.eventbus.postgres.instantWithTimeZone
import io.github.stream29.kodex.identity.TenantRole
import org.jetbrains.exposed.v1.core.Table

internal fun tenantRole(value: String): TenantRole = when (value) {
    "owner" -> TenantRole.Owner
    "member" -> TenantRole.Member
    else -> error("Invalid tenant role")
}

internal object AuthTenants : Table("tenants") {
    val tenantId = text("tenant_id")
    val name = text("name")
    val createdAt = instantWithTimeZone("created_at")
    val updatedAt = instantWithTimeZone("updated_at")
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
}

internal object AuthEnvironments : Table("cloud_environments") {
    val environmentId = text("environment_id")
    val tenantId = text("tenant_id")
    val userId = text("user_id").nullable()
    val ownerKind = text("owner_kind")
    val revokedAt = instantWithTimeZone("revoked_at").nullable()
    override val primaryKey = PrimaryKey(environmentId)
}
