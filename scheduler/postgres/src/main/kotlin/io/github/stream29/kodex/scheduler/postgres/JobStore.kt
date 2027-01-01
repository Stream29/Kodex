package io.github.stream29.kodex.scheduler.postgres

import io.github.stream29.kodex.scheduler.contract.CronExpression
import io.github.stream29.kodex.scheduler.contract.DeadLetterCursor
import io.github.stream29.kodex.scheduler.contract.DeadLetterRecord
import io.github.stream29.kodex.scheduler.contract.FireId
import io.github.stream29.kodex.scheduler.contract.Guard
import io.github.stream29.kodex.scheduler.contract.JobAdministration
import io.github.stream29.kodex.scheduler.contract.JobDeadLetters
import io.github.stream29.kodex.scheduler.contract.JobDefinition
import io.github.stream29.kodex.scheduler.contract.JobKey
import io.github.stream29.kodex.scheduler.contract.JobKind
import io.github.stream29.kodex.scheduler.contract.JobRef
import io.github.stream29.kodex.scheduler.contract.JobScheduler
import io.github.stream29.kodex.scheduler.contract.JobSnapshot
import io.github.stream29.kodex.scheduler.contract.JobStatus
import io.github.stream29.kodex.scheduler.contract.Mutation
import io.github.stream29.kodex.scheduler.contract.RetryPolicy
import io.github.stream29.kodex.scheduler.contract.ScheduleSpec
import io.github.stream29.kodex.scheduler.contract.Version
import io.github.stream29.kodex.scheduler.contract.checkedAdd
import io.github.stream29.kodex.scheduler.contract.nextAfter
import io.github.stream29.kodex.scheduler.contract.nextCronAfter
import io.github.stream29.kodex.scheduler.contract.normalizeJobInstant
import io.github.stream29.kodex.scheduler.contract.normalized
import io.github.stream29.kodex.scheduler.contract.positiveJobMicros
import io.github.stream29.kodex.scheduler.contract.retryAt
import kotlinx.coroutines.CancellationException
import kotlinx.datetime.TimeZone
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.time.OffsetDateTime
import java.time.ZoneOffset
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Instant
import kotlin.time.toJavaInstant
import kotlin.time.toKotlinInstant

internal class JobStore(private val transaction: JdbcTransaction) : JobScheduler, JobAdministration, JobDeadLetters {
    private val owner = Thread.currentThread()
    private var open = true
    private val jdbc: Connection
        get() {
            checkScope()
            return transaction.connection.connection as Connection
        }

    private val sampledNow: Instant by lazy(LazyThreadSafetyMode.NONE, ::databaseNow)

    override val now: Instant
        get() {
            checkScope()
            return sampledNow
        }

    fun <R> scoped(block: JobStore.() -> R): R = try {
        block()
    } finally {
        open = false
    }

    private fun checkScope() {
        check(Thread.currentThread() === owner && open) { "Job capabilities are local to their JDBC transaction block" }
    }

    override fun <P : Any> inspect(ref: JobRef<P>): JobSnapshot? =
        query("SELECT $JobSnapshotColumns FROM scheduled_jobs WHERE kind = ? AND job_key = ?", ref.kind.value, ref.key.value) {
            jobSnapshot()
        }.singleOrNull()

    override fun <P : Any> inspectAll(def: JobDefinition<P>, keys: Set<JobKey>): Map<JobKey, JobSnapshot> {
        checkScope()
        if (keys.isEmpty()) return emptyMap()
        val connection = jdbc
        val array = connection.createArrayOf("text", keys.map(JobKey::value).toTypedArray())
        try {
            return query("SELECT $JobSnapshotColumns FROM scheduled_jobs WHERE kind = ? AND job_key = ANY (?)", def.kind.value, array) {
                JobKey(getString("job_key")) to jobSnapshot()
            }.toMap()
        } finally {
            array.free()
        }
    }

