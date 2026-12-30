package io.github.stream29.kodex.admin.contract

import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.identity.UserId
import kotlin.time.Instant

/** Validated pagination window for admin list GET queries. */
public data class AdminPageRequest(
    public val limit: Int = AdminRoutes.DefaultPageLimit,
    public val offset: Int = 0,
) {
    init {
        require(limit in 1..AdminRoutes.MaxPageLimit) {
            "limit must be in 1..${AdminRoutes.MaxPageLimit}."
        }
        require(offset >= 0) {
            "offset must be >= 0."
        }
    }
}

/** Pairs a resource filter [filter] with its pagination window [page]. */
public data class AdminPageQuery<F>(
    public val filter: F,
    public val page: AdminPageRequest = AdminPageRequest(),
)

/** Filter parameters for `GET /admin/api/v1/tenants`. */
public data class AdminTenantFilter(
    public val query: String? = null,
    public val includeDeleting: Boolean = true,
)

/** Filter parameters for `GET /admin/api/v1/users`. */
public data class AdminUserFilter(
    public val tenantId: TenantId? = null,
    public val role: TenantRole? = null,
    public val status: AdminUserStatus? = null,
    public val query: String? = null,
)

/** Filter parameters for `GET /admin/api/v1/environments`. */
public data class AdminEnvironmentFilter(
    public val tenantId: TenantId? = null,
    public val userId: UserId? = null,
    public val includeRevoked: Boolean = true,
)

/** Filter parameters for `GET /admin/api/v1/access/device-tokens`. */
public data class AdminDeviceTokenFilter(
    public val tenantId: TenantId? = null,
    public val userId: UserId? = null,
    public val environmentId: EnvironmentId? = null,
    public val role: TokenRole? = null,
    public val includeRevoked: Boolean = true,
)

/** Filter parameters for `GET /admin/api/v1/access/browser-sessions`. */
public data class AdminBrowserSessionFilter(
    public val tenantId: TenantId? = null,
    public val userId: UserId? = null,
    public val includeRevoked: Boolean = false,
)

/** Filter parameters for `GET /admin/api/v1/audit-logs`. */
public data class AdminAuditLogFilter(
    public val from: Instant? = null,
    public val to: Instant? = null,
    public val action: String? = null,
    public val targetType: AdminAuditTargetType? = null,
    public val targetId: String? = null,
    public val outcome: AdminAuditOutcome? = null,
)

/** Result of strictly parsing admin GET query parameters. */
public sealed interface AdminQueryParseResult<out T> {
    public data class Success<T>(public val value: T) : AdminQueryParseResult<T>
    public data class Failure(public val parameter: String, public val message: String) : AdminQueryParseResult<Nothing>
}

/** Three-state overflow-safe projection of an admin list page response. */
public sealed interface AdminPageProjection {
    /** Confirmed empty result set (`total == 0`). */
    public data class Empty(public val offset: Int) : AdminPageProjection {
        public val canReturnFirst: Boolean get() = offset > 0
    }

    /** Valid empty page past the end of a non-empty result set (`total > 0 && offset >= total`). */
    public data class OutOfRange(
        public val total: Long,
        public val limit: Int,
        public val offset: Int,
        public val lastOffset: Long,
    ) : AdminPageProjection

    /** Non-empty slice strictly within `total` (`offset < total`). */
    public data class Items(
        public val total: Long,
        public val limit: Int,
        public val offset: Int,
        public val rangeStart: Long,
        public val rangeEnd: Long,
        public val previousOffset: Int?,
        public val nextOffset: Int?,
    ) : AdminPageProjection
}

/** Canonical wire name for [TenantRole] query parameters. */
public expect fun TenantRole.wireName(): String

/** Canonical wire name for [AdminUserStatus] query parameters. */
public expect fun AdminUserStatus.wireName(): String

/** Canonical wire name for [TokenRole] query parameters. */
public expect fun TokenRole.wireName(): String

/** Canonical wire name for [AdminAuditTargetType] query parameters. */
public expect fun AdminAuditTargetType.wireName(): String

/** Canonical wire name for [AdminAuditOutcome] query parameters. */
public expect fun AdminAuditOutcome.wireName(): String

/** Parses a non-blank [TenantRole] wire value case-insensitively without trimming; returns null otherwise. */
public expect fun parseTenantRoleOrNull(raw: String): TenantRole?

/** Parses a non-blank [AdminUserStatus] wire value case-insensitively without trimming; returns null otherwise. */
public expect fun parseAdminUserStatusOrNull(raw: String): AdminUserStatus?

/** Parses a non-blank [TokenRole] wire value case-insensitively without trimming; returns null otherwise. */
public expect fun parseTokenRoleOrNull(raw: String): TokenRole?

/** Parses a non-blank [AdminAuditTargetType] wire value case-insensitively without trimming; returns null otherwise. */
public expect fun parseAdminAuditTargetTypeOrNull(raw: String): AdminAuditTargetType?

