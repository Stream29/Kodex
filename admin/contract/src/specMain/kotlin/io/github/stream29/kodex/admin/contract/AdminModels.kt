package io.github.stream29.kodex.admin.contract

import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.identity.UserId
import kotlin.time.Instant
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

@Serializable
public enum class AdminErrorCode {
    @SerialName("unauthenticated") Unauthenticated,
    @SerialName("invalid_credentials") InvalidCredentials,
    @SerialName("rate_limited") RateLimited,
    @SerialName("forbidden_origin") ForbiddenOrigin,
    @SerialName("not_found") NotFound,
    @SerialName("conflict") Conflict,
    @SerialName("invalid_request") InvalidRequest,
    @SerialName("invitations_disabled") InvitationsDisabled,
    @SerialName("tenant_deleting") TenantDeleting,
    @SerialName("user_deleting") UserDeleting,
    @SerialName("owner_confirmation_required") OwnerConfirmationRequired,
    @SerialName("internal_error") InternalError,
}

@Serializable
public data class AdminErrorResponse(
    public val code: AdminErrorCode,
    public val message: String,
    public val requestId: String? = null,
)

@Serializable
public data class AdminPage<T>(
    public val items: List<T>,
    public val total: Long,
    public val limit: Int,
    public val offset: Int,
)

@Serializable
public class AdminLoginRequest(
    public val token: String,
) {
    override fun toString(): String = "AdminLoginRequest(token=<redacted>)"
}

@Serializable
public data class AdminSessionStatus(
    public val authenticated: Boolean,
    public val expiresAt: Instant? = null,
    public val remainingSeconds: Long? = null,
)

@Serializable
public data class AdminHealthResponse(
    public val status: String,
    public val version: String,
)

@Serializable
public data class AdminReadyResponse(
    public val status: String,
    public val version: String,
    public val postgres: Boolean,
    public val redis: Boolean,
)

@Serializable
public enum class AdminUserStatus {
    @SerialName("active") Active,
    @SerialName("deleting") Deleting,
}

@Serializable
public data class AdminTenantSummary(
    public val tenantId: TenantId,
    public val name: String,
    public val createdAt: Instant,
    public val updatedAt: Instant,
    public val deletingAt: Instant? = null,
    public val activeMemberCount: Long,
    public val deletingMemberCount: Long,
    public val ownerUserId: UserId? = null,
    public val ownerUsername: String? = null,
    public val ownerDisplayName: String? = null,
)

@Serializable
public data class AdminUserSummary(
    public val userId: UserId,
    public val tenantId: TenantId,
    public val tenantName: String,
    public val username: String,
    public val displayName: String,
    public val role: TenantRole,
    public val status: AdminUserStatus,
    public val deletingAt: Instant? = null,
    public val createdAt: Instant,
    public val passwordUpdatedAt: Instant,
)

@Serializable
public data class AdminUserDetail(
    public val user: AdminUserSummary,
    public val activeSessionCount: Long,
    public val activeDeviceTokenCount: Long,
    public val activeEnvironmentCount: Long,
    public val tenantDeletingAt: Instant? = null,
)

@Serializable
public data class AdminInvitationRecord(
    public val inviteId: String,
    public val tenantId: TenantId,
    public val role: TenantRole,
    public val invitedBy: UserId? = null,
    public val expiresAt: Instant,
    public val acceptedAt: Instant? = null,
    public val acceptedUserId: UserId? = null,
    public val createdAt: Instant,
)

@Serializable
public class AdminIssuedInvitation(
    public val invitation: AdminInvitationRecord,
    public val token: String,
    public val invitePath: String,
) {
    override fun toString(): String = "AdminIssuedInvitation(invitation=$invitation, token=<redacted>, invitePath=<redacted>)"
}

@Serializable
public data class AdminTenantResourceCounts(
    public val environments: Long,
    public val providers: Long,
    public val mcpServers: Long,
    public val acpConfigs: Long,
    public val agents: Long,
    public val pendingInvitations: Long,
)

@Serializable
public data class AdminTenantDetail(
    public val tenant: AdminTenantSummary,
    public val members: List<AdminUserSummary>,
    public val invitations: List<AdminInvitationRecord>,
    public val resources: AdminTenantResourceCounts,
)

@Serializable
public sealed interface AdminCreateTenantMode {
    @Serializable
    @SerialName("direct_owner")
    public class DirectOwner(
        public val username: String,
        public val displayName: String,
        public val password: String,
    ) : AdminCreateTenantMode {
        override fun toString(): String =
            "DirectOwner(username=<redacted>, displayName=<redacted>, password=<redacted>)"
    }

    @Serializable
    @SerialName("owner_invite")
    public data class OwnerInvite(
        public val expiresInHours: Int = 24,
    ) : AdminCreateTenantMode
}

@Serializable
public data class AdminCreateTenantRequest(
    public val name: String,
    public val mode: AdminCreateTenantMode,
)

