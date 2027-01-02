package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableSortKey
import io.github.stream29.kodex.app.sessioncatalog.contract.InitialScheduleVersion
import io.github.stream29.kodex.app.sessioncatalog.contract.PersonalQueryKey
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionCoverageBudgets
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionResyncReason
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionScope
import io.github.stream29.kodex.app.sessioncatalog.contract.QueryPageInfo
import io.github.stream29.kodex.app.sessioncatalog.contract.QueryPrefixEntry
import io.github.stream29.kodex.app.sessioncatalog.contract.QuerySegmentBounds
import io.github.stream29.kodex.app.sessioncatalog.contract.ScheduleProjection
import io.github.stream29.kodex.app.sessioncatalog.contract.ScheduleProjectionTrigger
import io.github.stream29.kodex.identity.AgentAction
import io.github.stream29.kodex.identity.AgentScope
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.canAccessAgent
import io.github.stream29.kodex.identity.currentUserOrNull
import io.github.stream29.kodex.identity.originalAgentCaller
import io.github.stream29.kodex.identity.reviewAgentAccess
import java.sql.Connection
import java.sql.ResultSet
import java.time.OffsetDateTime
import kotlin.time.Instant

/**
 * Validated G73 personal-workspace durable Schedule keyset page request (§5.3–§5.6, §6.3, U13).
 *
 * Strictly scoped to personal [PersonalQueryKey.Schedules] ordered by
 * [DurableSortKey.ScheduleIdAscKey] (`schedule_id ASC`), completely separate from CLI full
 * `ScheduleSummary` reads and their `enabled DESC, scheduled_at ASC NULLS LAST, schedule_id ASC`
 * ordering. Freezes [segment], optional [afterKeyExclusive] anchor, and bounded [limit] (`1..200`,
 * default `50`) without `OFFSET`.
 */
public data class PersonalScheduleKeysetPageRequest(
    public val queryKey: PersonalQueryKey.Schedules = PersonalQueryKey.Schedules(),
    public val segment: QuerySegmentBounds<DurableSortKey.ScheduleIdAscKey> = QuerySegmentBounds.initial(),
    public val afterKeyExclusive: DurableSortKey.ScheduleIdAscKey? = null,
    public val limit: Int = ProjectionCoverageBudgets.DEFAULT_PAGE_SIZE,
) {
    init {
        validateSchedulePageBounds(segment, afterKeyExclusive, limit)
    }

    /** Effective strict exclusive lower bound (`schedule_id > ?`) for this page within [segment]. */
    public val effectiveAfterExclusive: DurableSortKey.ScheduleIdAscKey?
        get() = afterKeyExclusive ?: segment.segmentStartExclusive
}

/**
 * One bounded, strictly ascending G73 personal durable Schedule keyset slice captured on a
 * caller-owned primary `REPEATABLE READ READ ONLY` connection (§2.5, §5.3–§5.6, U13).
 *
 * Carries complete closed [ScheduleProjection] items (real `schedules.version`, persisted business
 * `trigger`, `createdAt`, derived `nextRunAt`, and `deadLetterError`), deduplicated
 * [distinctRootAgentIds] in encounter order for same-RR `AgentRead` (`D + committedTurnClock`)
 * batch hydration, and [QueryPageInfo] computed via `LIMIT + 1`. Never carries `H`, `D`, `L`,
 * schedule counts, or CLI summary mirrors.
 */
