package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableSortKey
import io.github.stream29.kodex.app.sessioncatalog.contract.PersonalQueryKey
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionCoverageBudgets
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.app.sessioncatalog.contract.QueryPageInfo
import io.github.stream29.kodex.app.sessioncatalog.contract.QueryPrefixEntry
import io.github.stream29.kodex.app.sessioncatalog.contract.QuerySegmentBounds
import io.github.stream29.kodex.app.sessioncatalog.contract.RootLifecycleFilter
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskSessionStatus
import io.github.stream29.kodex.identity.AgentAction
import io.github.stream29.kodex.identity.AgentScope
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.canAccessAgent
import io.github.stream29.kodex.identity.currentUserOrNull
import io.github.stream29.kodex.identity.originalAgentCaller
import io.github.stream29.kodex.identity.reviewAgentAccess
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Types
import java.time.Instant as JavaInstant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import kotlin.time.Instant

/**
 * Validated single-page durable keyset request shared strictly by G86 personal
 * [PersonalQueryKey.TasksPartition] and G120 personal [PersonalQueryKey.SessionGroupPage]
 * (§5.1, §5.4, §5.6).
 *
 * Rejects all other [PersonalQueryKey] kinds (group heads, subagents, schedules), enforces
 * `1..200` page limits (default `50`), and guarantees any [afterKeyExclusive] anchor lies strictly
 * after a non-null frozen [QuerySegmentBounds.segmentStartExclusive]. Never accepts live
 * `ActiveSet` overlays as durable cursors.
 */
public data class PersonalRootKeysetPageRequest(
    public val queryKey: PersonalQueryKey,
    public val segment: QuerySegmentBounds<DurableSortKey.UpdatedAtDescAgentKey> = QuerySegmentBounds.initial(),
    public val afterKeyExclusive: DurableSortKey.UpdatedAtDescAgentKey? = null,
    public val limit: Int = ProjectionCoverageBudgets.DEFAULT_PAGE_SIZE,
) {
    init {
        require(queryKey is PersonalQueryKey.TasksPartition || queryKey is PersonalQueryKey.SessionGroupPage) {
            "PersonalRootKeysetPageRequest supports only TasksPartition and SessionGroupPage, got $queryKey."
        }
        validateRootPageBounds(segment, afterKeyExclusive, limit)
    }

    /** Effective exclusive lower bound in `updated_at DESC NULLS LAST, agent_id DESC` order. */
    public val effectiveAfterExclusive: DurableSortKey.UpdatedAtDescAgentKey?
        get() = afterKeyExclusive ?: segment.segmentStartExclusive
}

/**
 * One validated personal Sessions `(environmentId, cwdPath)` group page request inside a bounded
 * G120 multi-group expansion batch (§5.4, §5.6).
 */
public data class PersonalSessionGroupPageRequest(
    public val queryKey: PersonalQueryKey.SessionGroupPage,
    public val segment: QuerySegmentBounds<DurableSortKey.UpdatedAtDescAgentKey> = QuerySegmentBounds.initial(),
    public val afterKeyExclusive: DurableSortKey.UpdatedAtDescAgentKey? = null,
    public val limit: Int = ProjectionCoverageBudgets.DEFAULT_PAGE_SIZE,
) {
    init {
        validateRootPageBounds(segment, afterKeyExclusive, limit)
    }

    /** Effective exclusive lower bound in `updated_at DESC NULLS LAST, agent_id DESC` order. */
    public val effectiveAfterExclusive: DurableSortKey.UpdatedAtDescAgentKey?
        get() = afterKeyExclusive ?: segment.segmentStartExclusive

    public fun toRootPageRequest(): PersonalRootKeysetPageRequest = PersonalRootKeysetPageRequest(
        queryKey = queryKey,
        segment = segment,
        afterKeyExclusive = afterKeyExclusive,
        limit = limit,
    )
}

/**
 * Validated G120 personal multi-group expansion batch enforcing both §5.6 scale budgets:
 * at most [ProjectionCoverageBudgets.MAX_SESSION_GROUPS_PER_EXPAND] (`16`) distinct group requests
 * and total requested limit at most [ProjectionCoverageBudgets.MAX_SESSION_AGENTS_PER_RESPONSE]
 * (`200`). Exceeding either budget or duplicating a [PersonalQueryKey.SessionGroupPage] is rejected
 * explicitly without silent truncation.
 */
