package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.agentschedule.postgres.hasPendingScheduleFireProjection
import io.github.stream29.kodex.agentschedule.postgres.parseScheduleFireJobKeyOrNull
import io.github.stream29.kodex.agentschedule.postgres.settlePendingScheduleFireProjectionInTx
import io.github.stream29.kodex.agentschedule.postgres.settleScheduleJobBatchInTx
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.eventbus.postgres.LockOrderDriftException
import io.github.stream29.kodex.scheduler.contract.JobKind
import io.github.stream29.kodex.scheduler.postgres.JobSettlementDecision
import io.github.stream29.kodex.scheduler.postgres.JobSettlementRequest
import io.github.stream29.kodex.scheduler.postgres.JobSettlementTransition
import io.github.stream29.kodex.scheduler.postgres.JobTransitionOutcome
import io.github.stream29.kodex.scheduler.postgres.PgJobDomainSettler
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.sql.Connection

/**
 * Same-connection [PgJobDomainSettler] for `schedule.fire` (§2.5), bridging `:scheduler-postgres`
 * two-phase transitions into `:agent-schedule-postgres` canonical lock ordering and U05
 * transactional projection flushing on the scheduler's active [JdbcTransaction] and JDBC [Connection].
 *
 * Kept `internal` so `:scheduler-postgres` and `:agent-schedule-postgres` (`implementation`
 * dependencies of `:backend-persistence`) do not leak into the public ABI of `:backend-persistence`.
 */
internal fun scheduleFireDomainSettler(database: PostgresDatabase): PgJobDomainSettler =
    PgJobDomainSettler { request, transition ->
        require(request.id.kind == JobKind.ScheduleFire) {
            "ScheduleFireDomainSettler only handles '${JobKind.ScheduleFire.value}', got '${request.id.kind.value}'."
        }
        val scheduleId = parseScheduleFireJobKeyOrNull(request.id.key)
            ?: throw IllegalStateException(
                "Invalid '${JobKind.ScheduleFire.value}' job key '${request.id.key.value}' during ${request::class.simpleName}.",
            )
        val jdbc = connection.connection as? Connection
            ?: throw IllegalStateException("Expected a live JDBC Connection for schedule.fire settlement.")
        check(!jdbc.isClosed) {
            "Cannot settle '${JobKind.ScheduleFire.value}' on a closed PostgreSQL Connection."
        }
        check(!jdbc.isReadOnly) {
            "Cannot settle '${JobKind.ScheduleFire.value}' on a read-only PostgreSQL Connection."
        }
        check(!jdbc.autoCommit) {
            "Cannot settle '${JobKind.ScheduleFire.value}' outside an active PostgreSQL transaction (autoCommit=false)."
        }
        // Transaction isolation is established by PgTransactionRunner.write BEFORE the R8 ACCESS SHARE lock.
        check(jdbc.transactionIsolation == Connection.TRANSACTION_READ_COMMITTED) {
            "Cannot settle '${JobKind.ScheduleFire.value}' without READ COMMITTED isolation."
        }
        when (request) {
            is JobSettlementRequest.Succeed -> settleSucceedInTx(
                database = database,
                scheduleId = scheduleId,
                transition = transition,
            )
            is JobSettlementRequest.Fail,
            is JobSettlementRequest.ExpireExhausted,
            -> settleFailureOrExpireInTx(
                database = database,
                scheduleId = scheduleId,
                request = request,
                transition = transition,
            )
        }
    }

private fun JdbcTransaction.settleSucceedInTx(
    database: PostgresDatabase,
    scheduleId: Long,
    transition: JobSettlementTransition,
): JobSettlementDecision {
    val outcome = transition.execute()
    when (outcome) {
        is JobTransitionOutcome.Completed,
        is JobTransitionOutcome.Rescheduled,
        -> Unit
        JobTransitionOutcome.Skipped,
        is JobTransitionOutcome.Retried,
        is JobTransitionOutcome.DeadLettered,
        -> throw IllegalStateException(
            "Unexpected JobTransitionOutcome $outcome for schedule.fire Succeed on schedule $scheduleId.",
        )
    }
    if (!hasPendingScheduleFireProjection()) {
        throw IllegalStateException(
            "schedule.fire $scheduleId settled to $outcome without a pending domain fire projection; " +
                "rolling back to avoid unprojected scheduled_jobs mutation.",
        )
    }
    val settledChanges = settlePendingScheduleFireProjectionInTx(database)
    check(settledChanges.isNotEmpty()) {
        "schedule.fire $scheduleId settled to $outcome without producing any ScheduleProjection change."
    }
    check(!hasPendingScheduleFireProjection()) {
        "Pending schedule.fire projection remained registered on transaction after settlement for schedule $scheduleId."
    }
    return transition.complete(outcome)
}