public data class PersonalScheduleKeysetSlice(
    public val queryKey: PersonalQueryKey.Schedules,
    public val segment: QuerySegmentBounds<DurableSortKey.ScheduleIdAscKey>,
    public val afterKeyExclusive: DurableSortKey.ScheduleIdAscKey?,
    public val schedules: List<ScheduleProjection>,
    public val distinctRootAgentIds: Set<AgentId>,
    public val pageInfo: QueryPageInfo<DurableSortKey.ScheduleIdAscKey>,
) {
    init {
        validateSchedulePageBounds(segment, afterKeyExclusive, pageInfo.requestedLimit)
        require(schedules.size <= pageInfo.requestedLimit) {
            "PersonalScheduleKeysetSlice schedules size (${schedules.size}) exceeds requestedLimit (${pageInfo.requestedLimit})."
        }
        val effectiveAfter = afterKeyExclusive ?: segment.segmentStartExclusive
        val expectedRoots = LinkedHashSet<AgentId>(schedules.size)
        for (index in schedules.indices) {
            val schedule = schedules[index]
            val sortKey = DurableSortKey.ScheduleIdAscKey(schedule.scheduleId)
            if (effectiveAfter != null) {
                require(sortKey > effectiveAfter) {
                    "Schedule sortKey ($sortKey) must be strictly after cursor ($effectiveAfter)."
                }
            }
            if (index > 0) {
                val previousId = schedules[index - 1].scheduleId
                require(previousId < schedule.scheduleId) {
                    "PersonalScheduleKeysetSlice must be strictly ordered by scheduleId ASC: $previousId vs ${schedule.scheduleId}."
                }
            }
            if (queryKey.rootAgentId != null) {
                require(schedule.rootAgentId == queryKey.rootAgentId) {
                    "Schedule ${schedule.scheduleId} rootAgentId (${schedule.rootAgentId}) != filtered ${queryKey.rootAgentId}."
                }
            }
            expectedRoots.add(schedule.rootAgentId)
        }
        require(distinctRootAgentIds == expectedRoots) {
            "PersonalScheduleKeysetSlice.distinctRootAgentIds must match exact deduplicated rootAgentIds of schedules."
        }
        val expectedTail = schedules.lastOrNull()?.let { DurableSortKey.ScheduleIdAscKey(it.scheduleId) }
        require(pageInfo.tailKeyInclusive == expectedTail) {
            "pageInfo.tailKeyInclusive (${pageInfo.tailKeyInclusive}) must match last schedule key ($expectedTail)."
        }
        if (pageInfo.hasMore) {
            require(schedules.size == pageInfo.requestedLimit) {
                "hasMore == true requires full page (${pageInfo.requestedLimit}), got ${schedules.size}."
            }
        }
    }

    /** Contiguous ordered `(scheduleId, ScheduleIdAscKey)` prefix entries matching `PersonalQueryCoverage`. */
    public val prefixEntries: List<QueryPrefixEntry<Long, DurableSortKey.ScheduleIdAscKey>>
        get() = schedules.map { schedule ->
            QueryPrefixEntry(
                id = schedule.scheduleId,
                sortKey = DurableSortKey.ScheduleIdAscKey(schedule.scheduleId),
            )
        }

    /** Deduplicated owning root [AgentId]s in first-seen page order for same-RR `D` batch loading. */
    public val orderedDistinctRootAgentIds: List<AgentId>
        get() = distinctRootAgentIds.toList()
}

/**
 * Fail-closed outcome of reading one G73 personal durable Schedule keyset page on a caller-owned
 * primary `REPEATABLE READ READ ONLY` connection (§5.3–§5.6, U13).
 */
public sealed interface PersonalScheduleKeysetResult {
    public data class Ready(
        public val owner: ProjectionOwner,
        public val value: PersonalScheduleKeysetSlice,
    ) : PersonalScheduleKeysetResult

    /** Caller is not authorized for self-only personal schedule workspace reads (§4.5, §5.3). */
    public data class Unauthorized(
        public val owner: ProjectionOwner,
    ) : PersonalScheduleKeysetResult

    /** Owner user or tenant is missing, deleting (`deleting_at IS NOT NULL`), or caller role drifted. */
    public data class PrincipalUnavailable(
        public val owner: ProjectionOwner,
    ) : PersonalScheduleKeysetResult

    /**
     * Durable schedule, owning root, or joined `scheduled_jobs` row violated structural invariants
     * (unknown `trigger_kind` or job status, invalid trigger shape, non-positive version/id,
     * subagent/archived/non-`Root.Scheduled` target, or owner/filter drift); fail closed.
     */
    public data class Corrupted(
        public val scope: ProjectionScope.Personal,
        public val reason: ProjectionResyncReason = ProjectionResyncReason.JournalCorruption,
    ) : PersonalScheduleKeysetResult
}