public data class PersonalSessionGroupBatchRequest(
    public val requests: List<PersonalSessionGroupPageRequest>,
) {
    public val totalRequestedLimit: Int

    init {
        require(requests.size <= ProjectionCoverageBudgets.MAX_SESSION_GROUPS_PER_EXPAND) {
            "G120 multi-group batch size (${requests.size}) exceeds max " +
                "${ProjectionCoverageBudgets.MAX_SESSION_GROUPS_PER_EXPAND}."
        }
        val seenKeys = HashSet<PersonalQueryKey.SessionGroupPage>(requests.size)
        var sum = 0L
        for (request in requests) {
            require(seenKeys.add(request.queryKey)) {
                "Duplicate SessionGroupPage request in G120 batch: ${request.queryKey}."
            }
            sum += request.limit.toLong()
        }
        require(sum <= ProjectionCoverageBudgets.MAX_SESSION_AGENTS_PER_RESPONSE.toLong()) {
            "G120 multi-group total requested limit ($sum) exceeds max " +
                "${ProjectionCoverageBudgets.MAX_SESSION_AGENTS_PER_RESPONSE}."
        }
        totalRequestedLimit = sum.toInt()
    }
}

/**
 * One bounded, strictly ordered durable root keyset slice produced inside a caller-owned primary
 * `REPEATABLE READ READ ONLY` snapshot (§5.3, §5.4).
 *
 * Carries only ordered `(agentId, UpdatedAtDescAgentKey)` entries and [QueryPageInfo] (determined
 * via `LIMIT + 1`, never `OFFSET`) for handoff to the same-RR `AgentRead` (`D + committedTurnClock`)
 * batch reader. Never carries `H`, durable aggregates, group headers, or live `ActiveSet` overlays.
 */
public data class PersonalRootKeysetSlice(
    public val queryKey: PersonalQueryKey,
    public val segment: QuerySegmentBounds<DurableSortKey.UpdatedAtDescAgentKey>,
    public val afterKeyExclusive: DurableSortKey.UpdatedAtDescAgentKey?,
    public val entries: List<QueryPrefixEntry<AgentId, DurableSortKey.UpdatedAtDescAgentKey>>,
    public val pageInfo: QueryPageInfo<DurableSortKey.UpdatedAtDescAgentKey>,
) {
    init {
        require(queryKey is PersonalQueryKey.TasksPartition || queryKey is PersonalQueryKey.SessionGroupPage) {
            "PersonalRootKeysetSlice supports only TasksPartition and SessionGroupPage, got $queryKey."
        }
        validateRootPageBounds(segment, afterKeyExclusive, pageInfo.requestedLimit)
        require(entries.size <= pageInfo.requestedLimit) {
            "PersonalRootKeysetSlice entries size (${entries.size}) exceeds requestedLimit (${pageInfo.requestedLimit})."
        }
        val effectiveAfter = afterKeyExclusive ?: segment.segmentStartExclusive
        val seenIds = HashSet<AgentId>(entries.size)
        for (index in entries.indices) {
            val entry = entries[index]
            require(entry.id == entry.sortKey.agentId) {
                "Entry id (${entry.id}) must match sortKey.agentId (${entry.sortKey.agentId})."
            }
            require(seenIds.add(entry.id)) {
                "PersonalRootKeysetSlice contains duplicate agentId=${entry.id}."
            }
            if (effectiveAfter != null) {
                require(entry.sortKey > effectiveAfter) {
                    "Entry sortKey (${entry.sortKey}) must be strictly after cursor ($effectiveAfter)."
                }
            }
            if (index > 0) {
                require(entries[index - 1].sortKey < entry.sortKey) {
                    "Entries must be strictly ordered: ${entries[index - 1].sortKey} vs ${entry.sortKey}."
                }
            }
        }
        require(entries.lastOrNull()?.sortKey == pageInfo.tailKeyInclusive) {
            "pageInfo.tailKeyInclusive (${pageInfo.tailKeyInclusive}) must match last entry sortKey " +
                "(${entries.lastOrNull()?.sortKey})."
        }
        if (pageInfo.hasMore) {
            require(entries.size == pageInfo.requestedLimit) {
                "hasMore == true requires full page (${pageInfo.requestedLimit}), got ${entries.size}."
            }
        }
    }

    /** Strictly ordered root [AgentId]s in this slice for same-RR `AgentRead` batch hydration. */
    public val orderedAgentIds: List<AgentId>
        get() = entries.map(QueryPrefixEntry<AgentId, DurableSortKey.UpdatedAtDescAgentKey>::id)

    /** Distinct root [AgentId]s in this slice preserving display order. */
    public val distinctAgentIds: Set<AgentId>
        get() = entries.mapTo(LinkedHashSet(entries.size)) { it.id }
}

