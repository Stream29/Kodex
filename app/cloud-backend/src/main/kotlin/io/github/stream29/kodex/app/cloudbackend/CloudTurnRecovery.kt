package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentsession.BackendStopping
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.TurnStatus
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.settleAgentStopWithHead
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.app.backend.persistence.CloudAcpLostOwnerFailureOutcome
import io.github.stream29.kodex.app.backend.persistence.CloudAcpLostOwnerFailurePort
import io.github.stream29.kodex.app.backend.persistence.CloudDurableTurnStateReader
import io.github.stream29.kodex.app.backend.persistence.CloudFreshTurnRuntimeOpener
import io.github.stream29.kodex.app.backend.persistence.CloudLostOwnerTurnSealOutcome
import io.github.stream29.kodex.app.backend.persistence.CloudLostOwnerTurnSealer
import io.github.stream29.kodex.app.backend.persistence.CloudRunGenerationContinuityCheck
import io.github.stream29.kodex.app.backend.persistence.CloudTurnHandoffOutcome
import io.github.stream29.kodex.app.backend.persistence.CloudTurnRecoveryCandidateScanner
import io.github.stream29.kodex.app.backend.persistence.CloudWatchdogDurableStateReader
import io.github.stream29.kodex.app.backend.persistence.handoffUnownedCloudTurn
import io.github.stream29.kodex.app.backend.persistence.postgresDurableTurnStateReader as persistencePostgresDurableTurnStateReader
import io.github.stream29.kodex.app.backend.persistence.postgresTurnRecoveryCandidateScanner as persistencePostgresTurnRecoveryCandidateScanner
import io.github.stream29.kodex.app.backend.persistence.postgresWatchdogDurableStateReader as persistencePostgresWatchdogDurableStateReader
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.userContextElement
import io.github.stream29.kodex.utils.coroutines.StorageHandoff
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal const val DefaultUnclosedTurnScanIntervalSeconds: Long = 5L
internal const val DefaultUnclosedTurnScanBatchLimit: Int = 100

/**
 * Optional host/D-layer overrides for worker turn recovery & Watchdog third-branch reconciliation
 * (RL33 §3 branches 2–3 & §7 combined with DB-R5 §3.4–3.5 recovery gate / cancelling handoff).
 *
 * When a port is omitted, [CloudBackendAssembly] binds the honest primary-PG implementation over
 * the 3-state `agents.turn_status` + `agents.cancelling_handoff_pending` schema and keeps unbound
 * `TurnStatus.Interrupted` PG sealing and §7 ACP lost-owner failure strictly fail-closed
 * (`Unproven`) so claims are retained rather than fabricated.
 */
internal class CloudWorkerTurnRecoveryPorts(
    val candidateScanner: CloudTurnRecoveryCandidateScanner? = null,
    val durableStateReader: CloudDurableTurnStateReader? = null,
    val watchdogDurableStateReader: CloudWatchdogDurableStateReader? = null,
    val turnSealer: CloudLostOwnerTurnSealer? = null,
    val acpLostOwnerFailure: CloudAcpLostOwnerFailurePort? = null,
)

/**
 * Required host/persistence/R5 bindings for the single unowned-turn fallback scanner (§3 branch 2).
 * Carries no fabricated defaults for PG scans, R5 continuity, or fresh runtime opening.
 */
internal class CloudTurnRecoveryDependencies(
    val turnStore: TurnStore,
    val turnScope: CoroutineScope,
    val candidateScanner: CloudTurnRecoveryCandidateScanner,
    val activeOwner: suspend (AgentId) -> UserContext?,
    val durableStateReader: CloudDurableTurnStateReader,
    val continuityCheck: CloudRunGenerationContinuityCheck,
    val freshRuntimeOpener: CloudFreshTurnRuntimeOpener,
    val checkAdmission: () -> Unit,
    val onStorageHandoff: () -> Unit = {},
)

internal fun startUnclosedTurnFallbackScanner(
    scope: CoroutineScope,
    dependencies: CloudTurnRecoveryDependencies,
    batchLimit: Int = DefaultUnclosedTurnScanBatchLimit,
    isDraining: () -> Boolean = { false },
    onStorageHandoff: () -> Unit = dependencies.onStorageHandoff,
): Job {
    require(batchLimit > 0) { "batchLimit must be positive, got $batchLimit." }
    return scope.launch(CoroutineName("cloud-unclosed-turn-scanner")) {
        while (isActive) {
            delay(DefaultUnclosedTurnScanIntervalSeconds.seconds)
            if (isDraining()) continue
            try {
                reconcileUnclosedTurnsOnce(dependencies, batchLimit = batchLimit)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: StorageHandoff) {
                runCatching { onStorageHandoff() }
                break
            } catch (blocked: CloudTurnRecoveryBlockedException) {
                serverLogger.debug {
                    "Unclosed-turn fallback sweep deferred while recovery gate is closed: ${blocked.reason}"
                }
            } catch (_: BackendStopping) {
                if (isDraining()) return@launch
                serverLogger.debug {
                    "Unclosed-turn fallback sweep deferred while backend admission is stopping."
                }
            } catch (failure: Exception) {
                serverLogger.warn(failure.forDiagnosticLog()) {
                    "Periodic unclosed-turn reconciliation sweep failed."
                }
            }
        }
    }
}

