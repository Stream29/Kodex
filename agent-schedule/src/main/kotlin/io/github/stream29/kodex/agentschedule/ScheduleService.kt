package io.github.stream29.kodex.agentschedule

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.NonRootScheduleTargetException
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleSummary
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentschedule.contract.parseZonedCron
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentschedule.contract.ScheduleRejectionReason
import io.github.stream29.kodex.agentschedule.contract.ScheduleRejection
import io.github.stream29.kodex.agentschedule.contract.scheduleRejection
import io.github.stream29.kodex.eventbus.contract.CatalogRefreshBus
import io.github.stream29.kodex.scheduler.contract.CronExpression
import io.github.stream29.kodex.scheduler.contract.Guard
import io.github.stream29.kodex.scheduler.contract.JobSnapshot
import io.github.stream29.kodex.scheduler.contract.JobStatus
import io.github.stream29.kodex.scheduler.contract.Mutation
import io.github.stream29.kodex.scheduler.contract.ScheduleSpec
import io.github.stream29.kodex.scheduler.contract.Version
import io.github.stream29.kodex.scheduler.contract.nextCronTriggerAt
import io.github.stream29.kodex.scheduler.contract.normalizeJobInstant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.datetime.TimeZone
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private val logger = KotlinLogging.logger {}

/** Canonical ordering: enabled schedules by next trigger ascending (nulls last) then ID, then paused schedules by ID. */
public val ScheduleRecordComparator: Comparator<ScheduleRecord> =
    compareBy<ScheduleRecord> { !it.enabled }
        .thenBy(nullsLast<Instant>()) { if (it.enabled) it.triggerAt else null }
        .thenBy { it.scheduleId }

/**
 * Concrete domain service owning all schedule validation, trigger resolution, pause/resume/overdue rules,
 * firing semantics, error classification, and G87 catalog refresh publication.
 */