/** Parses a non-blank [AdminAuditOutcome] wire value case-insensitively without trimming; returns null otherwise. */
public expect fun parseAdminAuditOutcomeOrNull(raw: String): AdminAuditOutcome?

/** Parses an ISO-8601 [Instant] without surrounding whitespace or NUL characters; returns null otherwise. */
public expect fun parseAdminInstantOrNull(raw: String): Instant?

/**
 * Strictly parses `limit` and `offset` from [params].
 * Duplicate known keys are rejected first; missing or explicit empty string `""` selects defaults;
 * unknown keys are ignored.
 */
public expect fun parseAdminPageRequest(
    params: Map<String, List<String>>,
): AdminQueryParseResult<AdminPageRequest>

/** Strictly parses `GET /admin/api/v1/tenants` query parameters; unknown keys are ignored. */
public expect fun parseAdminTenantQuery(
    params: Map<String, List<String>>,
): AdminQueryParseResult<AdminPageQuery<AdminTenantFilter>>

/** Strictly parses `GET /admin/api/v1/users` query parameters; unknown keys are ignored. */
public expect fun parseAdminUserQuery(
    params: Map<String, List<String>>,
): AdminQueryParseResult<AdminPageQuery<AdminUserFilter>>

/** Strictly parses `GET /admin/api/v1/environments` query parameters; unknown keys are ignored. */
public expect fun parseAdminEnvironmentQuery(
    params: Map<String, List<String>>,
): AdminQueryParseResult<AdminPageQuery<AdminEnvironmentFilter>>

/** Strictly parses `GET /admin/api/v1/access/device-tokens` query parameters; unknown keys are ignored. */
public expect fun parseAdminDeviceTokenQuery(
    params: Map<String, List<String>>,
): AdminQueryParseResult<AdminPageQuery<AdminDeviceTokenFilter>>

/** Strictly parses `GET /admin/api/v1/access/browser-sessions` query parameters; unknown keys are ignored. */
public expect fun parseAdminBrowserSessionQuery(
    params: Map<String, List<String>>,
): AdminQueryParseResult<AdminPageQuery<AdminBrowserSessionFilter>>

/** Strictly parses `GET /admin/api/v1/audit-logs` query parameters; unknown keys are ignored. */
public expect fun parseAdminAuditLogQuery(
    params: Map<String, List<String>>,
): AdminQueryParseResult<AdminPageQuery<AdminAuditLogFilter>>

/** Encodes [query] into canonical unescaped query parameter pairs for `GET /admin/api/v1/tenants`. */
public expect fun encodeAdminTenantQuery(
    query: AdminPageQuery<AdminTenantFilter>,
): List<Pair<String, String>>

/** Encodes [query] into canonical unescaped query parameter pairs for `GET /admin/api/v1/users`. */
public expect fun encodeAdminUserQuery(
    query: AdminPageQuery<AdminUserFilter>,
): List<Pair<String, String>>

/** Encodes [query] into canonical unescaped query parameter pairs for `GET /admin/api/v1/environments`. */
public expect fun encodeAdminEnvironmentQuery(
    query: AdminPageQuery<AdminEnvironmentFilter>,
): List<Pair<String, String>>

/** Encodes [query] into canonical unescaped query parameter pairs for `GET /admin/api/v1/access/device-tokens`. */
public expect fun encodeAdminDeviceTokenQuery(
    query: AdminPageQuery<AdminDeviceTokenFilter>,
): List<Pair<String, String>>

/** Encodes [query] into canonical unescaped query parameter pairs for `GET /admin/api/v1/access/browser-sessions`. */
public expect fun encodeAdminBrowserSessionQuery(
    query: AdminPageQuery<AdminBrowserSessionFilter>,
): List<Pair<String, String>>

/** Encodes [query] into canonical unescaped query parameter pairs for `GET /admin/api/v1/audit-logs`. */
public expect fun encodeAdminAuditLogQuery(
    query: AdminPageQuery<AdminAuditLogFilter>,
): List<Pair<String, String>>

/**
 * Computes the last valid page offset using `Long` arithmetic: `((total - 1L) / limit.toLong()) * limit.toLong()`.
 * Returns `0L` when [total] is `0L`.
 * @throws IllegalArgumentException if [total] < 0 or [limit] <= 0.
 */
public expect fun lastAdminPageOffset(total: Long, limit: Int): Long

/** Stage-1 weak consistency validation for an [AdminPage] response. */
public expect fun isValidAdminPageWeak(page: AdminPage<*>): Boolean

/** Stage-3 strict snapshot validation checking echoed [requested] window and exact slice cardinality. */
public expect fun isValidAdminPageStrict(requested: AdminPageRequest, page: AdminPage<*>): Boolean

/**
 * Validates Stage-1 weak invariants for `(total, limit, offset, itemCount)` and projects the slice
 * into [AdminPageProjection], or returns null when the page metadata is contradictory.
 */
public expect fun projectAdminPage(
    total: Long,
    limit: Int,
    offset: Int,
    itemCount: Int,
): AdminPageProjection?