/**
 * Same-connection PostgreSQL durable keyset page reader for G73 personal workspace Schedules
 * ([PersonalQueryKey.Schedules], [DurableSortKey.ScheduleIdAscKey], §2.5, §5.3–§5.6, §6.3, U13).
 *
 * Invariants:
 * - Consumes strictly the caller's active primary `REPEATABLE READ READ ONLY` [Connection] and
 *   [ProjectionOwner] (or authenticated self [UserContext]); never opens, commits, or rolls back
 *   transactions, never writes or acquires locks, never reads Redis, and never creates caches.
 * - Enforces explicit `(tenant_id, owner_user_id)` ownership, active non-deleting user/tenant
 *   checks, and self-only personal + schedule domain permissions (`AgentAction.Personal` /
 *   `AgentAction.Schedule`); rejects cross-owner callers and unknown persisted enum values.
 * - Uses strict `schedule_id > ?` keyset bounds with `ORDER BY s.schedule_id ASC LIMIT (limit + 1)`
 *   and zero `OFFSET`, returning closed [ScheduleProjection] rows (including real `schedules.version`
 *   and persisted business `trigger`) plus deduplicated root IDs for same-RR `AgentRead` batch reads.
 * - Strictly separate from CLI full `summaries` (`ScheduleOrder`) and from schedule aggregate counts.
 */
public object PersonalScheduleKeysetReader {
    /**
     * Reads one bounded G73 personal Schedule durable page for [owner] on the caller's active
     * primary `REPEATABLE READ READ ONLY` [connection].
     */
    public fun readSchedulePage(
        connection: Connection,
        owner: ProjectionOwner,
        request: PersonalScheduleKeysetPageRequest = PersonalScheduleKeysetPageRequest(),
    ): PersonalScheduleKeysetResult = readSchedulePageInternal(
        connection = connection,
        owner = owner,
        explicitCaller = null,
        request = request,
    )

    /**
     * Convenience overload constructing [PersonalScheduleKeysetPageRequest] for [owner] on the
     * caller's active primary `REPEATABLE READ READ ONLY` [connection].
     */
    public fun readSchedulePage(
        connection: Connection,
        owner: ProjectionOwner,
        queryKey: PersonalQueryKey.Schedules = PersonalQueryKey.Schedules(),
        segment: QuerySegmentBounds<DurableSortKey.ScheduleIdAscKey> = QuerySegmentBounds.initial(),
        afterKeyExclusive: DurableSortKey.ScheduleIdAscKey? = null,
        limit: Int = ProjectionCoverageBudgets.DEFAULT_PAGE_SIZE,
    ): PersonalScheduleKeysetResult = readSchedulePage(
        connection = connection,
        owner = owner,
        request = PersonalScheduleKeysetPageRequest(
            queryKey = queryKey,
            segment = segment,
            afterKeyExclusive = afterKeyExclusive,
            limit = limit,
        ),
    )

    /**
     * Verifies self-only personal + schedule authorization for authenticated [caller] (including
     * role match and active user/tenant) and reads one bounded G73 personal Schedule durable page
     * on the caller's active primary `REPEATABLE READ READ ONLY` [connection].
     */
    public fun readSchedulePage(
        connection: Connection,
        caller: UserContext,
        request: PersonalScheduleKeysetPageRequest = PersonalScheduleKeysetPageRequest(),
    ): PersonalScheduleKeysetResult = readSchedulePageInternal(
        connection = connection,
        owner = ProjectionOwner(tenantId = caller.tenantId, ownerUserId = caller.userId),
        explicitCaller = caller,
        request = request,
    )

    /**
     * Convenience overload constructing [PersonalScheduleKeysetPageRequest] for authenticated
     * [caller] on the caller's active primary `REPEATABLE READ READ ONLY` [connection].
     */
    public fun readSchedulePage(
        connection: Connection,
        caller: UserContext,
        queryKey: PersonalQueryKey.Schedules = PersonalQueryKey.Schedules(),
        segment: QuerySegmentBounds<DurableSortKey.ScheduleIdAscKey> = QuerySegmentBounds.initial(),
        afterKeyExclusive: DurableSortKey.ScheduleIdAscKey? = null,
        limit: Int = ProjectionCoverageBudgets.DEFAULT_PAGE_SIZE,
    ): PersonalScheduleKeysetResult = readSchedulePage(
        connection = connection,
        caller = caller,
        request = PersonalScheduleKeysetPageRequest(
            queryKey = queryKey,
            segment = segment,
            afterKeyExclusive = afterKeyExclusive,
            limit = limit,
        ),
    )
}