@Serializable
public data class AdminCreateTenantResponse(
    public val tenant: AdminTenantSummary,
    public val ownerUserId: UserId? = null,
    public val issuedInvitation: AdminIssuedInvitation? = null,
)

@Serializable
public data class AdminRenameTenantRequest(
    public val name: String,
)

@Serializable
public data class AdminCreateInvitationRequest(
    public val role: TenantRole,
    public val expiresInHours: Int = 24,
)

@Serializable
public data class AdminResetPasswordRequest(
    public val newPassword: String,
) {
    override fun toString(): String = "AdminResetPasswordRequest(newPassword=<redacted>)"
}

@Serializable
public data class AdminChangeRoleRequest(
    public val role: TenantRole,
    public val replaceExistingOwner: Boolean = false,
    public val confirmWithoutOwner: Boolean = false,
)

@Serializable
public data class AdminDeleteUserRequest(
    public val confirmWithoutOwner: Boolean = false,
)

@Serializable
public data class AdminAcceptedResponse(
    public val accepted: Boolean,
    public val alreadyDeleting: Boolean,
    public val targetId: String,
    public val deletingAt: Instant,
)

@Serializable
public data class AdminRevokeResponse(
    public val revoked: Boolean,
    public val targetId: String,
    public val revokedCount: Long = 0L,
)

@Serializable
public data class ClusterInstanceHeartbeat(
    public val instanceId: String,
    public val role: String,
    public val version: String,
    public val startedAt: Instant,
    public val updatedAt: Instant,
    public val ready: Boolean,
    public val draining: Boolean,
    public val sseStreams: Int,
    public val activeAgentsLocal: Int = 0,
)

/**
 * Snapshot of `/admin/api/v1/runtime/overview`.
 *
 * @property postgresHealthy Connectivity result of the PostgreSQL readiness probe; independent of [schemaVersion]
 *   and the global system-counts group (PostgreSQL can be reachable while the schema gate or counts are unavailable).
 * @property schemaVersion Canonical three-part PostgreSQL schema version (`D`, `major.minor.patch`, distinct from
 *   software version `A`; `D != A` is valid when no schema change occurred) from the global system-counts query;
 *   `null` iff the schema gate failed or counts were not obtained.
 * @property tenantCount Total tenant count from the same system-counts query as [schemaVersion]; present together with
 *   [activeUserCount], [deletingUserCount], and [deletingTenantCount], or all `null` when counts were not obtained.
 * @property activeUserCount Active user count from the same system-counts query as [schemaVersion]; `null` only when counts were not obtained.
 * @property deletingUserCount Deleting user count from the same system-counts query as [schemaVersion]; `null` only when counts were not obtained.
 * @property deletingTenantCount Deleting tenant count from the same system-counts query as [schemaVersion]; `null` only when counts were not obtained.
 */
@Serializable
public data class AdminRuntimeOverview(
    public val postgresHealthy: Boolean,
    public val redisHealthy: Boolean,
    public val schemaVersion: String?,
    public val instances: List<ClusterInstanceHeartbeat>,
    public val totalSseStreams: Long,
    public val activeTurnCount: Long,
    public val onlineEnvironmentCount: Long,
    public val totalEnvironmentCount: Long,
    public val tenantCount: Long?,
    public val activeUserCount: Long?,
    public val deletingUserCount: Long?,
    public val deletingTenantCount: Long?,
) {
    init {
        if (schemaVersion != null) {
            require(isCanonicalSchemaVersion(schemaVersion)) {
                "schemaVersion must be a canonical three-part ASCII version (major.minor.patch)."
            }
        }
    }
}

@Serializable
public data class AdminActiveTurnRecord(
    public val agentId: Int,
    public val tenantId: TenantId? = null,
    public val ownerUserId: UserId? = null,
    public val state: String,
    public val leaseId: String? = null,
    public val expiresAt: Instant? = null,
)

@Serializable
public data class AdminEnvironmentRecord(
    public val environmentId: EnvironmentId,
    public val tenantId: TenantId,
    public val ownerUserId: UserId? = null,
    public val ownerKind: String,
    public val displayName: String,
    public val osPlatform: OsPlatform,
    public val hostname: String,
    public val nextConnectionGeneration: Long,
    public val lastHeartbeatAt: Instant? = null,
    public val revokedAt: Instant? = null,
    public val createdAt: Instant,
    public val online: Boolean,
    public val ownerInstanceId: String? = null,
)

@Serializable
public data class AdminDeviceTokenRecord(
    public val tokenId: String,
    public val label: String,
    public val role: TokenRole,
    public val userId: UserId? = null,
    public val tenantId: TenantId? = null,
    public val boundEnvironmentId: EnvironmentId? = null,
    public val createdAt: Instant,
    public val expiresAt: Instant? = null,
    public val revokedAt: Instant? = null,
    public val lastUsedAt: Instant? = null,
)