/**
 * Multi-group durable root keyset batch returned by [PersonalRootKeysetReader.readSessionGroupPages]
 * in one bounded set-based SQL query on the caller's primary `REPEATABLE READ READ ONLY` connection
 * (§5.4, §5.6).
 *
 * [pages] matches the caller's exact request order (including empty groups) and
 * [orderedDistinctAgentIds] provides the deduplicated union of root IDs across all pages for one
 * same-RR `AgentRead` batch read.
 */
public data class PersonalSessionGroupKeysetBatch(
    public val pages: List<PersonalRootKeysetSlice>,
) {
    public val totalEntryCount: Int
    public val orderedDistinctAgentIds: List<AgentId>
    public val pagesByKey: Map<PersonalQueryKey.SessionGroupPage, PersonalRootKeysetSlice>

    init {
        require(pages.size <= ProjectionCoverageBudgets.MAX_SESSION_GROUPS_PER_EXPAND) {
            "PersonalSessionGroupKeysetBatch page count (${pages.size}) exceeds max " +
                "${ProjectionCoverageBudgets.MAX_SESSION_GROUPS_PER_EXPAND}."
        }
        var count = 0
        val distinct = LinkedHashSet<AgentId>()
        val map = LinkedHashMap<PersonalQueryKey.SessionGroupPage, PersonalRootKeysetSlice>(pages.size)
        for (page in pages) {
            val key = requireNotNull(page.queryKey as? PersonalQueryKey.SessionGroupPage) {
                "PersonalSessionGroupKeysetBatch requires SessionGroupPage keys, got ${page.queryKey}."
            }
            require(map.put(key, page) == null) {
                "Duplicate SessionGroupPage in PersonalSessionGroupKeysetBatch: $key."
            }
            count += page.entries.size
            for (entry in page.entries) {
                distinct.add(entry.id)
            }
        }
        require(count <= ProjectionCoverageBudgets.MAX_SESSION_AGENTS_PER_RESPONSE) {
            "PersonalSessionGroupKeysetBatch total entry count ($count) exceeds max " +
                "${ProjectionCoverageBudgets.MAX_SESSION_AGENTS_PER_RESPONSE}."
        }
        totalEntryCount = count
        orderedDistinctAgentIds = distinct.toList()
        pagesByKey = map
    }
}

/**
 * Result of executing a personal durable root keyset read inside a caller-owned primary
 * `REPEATABLE READ READ ONLY` transaction.
 */
public sealed interface PersonalRootKeysetResult<out T> {
    public data class Ready<out T>(
        public val owner: ProjectionOwner,
        public val value: T,
    ) : PersonalRootKeysetResult<T>

    /** Owner or tenant is missing, deleting (`deleting_at IS NOT NULL`), or bound caller drifted/mismatched. */
    public data class PrincipalUnavailable(
        public val owner: ProjectionOwner,
    ) : PersonalRootKeysetResult<Nothing>
}

/**
 * Same-connection PostgreSQL durable root keyset page reader shared by G86 personal
 * [PersonalQueryKey.TasksPartition] and G120 personal [PersonalQueryKey.SessionGroupPage]
 * (§5.1, §5.4, §5.6).
 *
 * Invariants:
 * - Consumes only the caller's active primary `REPEATABLE READ READ ONLY` [Connection] and
 *   [ProjectionOwner]; never opens/commits/rolls back transactions, never writes to PostgreSQL,
 *   never scans all entities, never uses `OFFSET`, and never consults Redis or `ActiveSet`.
 * - Enforces explicit `(tenant_id, owner_user_id)` scoping, active non-deleting user/tenant checks,
 *   and bound `UserContext` identity/role consistency whenever a user context is present.
 * - Aligns §5.1 durable four-bucket priority (`AwaitingReply > Running > Error > Idle`) with U02's
 *   closed ten-value `durable_phase` algebra, rejecting unknown query keys, unknown session/phase
 *   values, and over-budget requests.
 */
public object PersonalRootKeysetReader {
    /** Reads one bounded durable root page for [PersonalQueryKey.TasksPartition] or [PersonalQueryKey.SessionGroupPage]. */
    public fun readRootPage(
        connection: Connection,
        owner: ProjectionOwner,
        request: PersonalRootKeysetPageRequest,
    ): PersonalRootKeysetResult<PersonalRootKeysetSlice> {
        if (!verifyPrimaryRepeatableReadOnlyOwner(connection, owner)) {
            return PersonalRootKeysetResult.PrincipalUnavailable(owner)
        }
        val slice = when (val key = request.queryKey) {
            is PersonalQueryKey.TasksPartition -> executeTasksPartitionQuery(
                connection = connection,
                owner = owner,
                queryKey = key,
                segment = request.segment,
                afterKeyExclusive = request.afterKeyExclusive,
                limit = request.limit,
            )
            is PersonalQueryKey.SessionGroupPage -> executeSingleSessionGroupQuery(
                connection = connection,
                owner = owner,
                queryKey = key,
                segment = request.segment,
                afterKeyExclusive = request.afterKeyExclusive,
                limit = request.limit,
            )
            else -> throw IllegalArgumentException(
                "Unsupported PersonalQueryKey for root keyset page read: $key.",
            )
        }
        return PersonalRootKeysetResult.Ready(owner = owner, value = slice)
    }

