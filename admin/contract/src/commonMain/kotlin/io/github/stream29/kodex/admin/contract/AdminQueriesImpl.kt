package io.github.stream29.kodex.admin.contract

import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.identity.validUserId
import kotlin.time.Instant

private const val ParamLimit: String = "limit"
private const val ParamOffset: String = "offset"
private const val ParamQuery: String = "q"
private const val ParamIncludeDeleting: String = "includeDeleting"
private const val ParamIncludeRevoked: String = "includeRevoked"
private const val ParamTenantId: String = "tenantId"
private const val ParamUserId: String = "userId"
private const val ParamEnvironmentId: String = "environmentId"
private const val ParamRole: String = "role"
private const val ParamStatus: String = "status"
private const val ParamFrom: String = "from"
private const val ParamTo: String = "to"
private const val ParamAction: String = "action"
private const val ParamTargetType: String = "targetType"
private const val ParamTargetId: String = "targetId"
private const val ParamOutcome: String = "outcome"

private sealed interface SingleParam {
    data object Absent : SingleParam
    data class Present(val value: String) : SingleParam
    data object Duplicate : SingleParam
}

public actual fun TenantRole.wireName(): String = when (this) {
    TenantRole.Owner -> "owner"
    TenantRole.Admin -> "admin"
    TenantRole.Member -> "member"
}

public actual fun AdminUserStatus.wireName(): String = when (this) {
    AdminUserStatus.Active -> "active"
    AdminUserStatus.Deleting -> "deleting"
}

public actual fun TokenRole.wireName(): String = name

public actual fun AdminAuditTargetType.wireName(): String = when (this) {
    AdminAuditTargetType.Tenant -> "tenant"
    AdminAuditTargetType.User -> "user"
    AdminAuditTargetType.Invitation -> "invitation"
    AdminAuditTargetType.Environment -> "environment"
    AdminAuditTargetType.DeviceToken -> "device_token"
    AdminAuditTargetType.BrowserSession -> "browser_session"
    AdminAuditTargetType.Policy -> "policy"
    AdminAuditTargetType.AdminSession -> "admin_session"
}

public actual fun AdminAuditOutcome.wireName(): String = when (this) {
    AdminAuditOutcome.Succeeded -> "succeeded"
    AdminAuditOutcome.Accepted -> "accepted"
    AdminAuditOutcome.Rejected -> "rejected"
    AdminAuditOutcome.Failed -> "failed"
}

public actual fun parseTenantRoleOrNull(raw: String): TenantRole? =
    TenantRole.entries.firstOrNull { it.wireName().equals(raw, ignoreCase = true) }

public actual fun parseAdminUserStatusOrNull(raw: String): AdminUserStatus? =
    AdminUserStatus.entries.firstOrNull { it.wireName().equals(raw, ignoreCase = true) }

public actual fun parseTokenRoleOrNull(raw: String): TokenRole? =
    TokenRole.entries.firstOrNull { it.wireName().equals(raw, ignoreCase = true) }

public actual fun parseAdminAuditTargetTypeOrNull(raw: String): AdminAuditTargetType? =
    AdminAuditTargetType.entries.firstOrNull { it.wireName().equals(raw, ignoreCase = true) }

public actual fun parseAdminAuditOutcomeOrNull(raw: String): AdminAuditOutcome? =
    AdminAuditOutcome.entries.firstOrNull { it.wireName().equals(raw, ignoreCase = true) }

public actual fun parseAdminInstantOrNull(raw: String): Instant? {
    if ('\u0000' in raw || raw.isBlank() || raw != raw.trim()) return null
    return try {
        Instant.parse(raw)
    } catch (_: IllegalArgumentException) {
        null
    }
}

public actual fun parseAdminPageRequest(
    params: Map<String, List<String>>,
): AdminQueryParseResult<AdminPageRequest> {
    val limit = when (val parsed = parseOptionalParam(params, ParamLimit, ::parseLimitValue)) {
        is AdminQueryParseResult.Success -> parsed.value ?: AdminRoutes.DefaultPageLimit
        is AdminQueryParseResult.Failure -> return parsed
    }
    val offset = when (val parsed = parseOptionalParam(params, ParamOffset, ::parseOffsetValue)) {
        is AdminQueryParseResult.Success -> parsed.value ?: 0
        is AdminQueryParseResult.Failure -> return parsed
    }
    return AdminQueryParseResult.Success(AdminPageRequest(limit = limit, offset = offset))
}

