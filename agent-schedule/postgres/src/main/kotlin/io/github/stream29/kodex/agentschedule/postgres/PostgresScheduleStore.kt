package io.github.stream29.kodex.agentschedule.postgres

import io.github.stream29.kodex.scheduler.postgres.hintAfterCommit
import io.github.stream29.kodex.scheduler.postgres.hintCatalogAfterCommit
import io.github.stream29.kodex.scheduler.postgres.CommitHint
import io.github.stream29.kodex.agentstorage.postgres.CatalogHintKeys
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.agentschedule.LockedScheduleRoot
import io.github.stream29.kodex.agentschedule.ScheduleService
import io.github.stream29.kodex.agentschedule.ScheduleStore
import io.github.stream29.kodex.agentschedule.ScheduleTargetGuard
import io.github.stream29.kodex.agentschedule.ScheduleTargetStatus
import io.github.stream29.kodex.agentschedule.ScheduleTxContext
import io.github.stream29.kodex.agentschedule.ScheduleWakeupPort
import io.github.stream29.kodex.agentschedule.ScheduleWriteTransaction
import io.github.stream29.kodex.agentschedule.StoredScheduleRow
import io.github.stream29.kodex.agentschedule.StoredScheduleTrigger
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.formatZonedCron
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.postgres.AgentDurableSnapshot
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresSessionType
import io.github.stream29.kodex.agentstorage.postgres.captureAgentDurableSnapshot
import io.github.stream29.kodex.agentstorage.postgres.refreshScheduleSessionTypeInTx
import io.github.stream29.kodex.agentstorage.postgres.settleAgentDurableProjectionInTx
import io.github.stream29.kodex.agentstorage.postgres.acquireSessionTreeSharedLock
import io.github.stream29.kodex.agentstorage.postgres.activeAgentOwner
import io.github.stream29.kodex.agentstorage.postgres.agentScopeSql
import io.github.stream29.kodex.agentstorage.postgres.bindAgentScope
import io.github.stream29.kodex.agentstorage.postgres.lockAgentAccess
import io.github.stream29.kodex.agentstorage.postgres.lockAgentsAscending
import io.github.stream29.kodex.agentstorage.postgres.visibleAgents
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.app.sessioncatalog.contract.InitialScheduleVersion
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionChange
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.eventbus.postgres.FireScheduleJob
import io.github.stream29.kodex.eventbus.postgres.LockOrderDriftException
import io.github.stream29.kodex.eventbus.postgres.PostgresEventLedger
import io.github.stream29.kodex.eventbus.postgres.RowLockMode
import io.github.stream29.kodex.eventbus.postgres.pgClockTimestamp
import io.github.stream29.kodex.eventbus.postgres.scheduleFireJobRef
import io.github.stream29.kodex.eventbus.postgres.suspendTransactionRetryingDrift
import io.github.stream29.kodex.identity.AgentAction
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.currentUser
import io.github.stream29.kodex.scheduler.contract.Guard
import io.github.stream29.kodex.scheduler.contract.JobSnapshot
import io.github.stream29.kodex.scheduler.contract.Mutation
import io.github.stream29.kodex.scheduler.contract.ScheduleSpec
import io.github.stream29.kodex.scheduler.contract.Version
import io.github.stream29.kodex.scheduler.postgres.PgEffect
import io.github.stream29.kodex.scheduler.postgres.PgHandlers
import io.github.stream29.kodex.scheduler.postgres.withJobAdministration
import io.github.stream29.kodex.scheduler.postgres.withJobs
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.innerJoin
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.statements.UpdateBuilder
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption.PostgreSQL
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insertReturning
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import java.sql.Connection
import java.sql.ResultSet
import java.time.OffsetDateTime
import kotlin.time.Instant
import kotlin.time.toKotlinInstant

/**
 * PostgreSQL schedule persistence and L0 job binding for [ScheduleService].
 * Local writes advance [changesNonce]. Cross-process observers must also supply [scheduleWakeups]
 * and periodically re-read the joined schedule and job; silence is not proof of freshness.
 */