    /** Reads one bounded G86 personal Tasks durable bucket page (`updated_at DESC NULLS LAST, agent_id DESC`). */
    public fun readTasksPartitionPage(
        connection: Connection,
        owner: ProjectionOwner,
        queryKey: PersonalQueryKey.TasksPartition,
        segment: QuerySegmentBounds<DurableSortKey.UpdatedAtDescAgentKey> = QuerySegmentBounds.initial(),
        afterKeyExclusive: DurableSortKey.UpdatedAtDescAgentKey? = null,
        limit: Int = ProjectionCoverageBudgets.DEFAULT_PAGE_SIZE,
    ): PersonalRootKeysetResult<PersonalRootKeysetSlice> = readRootPage(
        connection = connection,
        owner = owner,
        request = PersonalRootKeysetPageRequest(
            queryKey = queryKey,
            segment = segment,
            afterKeyExclusive = afterKeyExclusive,
            limit = limit,
        ),
    )

    /** Reads one bounded G120 personal Sessions `(environmentId, cwdPath)` group page (`updated_at DESC NULLS LAST, agent_id DESC`). */
    public fun readSessionGroupPage(
        connection: Connection,
        owner: ProjectionOwner,
        queryKey: PersonalQueryKey.SessionGroupPage,
        segment: QuerySegmentBounds<DurableSortKey.UpdatedAtDescAgentKey> = QuerySegmentBounds.initial(),
        afterKeyExclusive: DurableSortKey.UpdatedAtDescAgentKey? = null,
        limit: Int = ProjectionCoverageBudgets.DEFAULT_PAGE_SIZE,
    ): PersonalRootKeysetResult<PersonalRootKeysetSlice> = readRootPage(
        connection = connection,
        owner = owner,
        request = PersonalRootKeysetPageRequest(
            queryKey = queryKey,
            segment = segment,
            afterKeyExclusive = afterKeyExclusive,
            limit = limit,
        ),
    )

    /**
     * Reads up to `16` G120 personal [PersonalQueryKey.SessionGroupPage] slices (total `<= 200`
     * agents) in one bounded set-based SQL query on [connection] without per-group transactions.
     */
    public fun readSessionGroupPages(
        connection: Connection,
        owner: ProjectionOwner,
        batch: PersonalSessionGroupBatchRequest,
    ): PersonalRootKeysetResult<PersonalSessionGroupKeysetBatch> {
        if (!verifyPrimaryRepeatableReadOnlyOwner(connection, owner)) {
            return PersonalRootKeysetResult.PrincipalUnavailable(owner)
        }
        if (batch.requests.isEmpty()) {
            return PersonalRootKeysetResult.Ready(
                owner = owner,
                value = PersonalSessionGroupKeysetBatch(pages = emptyList()),
            )
        }
        val resultBatch = executeMultiSessionGroupQuery(
            connection = connection,
            owner = owner,
            requests = batch.requests,
        )
        return PersonalRootKeysetResult.Ready(owner = owner, value = resultBatch)
    }

    /** Convenience overload validating [requests] as a [PersonalSessionGroupBatchRequest]. */
    public fun readSessionGroupPages(
        connection: Connection,
        owner: ProjectionOwner,
        requests: List<PersonalSessionGroupPageRequest>,
    ): PersonalRootKeysetResult<PersonalSessionGroupKeysetBatch> = readSessionGroupPages(
        connection = connection,
        owner = owner,
        batch = PersonalSessionGroupBatchRequest(requests),
    )
}

private fun validateRootPageBounds(
    segment: QuerySegmentBounds<DurableSortKey.UpdatedAtDescAgentKey>,
    afterKeyExclusive: DurableSortKey.UpdatedAtDescAgentKey?,
    limit: Int,
) {
    require(limit in ProjectionCoverageBudgets.MIN_PAGE_SIZE..ProjectionCoverageBudgets.MAX_PAGE_SIZE) {
        "Root keyset page limit must be in " +
            "${ProjectionCoverageBudgets.MIN_PAGE_SIZE}..${ProjectionCoverageBudgets.MAX_PAGE_SIZE}, got $limit."
    }
    val startExclusive = segment.segmentStartExclusive
    if (startExclusive != null && afterKeyExclusive != null) {
        require(afterKeyExclusive > startExclusive) {
            "afterKeyExclusive ($afterKeyExclusive) must be strictly after segmentStartExclusive ($startExclusive)."
        }
    }
}