private sealed interface ScheduleCallerAuthCheck {
    data class Authorized(val expectedRole: TenantRole?) : ScheduleCallerAuthCheck
    data object Unauthorized : ScheduleCallerAuthCheck
}

private enum class SchedulePrincipalCheck {
    Ready,
    Unauthorized,
    PrincipalUnavailable,
    Corrupted,
}

private fun readSchedulePageInternal(
    connection: Connection,
    owner: ProjectionOwner,
    explicitCaller: UserContext?,
    request: PersonalScheduleKeysetPageRequest,
): PersonalScheduleKeysetResult {
    val callerCheck = resolveAndAuthorizeScheduleCaller(owner, explicitCaller)
    if (callerCheck !is ScheduleCallerAuthCheck.Authorized) {
        return PersonalScheduleKeysetResult.Unauthorized(owner)
    }
    when (verifyPrimaryRrRoSchedulePrincipal(connection, owner, callerCheck.expectedRole)) {
        SchedulePrincipalCheck.Ready -> Unit
        SchedulePrincipalCheck.Unauthorized -> return PersonalScheduleKeysetResult.Unauthorized(owner)
        SchedulePrincipalCheck.PrincipalUnavailable -> return PersonalScheduleKeysetResult.PrincipalUnavailable(owner)
        SchedulePrincipalCheck.Corrupted -> return PersonalScheduleKeysetResult.Corrupted(
            scope = ProjectionScope.Personal(owner),
            reason = ProjectionResyncReason.JournalCorruption,
        )
    }

    val decoded = executePersonalScheduleKeysetQueryOrNull(
        connection = connection,
        owner = owner,
        request = request,
    ) ?: return PersonalScheduleKeysetResult.Corrupted(
        scope = ProjectionScope.Personal(owner),
        reason = ProjectionResyncReason.JournalCorruption,
    )

    val hasMore = decoded.size > request.limit
    val pageSchedules = if (hasMore) decoded.subList(0, request.limit).toList() else decoded
    val distinctRoots = LinkedHashSet<AgentId>(pageSchedules.size)
    for (schedule in pageSchedules) {
        distinctRoots.add(schedule.rootAgentId)
    }
    val tailKeyInclusive = pageSchedules.lastOrNull()?.let { DurableSortKey.ScheduleIdAscKey(it.scheduleId) }
    val pageInfo = QueryPageInfo(
        hasMore = hasMore,
        tailKeyInclusive = tailKeyInclusive,
        requestedLimit = request.limit,
    )
    return PersonalScheduleKeysetResult.Ready(
        owner = owner,
        value = PersonalScheduleKeysetSlice(
            queryKey = request.queryKey,
            segment = request.segment,
            afterKeyExclusive = request.afterKeyExclusive,
            schedules = pageSchedules,
            distinctRootAgentIds = distinctRoots,
            pageInfo = pageInfo,
        ),
    )
}

private fun validateSchedulePageBounds(
    segment: QuerySegmentBounds<DurableSortKey.ScheduleIdAscKey>,
    afterKeyExclusive: DurableSortKey.ScheduleIdAscKey?,
    limit: Int,
) {
    require(limit in ProjectionCoverageBudgets.MIN_PAGE_SIZE..ProjectionCoverageBudgets.MAX_PAGE_SIZE) {
        "PersonalScheduleKeyset limit must be in " +
            "${ProjectionCoverageBudgets.MIN_PAGE_SIZE}..${ProjectionCoverageBudgets.MAX_PAGE_SIZE}, got $limit."
    }
    val startExclusive = segment.segmentStartExclusive
    if (startExclusive != null && afterKeyExclusive != null) {
        require(afterKeyExclusive > startExclusive) {
            "PersonalScheduleKeyset afterKeyExclusive ($afterKeyExclusive) must be strictly after " +
                "segmentStartExclusive ($startExclusive)."
        }
    }
}