public class PostgresScheduleStore(
    private val database: PostgresDatabase,
    private val dispatcher: CoroutineDispatcher = database.ioDispatcher,
    private val requireAccess: () -> Unit = {},
    scope: CoroutineScope? = null,
    scheduleWakeups: Flow<Unit>? = null,
    private val projectionWriteSink: ScheduleProjectionWriteSink? = null,
) : ScheduleStore, AutoCloseable {
    init {
        require(scheduleWakeups == null || scope != null) {
            "scheduleWakeups requires a CoroutineScope."
        }
    }

    private val mutableChangesNonce = MutableStateFlow(0L)
    public val changesNonce: StateFlow<Long> = mutableChangesNonce.asStateFlow()
    private val wakeCollectorJob: Job? = scheduleWakeups?.let { flow ->
        checkNotNull(scope).launch { flow.collect { bumpChangesNonce() } }
    }

    public fun bumpChangesNonce() {
        mutableChangesNonce.update { it + 1L }
    }

    private suspend fun <T> read(block: JdbcTransaction.() -> T): T =
        database.suspendTransaction(dispatcher) {
            requireAccess()
            block()
        }

    public override suspend fun list(agentId: AgentId): List<ScheduleRecord> = read {
        querySchedulesJoined(rootAgentId = agentId)
    }

    public override suspend fun listAll(): List<ScheduleRecord> = read {
        querySchedulesJoined()
    }

    public override suspend fun get(scheduleId: Long): ScheduleRecord? = read {
        queryScheduleJoined(scheduleId)
    }

    public override suspend fun <T> write(block: ScheduleWriteTransaction.() -> T): T {
        currentCoroutineContext().ensureActive()
        // Only the scheduler's lease-verified effect may enter without a caller.
        currentUser()
        return withContext(NonCancellable) {
            var committedChange = false
            val result = database.suspendTransactionRetryingDrift(
                dispatcher = dispatcher,
                isolationSql = "SET TRANSACTION ISOLATION LEVEL READ COMMITTED",
            ) {
                requireAccess()
                committedChange = false
                val txHandle = PgScheduleWriteTransaction(this, pgClockTimestamp(), schedulerEffect = false)
                block(txHandle).also {
                    txHandle.settleAndFlushProjectionChangesInTx(database, projectionWriteSink)
                    committedChange = txHandle.changed
                }
            }
            if (committedChange) bumpChangesNonce()
            result
        }
    }

    public suspend fun closeAndJoin() {
        withContext(NonCancellable) { wakeCollectorJob?.cancelAndJoin() }
    }

    public override fun close() {
        wakeCollectorJob?.cancel()
    }
}

/** PostgreSQL implementation of [ScheduleTargetGuard] enforcing Level 1/2 locking and `Root.Scheduled` sync. */
public class PostgresScheduleTargetGuard(
    private val database: PostgresDatabase,
    private val dispatcher: CoroutineDispatcher = database.ioDispatcher,
    private val requireAccess: () -> Unit = {},
) : ScheduleTargetGuard {
    public override suspend fun isChildAgent(agentId: AgentId): Boolean =
        database.suspendTransaction(dispatcher) {
            requireAccess()
            AgentsTable.select(AgentsTable.parentAgentId)
                .where { (AgentsTable.agentId eq agentId.value) and visibleAgents(AgentAction.Schedule) }
                .singleOrNull()
                ?.get(AgentsTable.parentAgentId) != null
        }

    public override fun lockAndInspectCreateTarget(
        tx: ScheduleTxContext,
        agentId: AgentId,
    ): ScheduleTargetStatus {
        val pgTx = tx.requirePgSchedule()
        val status = pgTx.tx.lockAndInspectCreateTargetInTx(agentId)
        if (status == ScheduleTargetStatus.Ready) {
            pgTx.rememberLockedRootBefore(pgTx.tx.captureAgentDurableSnapshot(agentId))
        }
        return status
    }

    public override fun lockRootForUpdate(
        tx: ScheduleTxContext,
        rootAgentId: AgentId,
    ): LockedScheduleRoot? {
        val pgTx = tx.requirePgSchedule()
        val locked = pgTx.tx.lockRootForUpdateInTx(rootAgentId) ?: return null
        pgTx.rememberLockedRootBefore(pgTx.tx.captureAgentDurableSnapshot(rootAgentId))
        return locked
    }

    public override fun refreshSessionType(tx: ScheduleTxContext, rootAgentId: AgentId) {
        val pgTx = tx.requirePgSchedule()
        pgTx.tx.refreshScheduleSessionTypeInTx(rootAgentId)
        pgTx.markRootLifecycleRefreshed(rootAgentId)
    }
}

