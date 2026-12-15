package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.postgres.instantWithTimeZone
import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.inList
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
    val customDisplayName = text("custom_display_name").nullable()
    val osPlatform = text("os_platform")
    val hostname = text("hostname")
    val capabilitiesJson = text("capabilities_json")
    val autoDetectedShellsJson = text("auto_detected_shells_json").default("[]")
    val hostDefaultShell = text("host_default_shell").nullable()
    val defaultShellOverride = text("default_shell_override").nullable()
    val revokedAt = instantWithTimeZone("revoked_at").nullable()
    val lastHeartbeatAt = instantWithTimeZone("last_heartbeat_at").nullable()
    val createdAt = instantWithTimeZone("created_at")

    override val primaryKey = PrimaryKey(environmentId)
}

internal object CloudEnvironmentShellsTable : Table("cloud_environment_shells") {
    val environmentId = text("environment_id")
        .references(CloudEnvironmentsTable.environmentId, onDelete = ReferenceOption.CASCADE)
    val name = text("name")
    val kind = text("kind")
    val specJson = text("spec_json")
    val description = text("description").default("")
    val createdAt = instantWithTimeZone("created_at")
    val updatedAt = instantWithTimeZone("updated_at")

    override val primaryKey = PrimaryKey(environmentId, name)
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
    val tokenId = text("token_id").references(CloudDeviceTokensTable.tokenId, onDelete = ReferenceOption.CASCADE).nullable()
    val authMethod = text("auth_method").default("device_token")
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

internal object CloudAdminUserTable : Table("cloud_admin_user") {
    val id = integer("id").check("chk_cloud_admin_user_singleton") { it eq 1 }
    val username = text("username")
    val passwordHash = text("password_hash")
    val passwordUpdatedAt = instantWithTimeZone("password_updated_at")
    val createdAt = instantWithTimeZone("created_at")

    override val primaryKey = PrimaryKey(id)
}

internal object CloudWebAuthnCredentialsTable : Table("cloud_webauthn_credentials") {
    val credentialId = text("credential_id")
    val label = text("label")
    val publicKeyCose = binary("public_key_cose")
    val signCount = long("sign_count")
    val transportsJson = text("transports_json")
    val aaguid = text("aaguid").nullable()
    val createdAt = instantWithTimeZone("created_at")
    val lastUsedAt = instantWithTimeZone("last_used_at").nullable()

    override val primaryKey = PrimaryKey(credentialId)
}

internal object CloudOpenAiCredentialsTable : Table("cloud_openai_credentials") {
    val id = text("id")
    val label = text("label").uniqueIndex("uq_cloud_openai_credentials_label")
    val authMode = text("auth_mode")
    val accountId = text("account_id").nullable()
    val email = text("email").nullable()
    val subscriptionPlan = text("subscription_plan").nullable()
    val accessToken = text("access_token")
    val refreshToken = text("refresh_token")
    val idToken = text("id_token").nullable()
    val expiresAt = instantWithTimeZone("expires_at").nullable()
    val lastRefreshAt = instantWithTimeZone("last_refresh_at")
    val status = text("status")
    val lastError = text("last_error").nullable()
    val generation = long("generation").default(0L)
    val createdAt = instantWithTimeZone("created_at")
    val updatedAt = instantWithTimeZone("updated_at")

    override val primaryKey = PrimaryKey(id)
}

internal object CloudProvidersTable : Table("cloud_providers") {
    val id = text("id")
    val label = text("label").uniqueIndex("uq_cloud_providers_label")
    val protocol = text("protocol").check("chk_cloud_providers_protocol") {
        it inList listOf("chatgpt_oauth", "codex_api", "deepseek_responses")
    }
    val capabilitiesJson = text("capabilities_json")
    val compactionStrategyJson = text("compaction_strategy_json")
    val baseUrl = text("base_url").nullable()
    val apiKey = text("api_key").nullable()
    val imageModel = text("image_model").nullable()
    val extraModelsJson = text("extra_models_json").default("[]")
    val modelOverridesJson = text("model_overrides_json").default("[]")
    val accountId = text("account_id").nullable()
    val email = text("email").nullable()
    val subscriptionPlan = text("subscription_plan").nullable()
    val accessToken = text("access_token").nullable()
    val refreshToken = text("refresh_token").nullable()
    val idToken = text("id_token").nullable()
    val expiresAt = instantWithTimeZone("expires_at").nullable()
    val lastRefreshAt = instantWithTimeZone("last_refresh_at").nullable()
    val health = text("health").default("active").check("chk_cloud_providers_health") {
        it inList listOf("active", "refresh_failed")
    }
    val lastError = text("last_error").nullable()
    val generation = long("generation").default(0L)
    val createdAt = instantWithTimeZone("created_at")
    val updatedAt = instantWithTimeZone("updated_at")

    override val primaryKey = PrimaryKey(id)
}

internal object CloudSettingsTable : Table("cloud_settings") {
    val singletonKey = integer("singleton_key").check("chk_cloud_settings_singleton") { it eq 1 }
    val backendJson = text("backend_json")
    val frontendJson = text("frontend_json")
    val updatedAt = instantWithTimeZone("updated_at")

    override val primaryKey = PrimaryKey(singletonKey)
}

internal val CloudAuthTables: List<Table> = listOf(
    CloudBackendMetadataTable,
    CloudEnvironmentsTable,
    CloudEnvironmentShellsTable,
    CloudDeviceTokensTable,
    CloudBrowserSessionsTable,
    CloudAdminUserTable,
    CloudWebAuthnCredentialsTable,
    CloudProvidersTable,
    CloudSettingsTable,
)