public class ScheduleService(
    private val store: ScheduleStore,
    private val targetGuard: ScheduleTargetGuard,
    private val wakeup: ScheduleWakeupPort,
    private val catalogRefresh: CatalogRefreshBus? = null,
    private val managedCatalog: ManagedScheduleCatalogPort? = null,
    private val checkAdmission: () -> Unit = {},
) {
    public suspend fun create(
        agentId: AgentId,
        trigger: ScheduleTriggerSpec,
        description: String,
        message: String,
    ): ScheduleRecord {
        checkAdmission()
        return mapScheduleValidationFailure {
            validateScheduleText(description, message)
            val created = store.write {
                when (targetGuard.lockAndInspectCreateTarget(this, agentId)) {
                    ScheduleTargetStatus.Ready -> Unit
                    ScheduleTargetStatus.NotFound -> throw scheduleRejection(
                        ScheduleRejectionReason.AGENT_NOT_FOUND,
                        "Schedule target agent ${agentId.value} does not exist.",
                    )
                    ScheduleTargetStatus.Subagent -> throw NonRootScheduleTargetException(agentId)
                    ScheduleTargetStatus.Archived -> throw IllegalArgumentException(
                        "Unarchive session ${agentId.value} before adding a schedule.",
                    )
                }
                val spec = resolveTrigger(trigger, now)
                val id = insertSchedule(
                    rootAgentId = agentId,
                    description = description,
                    message = message,
                    createdAt = now,
                    trigger = spec.toStoredTrigger(),
                )
                targetGuard.refreshSessionType(this, agentId)
                val result = upsertJob(id, spec, Guard.Missing)
                check(result is Mutation.Written) { "Failed to register schedule $id: $result" }
                markChanged()
                checkNotNull(queryScheduleRecord(id)) { "Created schedule $id could not be reloaded." }
            }
            publishCatalogChange()
            created
        }
    }

    public suspend fun update(
        scheduleId: Long,
        trigger: ScheduleTriggerSpec? = null,
        description: String? = null,
        message: String? = null,
        enabled: Boolean? = null,
    ): ScheduleRecord = updateOrNull(
        scheduleId = scheduleId,
        trigger = trigger,
        description = description,
        message = message,
        enabled = enabled,
    ) ?: throw scheduleRejection(ScheduleRejectionReason.SCHEDULE_NOT_FOUND, "Schedule $scheduleId not found.")

    public suspend fun updateOrNull(
        scheduleId: Long,
        trigger: ScheduleTriggerSpec? = null,
        description: String? = null,
        message: String? = null,
        enabled: Boolean? = null,
    ): ScheduleRecord? {
        checkAdmission()
        return mapScheduleValidationFailure {
            validateScheduleUpdate(trigger, description, message, enabled)
            val updated = store.write {
                val root = lockScheduleTree(scheduleId) ?: return@write null
                val row = lockSchedule(scheduleId, root) ?: return@write null
                val nextEnabled = enabled ?: row.enabled
                val changedSpec = trigger?.let { resolveTrigger(it, now) }
                updateScheduleRow(
                    scheduleId = scheduleId,
                    description = description,
                    message = message,
                    enabled = nextEnabled,
                    trigger = changedSpec?.toStoredTrigger(),
                )
                val job = if (nextEnabled && row.enabled) inspectJob(scheduleId) else null
                val result = when (val edit = jobEdit(row, nextEnabled, changedSpec, job, now)) {
                    JobEdit.Keep -> null
                    JobEdit.Cancel -> {
                        cancelJobIfPresent(scheduleId)
                        null
                    }
                    is JobEdit.Upsert -> upsertJob(scheduleId, edit.spec, edit.guard)
                    is JobEdit.ReplaceDeadLetter -> replaceDeadLetterJob(scheduleId, edit.version, edit.spec)
                }
                if (result != null && result !is Mutation.Written) {
                    failConcurrentMutation("Concurrent job mutation on schedule $scheduleId: $result")
                }
                markChanged()
                checkNotNull(queryScheduleRecord(scheduleId)) { "Updated schedule $scheduleId could not be reloaded." }
            }
            if (updated != null) publishCatalogChange()
            updated
        }
    }

    public suspend fun list(agentId: AgentId): List<ScheduleRecord> {
        checkAdmission()
        return mapScheduleValidationFailure {
            if (targetGuard.isChildAgent(agentId)) {
                throw NonRootScheduleTargetException(agentId)
            }
            store.list(agentId)
        }
    }

    /** Returns the full managed schedule catalog backing `GET /schedules`. */
    public suspend fun listAll(): List<ManagedScheduleEntry> {
        checkAdmission()
        return managedCatalog?.listAll() ?: store.listAll().map { ManagedScheduleEntry(record = it) }
    }

    /** Returns the narrow managed schedule summary catalog backing `kodex schedule list --all`. */
    public suspend fun listSummaries(): List<ScheduleSummary> {
        checkAdmission()
        return managedCatalog?.listSummaries() ?: store.listAll().map { ScheduleSummary(record = it) }
    }

    /** Returns all raw schedule records in canonical schedule order. */
    public suspend fun listAllRecords(): List<ScheduleRecord> {
        checkAdmission()
        return store.listAll()
    }

    public suspend fun get(scheduleId: Long): ScheduleRecord? {
        checkAdmission()
        return store.get(scheduleId)
    }

    public suspend fun delete(scheduleId: Long): Boolean {
        checkAdmission()
        val deleted = store.write {
            val root = lockScheduleTree(scheduleId) ?: return@write false
            val lockedRoot = targetGuard.lockRootForUpdate(this, root) ?: return@write false
            if (lockedRoot.rootAgentId != root) {
                failConcurrentMutation("Schedule $scheduleId root $root drifted.")
            }
            lockSchedule(scheduleId, root) ?: return@write false
            cancelJobIfPresent(scheduleId)
            deleteLockedSchedule(scheduleId)
            targetGuard.refreshSessionType(this, root)
            markChanged()
            true
        }
        if (deleted) publishCatalogChange()
        return deleted
    }

    /**
     * Fires [scheduleId] at [now] inside a store-owned write transaction, then publishes a G87
     * catalog invalidation if the schedule existed, was enabled, and delivered a wakeup.
     */
    public suspend fun fire(scheduleId: Long, now: Instant): Boolean {
        val fired = store.write { fireInTransaction(this, scheduleId, now) }
        if (fired) publishCatalogChange()
        return fired
    }

    /**
     * Executes the rollback-safe firing rule inside an already-open transaction (such as an L0
     * scheduler effect whose engine checks its lease and owns commit/rollback).
     */
    public fun fireInTransaction(
        tx: ScheduleWriteTransaction,
        scheduleId: Long,
        now: Instant,
    ): Boolean {
        val root = tx.lockScheduleTree(scheduleId) ?: return false
        val lockedRoot = targetGuard.lockRootForUpdate(tx, root) ?: return false
        if (lockedRoot.rootAgentId != root) {
            tx.failConcurrentMutation("Schedule $scheduleId root $root drifted.")
        }
        val row = tx.lockSchedule(scheduleId, root)
        val fire = scheduleFire(row, lockedRoot) { tx.incrementFireSeq(scheduleId) } ?: return false
        wakeup.enqueueScheduleWakeup(
            tx = tx,
            agentId = root,
            command = fire.command,
            createdAt = now,
        )
        if (fire.remaining == null) {
            // The L0 scheduler owns deletion of the firing job upon lease-verified commit.
            tx.deleteLockedSchedule(scheduleId)
            targetGuard.refreshSessionType(tx, root)
        }
        tx.markChanged()
        return true
    }

    private suspend fun publishCatalogChange() {
        val bus = catalogRefresh ?: return
        withContext(NonCancellable) {
            try {
                bus.publishChange()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                logger.warn(failure) { "Could not publish a committed schedule catalog change." }
            }
        }
    }
}