/** PostgreSQL wakeup outbox writer forwarding fired schedules through `eventing-postgres`. */
public class PostgresScheduleWakeupPort : ScheduleWakeupPort {
    public override fun enqueueScheduleWakeup(
        tx: ScheduleTxContext,
        agentId: AgentId,
        command: TurnControl.Steer,
        createdAt: Instant,
    ) {
        val pgTx = tx.requirePgSchedule()
        PostgresEventLedger(pgTx.tx, checkNotNull(pgTx.lockedTenant))
            .enqueueDirectWakeup(agentId, command, createdAt)
    }
}

/** Binds L0 `schedule.fire` job execution to [service] inside the scheduler's lease-verified transaction. */
public fun PgHandlers.bindScheduleJob(service: ScheduleService) {
    bind(FireScheduleJob) { firing ->
        PgEffect { now ->
            fireScheduleInTx(service = service, scheduleId = firing.payload, now = now)
        }
    }
}

/** L0 checks the lease after this effect and rolls back the whole transaction on lease loss. */
private fun JdbcTransaction.fireScheduleInTx(service: ScheduleService, scheduleId: Long, now: Instant) {
    executeScheduleFireEffectInTx(service = service, scheduleId = scheduleId, now = now)
}

/**
 * Executes the domain-side `schedule.fire` effect inside [this] transaction without acquiring
 * `projection_lane` prematurely; callers complete Level 6 `scheduled_jobs` settlement and then
 * invoke [settlePendingScheduleFireProjectionInTx] before `COMMIT` (§2.3, §2.5).
 */
public fun JdbcTransaction.executeScheduleFireEffectInTx(
    service: ScheduleService,
    scheduleId: Long,
    now: Instant,
): Boolean {
    check(getUserData(PendingScheduleFireTxKey) == null) {
        "Pending schedule fire projection already registered on this JdbcTransaction."
    }
    val txHandle = PgScheduleWriteTransaction(this, now, schedulerEffect = true)
    putUserData(PendingScheduleFireTxKey, txHandle)
    val fired = try {
        service.fireInTransaction(
            tx = txHandle,
            scheduleId = scheduleId,
            now = now,
        )
    } catch (failure: Throwable) {
        removeUserData(PendingScheduleFireTxKey)
        throw failure
    }
    if (!fired) {
        removeUserData(PendingScheduleFireTxKey)
    }
    return fired
}

/** Shared with the session catalog, which adds session metadata to the same projection. */
public const val ScheduleColumns: String =
    "s.schedule_id, s.root_agent_id, s.description, s.message, s.created_at, s.enabled, " +
        "s.trigger_kind, s.trigger_at, s.cron, s.zone_id, j.scheduled_at, j.status, j.last_error"
public const val ScheduleJoin: String =
    "FROM schedules s LEFT JOIN scheduled_jobs j ON j.kind = 'schedule.fire' AND j.job_key = s.schedule_id::text"
public const val ScheduleOrder: String =
    "ORDER BY s.enabled DESC, CASE WHEN s.enabled THEN j.scheduled_at ELSE NULL END ASC NULLS LAST, s.schedule_id ASC"