private fun verifyPrimaryRepeatableReadOnlyOwner(
    connection: Connection,
    owner: ProjectionOwner,
): Boolean {
    check(!connection.isClosed) {
        "Personal root keyset read requires an open JDBC connection."
    }
    check(!connection.autoCommit) {
        "Personal root keyset read requires an active primary REPEATABLE READ READ ONLY transaction (autoCommit is true)."
    }
    val boundCaller = currentUserOrNull()
    if (boundCaller != null) {
        if (boundCaller.tenantId != owner.tenantId || boundCaller.userId != owner.ownerUserId) {
            return false
        }
        val originalCaller = originalAgentCaller()
        if (originalCaller != boundCaller) {
            return false
        }
        if (!isPersonalAccessPermitted(boundCaller)) {
            return false
        }
    }
    connection.prepareStatement(VerifyPrimaryRrRoOwnerSql).use { stmt ->
        stmt.setString(1, owner.tenantId.value)
        stmt.setString(2, owner.ownerUserId.value)
        stmt.executeQuery().use { rows ->
            check(rows.next()) { "Expected primary REPEATABLE READ READ ONLY principal verification row." }
            val isolation = rows.getString(1)
            val readOnly = rows.getString(2)
            val inRecovery = rows.getBoolean(3)
            val recoveryWasNull = rows.wasNull()
            check(isolation == "repeatable read" && readOnly == "on") {
                "Personal root keyset read requires a REPEATABLE READ READ ONLY transaction " +
                    "(got transaction_isolation='$isolation', transaction_read_only='$readOnly')."
            }
            check(!recoveryWasNull && !inRecovery) {
                "Personal root keyset read requires a primary PostgreSQL connection (pg_is_in_recovery=$inRecovery)."
            }
            val rawRole = rows.getString(4) ?: return false
            val actualRole = parseKnownTenantRoleOrNull(rawRole) ?: return false
            val principal = UserContext(
                userId = owner.ownerUserId,
                tenantId = owner.tenantId,
                role = actualRole,
            )
            if (!isPersonalAccessPermitted(principal)) {
                return false
            }
            if (boundCaller != null && principal != boundCaller) {
                return false
            }
            return true
        }
    }
}

private fun isPersonalAccessPermitted(caller: UserContext): Boolean =
    reviewAgentAccess(caller, AgentAction.Personal) == AgentScope.Self &&
        caller.canAccessAgent(caller, AgentAction.Personal)

private fun parseKnownTenantRoleOrNull(raw: String): TenantRole? = when (raw) {
    "owner" -> TenantRole.Owner
    "admin" -> TenantRole.Admin
    "member" -> TenantRole.Member
    else -> null
}

private fun rootLifecyclePredicateSql(filter: RootLifecycleFilter): String = when {
    !filter.includeArchived && !filter.includeScheduled ->
        "a.archived_at IS NULL AND a.session_type = 'Root.Active'"
    !filter.includeArchived && filter.includeScheduled ->
        "a.archived_at IS NULL AND a.session_type IN ('Root.Active', 'Root.Scheduled')"
    filter.includeArchived && !filter.includeScheduled ->
        "a.session_type IN ('Root.Active', 'Root.Archived')"
    else ->
        "a.session_type IN ('Root.Active', 'Root.Scheduled', 'Root.Archived')"
}

private fun durableTaskBucketPredicateSql(bucket: TaskSessionStatus): String = when (bucket) {
    TaskSessionStatus.AwaitingReply -> "a.has_pending_ask IS TRUE"
    TaskSessionStatus.Running ->
        "a.has_pending_ask IS FALSE AND a.durable_phase = 'await_pending'"
    TaskSessionStatus.Error ->
        "a.has_pending_ask IS FALSE AND a.durable_phase IN ('completed_failure', 'completed_cancelled')"
    TaskSessionStatus.Idle ->
        "a.has_pending_ask IS FALSE AND a.durable_phase IN (" +
            "'empty', 'user_message', 'assistant_commentary', 'completed_success', " +
            "'tool_pending', 'tool_completed', 'resuming')"
}

private fun updatedAtKeysetPredicateSql(
    afterExclusive: DurableSortKey.UpdatedAtDescAgentKey?,
): String = when {
    afterExclusive == null -> ""
    afterExclusive.updatedAt == null ->
        "\n  AND a.updated_at IS NULL\n  AND a.agent_id < ?"
    else ->
        "\n  AND (a.updated_at IS NULL OR a.updated_at < ? OR (a.updated_at = ? AND a.agent_id < ?))"
}

