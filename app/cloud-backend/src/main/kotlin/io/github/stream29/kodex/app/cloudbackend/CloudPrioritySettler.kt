package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentruntime.contract.AgentRuntime
import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentruntime.contract.RetainedCancellingHandoffResult
import io.github.stream29.kodex.agentruntime.contract.RetainedCancellingTurnTakeover
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.AgentAccessDecision
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.TurnHandoffStatus
import io.github.stream29.kodex.agentstorage.postgres.PhysicalAgentSnapshot
import io.github.stream29.kodex.agentstorage.postgres.physicalAgentSnapshot
import io.github.stream29.kodex.agentstorage.postgres.reviewAgentTarget
import io.github.stream29.kodex.agentturn.contract.LiveTurnCompanionCheck
import io.github.stream29.kodex.agentturn.contract.LiveTurnCompanionState
import io.github.stream29.kodex.agentturn.contract.TurnAlreadyActiveException
import io.github.stream29.kodex.agentturn.contract.TurnCompanionCorruptedException
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnRecoveryPendingException
import io.github.stream29.kodex.agentturn.contract.TurnStartInvalidatedException
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.isParkedStopLease
import io.github.stream29.kodex.agentturn.redis.RedisServerRunId
import io.github.stream29.kodex.identity.AgentAction
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.currentUserOrNull
import io.github.stream29.kodex.identity.userContextElement
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

private class PriorityRecoveryFenceAborted(message: String) : RuntimeException(message)

/**
 * Binds a worker-only [CloudPriorityCancellingHandoffSettler] on [CloudTurnRecoveryStartupContext]
 * bridging `RedisTurnStoreHandle.takeOverRetainedCancellingTurn` directly (by exact function
 * reference) with [AgentRuntime.settleRetainedCancellingHandoff] (§3.4–3.5 U10).
 *
 * Enforces recovery-mode fencing (never ordinary gate admission):
 * - Requires `role.runsWorker == true` (API-only processes cannot take over retained cancellations).
 * - Verifies active recovering [CloudRecoveryAttempt], bound Redis `run_id`, non-draining process
 *   lifecycle (`ensureLifecycleAdmission` + `!isDraining()`), unchanged active PG owner, positive
 *   `pgStatus.turnClock`, and matching retained `Cancelling` non-parked evidence both before
 *   creating the recovery runtime and via [runtimeForRecovery]'s 3rd `verifyBeforeStart` callback
 *   immediately before Redis acquires the takeover lease.
 * - Never creates an ordinary `Running` turn, never maps `NotMatched` or preemption to clearance,
 *   propagates [CancellationException] and unexpected runtime/storage/Redis errors untouched, and
 *   leaves final baseline verification to `CloudTurnRecoveryScanner`'s fresh PG + Redis re-read.
 */
internal fun CloudTurnRecoveryStartupContext.prioritySettler(
    runtimeForRecovery: suspend (AgentId, UserContext, suspend () -> Unit) -> AgentRuntime?,
): CloudPriorityCancellingHandoffSettler {
    require(role.runsWorker) {
        "Only worker processes may create prioritySettler (role=$role)."
    }
    val context = this
    val takeover = RetainedCancellingTurnTakeover(turnStore::takeOverRetainedCancellingTurn)
    return CloudPriorityCancellingHandoffSettler { agentId, owner, pgStatus, retained ->
        context.settleRetainedCancellingViaRuntime(
            agentId = agentId,
            owner = owner,
            pgStatus = pgStatus,
            retained = retained,
            takeover = takeover,
            runtimeForRecovery = runtimeForRecovery,
        )
    }
}