public actual fun parseAdminTenantQuery(
    params: Map<String, List<String>>,
): AdminQueryParseResult<AdminPageQuery<AdminTenantFilter>> {
    val page = when (val parsed = parseAdminPageRequest(params)) {
        is AdminQueryParseResult.Success -> parsed.value
        is AdminQueryParseResult.Failure -> return parsed
    }
    val query = when (val parsed = parseOptionalParam(params, ParamQuery, ::parseTextValue)) {
        is AdminQueryParseResult.Success -> parsed.value
        is AdminQueryParseResult.Failure -> return parsed
    }
    val includeDeleting = when (val parsed = parseOptionalParam(params, ParamIncludeDeleting, ::parseBooleanValue)) {
        is AdminQueryParseResult.Success -> parsed.value ?: true
        is AdminQueryParseResult.Failure -> return parsed
    }
    return AdminQueryParseResult.Success(
        AdminPageQuery(
            filter = AdminTenantFilter(query = query, includeDeleting = includeDeleting),
            page = page,
        ),
    )
}

public actual fun parseAdminUserQuery(
    params: Map<String, List<String>>,
): AdminQueryParseResult<AdminPageQuery<AdminUserFilter>> {
    val page = when (val parsed = parseAdminPageRequest(params)) {
        is AdminQueryParseResult.Success -> parsed.value
        is AdminQueryParseResult.Failure -> return parsed
    }
    val tenantId = when (val parsed = parseOptionalParam(params, ParamTenantId, ::parseTenantIdValue)) {
        is AdminQueryParseResult.Success -> parsed.value
        is AdminQueryParseResult.Failure -> return parsed
    }
    val role = when (val parsed = parseOptionalEnumParam(params, ParamRole, ::parseTenantRoleOrNull)) {
        is AdminQueryParseResult.Success -> parsed.value
        is AdminQueryParseResult.Failure -> return parsed
    }
    val status = when (val parsed = parseOptionalEnumParam(params, ParamStatus, ::parseAdminUserStatusOrNull)) {
        is AdminQueryParseResult.Success -> parsed.value
        is AdminQueryParseResult.Failure -> return parsed
    }
    val query = when (val parsed = parseOptionalParam(params, ParamQuery, ::parseTextValue)) {
        is AdminQueryParseResult.Success -> parsed.value
        is AdminQueryParseResult.Failure -> return parsed
    }
    return AdminQueryParseResult.Success(
        AdminPageQuery(
            filter = AdminUserFilter(
                tenantId = tenantId,
                role = role,
                status = status,
                query = query,
            ),
            page = page,
        ),
    )
}

public actual fun parseAdminEnvironmentQuery(
    params: Map<String, List<String>>,
): AdminQueryParseResult<AdminPageQuery<AdminEnvironmentFilter>> {
    val page = when (val parsed = parseAdminPageRequest(params)) {
        is AdminQueryParseResult.Success -> parsed.value
        is AdminQueryParseResult.Failure -> return parsed
    }
    val tenantId = when (val parsed = parseOptionalParam(params, ParamTenantId, ::parseTenantIdValue)) {
        is AdminQueryParseResult.Success -> parsed.value
        is AdminQueryParseResult.Failure -> return parsed
    }
    val userId = when (val parsed = parseOptionalParam(params, ParamUserId, ::parseUserIdValue)) {
        is AdminQueryParseResult.Success -> parsed.value
        is AdminQueryParseResult.Failure -> return parsed
    }
    val includeRevoked = when (val parsed = parseOptionalParam(params, ParamIncludeRevoked, ::parseBooleanValue)) {
        is AdminQueryParseResult.Success -> parsed.value ?: true
        is AdminQueryParseResult.Failure -> return parsed
    }
    return AdminQueryParseResult.Success(
        AdminPageQuery(
            filter = AdminEnvironmentFilter(
                tenantId = tenantId,
                userId = userId,
                includeRevoked = includeRevoked,
            ),
            page = page,
        ),
    )
}