private fun PreparedStatement.bindUpdatedAtKeyset(
    startParam: Int,
    afterExclusive: DurableSortKey.UpdatedAtDescAgentKey?,
): Int {
    if (afterExclusive == null) return startParam
    val updatedAt = afterExclusive.updatedAt
    return if (updatedAt == null) {
        setInt(startParam, afterExclusive.agentId.value)
        startParam + 1
    } else {
        val utc = updatedAt.toUtcOffsetDateTime()
        setObject(startParam, utc)
        setObject(startParam + 1, utc)
        setInt(startParam + 2, afterExclusive.agentId.value)
        startParam + 3
    }
}

private fun executeTasksPartitionQuery(
    connection: Connection,
    owner: ProjectionOwner,
    queryKey: PersonalQueryKey.TasksPartition,
    segment: QuerySegmentBounds<DurableSortKey.UpdatedAtDescAgentKey>,
    afterKeyExclusive: DurableSortKey.UpdatedAtDescAgentKey?,
    limit: Int,
): PersonalRootKeysetSlice {
    val effectiveAfter = afterKeyExclusive ?: segment.segmentStartExclusive
    val envClause = if (queryKey.environmentId != null) "\n  AND a.cwd_environment = ?" else ""
    val keysetClause = updatedAtKeysetPredicateSql(effectiveAfter)
    val sql = """
        SELECT a.agent_id, a.updated_at
        FROM agents AS a
        WHERE a.tenant_id = ?
          AND a.owner_user_id = ?
          AND a.parent_agent_id IS NULL
          AND $ActiveOwnerGuardSql
          AND ${rootLifecyclePredicateSql(queryKey.filter)}
          AND ${durableTaskBucketPredicateSql(queryKey.bucket)}$envClause$keysetClause
        ORDER BY a.updated_at DESC NULLS LAST, a.agent_id DESC
        LIMIT ?
    """.trimIndent()
    return connection.prepareStatement(sql).use { stmt ->
        var param = 1
        stmt.setString(param++, owner.tenantId.value)
        stmt.setString(param++, owner.ownerUserId.value)
        queryKey.environmentId?.let { stmt.setString(param++, it) }
        param = stmt.bindUpdatedAtKeyset(param, effectiveAfter)
        stmt.setInt(param, limit + 1)
        stmt.executeQuery().use { rows ->
            collectRootKeysetSlice(
                rows = rows,
                queryKey = queryKey,
                segment = segment,
                afterKeyExclusive = afterKeyExclusive,
                limit = limit,
            )
        }
    }
}

private fun executeSingleSessionGroupQuery(
    connection: Connection,
    owner: ProjectionOwner,
    queryKey: PersonalQueryKey.SessionGroupPage,
    segment: QuerySegmentBounds<DurableSortKey.UpdatedAtDescAgentKey>,
    afterKeyExclusive: DurableSortKey.UpdatedAtDescAgentKey?,
    limit: Int,
): PersonalRootKeysetSlice {
    val effectiveAfter = afterKeyExclusive ?: segment.segmentStartExclusive
    val keysetClause = updatedAtKeysetPredicateSql(effectiveAfter)
    val sql = """
        SELECT a.agent_id, a.updated_at
        FROM agents AS a
        WHERE a.tenant_id = ?
          AND a.owner_user_id = ?
          AND a.parent_agent_id IS NULL
          AND $ActiveOwnerGuardSql
          AND a.cwd_environment = ?
          AND a.cwd_path = ?
          AND ${rootLifecyclePredicateSql(queryKey.filter)}$keysetClause
        ORDER BY a.updated_at DESC NULLS LAST, a.agent_id DESC
        LIMIT ?
    """.trimIndent()
    return connection.prepareStatement(sql).use { stmt ->
        var param = 1
        stmt.setString(param++, owner.tenantId.value)
        stmt.setString(param++, owner.ownerUserId.value)
        stmt.setString(param++, queryKey.cwd.environmentId)
        stmt.setString(param++, queryKey.cwd.path)
        param = stmt.bindUpdatedAtKeyset(param, effectiveAfter)
        stmt.setInt(param, limit + 1)
        stmt.executeQuery().use { rows ->
            collectRootKeysetSlice(
                rows = rows,
                queryKey = queryKey,
                segment = segment,
                afterKeyExclusive = afterKeyExclusive,
                limit = limit,
            )
        }
    }
}