    override fun <P : Any> upsert(def: JobDefinition<P>, payload: P, spec: ScheduleSpec, guard: Guard): Mutation {
        checkScope()
        val key = def.key(payload)
        val written = when (guard) {
            Guard.Missing -> {
                if (exists(def.kind, key)) return Mutation.Conflict
                insert(def, key, payload, spec)
            }
            is Guard.At -> {
                val current = lock(def.kind, key)
                if (current == null || current.status == DeadLetter || current.id.version != guard.version) {
                    return Mutation.Conflict
                }
                replace(current, def, payload, spec)
            }
        } ?: return Mutation.Conflict
        transaction.hintAfterCommit(JobHint.Ready)
        transaction.hintScheduleCatalogIfApplicable(def.kind, key)
        return Mutation.Written(written)
    }

    override fun <P : Any> cancel(ref: JobRef<P>, expected: Version): Mutation {
        val current = lock(ref.kind, ref.key) ?: return Mutation.Absent
        if (current.id.version != expected) return Mutation.Conflict
        return cancelIfPresent(ref)
    }

    override fun <P : Any> cancelIfPresent(ref: JobRef<P>): Mutation {
        val version = query(
            "DELETE FROM scheduled_jobs WHERE kind = ? AND job_key = ? RETURNING revision, fire_seq",
            ref.kind.value, ref.key.value, read = ResultSet::version,
        ).singleOrNull() ?: return Mutation.Absent
        transaction.hintAfterCommit(JobHint.Ready)
        transaction.hintScheduleCatalogIfApplicable(ref.kind, ref.key)
        return Mutation.Written(version)
    }

    fun cancelScheduleFireJobs(keys: Collection<JobKey>) {
        checkScope()
        if (keys.isEmpty()) return
        val connection = jdbc
        val array = connection.createArrayOf("text", keys.map(JobKey::value).toTypedArray())
        val deleted = try {
            query(
                """
                WITH locked AS (
                    SELECT kind, job_key FROM scheduled_jobs
                    WHERE kind = ? AND job_key = ANY(?)
                    ORDER BY job_key COLLATE "C" FOR UPDATE
                )
                DELETE FROM scheduled_jobs j USING locked l
                WHERE j.kind = l.kind AND j.job_key = l.job_key
                RETURNING j.job_key
                """.trimIndent(),
                JobKind.ScheduleFire.value, array,
            ) {
                JobKey(getString("job_key"))
            }
        } finally {
            array.free()
        }
        if (deleted.isNotEmpty()) {
            transaction.hintAfterCommit(JobHint.Ready)
            for (key in deleted) {
                transaction.hintScheduleCatalogIfApplicable(JobKind.ScheduleFire, key)
            }
        }
    }

    override fun <P : Any> redrive(ref: JobRef<P>, expected: Version): Mutation {
        val current = lock(ref.kind, ref.key) ?: return Mutation.Absent
        if (current.status != DeadLetter || current.id.version != expected) return Mutation.Conflict
        update(
            """
            UPDATE scheduled_jobs SET status = '$Scheduled', ready_at = ?, attempt = 0
            WHERE kind = ? AND job_key = ?
            """.trimIndent(),
            maxOf(current.due, databaseNow()), ref.kind.value, ref.key.value,
        )
        transaction.hintAfterCommit(JobHint.Ready)
        transaction.hintScheduleCatalogIfApplicable(ref.kind, ref.key)
        return Mutation.Written(expected)
    }

    override fun <P : Any> replaceDeadLetter(ref: JobRef<P>, expected: Version, payload: P, spec: ScheduleSpec): Mutation {
        val current = lock(ref.kind, ref.key) ?: return Mutation.Absent
        if (current.status != DeadLetter || current.id.version != expected) return Mutation.Conflict
        require(ref.definition.key(payload) == ref.key) { "Replacement must preserve the job key" }
        val version = replace(current, ref.definition, payload, spec)
        transaction.hintAfterCommit(JobHint.Ready)
        transaction.hintScheduleCatalogIfApplicable(ref.kind, ref.key)
        return Mutation.Written(version)
    }

