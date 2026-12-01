package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.postgres.instantWithTimeZone
import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.eq

internal object CloudBackendMetadataTable : Table("cloud_backend_metadata") {
    val singletonKey = integer("singleton_key").check("chk_cloud_backend_metadata_singleton") { it eq 1 }
    val backendInstanceId = text("backend_instance_id")
    val createdAt = instantWithTimeZone("created_at")

    override val primaryKey = PrimaryKey(singletonKey)
}

internal object CloudEnvironmentsTable : Table("cloud_environments") {
    val environmentId = text("environment_id")
    val displayName = text("display_name")
    val osPlatform = text("os_platform")
    val hostname = text("hostname")
    val capabilitiesJson = text("capabilities_json")
    val revokedAt = instantWithTimeZone("revoked_at").nullable()
    val lastHeartbeatAt = instantWithTimeZone("last_heartbeat_at").nullable()
    val createdAt = instantWithTimeZone("created_at")

    override val primaryKey = PrimaryKey(environmentId)
}

internal object CloudDeviceTokensTable : Table("cloud_device_tokens") {
    val tokenId = text("token_id")
    val label = text("label")
    val tokenHash = text("token_hash").uniqueIndex()
    val role = text("role").default("FrontendClient")
    val boundEnvironmentId = text("bound_environment_id").nullable()
    val createdAt = instantWithTimeZone("created_at")
    val expiresAt = instantWithTimeZone("expires_at").nullable()
    val revokedAt = instantWithTimeZone("revoked_at").nullable()
    val lastUsedAt = instantWithTimeZone("last_used_at").nullable()

    override val primaryKey = PrimaryKey(tokenId)

    init {
        index("idx_cloud_device_tokens_bound_env", false, boundEnvironmentId)
    }
}

internal object CloudBrowserSessionsTable : Table("cloud_browser_sessions") {
    val sessionIdHash = text("session_id_hash")
    val tokenId = text("token_id").references(CloudDeviceTokensTable.tokenId, onDelete = ReferenceOption.CASCADE)
    val createdAt = instantWithTimeZone("created_at")
    val expiresAt = instantWithTimeZone("expires_at")
    val revokedAt = instantWithTimeZone("revoked_at").nullable()
    val lastSeenAt = instantWithTimeZone("last_seen_at").nullable()

    override val primaryKey = PrimaryKey(sessionIdHash)

    init {
        index("idx_cloud_browser_sessions_token_id", false, tokenId)
        index("idx_cloud_browser_sessions_expires_at", false, expiresAt)
    }
}

internal val CloudAuthTables: List<Table> = listOf(
    CloudBackendMetadataTable,
    CloudEnvironmentsTable,
    CloudDeviceTokensTable,
    CloudBrowserSessionsTable,
)