public fun decodeScheduleTriggerAndRecord(row: ResultSet): ScheduleRecord {
    val enabled = row.getBoolean("enabled")
    val time = if (enabled) "scheduled_at" else "trigger_at"
    return ScheduleRecord(
        scheduleId = row.getLong("schedule_id"),
        agentId = AgentId(row.getInt("root_agent_id")),
        triggerAt = row.getObject(time, OffsetDateTime::class.java)?.toInstant()?.toKotlinInstant(),
        cron = if (row.getString("trigger_kind") == "cron") formatZonedCron(row.getString("zone_id"), row.getString("cron")) else null,
        description = row.getString("description"),
        message = row.getString("message"),
        enabled = enabled,
        createdAt = row.getObject("created_at", OffsetDateTime::class.java).toInstant().toKotlinInstant(),
        deadLetterError = if (row.getString("status") == "dead_letter") row.getString("last_error") else null,
    )
}

public data object SchedulesChanged : CommitHint

internal class PgScheduleWriteTransaction(
    val tx: JdbcTransaction,
    override val now: Instant,
    private val schedulerEffect: Boolean,
) : ScheduleWriteTransaction {
    var changed: Boolean = false
        private set
    private val lockedRootsBefore = LinkedHashMap<AgentId, AgentDurableSnapshot>()
    private val refreshedRoots = LinkedHashSet<AgentId>()
    private val createdSchedules = LinkedHashMap<Long, AgentId>()
    private val lockedSchedulesBefore = LinkedHashMap<Long, LockedScheduleProjectionSnapshot>()
    private val updatedSchedules = LinkedHashSet<Long>()
    private val deletedSchedules = LinkedHashMap<Long, LockedScheduleProjectionSnapshot>()
    private var projectionSettled: Boolean = false

    fun rememberLockedRootBefore(snapshot: AgentDurableSnapshot) {
        lockedRootsBefore.putIfAbsent(snapshot.identity.agentId, snapshot)
    }

    fun markRootLifecycleRefreshed(rootAgentId: AgentId) {
        check(rootAgentId in lockedRootsBefore) {
            "Root Agent $rootAgentId durable snapshot must be captured under lock before refreshing session_type."
        }
        refreshedRoots += rootAgentId
    }

    override fun markChanged() {
        if (!changed) {
            changed = true
            tx.hintAfterCommit(SchedulesChanged)
        }
    }

    override fun insertSchedule(
        rootAgentId: AgentId,
        description: String,
        message: String,
        createdAt: Instant,
        trigger: StoredScheduleTrigger,
    ): Long = SchedulesTable.insertReturning(listOf(SchedulesTable.scheduleId)) {
        it[SchedulesTable.rootAgentId] = rootAgentId.value
        it[SchedulesTable.description] = description
        it[SchedulesTable.message] = message
        it[SchedulesTable.createdAt] = createdAt
        it[SchedulesTable.version] = InitialScheduleVersion
        it.setTrigger(trigger)
    }.single()[SchedulesTable.scheduleId].also { scheduleId ->
        createdSchedules[scheduleId] = rootAgentId
        tx.hintCatalogAfterCommit(CatalogHintKeys.schedule(scheduleId))
    }

    var lockedTenant: TenantId? = null
        private set

    override fun lockScheduleTree(scheduleId: Long): AgentId? {
        val row = SchedulesTable.innerJoin(AgentsTable, { rootAgentId }, { agentId })
            .select(SchedulesTable.rootAgentId)
            .where { (SchedulesTable.scheduleId eq scheduleId) and AgentsTable.parentAgentId.isNull() }
            .singleOrNull() ?: return null
        val root = AgentId(row[SchedulesTable.rootAgentId])
        // Membership precedes the tree lock, as in removal. The fence spans fire_seq and outbox commit.
        val owner = if (schedulerEffect) {
            tx.activeAgentOwner(root, lock = true)
        } else {
            tx.lockAgentAccess(root, AgentAction.Schedule)
        } ?: return null
        lockedTenant = owner.tenantId
        tx.acquireSessionTreeSharedLock(root)
        return root
    }

    override fun lockSchedule(scheduleId: Long, expectedRootAgentId: AgentId): StoredScheduleRow? {
        val row = lockScheduleInTx(scheduleId, expectedRootAgentId) ?: return null
        if (scheduleId !in lockedSchedulesBefore) {
            val snapshot = checkNotNull(
                tx.readLockedScheduleProjectionInTx(scheduleId, expectedRootAgentId = expectedRootAgentId),
            ) { "Locked schedule $scheduleId could not be projected inside READ COMMITTED transaction." }
            lockedSchedulesBefore[scheduleId] = snapshot
        }
        return row
    }

    override fun updateScheduleRow(
        scheduleId: Long,
        description: String?,
        message: String?,
        enabled: Boolean,
        trigger: StoredScheduleTrigger?,
    ) {
        SchedulesTable.update({ SchedulesTable.scheduleId eq scheduleId }) {
            if (description != null) it[SchedulesTable.description] = description
            if (message != null) it[SchedulesTable.message] = message
            it[SchedulesTable.enabled] = enabled
            if (trigger != null) it.setTrigger(trigger)
        }
        updatedSchedules += scheduleId
        tx.hintCatalogAfterCommit(CatalogHintKeys.schedule(scheduleId))
    }

    override fun incrementFireSeq(scheduleId: Long): Long =
        (tx.connection.connection as Connection).prepareStatement(
            "UPDATE schedules SET fire_seq = fire_seq + 1 WHERE schedule_id = ? RETURNING fire_seq",
        ).use { statement ->
            statement.setLong(1, scheduleId)
            statement.executeQuery().use { rows ->
                check(rows.next()) { "Missing schedule $scheduleId while incrementing fire_seq." }
                rows.getLong(1)
            }
        }.also {
            tx.hintCatalogAfterCommit(CatalogHintKeys.schedule(scheduleId))
        }

    override fun deleteLockedSchedule(scheduleId: Long) {
        val before = lockedSchedulesBefore[scheduleId]
            ?: error("Schedule $scheduleId must be locked and captured before deleteLockedSchedule.")
        val deletedOwner = (tx.connection.connection as Connection).prepareStatement(
            """
            DELETE FROM schedules s
            USING agents a
            WHERE s.schedule_id = ? AND a.agent_id = s.root_agent_id
            RETURNING a.tenant_id, a.owner_user_id, s.root_agent_id
            """.trimIndent(),
        ).use { statement ->
            statement.setLong(1, scheduleId)
            statement.executeQuery().use { rows ->
                check(rows.next()) { "Missing locked schedule $scheduleId on delete." }
                Triple(TenantId(rows.getString(1)), UserId(rows.getString(2)), AgentId(rows.getInt(3)))
            }
        }
        val actualOwner = ProjectionOwner(tenantId = deletedOwner.first, ownerUserId = deletedOwner.second)
        check(actualOwner == before.identity.owner && deletedOwner.third == before.identity.rootAgentId) {
            "Deleted schedule $scheduleId identity drifted from captured snapshot ${before.identity}."
        }
        deletedSchedules[scheduleId] = before
        tx.hintCatalogAfterCommit(
            CatalogHintKeys.deletedSchedule(deletedOwner.first, deletedOwner.second, deletedOwner.third),
        )
    }

    override fun queryScheduleRecord(scheduleId: Long): ScheduleRecord? =
        tx.queryScheduleJoined(scheduleId)

    override fun inspectJob(scheduleId: Long): JobSnapshot? =
        tx.withJobs { inspect(scheduleFireJobRef(scheduleId)) }

    override fun upsertJob(scheduleId: Long, spec: ScheduleSpec, guard: Guard): Mutation =
        tx.withJobs { upsert(FireScheduleJob, scheduleId, spec, guard) }

    override fun replaceDeadLetterJob(scheduleId: Long, expected: Version, spec: ScheduleSpec): Mutation =
        tx.withJobAdministration { replaceDeadLetter(scheduleFireJobRef(scheduleId), expected, scheduleId, spec) }

    override fun cancelJobIfPresent(scheduleId: Long): Mutation =
        tx.withJobs { cancelIfPresent(scheduleFireJobRef(scheduleId)) }

    override fun failConcurrentMutation(message: String): Nothing =
        throw LockOrderDriftException(message)

    fun settleAndFlushProjectionChangesInTx(
        database: PostgresDatabase,
        explicitSink: ScheduleProjectionWriteSink?,
    ): List<ProjectionChange> {
        check(!projectionSettled) { "Schedule projection changes were already settled in this transaction." }
        projectionSettled = true
        val changes = ArrayList<ProjectionChange>(
            refreshedRoots.size + createdSchedules.size + lockedSchedulesBefore.size,
        )
        for (rootAgentId in refreshedRoots.sortedBy(AgentId::value)) {
            val beforeRoot = checkNotNull(lockedRootsBefore[rootAgentId]) {
                "Missing pre-mutation snapshot for refreshed root Agent $rootAgentId."
            }
            tx.settleAgentDurableProjectionInTx(
                agentId = rootAgentId,
                before = beforeRoot,
                initialCreation = false,
            )?.let { delta ->
                changes += delta.toScheduleCoTransactionalChange()
            }
        }
        for ((scheduleId, rootAgentId) in createdSchedules) {
            if (scheduleId in deletedSchedules) continue
            val created = checkNotNull(
                tx.readLockedScheduleProjectionInTx(scheduleId, expectedRootAgentId = rootAgentId),
            ) { "Created schedule $scheduleId could not be projected at transaction tail." }
            check(created.projection.version == InitialScheduleVersion) {
                "Created schedule $scheduleId must have version=$InitialScheduleVersion (found ${created.projection.version})."
            }
            changes += ProjectionChange.ScheduleUpsert(
                identity = created.identity,
                previousIndexFacts = null,
                projection = created.projection,
            )
        }
        for ((scheduleId, before) in deletedSchedules) {
            if (scheduleId in createdSchedules) {
                changes += ProjectionChange.ScheduleUpsert(
                    identity = before.identity,
                    previousIndexFacts = null,
                    projection = before.projection,
                )
            }
            changes += ProjectionChange.ScheduleRemoved(
                identity = before.identity,
                previousIndexFacts = before.toIndexFacts(),
            )
        }
        val candidateUpdatedIds = LinkedHashSet<Long>(updatedSchedules.size + lockedSchedulesBefore.size)
        candidateUpdatedIds += updatedSchedules
        if (schedulerEffect) {
            candidateUpdatedIds += lockedSchedulesBefore.keys
        }
        for (scheduleId in candidateUpdatedIds.sorted()) {
            if (scheduleId in createdSchedules || scheduleId in deletedSchedules) continue
            val before = checkNotNull(lockedSchedulesBefore[scheduleId]) {
                "Updated schedule $scheduleId must be locked and captured before mutation."
            }
            val after = checkNotNull(
                tx.readLockedScheduleProjectionInTx(scheduleId, expectedRootAgentId = before.identity.rootAgentId),
            ) { "Updated schedule $scheduleId disappeared before transaction tail projection." }
            tx.settleScheduleProjectionChangeInTx(before, after)?.let { changes += it }
        }
        if (changes.isNotEmpty()) {
            tx.dispatchScheduleProjectionChangesInTx(database, changes, explicitSink)
        }
        return changes
    }
}