    override fun scan(kind: JobKind?, after: DeadLetterCursor?, limit: Int): List<DeadLetterRecord> {
        require(limit > 0) { "Dead-letter scan limit must be positive" }
        val arguments = buildList<Any> {
            kind?.let { add(it.value) }
            after?.let { add(it.kind.value); add(it.key.value) }
            add(limit)
        }
        val filter = if (kind == null) "" else " AND kind = ?"
        val cursor = if (after == null) "" else " AND (kind, job_key) > (?, ?)"
        return query(
            """
            SELECT kind, job_key, revision, fire_seq, scheduled_at, attempt, last_error
            FROM scheduled_jobs WHERE status = '$DeadLetter'$filter$cursor
            ORDER BY kind, job_key LIMIT ?
            """.trimIndent(),
            *arguments.toTypedArray(),
            read = ResultSet::deadLetterRecord,
        )
    }

    fun expireExhausted(limit: Int): List<DeadLetterRecord> {
        val records = query(
            """
            WITH picked AS (
                SELECT kind, job_key FROM scheduled_jobs
                WHERE status = '$Claimed' AND lease_until <= ? AND attempt = max_attempts
                ORDER BY lease_until, kind, job_key LIMIT ? FOR UPDATE SKIP LOCKED
            )
            UPDATE scheduled_jobs j
            SET status = '$DeadLetter', lease_owner = NULL, lease_until = NULL, last_error = 'LEASE_EXPIRED_UNKNOWN'
            FROM picked p WHERE (j.kind, j.job_key) = (p.kind, p.job_key)
            RETURNING j.kind, j.job_key, j.revision, j.fire_seq, j.scheduled_at, j.attempt, j.last_error
            """.trimIndent(),
            databaseNow(), limit, read = ResultSet::deadLetterRecord,
        )
        if (records.isNotEmpty()) {
            transaction.hintAfterCommit(JobHint.Dead)
            for (record in records) {
                transaction.hintScheduleCatalogIfApplicable(record.id.kind, record.id.key)
            }
        }
        return records
    }

    fun claim(slots: Int, expiredFirst: Boolean, lease: Duration): List<Claim> {
        val time = databaseNow()
        val until = checkedAdd(time, lease)
        val first = if (expiredFirst) Claimed else Scheduled
        val second = if (expiredFirst) Scheduled else Claimed
        val primary = claimFrom(first, slots, time, until)
        return if (primary.size == slots) primary else primary + claimFrom(second, slots - primary.size, time, until)
    }

    private fun claimFrom(status: String, limit: Int, time: Instant, until: Instant): List<Claim> {
        val deadline = if (status == Claimed) "lease_until" else "ready_at"
        return query(
            """
            WITH picked AS (
                SELECT kind, job_key FROM scheduled_jobs
                WHERE status = '$status' AND $deadline <= ? AND attempt < max_attempts
                ORDER BY $deadline, kind, job_key LIMIT ? FOR UPDATE SKIP LOCKED
            )
            UPDATE scheduled_jobs j
            SET status = '$Claimed', lease_owner = $Ticket, lease_until = ?, attempt = j.attempt + 1
            FROM picked p WHERE (j.kind, j.job_key) = (p.kind, p.job_key)
            RETURNING j.kind, j.job_key, j.revision, j.fire_seq, j.scheduled_at, j.lease_owner, j.payload_json
            """.trimIndent(),
            time, limit, until,
        ) {
            Claim(fireId(), instant("scheduled_at"), getLong("lease_owner"), getString("payload_json"))
        }
    }

    fun nextWakeIn(): Duration? {
        val earliest = query(
            """
            SELECT LEAST(
                (SELECT ready_at FROM scheduled_jobs WHERE status = '$Scheduled' ORDER BY ready_at LIMIT 1),
                (SELECT lease_until FROM scheduled_jobs WHERE status = '$Claimed' ORDER BY lease_until LIMIT 1)
            ) AS deadline
            """.trimIndent(),
        ) { nullableInstant("deadline") }.single()
        return earliest?.minus(databaseNow())
    }