private fun resolveAndAuthorizeScheduleCaller(
    owner: ProjectionOwner,
    explicitCaller: UserContext?,
): ScheduleCallerAuthCheck {
    val boundCaller = currentUserOrNull()
    val effectiveCaller = when {
        explicitCaller != null -> {
            if (explicitCaller.tenantId != owner.tenantId || explicitCaller.userId != owner.ownerUserId) {
                return ScheduleCallerAuthCheck.Unauthorized
            }
            if (boundCaller != null) {
                if (boundCaller != explicitCaller || originalAgentCaller() != boundCaller) {
                    return ScheduleCallerAuthCheck.Unauthorized
                }
            }
            explicitCaller
        }
        boundCaller != null -> {
            if (boundCaller.tenantId != owner.tenantId || boundCaller.userId != owner.ownerUserId) {
                return ScheduleCallerAuthCheck.Unauthorized
            }
            if (originalAgentCaller() != boundCaller) {
                return ScheduleCallerAuthCheck.Unauthorized
            }
            boundCaller
        }
        else -> null
    }
    if (effectiveCaller != null && !isAuthorizedPersonalSchedulePrincipal(effectiveCaller)) {
        return ScheduleCallerAuthCheck.Unauthorized
    }
    return ScheduleCallerAuthCheck.Authorized(expectedRole = effectiveCaller?.role)
}

private fun isAuthorizedPersonalSchedulePrincipal(principal: UserContext): Boolean {
    if (reviewAgentAccess(principal, AgentAction.Personal) != AgentScope.Self) {
        return false
    }
    if (!principal.canAccessAgent(principal, AgentAction.Personal)) {
        return false
    }
    return principal.canAccessAgent(principal, AgentAction.Schedule)
}

private fun verifyPrimaryRrRoSchedulePrincipal(
    connection: Connection,
    owner: ProjectionOwner,
    expectedRole: TenantRole?,
): SchedulePrincipalCheck {
    check(!connection.isClosed) {
        "Personal schedule keyset read requires an open JDBC connection."
    }
    check(!connection.autoCommit) {
        "Personal schedule keyset read requires an active primary REPEATABLE READ READ ONLY transaction (autoCommit is true)."
    }
    connection.prepareStatement(VerifyPrimaryRrRoSchedulePrincipalSql).use { stmt ->
        stmt.setString(1, owner.tenantId.value)
        stmt.setString(2, owner.ownerUserId.value)
        stmt.executeQuery().use { rows ->
            check(rows.next()) { "Expected primary REPEATABLE READ READ ONLY principal verification row." }
            val isolation = rows.getString(1)
            val readOnly = rows.getString(2)
            val inRecovery = rows.getBoolean(3)
            val recoveryWasNull = rows.wasNull()
            check(isolation == "repeatable read" && readOnly == "on") {
                "Personal schedule keyset read requires a REPEATABLE READ READ ONLY transaction " +
                    "(got transaction_isolation='$isolation', transaction_read_only='$readOnly')."
            }
            check(!recoveryWasNull && !inRecovery) {
                "Personal schedule keyset read requires a primary PostgreSQL connection (pg_is_in_recovery=$inRecovery)."
            }
            val rawRole = rows.getString(4) ?: return SchedulePrincipalCheck.PrincipalUnavailable
            val actualRole = parseScheduleTenantRoleOrNull(rawRole) ?: return SchedulePrincipalCheck.Corrupted
            if (expectedRole != null && actualRole != expectedRole) {
                return SchedulePrincipalCheck.PrincipalUnavailable
            }
            val verifiedPrincipal = UserContext(
                userId = owner.ownerUserId,
                tenantId = owner.tenantId,
                role = actualRole,
            )
            if (!isAuthorizedPersonalSchedulePrincipal(verifiedPrincipal)) {
                return SchedulePrincipalCheck.Unauthorized
            }
            return SchedulePrincipalCheck.Ready
        }
    }
}

