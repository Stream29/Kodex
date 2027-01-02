package io.github.stream29.kodex.agentschedule.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.postgres.AgentDurableIdentity
import io.github.stream29.kodex.agentstorage.postgres.AgentDurablePhase
import io.github.stream29.kodex.agentstorage.postgres.AgentDurableSnapshot
import io.github.stream29.kodex.agentstorage.postgres.AgentProjectionDelta
import io.github.stream29.kodex.agentstorage.postgres.AgentRunnerBindingKind
import io.github.stream29.kodex.agentstorage.postgres.AgentRunnerBindingRef
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.acquireSessionTreeSharedLock
import io.github.stream29.kodex.agentstorage.postgres.lockAgentsAscending
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentIdentity
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableAgentState
import io.github.stream29.kodex.app.sessioncatalog.contract.DurablePhase
import io.github.stream29.kodex.app.sessioncatalog.contract.InitialScheduleVersion
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionChange
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.app.sessioncatalog.contract.RunnerRef
import io.github.stream29.kodex.app.sessioncatalog.contract.ScheduleIdentity
import io.github.stream29.kodex.app.sessioncatalog.contract.ScheduleIndexFacts
import io.github.stream29.kodex.app.sessioncatalog.contract.ScheduleProjection
import io.github.stream29.kodex.app.sessioncatalog.contract.ScheduleProjectionTrigger
import io.github.stream29.kodex.app.sessioncatalog.contract.ScheduleVersionAdvance
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionRunnerKind
import io.github.stream29.kodex.app.sessioncatalog.contract.toIndexFacts
import io.github.stream29.kodex.eventbus.contract.DynamicEventErrorCode
import io.github.stream29.kodex.eventbus.contract.DynamicEventException
import io.github.stream29.kodex.eventbus.postgres.LockOrderDriftException
import io.github.stream29.kodex.eventbus.postgres.RowLockMode
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.scheduler.contract.JobKey
import org.jetbrains.exposed.v1.core.Key
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.sql.Connection
import java.sql.ResultSet
import java.time.OffsetDateTime
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.toKotlinInstant

/**
 * Same-connection transactional sink flushing closed [ProjectionChange] batches emitted by
 * schedule write transactions (`ScheduleUpsert`, `ScheduleRemoved`, and co-transactional root
 * `AgentUpsert` when `Root.Active <-> Root.Scheduled` changes) into U05
 * `ProjectionTransactionChanges` -> `projection_lane` -> `projection_change` (§2.2, §2.3, §2.5).
 *
 * Implementations must reuse [tx] / [connection], never open a second transaction or commit/roll back
 * [connection], never fall back to legacy catalog projections, and never silently drop changes.
 */
public fun interface ScheduleProjectionWriteSink {
    public fun recordAndFlushInTransaction(
        tx: JdbcTransaction,
        connection: Connection,
        changes: List<ProjectionChange>,
    )
}

/**
 * Database-scoped registry binding the single same-connection [ScheduleProjectionWriteSink] for each
 * [PostgresDatabase] lifetime without introducing a reverse or Redis dependency into
 * `:agent-schedule-postgres`. Rejects duplicate bindings and fails closed when unbound.
 */
public object PostgresScheduleProjectionSinks {
    private val lock: Any = Any()
    private val sinks: WeakHashMap<PostgresDatabase, ScheduleProjectionWriteSink> = WeakHashMap()

    /** Binds [sink] as the sole transactional schedule projection sink for [database]. */
    public fun bind(
        database: PostgresDatabase,
        sink: ScheduleProjectionWriteSink,
    ): AutoCloseable {
        synchronized(lock) {
            check(database !in sinks) {
                "PostgresDatabase(schema=${database.schema}) already has a bound ScheduleProjectionWriteSink."
            }
            sinks[database] = sink
        }
        val closed = AtomicBoolean(false)
        return AutoCloseable {
            if (closed.compareAndSet(false, true)) {
                synchronized(lock) {
                    if (sinks[database] === sink) {
                        sinks.remove(database)
                    }
                }
            }
        }
    }

    /** Returns the bound [ScheduleProjectionWriteSink] for [database], or `null` when unbound. */
    public fun sinkOrNull(database: PostgresDatabase): ScheduleProjectionWriteSink? =
        synchronized(lock) { sinks[database] }