/**
 * Scans PG non-parked turns (`open`/`interrupted`) and durable cancellation-debt candidates in
 * paginated order and hands eligible same-generation unowned agents off to the single managed
 * Turn executor (`MasterAgentRuntime`) via unconditional `TurnStore.startTurn` (never bare PG
 * sealing).
 *
 * Excludes live leases, retained states, and active Watchdog claims; refuses normal fresh handoff
 * when run-generation continuity cannot be proven; never treats an absent Redis owner as confirmed
 * lost ownership.
 *
 * Returns the number of candidates handed off to the single executor (`onLeaseAcquired`).
 */
internal suspend fun reconcileUnclosedTurnsOnce(
    dependencies: CloudTurnRecoveryDependencies,
    batchLimit: Int = DefaultUnclosedTurnScanBatchLimit,
): Int {
    require(batchLimit > 0) { "batchLimit must be positive, got $batchLimit." }
    dependencies.checkAdmission()
    if (!dependencies.continuityCheck.isContinuous()) {
        serverLogger.debug {
            "Skipping unowned turn recovery sweep because Redis run generation continuity is unproven."
        }
        return 0
    }
    var cursor: AgentId? = null
    var handedOff = 0
    do {
        currentCoroutineContext().ensureActive()
        dependencies.checkAdmission()
        if (!dependencies.continuityCheck.isContinuous()) {
            serverLogger.debug {
                "Stopping unowned turn recovery sweep mid-pagination because Redis run generation continuity is unproven."
            }
            break
        }
        val page = dependencies.candidateScanner.scan(limit = batchLimit, afterAgentId = cursor)
        if (page.isEmpty()) break
        check(page.size <= batchLimit) {
            "Unowned turn candidate scan returned ${page.size} rows, exceeding batchLimit=$batchLimit."
        }
        var previousId = cursor
        for (row in page) {
            check(previousId == null || row.agentId.value > previousId.value) {
                "Unowned turn candidate scan must advance strictly by agent_id ASC " +
                    "(previous=${previousId?.value}, current=${row.agentId.value})."
            }
            previousId = row.agentId
        }
        cursor = previousId
        for (row in page) {
            currentCoroutineContext().ensureActive()
            dependencies.checkAdmission()
            if (!dependencies.continuityCheck.isContinuous()) {
                serverLogger.debug {
                    "Halting unowned turn recovery sweep before agent=${row.agentId.value}: continuity unproven."
                }
                return handedOff
            }
            try {
                val recovery = dependencies.turnStore.inspectTurnRecoveryState(row.agentId)
                if (recovery.liveTurn != null || recovery.retainedState != null || recovery.hasActiveClaim) {
                    continue
                }
                val owner = dependencies.activeOwner(row.agentId) ?: continue
                val outcome = withContext(userContextElement(owner)) {
                    handoffUnownedCloudTurn(
                        agentId = row.agentId,
                        turnStore = dependencies.turnStore,
                        turnScope = dependencies.turnScope,
                        durableStateReader = dependencies.durableStateReader,
                        continuityCheck = dependencies.continuityCheck,
                        freshRuntimeOpener = dependencies.freshRuntimeOpener,
                        checkAdmission = dependencies.checkAdmission,
                        onStorageHandoff = dependencies.onStorageHandoff,
                    )
                }
                when (outcome) {
                    CloudTurnHandoffOutcome.HandedOff -> handedOff++
                    CloudTurnHandoffOutcome.Skipped,
                    CloudTurnHandoffOutcome.AlreadyActive,
                    CloudTurnHandoffOutcome.RecoveryPending,
                    -> Unit
                    CloudTurnHandoffOutcome.StartInvalidated -> {
                        serverLogger.debug {
                            "Unowned turn handoff invalidated before lease acquisition for " +
                                "agent=${row.agentId.value} status=${row.turnStatus.wireName} turn=${row.turnClock.value}; will retry."
                        }
                    }
                    is CloudTurnHandoffOutcome.Blocked -> {
                        serverLogger.debug(outcome.cause) {
                            "Unowned turn handoff blocked for agent=${row.agentId.value} " +
                                "status=${row.turnStatus.wireName} turn=${row.turnClock.value} " +
                                "debt=${row.hasCancellationDebt}: ${outcome.detail}"
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (handoff: StorageHandoff) {
                throw handoff
            } catch (blocked: CloudTurnRecoveryBlockedException) {
                throw blocked
            } catch (stopping: BackendStopping) {
                throw stopping
            } catch (failure: Exception) {
                serverLogger.warn(failure.forDiagnosticLog()) {
                    "Failed to hand off unowned turn agent=${row.agentId.value} " +
                        "status=${row.turnStatus.wireName} turn=${row.turnClock.value} " +
                        "debt=${row.hasCancellationDebt}; will retry."
                }
            }
        }
    } while (page.size == batchLimit)
    return handedOff
}

/**
 * Primary-PG paginated scanner covering non-parked turns (`turn_status <> 'parked'`, i.e. `open` /
 * `interrupted`) and durable cancellation debt (`cancelling_handoff_pending = TRUE`), ordered
 * strictly by `agent_id ASC`. Delegates raw JDBC execution to `backend/persistence`.
 */
internal fun postgresTurnRecoveryCandidateScanner(
    database: PostgresDatabase,
    dispatcher: CoroutineDispatcher = database.ioDispatcher,
): CloudTurnRecoveryCandidateScanner =
    persistencePostgresTurnRecoveryCandidateScanner(database = database, dispatcher = dispatcher)

/**
 * Same-snapshot primary-PG `REPEATABLE READ READ ONLY` reader for Watchdog third-branch
 * reconciliation, delegated to `backend/persistence`.
 */
internal fun postgresWatchdogDurableStateReader(
    database: PostgresDatabase,
    dispatcher: CoroutineDispatcher = database.ioDispatcher,
): CloudWatchdogDurableStateReader =
    persistencePostgresWatchdogDurableStateReader(database = database, dispatcher = dispatcher)

/**
 * Same-snapshot primary-PG `REPEATABLE READ READ ONLY` durable entry reader for RL33 wakeup and
 * unowned fallback handoff, delegated to `backend/persistence`.
 */
internal fun postgresDurableTurnStateReader(
    database: PostgresDatabase,
    dispatcher: CoroutineDispatcher = database.ioDispatcher,
): CloudDurableTurnStateReader =
    persistencePostgresDurableTurnStateReader(database = database, dispatcher = dispatcher)

/**
 * Primary-PG lost-owner turn sealer over `agents.turn_status` + `agents.cancelling_handoff_pending`.
 *
 * - Seals confirmed non-cancelling, non-ACP turns to [TurnStatus.Parked] through DB-R5's
 *   `settleAgentStopWithHead(..., isCancelling = false, workBoundary = null)` without fabricating
 *   clearance when `cancelling_handoff_pending` is preserved.
 * - Fails closed ([CloudLostOwnerTurnSealOutcome.Unproven]) for [TurnStatus.Interrupted] until
 *   `PostgresStorage` exposes the conditional `open -> interrupted` seal transaction and a concrete
 *   D sealer is bound.
 */
internal fun postgresLostOwnerTurnSealer(
    database: PostgresDatabase,
    dispatcher: CoroutineDispatcher = database.ioDispatcher,
): CloudLostOwnerTurnSealer = CloudLostOwnerTurnSealer { agentId, expectedRevertClock, expectedTurnClock, targetStatus ->
    if (targetStatus != TurnStatus.Parked) {
        return@CloudLostOwnerTurnSealer CloudLostOwnerTurnSealOutcome.Unproven(
            "PostgreSQL conditional open -> interrupted seal port is not bound yet; cannot seal " +
                "agent=${agentId.value} revertClock=${expectedRevertClock.value} " +
                "turnClock=${expectedTurnClock.value} to ${targetStatus.wireName}.",
        )
    }
    val settlement = withContext(dispatcher) {
        database.settleAgentStopWithHead(
            agentId = agentId,
            turnClock = expectedTurnClock,
            isCancelling = false,
            workBoundary = null,
        )
    }
    when {
        settlement.cancellingHandoffPending -> CloudLostOwnerTurnSealOutcome.Unproven(
            "PG preserved cancelling_handoff_pending=true while sealing lost-owner " +
                "agent=${agentId.value} turnClock=${expectedTurnClock.value}.",
        )
        !settlement.stopped -> CloudLostOwnerTurnSealOutcome.SnapshotDrifted
        else -> CloudLostOwnerTurnSealOutcome.Sealed(
            targetStatus = TurnStatus.Parked,
            settlement = settlement,
        )
    }
}

/**
 * Default fail-closed [CloudAcpLostOwnerFailurePort] until first-edge DDL and the §7 conditional
 * PG ACP lost-owner failure transaction are bound at root; retains the Watchdog claim without
 * fabricating settlement or releasing `acp:call`.
 */
internal fun unboundAcpLostOwnerFailurePort(): CloudAcpLostOwnerFailurePort =
    CloudAcpLostOwnerFailurePort { agentId, expectedRevertClock, expectedTurnClock, expiredLeaseId ->
        CloudAcpLostOwnerFailureOutcome.Unproven(
            "§7 ACP lost-owner failure transaction port is not bound yet for " +
                "agent=${agentId.value} revertClock=${expectedRevertClock.value} " +
                "turnClock=${expectedTurnClock.value} leaseId=${expiredLeaseId.value}; retaining Watchdog claim.",
        )
    }