private fun ScheduleTxContext.requirePgSchedule(): PgScheduleWriteTransaction =
    this as? PgScheduleWriteTransaction
        ?: error("Expected a PostgreSQL schedule transaction context, got ${this::class.qualifiedName}.")

internal fun ScheduleTxContext.requirePostgresTransaction(): JdbcTransaction = requirePgSchedule().tx

private fun UpdateBuilder<*>.setTrigger(trigger: StoredScheduleTrigger) {
    when (trigger) {
        is StoredScheduleTrigger.OneShot -> {
            this[SchedulesTable.triggerKind] = "one_shot"
            this[SchedulesTable.triggerAt] = trigger.triggerAt
            this[SchedulesTable.cron] = null
            this[SchedulesTable.zoneId] = null
        }
        is StoredScheduleTrigger.Cron -> {
            this[SchedulesTable.triggerKind] = "cron"
            this[SchedulesTable.triggerAt] = null
            this[SchedulesTable.cron] = trigger.expression
            this[SchedulesTable.zoneId] = trigger.zoneId
        }
    }
}

private fun lockScheduleInTx(id: Long, root: AgentId): StoredScheduleRow? {
    val row = SchedulesTable.selectAll().where { SchedulesTable.scheduleId eq id }
        .forUpdate().singleOrNull() ?: return null
    if (row[SchedulesTable.rootAgentId] != root.value) throw LockOrderDriftException("Schedule $id root drifted.")
    return row.toStoredScheduleRow()
}