    /** Resolves [explicitSink] or the database-level binding, failing closed when none is bound. */
    public fun requireSink(
        database: PostgresDatabase,
        explicitSink: ScheduleProjectionWriteSink? = null,
    ): ScheduleProjectionWriteSink =
        explicitSink ?: sinkOrNull(database) ?: throw IllegalStateException(
            "No ScheduleProjectionWriteSink is bound for PostgresDatabase(schema=${database.schema}); " +
                "refusing to commit durable schedule projection change without transactional journal flush.",
        )
}

/**
 * Trusted read-only association resolved in Phase 1 before acquiring any `scheduled_jobs` row lock
 * for a `schedule.fire` candidate (§2.5 steps 1–2).
 */
public data class ScheduleJobCandidate(
    public val scheduleId: Long,
    public val rootAgentId: AgentId,
    public val owner: ProjectionOwner,
) {
    public val identity: ScheduleIdentity
        get() = ScheduleIdentity(owner = owner, rootAgentId = rootAgentId, scheduleId = scheduleId)
}

/**
 * Closed schedule durable projection paired with its owning [ScheduleIdentity] and root
 * `cwd_environment` captured under lock before update, fire, or delete (§2.2, §2.5).
 */
public data class LockedScheduleProjectionSnapshot(
    public val identity: ScheduleIdentity,
    public val projection: ScheduleProjection,
    public val environmentId: String,
) {
    init {
        require(identity.scheduleId == projection.scheduleId) {
            "LockedScheduleProjectionSnapshot identity.scheduleId (${identity.scheduleId}) != projection.scheduleId (${projection.scheduleId})."
        }
        require(identity.rootAgentId == projection.rootAgentId) {
            "LockedScheduleProjectionSnapshot identity.rootAgentId (${identity.rootAgentId}) != projection.rootAgentId (${projection.rootAgentId})."
        }
        require(environmentId.isNotBlank()) {
            "LockedScheduleProjectionSnapshot.environmentId must not be blank."
        }
    }

    /** Derives the minimal pre-change [ScheduleIndexFacts] contribution without full payloads. */
    public fun toIndexFacts(): ScheduleIndexFacts = ScheduleIndexFacts(
        rootAgentId = identity.rootAgentId,
        environmentId = environmentId,
        enabled = projection.enabled,
        nextRunAt = projection.nextRunAt,
    )
}

/**
 * Strictly parses a canonical `schedule.fire` [JobKey] (`scheduleId.toString()` for positive `Long`)
 * into its schedule ID, returning `null` for non-canonical or non-positive keys.
 */
public fun parseScheduleFireJobKeyOrNull(jobKey: JobKey): Long? {
    val raw = jobKey.value
    if (raw.isEmpty() || raw[0] !in '1'..'9') return null
    if (!raw.all { it in '0'..'9' }) return null
    val parsed = raw.toLongOrNull() ?: return null
    return parsed.takeIf { it >= 1L && it.toString() == raw }
}

/**
 * Phase 1 read-only trusted association lookup for one `schedule.fire` [jobKey] without acquiring
 * locks on `agents`, `schedules`, or `scheduled_jobs` (§2.5 steps 1–2).
 */
public fun JdbcTransaction.resolveScheduleJobCandidateInTx(jobKey: JobKey): ScheduleJobCandidate? {
    val scheduleId = parseScheduleFireJobKeyOrNull(jobKey) ?: return null
    return resolveScheduleJobCandidatesByIdsInTx(listOf(scheduleId))[scheduleId]
}

/**
 * Phase 1 read-only bounded batch association lookup for candidate `schedule.fire` [jobKeys]
 * without acquiring row locks (§2.5 steps 1–2).
 */
public fun JdbcTransaction.resolveScheduleJobCandidatesInTx(
    jobKeys: Collection<JobKey>,
): Map<JobKey, ScheduleJobCandidate> {
    if (jobKeys.isEmpty()) return emptyMap()
    val parsedByKey = LinkedHashMap<JobKey, Long>(jobKeys.size)
    for (key in jobKeys) {
        val scheduleId = parseScheduleFireJobKeyOrNull(key) ?: continue
        parsedByKey[key] = scheduleId
    }
    if (parsedByKey.isEmpty()) return emptyMap()
    val byId = resolveScheduleJobCandidatesByIdsInTx(parsedByKey.values.distinct().sorted())
    val result = LinkedHashMap<JobKey, ScheduleJobCandidate>(byId.size)
    for ((key, scheduleId) in parsedByKey) {
        byId[scheduleId]?.let { result[key] = it }
    }
    return result
}