internal class ScheduleFire(val command: TurnControl.Steer, val remaining: StoredScheduleRow?)

internal inline fun scheduleFire(
    row: StoredScheduleRow?,
    root: LockedScheduleRoot,
    nextSequence: () -> Long,
): ScheduleFire? {
    if (row == null || !row.enabled) return null
    // Job versions restart on resume. Only the schedule owns the sequence used for delivery.
    val source = "schedule:${row.scheduleId}:fire:${nextSequence()}"
    val command = TurnControl.Steer(
        commandId = source,
        targetRevertClock = root.revertClock,
        events = listOf(StableScheduleEvent(row.scheduleId, row.description, row.message)),
        sourceEventId = source,
        ownerAgentId = root.rootAgentId,
    )
    return ScheduleFire(command, row.takeUnless { it.trigger is StoredScheduleTrigger.OneShot })
}

internal sealed interface JobEdit {
    data object Keep : JobEdit
    data object Cancel : JobEdit
    data class Upsert(val spec: ScheduleSpec, val guard: Guard) : JobEdit
    data class ReplaceDeadLetter(val spec: ScheduleSpec, val version: Version) : JobEdit
}

internal fun jobEdit(
    row: StoredScheduleRow,
    nextEnabled: Boolean,
    changedSpec: ScheduleSpec?,
    job: JobSnapshot?,
    now: Instant,
): JobEdit {
    if (!nextEnabled) return JobEdit.Cancel
    if (changedSpec == null && job != null && job.status != JobStatus.DeadLetter) return JobEdit.Keep
    val spec = changedSpec ?: resumeSpec(row.trigger, now)
    val due = if (!row.enabled && spec is ScheduleSpec.OneShot) {
        spec.copy(at = maxOf(spec.at, normalizeJobInstant(now)))
    } else {
        spec
    }
    return when {
        job == null -> JobEdit.Upsert(due, Guard.Missing)
        job.status == JobStatus.DeadLetter -> JobEdit.ReplaceDeadLetter(due, job.version)
        else -> JobEdit.Upsert(due, Guard.At(job.version))
    }
}

internal fun validateScheduleUpdate(
    trigger: ScheduleTriggerSpec?,
    description: String?,
    message: String?,
    enabled: Boolean?,
) {
    require(trigger != null || description != null || message != null || enabled != null) {
        "Provide a trigger, description, message or enabled state."
    }
    validateScheduleText(description, message)
}

private fun validateScheduleText(description: String?, message: String?) {
    require(description == null || description.isNotBlank()) { "Schedule description must not be blank." }
    require(message == null || message.isNotBlank()) { "Schedule message must not be blank." }
}

private inline fun <T> mapScheduleValidationFailure(call: () -> T): T = try {
    call()
} catch (failure: IllegalArgumentException) {
    val original = generateSequence(failure) { it.cause as? IllegalArgumentException }.last()
    if (original.cause is ScheduleRejection) throw original
    throw scheduleRejection(
        ScheduleRejectionReason.INVALID_SCHEDULE,
        failure.message?.takeIf(String::isNotBlank) ?: "Invalid schedule.",
        cause = failure,
    )
}

internal fun resolveTrigger(trigger: ScheduleTriggerSpec, now: Instant): ScheduleSpec = when (trigger) {
    is ScheduleTriggerSpec.At -> ScheduleSpec.OneShot(normalizeJobInstant(trigger.triggerAt))
    is ScheduleTriggerSpec.DelaySeconds -> ScheduleSpec.OneShot(normalizeJobInstant(now + trigger.seconds.seconds))
    is ScheduleTriggerSpec.Cron -> {
        val parsed = parseZonedCron(trigger.expression)
        cronSpec(parsed.cron, parsed.zoneId, now)
    }
}

private fun cronSpec(expression: CronExpression, zoneId: String, now: Instant): ScheduleSpec.Cron {
    val zone = TimeZone.of(zoneId)
    return ScheduleSpec.Cron(expression, zone, nextCronTriggerAt(expression, now, zone))
}

private fun resumeSpec(trigger: StoredScheduleTrigger, now: Instant): ScheduleSpec = when (trigger) {
    is StoredScheduleTrigger.OneShot -> ScheduleSpec.OneShot(normalizeJobInstant(trigger.triggerAt))
    is StoredScheduleTrigger.Cron -> cronSpec(CronExpression(trigger.expression), trigger.zoneId, now)
}

internal fun ScheduleSpec.toStoredTrigger(): StoredScheduleTrigger = when (this) {
    is ScheduleSpec.OneShot -> StoredScheduleTrigger.OneShot(at)
    is ScheduleSpec.Cron -> StoredScheduleTrigger.Cron(expression.value, zone.id)
    is ScheduleSpec.FixedDelay -> error("FixedDelay is not a supported user schedule trigger.")
}