    fun renew(claim: Claim, lease: Duration): Boolean {
        val row = lock(claim.id.kind, claim.id.key) ?: return false
        val time = databaseNow()
        if (!row.owns(claim, time)) return false
        val until = maxOf(requireNotNull(row.leaseUntil), checkedAdd(time, lease))
        update(
            "UPDATE scheduled_jobs SET lease_until = ? WHERE kind = ? AND job_key = ?",
            until, claim.id.kind.value, claim.id.key.value,
        )
        return true
    }

    fun succeed(claim: Claim, effect: PgEffect, checkActive: () -> Unit) {
        val effectTime = databaseNow()
        checkActive()
        try {
            with(effect) { transaction.commit(effectTime) }
        } catch (cancelled: CancellationException) {
            checkActive()
            throw cancelled.asEffectFailure()
        } catch (failure: Exception) {
            throw failure.asEffectFailure()
        }

        // Job locks come after all domain locks, including on the rollback path.
        val row = lock(claim.id.kind, claim.id.key) ?: throw LeaseLost()
        val time = databaseNow()
        checkActive()
        if (!row.owns(claim, time)) throw LeaseLost()
        val next = try {
            row.spec.nextAfter(row.due, time)
        } catch (_: IllegalArgumentException) {
            throw JobExecutionFailure("INVALID_NEXT_TRIGGER", permanent = true)
        }
        if (next == null) {
            update("DELETE FROM scheduled_jobs WHERE kind = ? AND job_key = ?", claim.id.kind.value, claim.id.key.value)
            transaction.hintScheduleCatalogIfApplicable(claim.id.kind, claim.id.key)
        } else {
            if (row.id.version.fireSeq == Long.MAX_VALUE) throw JobExecutionFailure("GENERATION_EXHAUSTED", permanent = true)
            update(
                """
                UPDATE scheduled_jobs
                SET fire_seq = fire_seq + 1, status = '$Scheduled', scheduled_at = ?, ready_at = ?,
                    attempt = 0, lease_owner = NULL, lease_until = NULL, last_error = NULL
                WHERE kind = ? AND job_key = ?
                """.trimIndent(),
                next, next, claim.id.kind.value, claim.id.key.value,
            )
            transaction.hintAfterCommit(JobHint.Ready)
            transaction.hintScheduleCatalogIfApplicable(claim.id.kind, claim.id.key)
        }
        checkActive()
    }

    fun fail(claim: Claim, retry: RetryPolicy?, reason: JobExecutionFailure): DeadLetterRecord? {
        val row = lock(claim.id.kind, claim.id.key) ?: return null
        val time = databaseNow()
        if (!row.owns(claim, time)) return null
        var code = reason.code
        val retryAt = if (reason.permanent || row.attempt >= row.maxAttempts || retry == null) {
            null
        } else {
            try {
                retry.retryAt(row.due, time, row.attempt)
            } catch (_: IllegalArgumentException) {
                code = "INVALID_RETRY_TIME"
                null
            }
        }
        if (retryAt != null) {
            update(
                """
                UPDATE scheduled_jobs
                SET status = '$Scheduled', ready_at = ?, last_error = ?, lease_owner = NULL, lease_until = NULL
                WHERE kind = ? AND job_key = ?
                """.trimIndent(),
                retryAt, code, claim.id.kind.value, claim.id.key.value,
            )
            transaction.hintAfterCommit(JobHint.Ready)
            transaction.hintScheduleCatalogIfApplicable(claim.id.kind, claim.id.key)
            return null
        }
        update(
            """
            UPDATE scheduled_jobs
            SET status = '$DeadLetter', last_error = ?, lease_owner = NULL, lease_until = NULL
            WHERE kind = ? AND job_key = ?
            """.trimIndent(),
            code, claim.id.kind.value, claim.id.key.value,
        )
        transaction.hintAfterCommit(JobHint.Dead)
        transaction.hintScheduleCatalogIfApplicable(claim.id.kind, claim.id.key)
        return DeadLetterRecord(claim.id, row.due, row.attempt, code)
    }