/**
 * Phase 2 two-phase bounded batch settlement for multiple `schedule.fire` candidates (such as
 * `JobStore.expireExhausted`, §2.5 steps 2–4) inside an already-open `READ COMMITTED` transaction.
 *
 * Acquires all locks across distinct owners, roots, and schedules in strictly canonical §2.3 order:
 * `users(tenant_id C ↑, user_id C ↑) -> Tree(root ↑) -> agents(agent_id ↑) -> schedules(schedule_id ↑)
 *  -> [settleJobs on scheduled_jobs] -> schedules.version + projection_lane(scope C ↑, lane ↑) -> COMMIT`.
 *
 * [settleJobs] receives the exact set of schedule IDs whose owning user, root, and schedule row were
 * locked and verified without drift; any schedule whose outward [ScheduleProjection] did not change
 * leaves `schedules.version` untouched and emits no journal entry.
 */
public fun <R> JdbcTransaction.settleScheduleJobBatchInTx(
    database: PostgresDatabase,
    scheduleIds: Collection<Long>,
    explicitSink: ScheduleProjectionWriteSink? = null,
    settleJobs: JdbcTransaction.(lockedScheduleIds: Set<Long>) -> R,
): R {
    val sortedIds = scheduleIds.asSequence().filter { it >= 1L }.distinct().sorted().toList()
    if (sortedIds.isEmpty()) return settleJobs(emptySet())

    val candidates = resolveScheduleJobCandidatesByIdsInTx(sortedIds)
    if (candidates.isEmpty()) return settleJobs(emptySet())

    // Level 0: Lock distinct active owners in canonical (tenant_id C, user_id C) ascending order.
    val activeOwners = lockActiveOwnersAscendingInTx(candidates.values.map(ScheduleJobCandidate::owner))
    val activeCandidates = candidates.values.filter { it.owner in activeOwners }
    if (activeCandidates.isEmpty()) return settleJobs(emptySet())

    // Level 1: Acquire shared tree locks in ascending rootAgentId order.
    val distinctRoots = activeCandidates.map(ScheduleJobCandidate::rootAgentId).distinct().sortedBy(AgentId::value)
    for (root in distinctRoots) {
        acquireSessionTreeSharedLock(root)
    }

    // Level 2: Lock root agent rows in ascending agent_id order.
    val lockedRoots = lockAgentsAscending(distinctRoots.associateWith { RowLockMode.NoKeyUpdate })
    val validRoots = LinkedHashSet<AgentId>(lockedRoots.size)
    for (root in distinctRoots) {
        val locked = lockedRoots[root] ?: continue
        if (locked.parentAgentId != null || locked.rootAgentId != root) {
            throw LockOrderDriftException("Schedule root $root drifted during batch Phase 2 locking.")
        }
        validRoots += root
    }
    val rootBoundCandidates = activeCandidates
        .filter { it.rootAgentId in validRoots }
        .sortedBy(ScheduleJobCandidate::scheduleId)
    if (rootBoundCandidates.isEmpty()) return settleJobs(emptySet())

    // Level 3: Lock schedules in strictly ascending schedule_id order and verify root binding.
    val lockedScheduleRoots = lockSchedulesAscendingForUpdateInTx(rootBoundCandidates.map(ScheduleJobCandidate::scheduleId))
    val beforeById = LinkedHashMap<Long, LockedScheduleProjectionSnapshot>(lockedScheduleRoots.size)
    for (candidate in rootBoundCandidates) {
        val actualRoot = lockedScheduleRoots[candidate.scheduleId] ?: continue
        if (actualRoot != candidate.rootAgentId) {
            throw LockOrderDriftException(
                "Schedule ${candidate.scheduleId} root drifted from ${candidate.rootAgentId} to $actualRoot.",
            )
        }
        val snapshot = readLockedScheduleProjectionInTx(candidate.scheduleId, expectedRootAgentId = actualRoot) ?: continue
        if (snapshot.identity.owner != candidate.owner) {
            throw LockOrderDriftException("Schedule ${candidate.scheduleId} owner drifted during batch Phase 2 locking.")
        }
        beforeById[candidate.scheduleId] = snapshot
    }

    val result = settleJobs(beforeById.keys.toSet())
    if (beforeById.isEmpty()) return result

    val changes = ArrayList<ProjectionChange>(beforeById.size)
    for ((scheduleId, before) in beforeById) {
        val after = readLockedScheduleProjectionInTx(scheduleId, expectedRootAgentId = before.identity.rootAgentId)
        if (after == null) {
            changes += ProjectionChange.ScheduleRemoved(
                identity = before.identity,
                previousIndexFacts = before.toIndexFacts(),
            )
        } else {
            settleScheduleProjectionChangeInTx(before, after)?.let { changes += it }
        }
    }
    if (changes.isNotEmpty()) {
        dispatchScheduleProjectionChangesInTx(database, changes, explicitSink)
    }
    return result
}