public actual fun parseAdminDeviceTokenQuery(
    params: Map<String, List<String>>,
): AdminQueryParseResult<AdminPageQuery<AdminDeviceTokenFilter>> {
    val page = when (val parsed = parseAdminPageRequest(params)) {
        is AdminQueryParseResult.Success -> parsed.value
        is AdminQueryParseResult.Failure -> return parsed
    }
    val tenantId = when (val parsed = parseOptionalParam(params, ParamTenantId, ::parseTenantIdValue)) {
        is AdminQueryParseResult.Success -> parsed.value
        is AdminQueryParseResult.Failure -> return parsed
    }
    val userId = when (val parsed = parseOptionalParam(params, ParamUserId, ::parseUserIdValue)) {
        is AdminQueryParseResult.Success -> parsed.value
        is AdminQueryParseResult.Failure -> return parsed
    }
    val environmentId = when (val parsed = parseOptionalParam(params, ParamEnvironmentId, ::parseEnvironmentIdValue)) {
        is AdminQueryParseResult.Success -> parsed.value
        is AdminQueryParseResult.Failure -> return parsed
    }
    val role = when (val parsed = parseOptionalEnumParam(params, ParamRole, ::parseTokenRoleOrNull)) {
        is AdminQueryParseResult.Success -> parsed.value
        is AdminQueryParseResult.Failure -> return parsed
    }
    val includeRevoked = when (val parsed = parseOptionalParam(params, ParamIncludeRevoked, ::parseBooleanValue)) {
        is AdminQueryParseResult.Success -> parsed.value ?: true
        is AdminQueryParseResult.Failure -> return parsed
    }
    return AdminQueryParseResult.Success(
        AdminPageQuery(
            filter = AdminDeviceTokenFilter(
                tenantId = tenantId,
                userId = userId,
                environmentId = environmentId,
                role = role,
                includeRevoked = includeRevoked,
            ),
            page = page,
        ),
    )
}

public actual fun parseAdminBrowserSessionQuery(
    params: Map<String, List<String>>,
): AdminQueryParseResult<AdminPageQuery<AdminBrowserSessionFilter>> {
    val page = when (val parsed = parseAdminPageRequest(params)) {
        is AdminQueryParseResult.Success -> parsed.value
        is AdminQueryParseResult.Failure -> return parsed
    }
    val tenantId = when (val parsed = parseOptionalParam(params, ParamTenantId, ::parseTenantIdValue)) {
        is AdminQueryParseResult.Success -> parsed.value
        is AdminQueryParseResult.Failure -> return parsed
    }
    val userId = when (val parsed = parseOptionalParam(params, ParamUserId, ::parseUserIdValue)) {
        is AdminQueryParseResult.Success -> parsed.value
        is AdminQueryParseResult.Failure -> return parsed
    }
    val includeRevoked = when (val parsed = parseOptionalParam(params, ParamIncludeRevoked, ::parseBooleanValue)) {
        is AdminQueryParseResult.Success -> parsed.value ?: false
        is AdminQueryParseResult.Failure -> return parsed
    }
    return AdminQueryParseResult.Success(
        AdminPageQuery(
            filter = AdminBrowserSessionFilter(
                tenantId = tenantId,
                userId = userId,
                includeRevoked = includeRevoked,
            ),
            page = page,
        ),
    )
}