    private fun exists(kind: JobKind, key: JobKey): Boolean =
        query("SELECT EXISTS (SELECT 1 FROM scheduled_jobs WHERE kind = ? AND job_key = ?)", kind.value, key.value) {
            getBoolean(1)
        }.single()

    private fun lock(kind: JobKind, key: JobKey): LockedJob? =
        query("SELECT $JobLockColumns FROM scheduled_jobs WHERE kind = ? AND job_key = ? FOR UPDATE", kind.value, key.value) {
            LockedJob(
                fireId(), instant("scheduled_at"), getString("status"), getLong("lease_owner"),
                nullableInstant("lease_until"), getInt("attempt"), getInt("max_attempts"), storedSpec(),
            )
        }.singleOrNull()

    private fun <P : Any> insert(def: JobDefinition<P>, key: JobKey, payload: P, spec: ScheduleSpec): Version? {
        val plan = spec.normalized().toStoredPlan()
        return query(
            """
            INSERT INTO scheduled_jobs (kind, job_key, payload_json, revision, fire_seq,
                spec_type, cron, zone_id, interval_us, scheduled_at, ready_at, status, attempt, max_attempts)
            VALUES (?, ?, ?, $Ticket, 1, ?, ?, ?, ?, ?, ?, '$Scheduled', 0, ?)
            ON CONFLICT (kind, job_key) DO NOTHING RETURNING revision, fire_seq
            """.trimIndent(),
            def.kind.value, key.value, def.codec.encode(payload), plan.spec.type, plan.spec.cron,
            plan.spec.zone, plan.spec.intervalMicros, plan.due, plan.due, def.retry.attempts,
            read = ResultSet::version,
        ).singleOrNull()
    }

    private fun <P : Any> replace(row: LockedJob, def: JobDefinition<P>, payload: P, spec: ScheduleSpec): Version {
        val plan = spec.normalized().toStoredPlan()
        return query(
            """
            UPDATE scheduled_jobs
            SET revision = $Ticket, payload_json = ?, spec_type = ?, cron = ?, zone_id = ?, interval_us = ?,
                scheduled_at = ?, ready_at = ?, status = '$Scheduled', attempt = 0, max_attempts = ?,
                lease_owner = NULL, lease_until = NULL, last_error = NULL
            WHERE kind = ? AND job_key = ?
            RETURNING revision, fire_seq
            """.trimIndent(),
            def.codec.encode(payload), plan.spec.type, plan.spec.cron, plan.spec.zone, plan.spec.intervalMicros,
            plan.due, plan.due, def.retry.attempts, row.id.kind.value, row.id.key.value, read = ResultSet::version,
        ).single()
    }

    private fun databaseNow(): Instant =
        query("SELECT clock_timestamp() AS observed_at") { normalizeJobInstant(instant("observed_at")) }.single()

    private fun <T> query(sql: String, vararg args: Any?, read: ResultSet.() -> T): List<T> =
        jdbc.prepareStatement(sql).use { statement ->
            statement.bind(args)
            statement.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.read()) } }
        }

    private fun update(sql: String, vararg args: Any?) {
        jdbc.prepareStatement(sql).use { statement ->
            statement.bind(args)
            check(statement.executeUpdate() == 1) { "Locked scheduler row was not updated" }
        }
    }
}

internal data class Claim(val id: FireId, val due: Instant, val owner: Long, val payload: String)

private data class LockedJob(
    val id: FireId,
    val due: Instant,
    val status: String,
    val owner: Long,
    val leaseUntil: Instant?,
    val attempt: Int,
    val maxAttempts: Int,
    val spec: StoredSpec,
) {
    fun owns(claim: Claim, time: Instant): Boolean =
        status == Claimed && id == claim.id && owner == claim.owner && leaseUntil != null && leaseUntil > time
}