private fun ResultRow.toStoredScheduleRow(): StoredScheduleRow {
    val trigger = when (val kind = this[SchedulesTable.triggerKind]) {
        "one_shot" -> StoredScheduleTrigger.OneShot(checkNotNull(this[SchedulesTable.triggerAt]))
        "cron" -> StoredScheduleTrigger.Cron(
            expression = checkNotNull(this[SchedulesTable.cron]),
            zoneId = checkNotNull(this[SchedulesTable.zoneId]),
        )
        else -> error("Unknown schedule trigger_kind: $kind")
    }
    return StoredScheduleRow(
        scheduleId = this[SchedulesTable.scheduleId],
        rootAgentId = AgentId(this[SchedulesTable.rootAgentId]),
        description = this[SchedulesTable.description],
        message = this[SchedulesTable.message],
        enabled = this[SchedulesTable.enabled],
        createdAt = this[SchedulesTable.createdAt],
        trigger = trigger,
    )
}

private fun JdbcTransaction.queryScheduleJoined(scheduleId: Long): ScheduleRecord? =
    querySchedulesJoined(scheduleId = scheduleId).singleOrNull()

private fun JdbcTransaction.querySchedulesJoined(
    rootAgentId: AgentId? = null,
    scheduleId: Long? = null,
): List<ScheduleRecord> {
    val (action, target) = when {
        scheduleId != null -> AgentAction.Schedule to "AND s.schedule_id = ?"
        rootAgentId != null -> AgentAction.Schedule to "AND s.root_agent_id = ?"
        else -> AgentAction.Personal to ""
    }
    return (connection.connection as Connection).prepareStatement(
        """SELECT $ScheduleColumns $ScheduleJoin
           JOIN agents a ON a.agent_id = s.root_agent_id AND a.parent_agent_id IS NULL
           WHERE ${agentScopeSql("a")} $target $ScheduleOrder""",
    ).use { stmt ->
        val next = stmt.bindAgentScope(1, action)
        when {
            scheduleId != null -> stmt.setLong(next, scheduleId)
            rootAgentId != null -> stmt.setInt(next, rootAgentId.value)
        }
        stmt.executeQuery().use { rows ->
            buildList { while (rows.next()) add(decodeScheduleTriggerAndRecord(rows)) }
        }
    }
}