public actual fun parseAdminAuditLogQuery(
    params: Map<String, List<String>>,
): AdminQueryParseResult<AdminPageQuery<AdminAuditLogFilter>> {
    val page = when (val parsed = parseAdminPageRequest(params)) {
        is AdminQueryParseResult.Success -> parsed.value
        is AdminQueryParseResult.Failure -> return parsed
    }
    val from = when (val parsed = parseOptionalParam(params, ParamFrom, ::parseInstantValue)) {
        is AdminQueryParseResult.Success -> parsed.value
        is AdminQueryParseResult.Failure -> return parsed
    }
    val to = when (val parsed = parseOptionalParam(params, ParamTo, ::parseInstantValue)) {
        is AdminQueryParseResult.Success -> parsed.value
        is AdminQueryParseResult.Failure -> return parsed
    }
    if (from != null && to != null && from > to) {
        return AdminQueryParseResult.Failure(ParamFrom, "from must not be later than to.")
    }
    val action = when (val parsed = parseOptionalParam(params, ParamAction, ::parseTextValue)) {
        is AdminQueryParseResult.Success -> parsed.value
        is AdminQueryParseResult.Failure -> return parsed
    }
    val targetType = when (val parsed = parseOptionalEnumParam(params, ParamTargetType, ::parseAdminAuditTargetTypeOrNull)) {
        is AdminQueryParseResult.Success -> parsed.value
        is AdminQueryParseResult.Failure -> return parsed
    }
    val targetId = when (val parsed = parseOptionalParam(params, ParamTargetId, ::parseTextValue)) {
        is AdminQueryParseResult.Success -> parsed.value
        is AdminQueryParseResult.Failure -> return parsed
    }
    val outcome = when (val parsed = parseOptionalEnumParam(params, ParamOutcome, ::parseAdminAuditOutcomeOrNull)) {
        is AdminQueryParseResult.Success -> parsed.value
        is AdminQueryParseResult.Failure -> return parsed
    }
    return AdminQueryParseResult.Success(
        AdminPageQuery(
            filter = AdminAuditLogFilter(
                from = from,
                to = to,
                action = action,
                targetType = targetType,
                targetId = targetId,
                outcome = outcome,
            ),
            page = page,
        ),
    )
}

public actual fun encodeAdminTenantQuery(
    query: AdminPageQuery<AdminTenantFilter>,
): List<Pair<String, String>> = buildList {
    addOptionalText(ParamQuery, query.filter.query)
    add(ParamIncludeDeleting to query.filter.includeDeleting.toString())
    addPage(query.page)
}

public actual fun encodeAdminUserQuery(
    query: AdminPageQuery<AdminUserFilter>,
): List<Pair<String, String>> = buildList {
    query.filter.tenantId?.let { add(ParamTenantId to it.value) }
    query.filter.role?.let { add(ParamRole to it.wireName()) }
    query.filter.status?.let { add(ParamStatus to it.wireName()) }
    addOptionalText(ParamQuery, query.filter.query)
    addPage(query.page)
}

public actual fun encodeAdminEnvironmentQuery(
    query: AdminPageQuery<AdminEnvironmentFilter>,
): List<Pair<String, String>> = buildList {
    query.filter.tenantId?.let { add(ParamTenantId to it.value) }
    query.filter.userId?.let { add(ParamUserId to it.value) }
    add(ParamIncludeRevoked to query.filter.includeRevoked.toString())
    addPage(query.page)
}

public actual fun encodeAdminDeviceTokenQuery(
    query: AdminPageQuery<AdminDeviceTokenFilter>,
): List<Pair<String, String>> = buildList {
    query.filter.tenantId?.let { add(ParamTenantId to it.value) }
    query.filter.userId?.let { add(ParamUserId to it.value) }
    addOptionalEnvironmentId(query.filter.environmentId)
    query.filter.role?.let { add(ParamRole to it.wireName()) }
    add(ParamIncludeRevoked to query.filter.includeRevoked.toString())
    addPage(query.page)
}

public actual fun encodeAdminBrowserSessionQuery(
    query: AdminPageQuery<AdminBrowserSessionFilter>,
): List<Pair<String, String>> = buildList {
    query.filter.tenantId?.let { add(ParamTenantId to it.value) }
    query.filter.userId?.let { add(ParamUserId to it.value) }
    add(ParamIncludeRevoked to query.filter.includeRevoked.toString())
    addPage(query.page)
}