private fun executePersonalScheduleKeysetQueryOrNull(
    connection: Connection,
    owner: ProjectionOwner,
    request: PersonalScheduleKeysetPageRequest,
): List<ScheduleProjection>? {
    val queryKey = request.queryKey
    val effectiveAfter = request.effectiveAfterExclusive
    val predicates = ArrayList<String>(6)
    predicates += "a.tenant_id = ?"
    predicates += "a.owner_user_id = ?"
    predicates += ScheduleActiveOwnerGuardSql
    if (queryKey.environmentId != null) {
        predicates += "a.cwd_environment = ?"
    }
    if (queryKey.rootAgentId != null) {
        predicates += "s.root_agent_id = ?"
    }
    if (effectiveAfter != null) {
        predicates += "s.schedule_id > ?"
    }
    val sql = """
        SELECT
            s.schedule_id,
            s.version,
            s.root_agent_id,
            s.description,
            s.message,
            s.enabled,
            s.trigger_kind,
            s.trigger_at,
            s.cron,
            s.zone_id,
            s.created_at,
            j.scheduled_at,
            j.status,
            j.last_error,
            a.tenant_id,
            a.owner_user_id,
            a.parent_agent_id,
            a.root_agent_id,
            a.session_type,
            a.archived_at,
            a.cwd_environment
        FROM schedules AS s
        JOIN agents AS a
          ON a.agent_id = s.root_agent_id
        LEFT JOIN scheduled_jobs AS j
          ON j.kind = 'schedule.fire'
         AND j.job_key = s.schedule_id::text
        WHERE ${predicates.joinToString("\n          AND ")}
        ORDER BY s.schedule_id ASC
        LIMIT ?
    """.trimIndent()

    val fetchLimit = request.limit + 1
    val results = ArrayList<ScheduleProjection>(fetchLimit)
    var previousScheduleId: Long? = null
    connection.prepareStatement(sql).use { stmt ->
        var paramIndex = 1
        stmt.setString(paramIndex++, owner.tenantId.value)
        stmt.setString(paramIndex++, owner.ownerUserId.value)
        queryKey.environmentId?.let { stmt.setString(paramIndex++, it) }
        queryKey.rootAgentId?.let { stmt.setInt(paramIndex++, it.value) }
        effectiveAfter?.let { stmt.setLong(paramIndex++, it.scheduleId) }
        stmt.setInt(paramIndex, fetchLimit)
        stmt.executeQuery().use { rows ->
            while (rows.next()) {
                if (results.size >= fetchLimit) return null
                val projection = rows.decodeValidatedScheduleProjectionOrNull(
                    owner = owner,
                    queryKey = queryKey,
                    effectiveAfter = effectiveAfter,
                    previousScheduleId = previousScheduleId,
                ) ?: return null
                previousScheduleId = projection.scheduleId
                results.add(projection)
            }
        }
    }
    return results
}