private fun executeMultiSessionGroupQuery(
    connection: Connection,
    owner: ProjectionOwner,
    requests: List<PersonalSessionGroupPageRequest>,
): PersonalSessionGroupKeysetBatch {
    val anyIncludeArchived = requests.any { it.queryKey.filter.includeArchived }
    val archivedPredicate = if (anyIncludeArchived) {
        "(req.include_archived OR a.archived_at IS NULL)"
    } else {
        "a.archived_at IS NULL"
    }
    val valuesPlaceholders = requests.indices.joinToString(separator = ",\n        ") {
        "(?::integer, ?::text, ?::text, ?::boolean, ?::boolean, ?::boolean, ?::boolean, ?::timestamptz, ?::integer, ?::integer)"
    }
    val sql = """
        WITH req(
            req_ord,
            cwd_environment,
            cwd_path,
            include_archived,
            include_scheduled,
            has_cursor,
            cursor_is_null,
            cursor_updated_at,
            cursor_agent_id,
            fetch_limit
        ) AS (
            VALUES
                $valuesPlaceholders
        )
        SELECT
            req.req_ord,
            r.agent_id,
            r.updated_at
        FROM req
        JOIN LATERAL (
            SELECT
                a.agent_id,
                a.updated_at
            FROM agents AS a
            WHERE a.tenant_id = ?
              AND a.owner_user_id = ?
              AND a.parent_agent_id IS NULL
              AND $ActiveOwnerGuardSql
              AND a.cwd_environment = req.cwd_environment
              AND a.cwd_path = req.cwd_path
              AND (
                  a.session_type = 'Root.Active'
                  OR (req.include_scheduled AND a.session_type = 'Root.Scheduled')
                  OR (req.include_archived AND a.session_type = 'Root.Archived')
              )
              AND $archivedPredicate
              AND (
                  NOT req.has_cursor
                  OR (
                      req.cursor_is_null
                      AND a.updated_at IS NULL
                      AND a.agent_id < req.cursor_agent_id
                  )
                  OR (
                      NOT req.cursor_is_null
                      AND (
                          a.updated_at IS NULL
                          OR a.updated_at < req.cursor_updated_at
                          OR (a.updated_at = req.cursor_updated_at AND a.agent_id < req.cursor_agent_id)
                      )
                  )
              )
            ORDER BY a.updated_at DESC NULLS LAST, a.agent_id DESC
            LIMIT req.fetch_limit
        ) AS r ON TRUE
        ORDER BY req.req_ord ASC, r.updated_at DESC NULLS LAST, r.agent_id DESC
    """.trimIndent()

    val buckets = Array(requests.size) { index ->
        ArrayList<QueryPrefixEntry<AgentId, DurableSortKey.UpdatedAtDescAgentKey>>(requests[index].limit + 1)
    }
    connection.prepareStatement(sql).use { stmt ->
        var param = 1
        for ((index, req) in requests.withIndex()) {
            val effectiveAfter = req.effectiveAfterExclusive
            val hasCursor = effectiveAfter != null
            val cursorIsNull = effectiveAfter != null && effectiveAfter.updatedAt == null
            stmt.setInt(param++, index)
            stmt.setString(param++, req.queryKey.cwd.environmentId)
            stmt.setString(param++, req.queryKey.cwd.path)
            stmt.setBoolean(param++, req.queryKey.filter.includeArchived)
            stmt.setBoolean(param++, req.queryKey.filter.includeScheduled)
            stmt.setBoolean(param++, hasCursor)
            stmt.setBoolean(param++, cursorIsNull)
            val cursorUpdatedAt = effectiveAfter?.updatedAt
            if (cursorUpdatedAt != null) {
                stmt.setObject(param++, cursorUpdatedAt.toUtcOffsetDateTime())
            } else {
                stmt.setNull(param++, Types.TIMESTAMP_WITH_TIMEZONE)
            }
            if (effectiveAfter != null) {
                stmt.setInt(param++, effectiveAfter.agentId.value)
            } else {
                stmt.setNull(param++, Types.INTEGER)
            }
            stmt.setInt(param++, req.limit + 1)
        }
        stmt.setString(param++, owner.tenantId.value)
        stmt.setString(param, owner.ownerUserId.value)
        stmt.executeQuery().use { rows ->
            while (rows.next()) {
                val ord = rows.getInt(1)
                check(!rows.wasNull() && ord in requests.indices) {
                    "Unexpected req_ord=$ord in multi-group SessionGroupPage query (size=${requests.size})."
                }
                val entry = rows.readRootKeysetEntry(agentIdColumn = 2, updatedAtColumn = 3)
                val bucket = buckets[ord]
                check(bucket.size <= requests[ord].limit) {
                    "Multi-group query exceeded LIMIT + 1 for request index $ord."
                }
                bucket.add(entry)
            }
        }
    }

    val pages = List(requests.size) { index ->
        val req = requests[index]
        buildRootKeysetSlice(
            fetched = buckets[index],
            queryKey = req.queryKey,
            segment = req.segment,
            afterKeyExclusive = req.afterKeyExclusive,
            limit = req.limit,
        )
    }
    return PersonalSessionGroupKeysetBatch(pages = pages)
}