public actual fun encodeAdminAuditLogQuery(
    query: AdminPageQuery<AdminAuditLogFilter>,
): List<Pair<String, String>> {
    val from = query.filter.from
    val to = query.filter.to
    if (from != null && to != null) {
        require(from <= to) { "from must not be later than to." }
    }
    return buildList {
        from?.let { add(ParamFrom to it.toString()) }
        to?.let { add(ParamTo to it.toString()) }
        addOptionalText(ParamAction, query.filter.action)
        query.filter.targetType?.let { add(ParamTargetType to it.wireName()) }
        addOptionalText(ParamTargetId, query.filter.targetId)
        query.filter.outcome?.let { add(ParamOutcome to it.wireName()) }
        addPage(query.page)
    }
}

public actual fun lastAdminPageOffset(total: Long, limit: Int): Long {
    require(total >= 0L) { "total must be >= 0." }
    require(limit > 0) { "limit must be > 0." }
    return if (total == 0L) 0L else ((total - 1L) / limit.toLong()) * limit.toLong()
}

public actual fun isValidAdminPageWeak(page: AdminPage<*>): Boolean =
    projectAdminPage(page.total, page.limit, page.offset, page.items.size) != null

public actual fun isValidAdminPageStrict(
    requested: AdminPageRequest,
    page: AdminPage<*>,
): Boolean {
    if (!isValidAdminPageWeak(page)) return false
    if (page.limit != requested.limit || page.offset != requested.offset) return false
    val expectedCount = minOf(page.limit.toLong(), maxOf(page.total - page.offset.toLong(), 0L))
    return page.items.size.toLong() == expectedCount
}

public actual fun projectAdminPage(
    total: Long,
    limit: Int,
    offset: Int,
    itemCount: Int,
): AdminPageProjection? {
    if (total < 0L || limit <= 0 || offset < 0 || itemCount < 0) return null
    if (itemCount > limit) return null
    if (total == 0L && itemCount > 0) return null
    val offsetLong = offset.toLong()
    val itemCountLong = itemCount.toLong()
    if (offsetLong < total && itemCount == 0) return null
    if (itemCount > 0 && offsetLong + itemCountLong > total) return null
    if (total == 0L) return AdminPageProjection.Empty(offset = offset)
    if (offsetLong >= total) {
        return AdminPageProjection.OutOfRange(
            total = total,
            limit = limit,
            offset = offset,
            lastOffset = lastAdminPageOffset(total, limit),
        )
    }
    val limitLong = limit.toLong()
    val previousOffset = if (offset > 0) (offsetLong - limitLong).coerceAtLeast(0L).toInt() else null
    val nextOffsetLong = offsetLong + limitLong
    val nextOffset = if (nextOffsetLong < total && nextOffsetLong <= Int.MAX_VALUE.toLong()) {
        nextOffsetLong.toInt()
    } else {
        null
    }
    return AdminPageProjection.Items(
        total = total,
        limit = limit,
        offset = offset,
        rangeStart = offsetLong + 1L,
        rangeEnd = offsetLong + itemCountLong,
        previousOffset = previousOffset,
        nextOffset = nextOffset,
    )
}

private fun singleParam(params: Map<String, List<String>>, name: String): SingleParam {
    val values = params[name] ?: return SingleParam.Absent
    if (values.size > 1) return SingleParam.Duplicate
    if (values.isEmpty()) return SingleParam.Absent
    val value = values[0]
    if (value.isEmpty()) return SingleParam.Absent
    return SingleParam.Present(value)
}

private fun <T> parseOptionalParam(
    params: Map<String, List<String>>,
    name: String,
    parser: (name: String, raw: String) -> AdminQueryParseResult<T>,
): AdminQueryParseResult<T?> = when (val entry = singleParam(params, name)) {
    SingleParam.Absent -> AdminQueryParseResult.Success(null)
    SingleParam.Duplicate -> AdminQueryParseResult.Failure(name, "Duplicate query parameter: $name.")
    is SingleParam.Present -> {
        val raw = entry.value
        when {
            '\u0000' in raw -> AdminQueryParseResult.Failure(name, "$name must not contain NUL characters.")
            raw.isBlank() -> AdminQueryParseResult.Failure(name, "$name must not be blank.")
            else -> parser(name, raw)
        }
    }
}