private data class StoredPlan(val spec: StoredSpec, val due: Instant)

private data class StoredSpec(val type: String, val cron: String? = null, val zone: String? = null, val intervalMicros: Long? = null) {
    fun nextAfter(due: Instant, now: Instant): Instant? = when (type) {
        Cron -> nextCronAfter(requireNotNull(cron), TimeZone.of(requireNotNull(zone)), due, now)
        else -> toSchedule(due).nextAfter(due, now)
    }

    fun toSchedule(due: Instant): ScheduleSpec = when (type) {
        OneShot -> ScheduleSpec.OneShot(due)
        Cron -> ScheduleSpec.Cron(CronExpression(requireNotNull(cron)), TimeZone.of(requireNotNull(zone)), due)
        FixedDelay -> ScheduleSpec.FixedDelay(requireNotNull(intervalMicros).microseconds, due)
        else -> error("Unknown scheduler spec_type")
    }
}

private fun ScheduleSpec.toStoredPlan(): StoredPlan = when (this) {
    is ScheduleSpec.OneShot -> StoredPlan(StoredSpec(OneShot), at)
    is ScheduleSpec.Cron -> StoredPlan(StoredSpec(Cron, expression.value, zone.id), first)
    is ScheduleSpec.FixedDelay -> StoredPlan(StoredSpec(FixedDelay, intervalMicros = positiveJobMicros(interval)), first)
}

private val JobRef<*>.kind: JobKind get() = definition.kind

private const val ScheduleFireJobKind: String = "schedule.fire"

private const val JobSnapshotColumns: String =
    "job_key, revision, fire_seq, spec_type, cron, zone_id, interval_us, scheduled_at, status, attempt, last_error"

private const val JobLockColumns: String =
    "kind, job_key, revision, fire_seq, scheduled_at, status, lease_owner, lease_until, attempt, max_attempts, spec_type, cron, zone_id, interval_us"

private fun JdbcTransaction.hintScheduleCatalogIfApplicable(kind: JobKind, key: JobKey) {
    if (kind.value == ScheduleFireJobKind) {
        val scheduleId = key.value.toLongOrNull()
        hintCatalogAfterCommit(scheduleId?.let { "$ScheduleCatalogHintPrefix$it" })
    }
}

private fun PreparedStatement.bind(args: Array<out Any?>) {
    args.forEachIndexed { index, value ->
        setObject(index + 1, if (value is Instant) value.toJavaInstant().atOffset(ZoneOffset.UTC) else value)
    }
}

private fun ResultSet.instant(column: String): Instant = requireNotNull(nullableInstant(column))

private fun ResultSet.nullableInstant(column: String): Instant? =
    getObject(column, OffsetDateTime::class.java)?.toInstant()?.toKotlinInstant()

private fun ResultSet.version(): Version = Version(getLong("revision"), getLong("fire_seq"))

private fun ResultSet.fireId(): FireId = FireId(JobKind(getString("kind")), JobKey(getString("job_key")), version())

private fun ResultSet.deadLetterRecord(): DeadLetterRecord =
    DeadLetterRecord(fireId(), instant("scheduled_at"), getInt("attempt"), getString("last_error"))

private fun ResultSet.storedSpec(): StoredSpec {
    val micros = getLong("interval_us").let { if (wasNull()) null else it }
    return StoredSpec(getString("spec_type"), getString("cron"), getString("zone_id"), micros)
}

private fun ResultSet.jobSnapshot(): JobSnapshot {
    val due = instant("scheduled_at")
    val status = when (getString("status")) {
        Scheduled -> JobStatus.Scheduled
        Claimed -> JobStatus.Claimed
        DeadLetter -> JobStatus.DeadLetter
        else -> error("Unknown scheduler status")
    }
    return JobSnapshot(version(), storedSpec().toSchedule(due), due, status, getInt("attempt"), getString("last_error"))
}