/** Returns `true` iff a `schedule.fire` effect in [this] transaction has pending post-job projection settlement. */
public fun JdbcTransaction.hasPendingScheduleFireProjection(): Boolean =
    getUserData(PendingScheduleFireTxKey) != null

/**
 * Post-job settlement tail for `schedule.fire` `JobStore.succeed` (§2.3, §2.5).
 *
 * Must be invoked in the exact same `JdbcTransaction` strictly AFTER `JobStore.succeed` completes
 * its Level 6 `scheduled_jobs` `DELETE` (one-shot) or `UPDATE scheduled_at = next` (recurring cron)
 * and BEFORE `COMMIT`. Settles any root `Root.Scheduled -> Root.Active` lifecycle change and the
 * fired schedule's `ScheduleRemoved` / `ScheduleUpsert` (advancing `schedules.version` only on real
 * public change) and flushes once through [ScheduleProjectionWriteSink].
 */
public fun JdbcTransaction.settlePendingScheduleFireProjectionInTx(
    database: PostgresDatabase,
    explicitSink: ScheduleProjectionWriteSink? = null,
): List<ProjectionChange> {
    val pending = getUserData(PendingScheduleFireTxKey) ?: return emptyList()
    removeUserData(PendingScheduleFireTxKey)
    return pending.settleAndFlushProjectionChangesInTx(database, explicitSink)
}

internal val PendingScheduleFireTxKey: Key<PgScheduleWriteTransaction> = Key()

internal const val ScheduleReadCommittedGuardSql: String =
    "current_setting('transaction_isolation') = 'read committed'"

internal fun JdbcTransaction.readLockedScheduleProjectionInTx(
    scheduleId: Long,
    expectedRootAgentId: AgentId,
): LockedScheduleProjectionSnapshot? {
    val jdbc = connection.connection as Connection
    return jdbc.prepareStatement(ReadScheduleProjectionSql).use { stmt ->
        stmt.setLong(1, scheduleId)
        stmt.executeQuery().use { rs ->
            if (!rs.next()) return null
            val snapshot = rs.readLockedScheduleProjectionSnapshot()
            if (snapshot.identity.rootAgentId != expectedRootAgentId) {
                throw LockOrderDriftException(
                    "Schedule $scheduleId root drifted from $expectedRootAgentId to ${snapshot.identity.rootAgentId}.",
                )
            }
            snapshot
        }
    }
}

internal fun JdbcTransaction.settleScheduleProjectionChangeInTx(
    before: LockedScheduleProjectionSnapshot,
    after: LockedScheduleProjectionSnapshot,
): ProjectionChange.ScheduleUpsert? {
    check(before.identity == after.identity) {
        "Immutable ScheduleIdentity drifted inside transaction: ${before.identity} -> ${after.identity}."
    }
    check(after.projection.version == before.projection.version) {
        "Schedule ${before.identity.scheduleId} version mutated prematurely inside transaction: " +
            "${before.projection.version} -> ${after.projection.version}."
    }
    return when (val advance = before.projection.advanceTo(after.projection)) {
        is ScheduleVersionAdvance.Unchanged -> null
        ScheduleVersionAdvance.GenerationExhausted -> throw DynamicEventException(
            DynamicEventErrorCode.GenerationExhausted,
            "Schedule ${before.identity.scheduleId} version is exhausted.",
        )
        is ScheduleVersionAdvance.Advanced -> {
            persistScheduleVersionAdvanceInTx(
                scheduleId = before.identity.scheduleId,
                previousVersion = before.projection.version,
                nextVersion = advance.projection.version,
            )
            ProjectionChange.ScheduleUpsert(
                identity = before.identity,
                previousIndexFacts = before.toIndexFacts(),
                projection = advance.projection,
            )
        }
    }
}