/** Caller runs inside the write transaction; acquires Level 1 tree lock then Level 2 root row lock. */
private fun JdbcTransaction.lockAndInspectCreateTargetInTx(agentId: AgentId): ScheduleTargetStatus {
    lockAgentAccess(agentId, AgentAction.Schedule) ?: return ScheduleTargetStatus.NotFound
    acquireSessionTreeSharedLock(agentId)
    val agentRow = AgentsTable.select(AgentsTable.sessionType)
        .where { AgentsTable.agentId eq agentId.value }
        .forUpdate(PostgreSQL.ForNoKeyUpdate())
        .singleOrNull()
        ?: return ScheduleTargetStatus.NotFound
    return when (PostgresSessionType.fromWireName(agentRow[AgentsTable.sessionType])) {
        PostgresSessionType.Subagent -> ScheduleTargetStatus.Subagent
        PostgresSessionType.Archived -> ScheduleTargetStatus.Archived
        PostgresSessionType.Active, PostgresSessionType.Scheduled -> ScheduleTargetStatus.Ready
    }
}

private fun JdbcTransaction.lockRootForUpdateInTx(rootAgentId: AgentId): LockedScheduleRoot? {
    val locked = lockAgentsAscending(mapOf(rootAgentId to RowLockMode.NoKeyUpdate))[rootAgentId] ?: return null
    return LockedScheduleRoot(
        agentId = locked.agentId,
        rootAgentId = locked.rootAgentId,
        revertClock = locked.revertClock,
    )
}