private fun collectRootKeysetSlice(
    rows: ResultSet,
    queryKey: PersonalQueryKey,
    segment: QuerySegmentBounds<DurableSortKey.UpdatedAtDescAgentKey>,
    afterKeyExclusive: DurableSortKey.UpdatedAtDescAgentKey?,
    limit: Int,
): PersonalRootKeysetSlice {
    val fetched = ArrayList<QueryPrefixEntry<AgentId, DurableSortKey.UpdatedAtDescAgentKey>>(limit + 1)
    while (rows.next()) {
        check(fetched.size <= limit) {
            "Root keyset query exceeded LIMIT + 1 ($limit + 1) for $queryKey."
        }
        fetched.add(rows.readRootKeysetEntry(agentIdColumn = 1, updatedAtColumn = 2))
    }
    return buildRootKeysetSlice(
        fetched = fetched,
        queryKey = queryKey,
        segment = segment,
        afterKeyExclusive = afterKeyExclusive,
        limit = limit,
    )
}

private fun buildRootKeysetSlice(
    fetched: List<QueryPrefixEntry<AgentId, DurableSortKey.UpdatedAtDescAgentKey>>,
    queryKey: PersonalQueryKey,
    segment: QuerySegmentBounds<DurableSortKey.UpdatedAtDescAgentKey>,
    afterKeyExclusive: DurableSortKey.UpdatedAtDescAgentKey?,
    limit: Int,
): PersonalRootKeysetSlice {
    val hasMore = fetched.size > limit
    val entries = if (hasMore) fetched.subList(0, limit).toList() else fetched.toList()
    val pageInfo = QueryPageInfo(
        hasMore = hasMore,
        tailKeyInclusive = entries.lastOrNull()?.sortKey,
        requestedLimit = limit,
    )
    return PersonalRootKeysetSlice(
        queryKey = queryKey,
        segment = segment,
        afterKeyExclusive = afterKeyExclusive,
        entries = entries,
        pageInfo = pageInfo,
    )
}

private fun ResultSet.readRootKeysetEntry(
    agentIdColumn: Int,
    updatedAtColumn: Int,
): QueryPrefixEntry<AgentId, DurableSortKey.UpdatedAtDescAgentKey> {
    val rawAgentId = getInt(agentIdColumn)
    check(!wasNull()) { "agents.agent_id returned NULL during root keyset page read." }
    val agentId = AgentId(rawAgentId)
    val updatedAt = readNullableInstant(updatedAtColumn)
    val sortKey = DurableSortKey.UpdatedAtDescAgentKey(
        updatedAt = updatedAt,
        agentId = agentId,
    )
    return QueryPrefixEntry(id = agentId, sortKey = sortKey)
}

private fun ResultSet.readNullableInstant(columnIndex: Int): Instant? {
    val javaInstant = getObject(columnIndex, OffsetDateTime::class.java)?.toInstant() ?: return null
    return Instant.fromEpochSeconds(javaInstant.epochSecond, javaInstant.nano)
}

private fun Instant.toUtcOffsetDateTime(): OffsetDateTime =
    OffsetDateTime.ofInstant(
        JavaInstant.ofEpochSecond(epochSeconds, nanosecondsOfSecond.toLong()),
        ZoneOffset.UTC,
    )

private const val ActiveOwnerGuardSql: String = """
    EXISTS (
        SELECT 1
        FROM users AS u
        JOIN tenants AS t
          ON t.tenant_id = u.tenant_id
         AND t.deleting_at IS NULL
        WHERE u.tenant_id = a.tenant_id
          AND u.user_id = a.owner_user_id
          AND u.deleting_at IS NULL
    )
"""

private const val VerifyPrimaryRrRoOwnerSql: String = """
    SELECT
        pg_catalog.current_setting('transaction_isolation'),
        pg_catalog.current_setting('transaction_read_only'),
        pg_catalog.pg_is_in_recovery(),
        (
            SELECT u.tenant_role
            FROM users AS u
            JOIN tenants AS t
              ON t.tenant_id = u.tenant_id
             AND t.deleting_at IS NULL
            WHERE u.tenant_id = ?
              AND u.user_id = ?
              AND u.deleting_at IS NULL
        )
"""