internal fun JdbcTransaction.persistScheduleVersionAdvanceInTx(
    scheduleId: Long,
    previousVersion: Long,
    nextVersion: Long,
) {
    require(previousVersion >= InitialScheduleVersion && nextVersion == previousVersion + 1L) {
        "Invalid schedule version advance for $scheduleId: $previousVersion -> $nextVersion."
    }
    val jdbc = connection.connection as Connection
    val updated = jdbc.prepareStatement(
        """
        UPDATE schedules
        SET version = ?
        WHERE schedule_id = ?
          AND version = ?
          AND $ScheduleReadCommittedGuardSql
        """.trimIndent(),
    ).use { stmt ->
        stmt.setLong(1, nextVersion)
        stmt.setLong(2, scheduleId)
        stmt.setLong(3, previousVersion)
        stmt.executeUpdate()
    }
    check(updated == 1) {
        "Failed to advance schedules.version for schedule $scheduleId from $previousVersion to $nextVersion " +
            "(updated=$updated; requires READ COMMITTED and locked schedule row)."
    }
}

internal fun JdbcTransaction.dispatchScheduleProjectionChangesInTx(
    database: PostgresDatabase,
    changes: List<ProjectionChange>,
    explicitSink: ScheduleProjectionWriteSink? = null,
) {
    if (changes.isEmpty()) return
    val sink = PostgresScheduleProjectionSinks.requireSink(database, explicitSink)
    sink.recordAndFlushInTransaction(
        tx = this,
        connection = connection.connection as Connection,
        changes = changes,
    )
}

internal fun AgentProjectionDelta.toScheduleCoTransactionalChange(): ProjectionChange = when (this) {
    is AgentProjectionDelta.Upsert -> {
        val durableAfter = after.toScheduleDurableAgentState()
        val previousIndexFacts = before?.toScheduleDurableAgentState()?.toIndexFacts()
        ProjectionChange.AgentUpsert(
            identity = durableAfter.identity,
            previousIndexFacts = previousIndexFacts,
            durable = durableAfter,
            committedTurnClock = committedTurnClock,
        )
    }
    is AgentProjectionDelta.TurnBindingChanged -> ProjectionChange.TurnBindingChanged(
        identity = identity.toScheduleAgentIdentity(),
        committedTurnClock = committedTurnClock,
    )
}

private fun JdbcTransaction.resolveScheduleJobCandidatesByIdsInTx(
    scheduleIds: List<Long>,
): Map<Long, ScheduleJobCandidate> {
    if (scheduleIds.isEmpty()) return emptyMap()
    val jdbc = connection.connection as Connection
    val idArray = jdbc.createArrayOf("bigint", scheduleIds.toTypedArray())
    return try {
        jdbc.prepareStatement(
            """
            SELECT s.schedule_id,
                   s.root_agent_id,
                   a.tenant_id,
                   a.owner_user_id
            FROM schedules s
            JOIN agents a
              ON a.agent_id = s.root_agent_id
             AND a.parent_agent_id IS NULL
            JOIN users u
              ON u.user_id = a.owner_user_id
             AND u.tenant_id = a.tenant_id
            WHERE s.schedule_id = ANY(?)
              AND u.deleting_at IS NULL
            ORDER BY s.schedule_id ASC
            """.trimIndent(),
        ).use { stmt ->
            stmt.setArray(1, idArray)
            stmt.executeQuery().use { rs ->
                val result = LinkedHashMap<Long, ScheduleJobCandidate>(scheduleIds.size)
                while (rs.next()) {
                    val scheduleId = rs.getLong(1)
                    val rootAgentId = AgentId(rs.getInt(2))
                    val owner = ProjectionOwner(
                        tenantId = TenantId(rs.getString(3)),
                        ownerUserId = UserId(rs.getString(4)),
                    )
                    result[scheduleId] = ScheduleJobCandidate(
                        scheduleId = scheduleId,
                        rootAgentId = rootAgentId,
                        owner = owner,
                    )
                }
                result
            }
        }
    } finally {
        idArray.free()
    }
}