private fun JdbcTransaction.settleFailureOrExpireInTx(
    database: PostgresDatabase,
    scheduleId: Long,
    request: JobSettlementRequest,
    transition: JobSettlementTransition,
): JobSettlementDecision {
    // Use settleScheduleJobBatchInTx (rather than settleScheduleJobTransitionInTx) because it
    // enforces both user and tenant deleting_at guards and exposes exact `lockedScheduleIds` so
    // draining or absent schedules never invoke `transition.execute()` without canonical locks.
    return settleScheduleJobBatchInTx(
        database = database,
        scheduleIds = listOf(scheduleId),
    ) { lockedScheduleIds ->
        if (scheduleId in lockedScheduleIds) {
            val outcome = transition.execute()
            validateFailureOrExpireOutcome(scheduleId, request, outcome)
            transition.complete(outcome)
        } else {
            settleUnlockedScheduleCandidateInTx(scheduleId, request, transition)
        }
    }
}

private fun JdbcTransaction.settleUnlockedScheduleCandidateInTx(
    scheduleId: Long,
    request: JobSettlementRequest,
    transition: JobSettlementTransition,
): JobSettlementDecision = when (inspectUnlockedScheduleStateInTx(scheduleId)) {
    UnlockedScheduleState.PrincipalDraining -> transition.defer()
    UnlockedScheduleState.Absent -> {
        val outcome = transition.execute()
        validateFailureOrExpireOutcome(scheduleId, request, outcome)
        check(outcome === JobTransitionOutcome.Skipped) {
            "Orphan '${JobKind.ScheduleFire.value}' job $scheduleId settled to $outcome without a backing schedules row."
        }
        transition.complete(outcome)
    }
    UnlockedScheduleState.ActiveUnlocked -> throw LockOrderDriftException(
        "Schedule $scheduleId remained active with a non-draining principal but was not locked during Phase 2 ${request::class.simpleName}.",
    )
    UnlockedScheduleState.InvalidNonRoot -> throw IllegalStateException(
        "Schedule $scheduleId references a non-root agent during ${request::class.simpleName}; refusing to settle.",
    )
}

private fun validateFailureOrExpireOutcome(
    scheduleId: Long,
    request: JobSettlementRequest,
    outcome: JobTransitionOutcome,
) {
    val valid = when (request) {
        is JobSettlementRequest.Fail -> outcome === JobTransitionOutcome.Skipped ||
            outcome is JobTransitionOutcome.Retried ||
            outcome is JobTransitionOutcome.DeadLettered
        is JobSettlementRequest.ExpireExhausted -> outcome === JobTransitionOutcome.Skipped ||
            outcome is JobTransitionOutcome.DeadLettered
        is JobSettlementRequest.Succeed -> false
    }
    check(valid) {
        "Unexpected JobTransitionOutcome $outcome for schedule.fire ${request::class.simpleName} on schedule $scheduleId."
    }
}

private enum class UnlockedScheduleState {
    Absent,
    PrincipalDraining,
    ActiveUnlocked,
    InvalidNonRoot,
}

private fun JdbcTransaction.inspectUnlockedScheduleStateInTx(scheduleId: Long): UnlockedScheduleState {
    val jdbc = connection.connection as Connection
    return jdbc.prepareStatement(
        """
        SELECT (u.deleting_at IS NOT NULL OR t.deleting_at IS NOT NULL) AS principal_draining,
               (a.parent_agent_id IS NULL) AS is_root
        FROM schedules s
        JOIN agents a ON a.agent_id = s.root_agent_id
        JOIN users u ON u.user_id = a.owner_user_id AND u.tenant_id = a.tenant_id
        JOIN tenants t ON t.tenant_id = u.tenant_id
        WHERE s.schedule_id = ?
        """.trimIndent(),
    ).use { stmt ->
        stmt.setLong(1, scheduleId)
        stmt.executeQuery().use { rs ->
            if (!rs.next()) {
                UnlockedScheduleState.Absent
            } else if (!rs.getBoolean(2)) {
                UnlockedScheduleState.InvalidNonRoot
            } else if (rs.getBoolean(1)) {
                UnlockedScheduleState.PrincipalDraining
            } else {
                UnlockedScheduleState.ActiveUnlocked
            }
        }
    }
}