private fun ResultSet.decodeValidatedScheduleProjectionOrNull(
    owner: ProjectionOwner,
    queryKey: PersonalQueryKey.Schedules,
    effectiveAfter: DurableSortKey.ScheduleIdAscKey?,
    previousScheduleId: Long?,
): ScheduleProjection? {
    val scheduleId = getLong(1)
    if (wasNull() || scheduleId < 1L) return null
    if (effectiveAfter != null && scheduleId <= effectiveAfter.scheduleId) return null
    if (previousScheduleId != null && scheduleId <= previousScheduleId) return null

    val version = getLong(2)
    if (wasNull() || version < InitialScheduleVersion) return null

    val rawRootAgentId = getInt(3)
    if (wasNull() || rawRootAgentId < 0) return null
    val rootAgentId = AgentId(rawRootAgentId)
    if (queryKey.rootAgentId != null && rootAgentId != queryKey.rootAgentId) return null

    val description = getString(4) ?: return null
    val message = getString(5) ?: return null
    val enabled = getBoolean(6)
    if (wasNull()) return null

    val triggerKind = getString(7) ?: return null
    val triggerAt = readScheduleInstantOrNull(8)
    val cron = getString(9)
    val zoneId = getString(10)
    val trigger = when (triggerKind) {
        ScheduleTriggerKindOneShot -> {
            if (triggerAt == null || cron != null || zoneId != null) return null
            ScheduleProjectionTrigger.OneShot(triggerAt = triggerAt)
        }
        ScheduleTriggerKindCron -> {
            if (triggerAt != null || cron.isNullOrBlank() || zoneId.isNullOrBlank()) return null
            ScheduleProjectionTrigger.Cron(cron = cron, zoneId = zoneId)
        }
        else -> return null
    }

    val createdAt = readScheduleInstantOrNull(11) ?: return null
    val scheduledAt = readScheduleInstantOrNull(12)
    val jobStatus = getString(13)
    val jobLastError = getString(14)
    when (jobStatus) {
        null -> if (scheduledAt != null || jobLastError != null) return null
        ScheduleJobStatusScheduled, ScheduleJobStatusClaimed -> if (scheduledAt == null) return null
        ScheduleJobStatusDeadLetter -> if (scheduledAt == null || jobLastError == null) return null
        else -> return null
    }

    val rowTenantId = getString(15) ?: return null
    val rowOwnerUserId = getString(16) ?: return null
    if (rowTenantId != owner.tenantId.value || rowOwnerUserId != owner.ownerUserId.value) return null
    if (getObject(17) != null) return null
    val agentRootId = getInt(18)
    if (wasNull() || agentRootId != rawRootAgentId) return null
    val sessionType = getString(19) ?: return null
    if (sessionType != ScheduledRootSessionType) return null
    if (getObject(20) != null) return null
    val environmentId = getString(21) ?: return null
    if (environmentId.isBlank()) return null
    if (queryKey.environmentId != null && environmentId != queryKey.environmentId) return null

    return ScheduleProjection(
        scheduleId = scheduleId,
        version = version,
        rootAgentId = rootAgentId,
        description = description,
        message = message,
        enabled = enabled,
        trigger = trigger,
        createdAt = createdAt,
        nextRunAt = if (enabled) scheduledAt else null,
        deadLetterError = if (jobStatus == ScheduleJobStatusDeadLetter) jobLastError else null,
    )
}

private fun parseScheduleTenantRoleOrNull(raw: String): TenantRole? = when (raw) {
    "owner" -> TenantRole.Owner
    "admin" -> TenantRole.Admin
    "member" -> TenantRole.Member
    else -> null
}

private fun ResultSet.readScheduleInstantOrNull(columnIndex: Int): Instant? {
    val javaInstant = getObject(columnIndex, OffsetDateTime::class.java)?.toInstant() ?: return null
    return Instant.fromEpochSeconds(javaInstant.epochSecond, javaInstant.nano)
}

private const val ScheduleTriggerKindOneShot: String = "one_shot"
private const val ScheduleTriggerKindCron: String = "cron"
private const val ScheduleJobStatusScheduled: String = "scheduled"
private const val ScheduleJobStatusClaimed: String = "claimed"
private const val ScheduleJobStatusDeadLetter: String = "dead_letter"
private const val ScheduledRootSessionType: String = "Root.Scheduled"

private const val ScheduleActiveOwnerGuardSql: String = """
    EXISTS (
        SELECT 1
        FROM users AS u
        JOIN tenants AS t ON t.tenant_id = u.tenant_id
        WHERE u.tenant_id = a.tenant_id
          AND u.user_id = a.owner_user_id
          AND u.deleting_at IS NULL
          AND t.deleting_at IS NULL
    )
"""

private const val VerifyPrimaryRrRoSchedulePrincipalSql: String = """
    SELECT
        pg_catalog.current_setting('transaction_isolation'),
        pg_catalog.current_setting('transaction_read_only'),
        pg_catalog.pg_is_in_recovery(),
        (
            SELECT u.tenant_role
            FROM users AS u
            JOIN tenants AS t ON t.tenant_id = u.tenant_id
            WHERE u.tenant_id = ?
              AND u.user_id = ?
              AND u.deleting_at IS NULL
              AND t.deleting_at IS NULL
        )
"""