private fun JdbcTransaction.lockActiveOwnersAscendingInTx(
    owners: Collection<ProjectionOwner>,
): Set<ProjectionOwner> {
    val sorted = owners.distinct().sortedWith(ProjectionOwnerCOrder)
    if (sorted.isEmpty()) return emptySet()
    val jdbc = connection.connection as Connection
    val locked = LinkedHashSet<ProjectionOwner>(sorted.size)
    jdbc.prepareStatement(
        """
        SELECT u.tenant_id, u.user_id
        FROM users u
        JOIN tenants t ON t.tenant_id = u.tenant_id
        WHERE u.tenant_id = ?
          AND u.user_id = ?
          AND u.deleting_at IS NULL
          AND t.deleting_at IS NULL
        FOR SHARE OF u
        """.trimIndent(),
    ).use { stmt ->
        for (owner in sorted) {
            stmt.setString(1, owner.tenantId.value)
            stmt.setString(2, owner.ownerUserId.value)
            stmt.executeQuery().use { rs ->
                if (rs.next()) locked += owner
            }
        }
    }
    return locked
}

private fun JdbcTransaction.lockSchedulesAscendingForUpdateInTx(
    scheduleIds: List<Long>,
): Map<Long, AgentId> {
    if (scheduleIds.isEmpty()) return emptyMap()
    val jdbc = connection.connection as Connection
    val idArray = jdbc.createArrayOf("bigint", scheduleIds.toTypedArray())
    return try {
        jdbc.prepareStatement(
            """
            SELECT schedule_id, root_agent_id
            FROM schedules
            WHERE schedule_id = ANY(?)
            ORDER BY schedule_id ASC
            FOR UPDATE
            """.trimIndent(),
        ).use { stmt ->
            stmt.setArray(1, idArray)
            stmt.executeQuery().use { rs ->
                val result = LinkedHashMap<Long, AgentId>(scheduleIds.size)
                while (rs.next()) {
                    result[rs.getLong(1)] = AgentId(rs.getInt(2))
                }
                result
            }
        }
    } finally {
        idArray.free()
    }
}

private val ReadScheduleProjectionSql: String = """
    SELECT s.schedule_id,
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
           a.cwd_environment
    FROM schedules s
    JOIN agents a
      ON a.agent_id = s.root_agent_id
     AND a.parent_agent_id IS NULL
    LEFT JOIN scheduled_jobs j
      ON j.kind = 'schedule.fire'
     AND j.job_key = s.schedule_id::text
    WHERE s.schedule_id = ?
      AND $ScheduleReadCommittedGuardSql
""".trimIndent()

private fun ResultSet.readLockedScheduleProjectionSnapshot(): LockedScheduleProjectionSnapshot {
    val scheduleId = getLong(1)
    val version = getLong(2)
    val rootAgentId = AgentId(getInt(3))
    val description = checkNotNull(getString(4)) { "schedules.description returned NULL for $scheduleId." }
    val message = checkNotNull(getString(5)) { "schedules.message returned NULL for $scheduleId." }
    val enabled = getBoolean(6)
    val triggerKind = checkNotNull(getString(7)) { "schedules.trigger_kind returned NULL for $scheduleId." }
    val triggerAt = getObject(8, OffsetDateTime::class.java)?.toInstant()?.toKotlinInstant()
    val cron = getString(9)
    val zoneId = getString(10)
    val createdAt = checkNotNull(getObject(11, OffsetDateTime::class.java)) {
        "schedules.created_at returned NULL for $scheduleId."
    }.toInstant().toKotlinInstant()
    val scheduledAt = getObject(12, OffsetDateTime::class.java)?.toInstant()?.toKotlinInstant()
    val jobStatus = getString(13)
    val jobLastError = getString(14)
    val tenantId = TenantId(checkNotNull(getString(15)) { "agents.tenant_id returned NULL for schedule $scheduleId." })
    val ownerUserId = UserId(checkNotNull(getString(16)) { "agents.owner_user_id returned NULL for schedule $scheduleId." })
    val environmentId = checkNotNull(getString(17)) { "agents.cwd_environment returned NULL for schedule $scheduleId." }

    val trigger = when (triggerKind) {
        "one_shot" -> ScheduleProjectionTrigger.OneShot(
            triggerAt = checkNotNull(triggerAt) { "one_shot schedule $scheduleId missing trigger_at." },
        )
        "cron" -> ScheduleProjectionTrigger.Cron(
            cron = checkNotNull(cron) { "cron schedule $scheduleId missing cron." },
            zoneId = checkNotNull(zoneId) { "cron schedule $scheduleId missing zone_id." },
        )
        else -> error("Unknown schedule trigger_kind '$triggerKind' for schedule $scheduleId.")
    }
    val identity = ScheduleIdentity(
        owner = ProjectionOwner(tenantId = tenantId, ownerUserId = ownerUserId),
        rootAgentId = rootAgentId,
        scheduleId = scheduleId,
    )
    val projection = ScheduleProjection(
        scheduleId = scheduleId,
        version = version,
        rootAgentId = rootAgentId,
        description = description,
        message = message,
        enabled = enabled,
        trigger = trigger,
        createdAt = createdAt,
        nextRunAt = if (enabled) scheduledAt else null,
        deadLetterError = if (jobStatus == "dead_letter") jobLastError else null,
    )
    return LockedScheduleProjectionSnapshot(
        identity = identity,
        projection = projection,
        environmentId = environmentId,
    )
}