private suspend fun CloudTurnRecoveryStartupContext.settleRetainedCancellingViaRuntime(
    agentId: AgentId,
    owner: UserContext,
    pgStatus: TurnHandoffStatus,
    retained: TurnState.Active,
    takeover: RetainedCancellingTurnTakeover,
    runtimeForRecovery: suspend (AgentId, UserContext, suspend () -> Unit) -> AgentRuntime?,
): CloudCancellingHandoffSettlementAttempt {
    currentCoroutineContext().ensureActive()
    if (!role.runsWorker) {
        return CloudCancellingHandoffSettlementAttempt.Unavailable(
            "Priority cancelling handoff settlement requires a worker role (got $role).",
        )
    }
    val expectedTurnClock = pgStatus.turnClock
    if (expectedTurnClock.value <= 0L) {
        return CloudCancellingHandoffSettlementAttempt.Unconfirmed(
            "Priority cancelling handoff settlement requires positive PG turnClock, got ${expectedTurnClock.value}.",
        )
    }
    if (retained.leaseId.isParkedStopLease()) {
        return CloudCancellingHandoffSettlementAttempt.Unconfirmed(
            "Parked-stop lease '${retained.leaseId.value}' cannot be taken over as a cancelling handoff.",
        )
    }
    if (retained.phase !is TurnPhase.Cancelling) {
        return CloudCancellingHandoffSettlementAttempt.Unconfirmed(
            "Retained state phase ${retained.phase} for agent ${agentId.value} is not Cancelling.",
        )
    }
    if (retained.turnClock != expectedTurnClock) {
        return CloudCancellingHandoffSettlementAttempt.Unconfirmed(
            "Retained turnClock=${retained.turnClock?.value} disagreed with PG turnClock=${expectedTurnClock.value} for agent ${agentId.value}.",
        )
    }
    val caller = currentUserOrNull()
    if (caller != null) {
        if (caller.tenantId != owner.tenantId) {
            return CloudCancellingHandoffSettlementAttempt.Unconfirmed(
                "Caller tenant disagreed with active owner tenant for agent ${agentId.value}.",
            )
        }
        val decision = database.reviewAgentTarget(agentId, AgentAction.Control)
        if (decision !is AgentAccessDecision.Allowed) {
            return CloudCancellingHandoffSettlementAttempt.Unconfirmed(
                "Caller lacked AgentAction.Control access for agent ${agentId.value}.",
            )
        }
    }

    val activeAttempt = (gate.state.value as? CloudTurnRecoveryGateState.Recovering)?.attempt
        ?: return CloudCancellingHandoffSettlementAttempt.Unconfirmed(
            "Recovery gate is not in Recovering state for agent ${agentId.value}.",
        )
    val expectedRunId = activeAttempt.targetRunId
        ?: return CloudCancellingHandoffSettlementAttempt.Unconfirmed(
            "Active recovery attempt ${activeAttempt.sequence} has no bound targetRunId for agent ${agentId.value}.",
        )

    var verifyFenceCalls = 0
    val verifyRecoveryFence: suspend () -> Unit = {
        verifyActiveRecoveryFence(
            agentId = agentId,
            expectedOwner = owner,
            expectedAttempt = activeAttempt,
            expectedRunId = expectedRunId,
        )
        verifyFenceCalls++
    }

    return try {
        verifyRecoveryFence()
        val runtime = withContext(userContextElement(owner)) {
            runtimeForRecovery(agentId, owner, verifyRecoveryFence)
        }
        if (runtime == null) {
            return when (database.physicalAgentSnapshot(agentId)) {
                PhysicalAgentSnapshot.Missing ->
                    CloudCancellingHandoffSettlementAttempt.Unconfirmed(
                        "Agent ${agentId.value} is physically missing before cancelling takeover.",
                    )
                PhysicalAgentSnapshot.OwnerDeleting ->
                    CloudCancellingHandoffSettlementAttempt.Unconfirmed(
                        "Owner/tenant is deleting for agent ${agentId.value}; retained cancelling handoff preserved.",
                    )
                is PhysicalAgentSnapshot.Active ->
                    CloudCancellingHandoffSettlementAttempt.Unavailable(
                        "Recovery runtime factory returned null for active agent ${agentId.value}.",
                    )
            }
        }
        val callsBeforeTakeover = verifyFenceCalls
        val settled = withContext(userContextElement(owner)) {
            runtime.settleRetainedCancellingHandoff(
                expectedRetainedLeaseId = retained.leaseId,
                expectedTurnClock = expectedTurnClock,
                takeover = takeover,
            )
        }
        when (settled) {
            is RetainedCancellingHandoffResult.Settled -> {
                check(verifyFenceCalls > callsBeforeTakeover) {
                    "Recovery runtime factory must run verifyBeforeStart fence before acquiring cancelling takeover lease for agent ${agentId.value}."
                }
                if (settled.turnClock != expectedTurnClock) {
                    CloudCancellingHandoffSettlementAttempt.Unconfirmed(
                        "Settled turnClock=${settled.turnClock.value} disagreed with expectedTurnClock=${expectedTurnClock.value} for agent ${agentId.value}.",
                    )
                } else {
                    CloudCancellingHandoffSettlementAttempt.Settled(settled.turnClock)
                }
            }
            RetainedCancellingHandoffResult.NotMatched -> {
                check(verifyFenceCalls > callsBeforeTakeover) {
                    "Recovery runtime factory must run verifyBeforeStart fence before evaluating cancelling takeover for agent ${agentId.value}."
                }
                CloudCancellingHandoffSettlementAttempt.Unconfirmed(
                    "Retained cancelling turn (leaseId=${retained.leaseId.value}, turnClock=${expectedTurnClock.value}) " +
                        "did not match at atomic takeover for agent ${agentId.value}; preserving block for fresh PG/Redis re-check.",
                )
            }
            RetainedCancellingHandoffResult.OwnerUnavailable ->
                CloudCancellingHandoffSettlementAttempt.Unconfirmed(
                    "Active owner became unavailable for agent ${agentId.value} before cancelling takeover; retained state preserved.",
                )
            is RetainedCancellingHandoffResult.Unconfirmed ->
                CloudCancellingHandoffSettlementAttempt.Unconfirmed(settled.detail)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (aborted: PriorityRecoveryFenceAborted) {
        CloudCancellingHandoffSettlementAttempt.Unconfirmed(
            aborted.message ?: "Recovery fence aborted cancelling takeover for agent ${agentId.value}.",
        )
    } catch (pending: TurnRecoveryPendingException) {
        CloudCancellingHandoffSettlementAttempt.RecoveryPending(
            pending.message ?: "Cancelling handoff for agent ${agentId.value} is still pending Watchdog recovery.",
        )
    } catch (corrupted: TurnCompanionCorruptedException) {
        CloudCancellingHandoffSettlementAttempt.CompanionCorrupted(corrupted.reason)
    } catch (active: TurnAlreadyActiveException) {
        classifyPreemptingLiveTurn(
            agentId = agentId,
            expectedTurnClock = expectedTurnClock,
            expectedAttempt = activeAttempt,
            expectedRunId = expectedRunId,
            cause = active,
        )
    } catch (invalidated: TurnStartInvalidatedException) {
        CloudCancellingHandoffSettlementAttempt.Unconfirmed(
            invalidated.message ?: "Deletion-fence lease_start token invalidated before cancelling takeover for agent ${agentId.value}.",
        )
    } catch (interrupted: RecoverableTurnInterruptionException) {
        CloudCancellingHandoffSettlementAttempt.Unconfirmed(
            interrupted.message ?: "Recoverable interruption while settling cancelling handoff for agent ${agentId.value}.",
        )
    }
}

private suspend fun CloudTurnRecoveryStartupContext.verifyActiveRecoveryFence(
    agentId: AgentId,
    expectedOwner: UserContext,
    expectedAttempt: CloudRecoveryAttempt,
    expectedRunId: RedisServerRunId,
) {
    currentCoroutineContext().ensureActive()
    ensureLifecycleAdmission()
    if (isDraining()) {
        throw PriorityRecoveryFenceAborted(
            "Process is draining during priority cancelling settlement for agent ${agentId.value}.",
        )
    }
    val currentAttempt = (gate.state.value as? CloudTurnRecoveryGateState.Recovering)?.attempt
    if (currentAttempt != expectedAttempt) {
        throw PriorityRecoveryFenceAborted(
            "Recovery attempt ${expectedAttempt.sequence} was superseded before cancelling takeover for agent ${agentId.value}.",
        )
    }
    val observedRunId = turnStore.readServerRunId()
    if (observedRunId != expectedRunId) {
        throw PriorityRecoveryFenceAborted(
            "Redis run_id changed before cancelling takeover for agent ${agentId.value}.",
        )
    }
    when (val physical = database.physicalAgentSnapshot(agentId)) {
        PhysicalAgentSnapshot.Missing ->
            throw PriorityRecoveryFenceAborted("Agent ${agentId.value} is physically missing in PG.")
        PhysicalAgentSnapshot.OwnerDeleting ->
            throw PriorityRecoveryFenceAborted("Owner/tenant is deleting for agent ${agentId.value}.")
        is PhysicalAgentSnapshot.Active -> {
            if (physical.owner != expectedOwner) {
                throw PriorityRecoveryFenceAborted(
                    "Active owner changed before cancelling takeover for agent ${agentId.value}.",
                )
            }
        }
    }
    if (isDraining()) {
        throw PriorityRecoveryFenceAborted(
            "Process entered draining during recovery fence check for agent ${agentId.value}.",
        )
    }
    val afterAttempt = (gate.state.value as? CloudTurnRecoveryGateState.Recovering)?.attempt
    if (afterAttempt != expectedAttempt) {
        throw PriorityRecoveryFenceAborted(
            "Recovery attempt ${expectedAttempt.sequence} was superseded during fence check for agent ${agentId.value}.",
        )
    }
}

private suspend fun CloudTurnRecoveryStartupContext.classifyPreemptingLiveTurn(
    agentId: AgentId,
    expectedTurnClock: TurnClock,
    expectedAttempt: CloudRecoveryAttempt,
    expectedRunId: RedisServerRunId,
    cause: TurnAlreadyActiveException,
): CloudCancellingHandoffSettlementAttempt {
    currentCoroutineContext().ensureActive()
    if (isDraining()) {
        return CloudCancellingHandoffSettlementAttempt.Unconfirmed(
            "Process is draining while inspecting preempting live turn for agent ${agentId.value}.",
        )
    }
    val currentAttempt = (gate.state.value as? CloudTurnRecoveryGateState.Recovering)?.attempt
    if (currentAttempt != expectedAttempt) {
        return CloudCancellingHandoffSettlementAttempt.Unconfirmed(
            "Recovery attempt ${expectedAttempt.sequence} was superseded while inspecting preempting live turn for agent ${agentId.value}.",
        )
    }
    val observedRunId = turnStore.readServerRunId()
    if (observedRunId != expectedRunId) {
        return CloudCancellingHandoffSettlementAttempt.Unconfirmed(
            "Redis run_id changed while inspecting preempting live turn for agent ${agentId.value}.",
        )
    }
    val fresh = turnStore.inspectLiveTurnObservation(agentId)
    when (val check = fresh.companionCheck) {
        is LiveTurnCompanionCheck.Corrupted ->
            return CloudCancellingHandoffSettlementAttempt.CompanionCorrupted(check.reason)
        LiveTurnCompanionCheck.Absent -> Unit
        is LiveTurnCompanionCheck.Valid -> {
            val companion = check.companion
            val liveTurn = fresh.observation.liveTurn
            val deadlineMs = fresh.observation.liveLeaseDeadlineMs
            if (companion is LiveTurnCompanionState.Issued &&
                companion.turnClock == expectedTurnClock &&
                liveTurn != null &&
                !liveTurn.leaseId.isParkedStopLease() &&
                liveTurn.phase is TurnPhase.Cancelling &&
                liveTurn.turnClock == expectedTurnClock &&
                deadlineMs != null &&
                deadlineMs > fresh.observedAtMs
            ) {
                return CloudCancellingHandoffSettlementAttempt.LiveTakeoverInProgress(liveTurn.leaseId)
            }
        }
    }
    // Never treat preemption (including a live turn that already cleared or moved on) as settled or released;
    // preserve blocking so the scanner re-verifies fresh PG and Redis facts from scratch.
    return CloudCancellingHandoffSettlementAttempt.Unconfirmed(
        cause.message
            ?: "Concurrent live lease preempted cancelling takeover for agent ${agentId.value}; preserving block for fresh PG/Redis re-check.",
    )
}