private fun <T> parseOptionalEnumParam(
    params: Map<String, List<String>>,
    name: String,
    parser: (String) -> T?,
): AdminQueryParseResult<T?> = parseOptionalParam(params, name) { paramName, raw ->
    val parsed = parser(raw)
    if (parsed != null) AdminQueryParseResult.Success(parsed)
    else AdminQueryParseResult.Failure(paramName, "Invalid $paramName.")
}

private fun parseTenantIdValue(name: String, raw: String): AdminQueryParseResult<TenantId> = try {
    AdminQueryParseResult.Success(TenantId(raw))
} catch (_: IllegalArgumentException) {
    AdminQueryParseResult.Failure(name, "Invalid $name.")
}

private fun parseUserIdValue(name: String, raw: String): AdminQueryParseResult<UserId> =
    if (validUserId(raw)) AdminQueryParseResult.Success(UserId(raw))
    else AdminQueryParseResult.Failure(name, "Invalid $name.")

private fun parseEnvironmentIdValue(name: String, raw: String): AdminQueryParseResult<EnvironmentId> {
    if (raw != raw.trim()) {
        return AdminQueryParseResult.Failure(name, "$name must not have leading or trailing whitespace.")
    }
    return try {
        AdminQueryParseResult.Success(EnvironmentId(raw))
    } catch (_: IllegalArgumentException) {
        AdminQueryParseResult.Failure(name, "Invalid $name.")
    }
}

private fun parseTextValue(@Suppress("UNUSED_PARAMETER") name: String, raw: String): AdminQueryParseResult<String> =
    AdminQueryParseResult.Success(raw.trim())

private fun parseBooleanValue(name: String, raw: String): AdminQueryParseResult<Boolean> =
    raw.toBooleanStrictOrNull()?.let { AdminQueryParseResult.Success(it) }
        ?: AdminQueryParseResult.Failure(name, "$name must be 'true' or 'false'.")

private fun parseInstantValue(name: String, raw: String): AdminQueryParseResult<Instant> =
    parseAdminInstantOrNull(raw)?.let { AdminQueryParseResult.Success(it) }
        ?: AdminQueryParseResult.Failure(name, "Invalid $name timestamp.")

private fun parseLimitValue(name: String, raw: String): AdminQueryParseResult<Int> {
    if (!isAsciiUnsignedDigits(raw)) {
        return AdminQueryParseResult.Failure(name, "$name must be an integer in 1..${AdminRoutes.MaxPageLimit}.")
    }
    val parsed = raw.toIntOrNull()
    if (parsed == null || parsed !in 1..AdminRoutes.MaxPageLimit) {
        return AdminQueryParseResult.Failure(name, "$name must be an integer in 1..${AdminRoutes.MaxPageLimit}.")
    }
    return AdminQueryParseResult.Success(parsed)
}

private fun parseOffsetValue(name: String, raw: String): AdminQueryParseResult<Int> {
    if (!isAsciiUnsignedDigits(raw)) {
        return AdminQueryParseResult.Failure(name, "$name must be a non-negative integer.")
    }
    val parsed = raw.toIntOrNull()
        ?: return AdminQueryParseResult.Failure(name, "$name must be a non-negative integer.")
    return AdminQueryParseResult.Success(parsed)
}

private fun isAsciiUnsignedDigits(raw: String): Boolean =
    raw.isNotEmpty() && raw.all { it in '0'..'9' }

private fun MutableList<Pair<String, String>>.addOptionalText(name: String, raw: String?) {
    if (raw == null) return
    require('\u0000' !in raw) { "$name must not contain NUL characters." }
    val trimmed = raw.trim()
    if (trimmed.isNotEmpty()) add(name to trimmed)
}

private fun MutableList<Pair<String, String>>.addOptionalEnvironmentId(id: EnvironmentId?) {
    if (id == null) return
    require('\u0000' !in id.value) { "$ParamEnvironmentId must not contain NUL characters." }
    require(id.value == id.value.trim()) { "$ParamEnvironmentId must not have leading or trailing whitespace." }
    add(ParamEnvironmentId to id.value)
}

private fun MutableList<Pair<String, String>>.addPage(page: AdminPageRequest) {
    add(ParamLimit to page.limit.toString())
    add(ParamOffset to page.offset.toString())
}