@Serializable
public data class AdminBrowserSessionRecord(
    public val sessionIdHash: String,
    public val userId: UserId,
    public val tenantId: TenantId,
    public val tokenId: String? = null,
    public val authMethod: String,
    public val createdAt: Instant,
    public val expiresAt: Instant,
    public val revokedAt: Instant? = null,
    public val lastSeenAt: Instant? = null,
)

/**
 * Snapshot of `/admin/api/v1/system/status`.
 *
 * @property version Running Admin backend software version (`A`), distinct from the database [schemaVersion] (`D`).
 * @property postgresHealthy Connectivity result of the PostgreSQL readiness probe; independent of [schemaVersion]
 *   and the global system-counts group (PostgreSQL can be reachable while the schema gate or counts are unavailable).
 * @property schemaVersion Canonical three-part PostgreSQL schema version (`D`, `major.minor.patch`, distinct from
 *   software [version] `A`; `D != A` is valid when no schema change occurred) from the global system-counts query;
 *   `null` iff the schema gate failed or counts were not obtained.
 * @property invitationsEnabled Policy flag from the same system-counts query as [schemaVersion]; present together with
 *   [tenantCount], [activeUserCount], [deletingUserCount], [activeDeviceTokenCount], [activeSessionCount], and
 *   [pendingInvitationCount], or all `null` when counts were not obtained.
 * @property tenantCount Total tenant count from the same system-counts query as [schemaVersion]; `null` only when counts were not obtained.
 * @property activeUserCount Active user count from the same system-counts query as [schemaVersion]; `null` only when counts were not obtained.
 * @property deletingUserCount Deleting user count from the same system-counts query as [schemaVersion]; `null` only when counts were not obtained.
 * @property activeDeviceTokenCount Active device token count from the same system-counts query as [schemaVersion]; `null` only when counts were not obtained.
 * @property activeSessionCount Active browser session count from the same system-counts query as [schemaVersion]; `null` only when counts were not obtained.
 * @property pendingInvitationCount Pending invitation count from the same system-counts query as [schemaVersion]; `null` only when counts were not obtained.
 */
@Serializable
public data class AdminSystemStatus(
    public val version: String,
    public val bindHost: String,
    public val bindPort: Int,
    public val tlsEnabled: Boolean,
    public val insecureHttp: Boolean,
    public val trustedProxyCount: Int,
    public val sessionTtlSeconds: Long,
    public val postgresHealthy: Boolean,
    public val redisHealthy: Boolean,
    public val schemaVersion: String?,
    public val invitationsEnabled: Boolean?,
    public val tenantCount: Long?,
    public val activeUserCount: Long?,
    public val deletingUserCount: Long?,
    public val activeDeviceTokenCount: Long?,
    public val activeSessionCount: Long?,
    public val pendingInvitationCount: Long?,
) {
    init {
        if (schemaVersion != null) {
            require(isCanonicalSchemaVersion(schemaVersion)) {
                "schemaVersion must be a canonical three-part ASCII version (major.minor.patch)."
            }
        }
    }
}

private fun isCanonicalSchemaVersion(raw: String): Boolean {
    if (raw.isEmpty()) return false
    var segmentIndex = 0
    var segmentLength = 0
    var firstDigit = -1
    var accumulator = 0L
    for (index in raw.indices) {
        val ch = raw[index]
        if (ch == '.') {
            if (segmentLength == 0 || segmentIndex >= 2) return false
            segmentIndex += 1
            segmentLength = 0
            firstDigit = -1
            accumulator = 0L
        } else if (ch in '0'..'9') {
            val digit = ch.code - '0'.code
            if (segmentLength == 0) {
                firstDigit = digit
            } else if (firstDigit == 0) {
                return false
            }
            accumulator = accumulator * 10L + digit.toLong()
            if (accumulator > Int.MAX_VALUE.toLong()) return false
            segmentLength += 1
        } else {
            return false
        }
    }
    return segmentLength > 0 && segmentIndex == 2
}

@Serializable
public data class AdminSystemPolicy(
    public val invitationsEnabled: Boolean,
    public val updatedAt: Instant,
)

@Serializable
public data class AdminUpdateSystemPolicyRequest(
    public val invitationsEnabled: Boolean,
)

@Serializable
public enum class AdminAuditOutcome {
    @SerialName("succeeded") Succeeded,
    @SerialName("accepted") Accepted,
    @SerialName("rejected") Rejected,
    @SerialName("failed") Failed,
}

@Serializable
public enum class AdminAuditTargetType {
    @SerialName("tenant") Tenant,
    @SerialName("user") User,
    @SerialName("invitation") Invitation,
    @SerialName("environment") Environment,
    @SerialName("device_token") DeviceToken,
    @SerialName("browser_session") BrowserSession,
    @SerialName("policy") Policy,
    @SerialName("admin_session") AdminSession,
}

@Serializable
public data class AdminAuditLogRecord(
    public val auditId: Long,
    public val occurredAt: Instant,
    public val sourceIp: String,
    public val action: String,
    public val targetType: AdminAuditTargetType,
    public val targetId: String,
    public val outcome: AdminAuditOutcome,
    public val detail: JsonObject,
)