private fun AgentDurablePhase.toScheduleDurablePhase(): DurablePhase = when (this) {
    AgentDurablePhase.Empty -> DurablePhase.Empty
    AgentDurablePhase.UserMessage -> DurablePhase.UserMessage
    AgentDurablePhase.AssistantCommentary -> DurablePhase.AssistantCommentary
    AgentDurablePhase.CompletedSuccess -> DurablePhase.CompletedSuccess
    AgentDurablePhase.CompletedFailure -> DurablePhase.CompletedFailure
    AgentDurablePhase.CompletedCancelled -> DurablePhase.CompletedCancelled
    AgentDurablePhase.ToolPending -> DurablePhase.ToolPending
    AgentDurablePhase.AwaitPending -> DurablePhase.AwaitPending
    AgentDurablePhase.ToolCompleted -> DurablePhase.ToolCompleted
    AgentDurablePhase.Resuming -> DurablePhase.Resuming
}

private fun AgentRunnerBindingKind.toScheduleRunnerKind(): SessionRunnerKind = when (this) {
    AgentRunnerBindingKind.Responses -> SessionRunnerKind.Responses
    AgentRunnerBindingKind.Acp -> SessionRunnerKind.Acp
    AgentRunnerBindingKind.Gemini -> SessionRunnerKind.Gemini
}

private fun AgentRunnerBindingRef.toScheduleRunnerRef(): RunnerRef = RunnerRef(
    kind = kind.toScheduleRunnerKind(),
    clientConfigId = clientConfigId,
)

private fun AgentDurableIdentity.toScheduleAgentIdentity(): AgentIdentity = AgentIdentity(
    tenantId = tenantId,
    ownerUserId = ownerUserId,
    agentId = agentId,
    rootAgentId = rootAgentId,
    parentAgentId = parentAgentId,
)

private fun AgentDurableSnapshot.toScheduleDurableAgentState(): DurableAgentState = DurableAgentState(
    identity = identity.toScheduleAgentIdentity(),
    durableVersion = durableVersion,
    head = head,
    durablePhase = durablePhase.toScheduleDurablePhase(),
    hasPendingAsk = hasPendingAsk,
    name = name,
    cwd = cwd,
    runnerRef = runnerRef.toScheduleRunnerRef(),
    createdAt = createdAt,
    updatedAt = updatedAt,
    activityAt = activityAt,
    lifecycle = lifecycle,
    childCount = childCount,
)

/** Unsigned UTF-8 byte ordering matching PostgreSQL `(tenant_id COLLATE "C", user_id COLLATE "C")`. */
private val ProjectionOwnerCOrder: Comparator<ProjectionOwner> = Comparator { a, b ->
    val tenantCmp = compareUtf8Bytes(a.tenantId.value, b.tenantId.value)
    if (tenantCmp != 0) tenantCmp else compareUtf8Bytes(a.ownerUserId.value, b.ownerUserId.value)
}

private fun compareUtf8Bytes(left: String, right: String): Int {
    val a = left.encodeToByteArray()
    val b = right.encodeToByteArray()
    val limit = minOf(a.size, b.size)
    for (i in 0 until limit) {
        val diff = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)
        if (diff != 0) return diff
    }
    return a.size - b.size
}
