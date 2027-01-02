package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentsession.AgentControlOperations
import io.github.stream29.kodex.agentsession.BackendStopping
import io.github.stream29.kodex.acp.contract.AcpOptionsRevision
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.AgentAccessDecision
import io.github.stream29.kodex.agentstorage.contract.AgentCallerVerifier
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.reviewAgentTarget
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.LiveTurnCompanionCorruption
import io.github.stream29.kodex.agentturn.contract.TurnAgentDeletedException
import io.github.stream29.kodex.agentturn.contract.TurnCompanionCorruptedException
import io.github.stream29.kodex.agentturn.contract.TurnDetailSnapshot
import io.github.stream29.kodex.agentturn.contract.TurnNotAdmittedException
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentDetailAcpOptionsTransition
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentDetailBarrierDecision
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentDetailCommandBarrier
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentDetailFrame
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentDetailFrameRejection
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentDetailStreamState
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentDetailStreamStep
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentDetailWireInput
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.app.sessioncatalog.contract.buildAgentDetailFrame
import io.github.stream29.kodex.app.sessioncatalog.contract.evaluateAgentDetailSettlementBarrier
import io.github.stream29.kodex.app.sessioncatalog.contract.reduceAgentDetailWireInput
import io.github.stream29.kodex.auth.AuthRejected
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessRejected
import io.github.stream29.kodex.identity.AgentAction
import io.github.stream29.kodex.identity.AgentScope
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.canAccessAgent
import io.github.stream29.kodex.identity.currentUserOrNull
import io.github.stream29.kodex.identity.originalAgentCaller
import io.github.stream29.kodex.identity.originalAgentCallerElement
import io.github.stream29.kodex.identity.reviewAgentAccess
import io.github.stream29.kodex.identity.userContextElement
import io.github.stream29.kodex.utils.coroutines.StorageHandoff
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

internal const val DefaultAcpOptionsRetryInitialBackoffMs: Long = 250L
internal const val DefaultAcpOptionsRetryMaxBackoffMs: Long = 5_000L

/**
 * Narrow host-injected port supplying the independent authoritative personal ACP options revision
 * stream (`Available(bridgeId, configRev)` / `Unbound` / `Unavailable`) to A52 detail synthesis
 * (§1.6, §4.4, R5-U14-UNBLOCK-31).
 *
 * Strictly decoupled from Redis/TurnStore atomicity (`TurnDetailSnapshot`), never derived from
 * `TimelineHead`, and never allowed to block the first four A52 detail fields:
 * - Missing proof, interruption, or transient errors surface [AcpOptionsRevision.Unavailable] while
 *   reconnecting (never substituting [AcpOptionsRevision.Unbound] or clearing prior UI options).
 * - Authorization/authentication failures still close the A52 observation round immediately.
 */
internal fun interface AgentDetailAcpOptionsRevisionSource {
    fun observePersonalAcpOptionsRevision(
        caller: UserContext,
        agentId: AgentId,
    ): Flow<AcpOptionsRevision>
}

/**
 * Standard adapter binding [AgentControlOperations.observePersonalAcpOptionsRevision] to
 * [AgentDetailAcpOptionsRevisionSource].
 *
 * Evaluates `userContextElement(caller) + originalAgentCallerElement(caller)` lazily at collection
 * time via [flowOn] so upstream personal-only authorization and ACP projection lookups always see
 * the verified [caller] without violating Flow context preservation or masking an already-bound
 * outer original caller.
 */
internal fun AgentControlOperations.asDetailAcpOptionsRevisionSource(): AgentDetailAcpOptionsRevisionSource =
    AgentDetailAcpOptionsRevisionSource { caller, agentId ->
        flow {
            emitAll(
                this@asDetailAcpOptionsRevisionSource
                    .observePersonalAcpOptionsRevision(agentId)
                    .flowOn(userContextElement(caller) + originalAgentCallerElement(caller)),
            )
        }
    }

/** Optional wake source notifying an active personal A52 detail stream when caller auth/membership changes. */
internal fun interface AgentDetailRevocationWakeSource {
    fun subscribeRevocations(caller: UserContext): Flow<Unit>
}

/** Authoritative personal-only access decision for observing one Agent's A52 detail (§4.4). */
internal sealed interface AgentDetailAccessDecision {
    /** Self-only [AgentAction.Personal] (`AgentScope.Self`) ownership and active principal verified. */
    data class Authorized(
        val caller: UserContext,
        val owner: ProjectionOwner,
    ) : AgentDetailAccessDecision

    /** Target Agent does not exist (or its owner/tenant is deleting) in the caller's tenant. */
    data object TargetMissing : AgentDetailAccessDecision

    /** Caller credential/lease expired, revoked, unbound, role-drifted, or user/tenant deleting. */
    data class CallerUnauthenticated(
        val detail: String,
    ) : AgentDetailAccessDecision

    /** Caller is not the self-only owner of the target Agent (e.g. manager/cross-owner attempt). */
    data object Forbidden : AgentDetailAccessDecision

    /** Authorization or credential re-check backend is transiently unavailable or stopping. */
    data class Unavailable(
        val detail: String,
    ) : AgentDetailAccessDecision
}

/**
 * Per-read and pre-outbound self-only personal authorization verifier for A52 detail (§4.4).
 *
 * Never widens `AgentAction.Personal` to managers or cross-owner targets and never caches stale
 * authorization across wakeups or reconnects.
 */
internal fun interface AgentDetailAccessAuthorizer {
    suspend fun authorize(
        caller: UserContext,
        agentId: AgentId,
        lease: CloudBusinessSubscriptions.Lease?,
    ): AgentDetailAccessDecision
}

/**
 * Default PostgreSQL-backed personal A52 authorizer reusing `PostgresDatabase.reviewAgentTarget`
 * (`AgentAction.Personal` -> `AgentScope.Self`, active non-deleting user/tenant, exact role match)
 * plus optional coroutine `AgentCallerVerifier` and `CloudBusinessSubscriptions.Lease` liveness checks.
 */
internal class PostgresAgentDetailAccessAuthorizer(
    private val database: PostgresDatabase,
    private val verifyCallerCredential: (suspend (UserContext) -> Unit)? = null,
) : AgentDetailAccessAuthorizer {
    override suspend fun authorize(
        caller: UserContext,
        agentId: AgentId,
        lease: CloudBusinessSubscriptions.Lease?,
    ): AgentDetailAccessDecision {
        currentCoroutineContext().ensureActive()
        if (lease != null && lease.ended.isCompleted) {
            return AgentDetailAccessDecision.CallerUnauthenticated("Subscription lease ended.")
        }
        if (!isPersonalSelfCallerEligible(caller)) {
            return AgentDetailAccessDecision.Forbidden
        }
        val boundUser = currentUserOrNull()
        if (boundUser != null) {
            val boundOriginal = originalAgentCaller()
            if (boundUser != caller || boundOriginal != caller) {
                return AgentDetailAccessDecision.CallerUnauthenticated(
                    "Bound caller context drifted from requested personal caller.",
                )
            }
        }
        val verifierFailure = runCredentialVerification(caller)
        if (verifierFailure != null) {
            return verifierFailure
        }
        if (lease != null && lease.ended.isCompleted) {
            return AgentDetailAccessDecision.CallerUnauthenticated("Subscription lease ended during verification.")
        }
        val decision = withContext(userContextElement(caller) + originalAgentCallerElement(caller)) {
            database.reviewAgentTarget(agentId, AgentAction.Personal)
        }
        return when (decision) {
            is AgentAccessDecision.Allowed -> {
                if (decision.caller != caller ||
                    decision.owner != caller ||
                    !caller.canAccessAgent(decision.owner, AgentAction.Personal)
                ) {
                    AgentDetailAccessDecision.Forbidden
                } else {
                    AgentDetailAccessDecision.Authorized(
                        caller = caller,
                        owner = ProjectionOwner(tenantId = caller.tenantId, ownerUserId = caller.userId),
                    )
                }
            }
            AgentAccessDecision.Denied.MissingTarget -> AgentDetailAccessDecision.TargetMissing
            AgentAccessDecision.Denied.CallerChanged ->
                AgentDetailAccessDecision.CallerUnauthenticated("Caller principal or role changed in PostgreSQL.")
            AgentAccessDecision.Denied.OutsideScope -> AgentDetailAccessDecision.Forbidden
        }
    }

    private suspend fun runCredentialVerification(caller: UserContext): AgentDetailAccessDecision? {
        val contextVerifier = currentCoroutineContext()[AgentCallerVerifier]
        return try {
            contextVerifier?.verify?.invoke()
            verifyCallerCredential?.invoke(caller)
            null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (handoff: StorageHandoff) {
            throw handoff
        } catch (stopping: BackendStopping) {
            throw stopping
        } catch (rejected: BusinessRejected) {
            when (rejected.code) {
                BusinessErrorCode.UNAUTHENTICATED ->
                    AgentDetailAccessDecision.CallerUnauthenticated(rejected.message ?: "Caller unauthenticated.")
                BusinessErrorCode.FORBIDDEN -> AgentDetailAccessDecision.Forbidden
                BusinessErrorCode.AGENT_NOT_FOUND -> AgentDetailAccessDecision.TargetMissing
                else -> AgentDetailAccessDecision.Unavailable(rejected.message ?: rejected.code.name)
            }
        } catch (failure: Exception) {
            AgentDetailAccessDecision.Unavailable(failure.message ?: failure::class.simpleName.orEmpty())
        }
    }
}

/** Outbound frame sink for one personal A52 detail stream (§4.4). */
internal fun interface AgentDetailFrameSink {
    suspend fun emit(
        frame: AgentDetailFrame,
        acpTransition: AgentDetailAcpOptionsTransition,
    )
}

/**
 * Request parameters for opening one personal A52 detail observation round (§4.4).
 *
 * - [receiveHealthRecheckTicks] opts in to the existing 500ms process-level `HealthFingerprintVerified`
 *   recheck beat on [AgentDetailInvalidationDispatcher] strictly while in-flight command settlement
 *   obligations are active (zero extra timers or per-agent polling loops).
 * - [attachSingleAgentTurnChannel] and [attachSingleAgentControlsChannel] default to `true` so
 *   existing per-agent Redis Turn and controls channels continue providing immediate wakeups
 *   alongside the shared [AgentDetailInvalidationDispatcher] (§4.4); their values are NEVER used as
 *   authoritative payload or to trigger periodic polling.
 */
internal data class AgentDetailObservationRequest(
    val agentId: AgentId,
    val lease: CloudBusinessSubscriptions.Lease? = null,
    val receiveHealthRecheckTicks: Boolean = false,
    val attachSingleAgentTurnChannel: Boolean = true,
    val attachSingleAgentControlsChannel: Boolean = true,
)

/** Outcome of one single-shot authorized atomic personal detail snapshot read (§4.4 steps 1, 4). */
internal sealed interface AgentDetailSnapshotReadResult {
    /**
     * Authoritative single-read four-field [turnDetail] (`controls`, `queueVersion`,
     * `internalActiveOrReserved`, `retainedOrClaimed`) used for targeted post-admission causal
     * settlement verification without coupling to the independent streaming ACP options channel.
     */
    data class Ready(
        val owner: ProjectionOwner,
        val turnDetail: TurnDetailSnapshot,
    ) : AgentDetailSnapshotReadResult

    /** Target Agent does not exist or was physically deleted (`TurnAgentDeletedException` or PG missing). */
    data object TargetMissing : AgentDetailSnapshotReadResult

    /** Caller is not the self-only owner of the target Agent. */
    data object Forbidden : AgentDetailSnapshotReadResult

    /** Caller credential/lease is unauthenticated, revoked, expired, or principal changed. */
    data class Unauthenticated(
        val detail: String,
    ) : AgentDetailSnapshotReadResult

    /** Store, recovery gate, companion integrity, or backend drain prevented an authoritative read. */
    data class Unavailable(
        val reason: AgentDetailUnavailableReason,
    ) : AgentDetailSnapshotReadResult
}

/** Deterministic fail-closed unavailability reason for A52 personal detail reads and streams (§3.5, §4.4). */
internal sealed interface AgentDetailUnavailableReason {
    data object BackendDraining : AgentDetailUnavailableReason

    data class RecoveryGateClosed(
        val gateState: CloudTurnRecoveryGateState,
    ) : AgentDetailUnavailableReason

    data class SharedObservationDisrupted(
        val reason: AgentDetailDisruptionReason,
    ) : AgentDetailUnavailableReason

    data class CompanionCorrupted(
        val agentId: AgentId,
        val reason: LiveTurnCompanionCorruption,
    ) : AgentDetailUnavailableReason

    data class ControlsVersionUnavailable(
        val detail: String,
    ) : AgentDetailUnavailableReason

    data class TurnStoreReadFailed(
        val detail: String,
    ) : AgentDetailUnavailableReason

    data class AuthorizationUnavailable(
        val detail: String,
    ) : AgentDetailUnavailableReason
}

/** Failure terminating an A52 detail stream BEFORE the opening legal [AgentDetailFrame] is emitted (§4.3–4.4). */
internal sealed interface AgentDetailPreSnapshotFailure {
    data object TargetMissing : AgentDetailPreSnapshotFailure

    data object Forbidden : AgentDetailPreSnapshotFailure

    data class Unauthenticated(
        val detail: String,
    ) : AgentDetailPreSnapshotFailure

    data class Unavailable(
        val reason: AgentDetailUnavailableReason,
    ) : AgentDetailPreSnapshotFailure

    data class ProtocolRejected(
        val rejection: AgentDetailFrameRejection,
    ) : AgentDetailPreSnapshotFailure
}

/** Deterministic cause terminating an already-ready A52 observation round so the client rotates rounds (§4.4). */
internal sealed interface AgentDetailStreamInterruptReason {
    data object BackendDraining : AgentDetailStreamInterruptReason

    data class ObservationDisrupted(
        val reason: AgentDetailDisruptionReason,
    ) : AgentDetailStreamInterruptReason

    data class GenerationOrContinuityReset(
        val reason: AgentDetailRebaselineReason,
    ) : AgentDetailStreamInterruptReason

    data class UpstreamWakeChannelEnded(
        val channel: String,
        val detail: String,
    ) : AgentDetailStreamInterruptReason

    data class Unavailable(
        val reason: AgentDetailUnavailableReason,
    ) : AgentDetailStreamInterruptReason

    data class ProtocolRejected(
        val rejection: AgentDetailFrameRejection,
    ) : AgentDetailStreamInterruptReason
}

/** Terminal outcome of one personal A52 detail observation round (§4.4). */
internal sealed interface AgentDetailStreamOutcome {
    /** Opening atomic [AgentDetailFrame] was never emitted; caller must NOT commit HTTP 200 or send keepalive. */
    data class FailedBeforeSnapshot(
        val observationRoundToken: Long,
        val failure: AgentDetailPreSnapshotFailure,
    ) : AgentDetailStreamOutcome

    /** Target Agent was deleted after readiness (confirmed by PG or `TurnAgentDeletedException`). */
    data class TargetDeleted(
        val observationRoundToken: Long,
        val lastFrame: AgentDetailFrame,
    ) : AgentDetailStreamOutcome

    /** Personal ownership, principal, credential, or lease was revoked after readiness; queued frames dropped. */
    data class Revoked(
        val observationRoundToken: Long,
        val detail: String,
    ) : AgentDetailStreamOutcome

    /** Observation continuity broke after readiness; client must revoke active idle grace and reconnect for a fresh baseline. */
    data class Interrupted(
        val observationRoundToken: Long,
        val reason: AgentDetailStreamInterruptReason,
        val lastFrame: AgentDetailFrame,
    ) : AgentDetailStreamOutcome
}

/**
 * Single-Agent personal A52 detail observation synthesizer (§2.6, §3.3, §4.1–§4.5).
 *
 * Invariants:
 * - **Self-only personal authorization**: verifies `AgentAction.Personal` (`AgentScope.Self`),
 *   active non-deleting user/tenant, role match, credential, and optional subscription lease BEFORE
 *   attaching any upstream channel, before every atomic store read, and right before emitting every
 *   [AgentDetailFrame]. Never observes or leaks non-self/manager targets.
 * - **Subscribe-before-read ordering**: attaches shared [AgentDetailInvalidationDispatcher],
 *   single-agent `TurnStore.subscribeTurnState` / `TurnStore.subscribeControls` wake sources,
 *   required [AgentDetailAcpOptionsRevisionSource], optional revocation/lease watchers, and
 *   optional [CloudTurnRecoveryGate] watcher BEFORE calling the opening `turnStore.readTurnDetailSnapshot`.
 * - **Single atomic four-field authority**: every emitted [AgentDetailFrame]'s first four fields
 *   (`controls`, `queueVersion`, `internalActiveOrReserved`, `retainedOrClaimed`) originate strictly
 *   from one indivisible [TurnStore.readTurnDetailSnapshot] call. Single-agent `subscribeTurnState`
 *   and `subscribeControls` are wake-only triggers (with unchanged `ControlsSnapshot` deduplication
 *   so legacy 30s snapshot timeouts never turn into periodic polling).
 * - **Independent authentic three-state ACP revision (`Available` / `Unbound` / `Unavailable`)**:
 *   consumes [AgentDetailAcpOptionsRevisionSource.observePersonalAcpOptionsRevision] independently
 *   of Redis/TurnStore atomicity and `TimelineHead`. Starts at [AcpOptionsRevision.Unavailable] so
 *   the opening and subsequent four-field TurnStore frames are NEVER blocked by ACP readiness;
 *   disconnect/transient error publishes [AcpOptionsRevision.Unavailable] and reconnects with
 *   bounded backoff (never substituting [AcpOptionsRevision.Unbound] or clearing prior UI options);
 *   authorization/authentication failures immediately close A52; enforces same-bridge monotonic
 *   `configRev` while notifying on bridge switches even when `configRev` matches numerically.
 * - **Causal barrier & round isolation**: validates every frame through [reduceAgentDetailWireInput]
 *   (rejecting `ControlsVersionRegression`), exposes fresh atomic reads and
 *   [evaluateSettlementBarrier] delegating to [evaluateAgentDetailSettlementBarrier] /
 *   [TurnDetailSnapshot.satisfiesSettlementIdleBarrier], and closes the observation round on
 *   disruption/generation replacement so clients never settle from cached or pre-admission state.
 */
internal class AgentDetailObservationService(
    private val turnStore: TurnStore,
    private val invalidationDispatcher: AgentDetailInvalidationDispatcher,
    private val authorizer: AgentDetailAccessAuthorizer,
    private val acpOptionsRevisionSource: AgentDetailAcpOptionsRevisionSource,
    private val recoveryGate: CloudTurnRecoveryGate? = null,
    private val revocationWakeSource: AgentDetailRevocationWakeSource? = null,
    private val isDraining: () -> Boolean = { false },
    private val acpRetryInitialBackoffMs: Long = DefaultAcpOptionsRetryInitialBackoffMs,
    private val acpRetryMaxBackoffMs: Long = DefaultAcpOptionsRetryMaxBackoffMs,
) {
    init {
        require(acpRetryInitialBackoffMs > 0L) {
            "acpRetryInitialBackoffMs must be positive, got $acpRetryInitialBackoffMs."
        }
        require(acpRetryMaxBackoffMs >= acpRetryInitialBackoffMs) {
            "acpRetryMaxBackoffMs ($acpRetryMaxBackoffMs) must be >= acpRetryInitialBackoffMs ($acpRetryInitialBackoffMs)."
        }
    }

    private val nextRoundToken = AtomicLong(1L)

    /**
     * Convenience constructor wiring [PostgresAgentDetailAccessAuthorizer] directly over [database].
     */
    constructor(
        database: PostgresDatabase,
        turnStore: TurnStore,
        invalidationDispatcher: AgentDetailInvalidationDispatcher,
        acpOptionsRevisionSource: AgentDetailAcpOptionsRevisionSource,
        recoveryGate: CloudTurnRecoveryGate? = null,
        revocationWakeSource: AgentDetailRevocationWakeSource? = null,
        verifyCallerCredential: (suspend (UserContext) -> Unit)? = null,
        isDraining: () -> Boolean = { false },
        acpRetryInitialBackoffMs: Long = DefaultAcpOptionsRetryInitialBackoffMs,
        acpRetryMaxBackoffMs: Long = DefaultAcpOptionsRetryMaxBackoffMs,
    ) : this(
        turnStore = turnStore,
        invalidationDispatcher = invalidationDispatcher,
        authorizer = PostgresAgentDetailAccessAuthorizer(
            database = database,
            verifyCallerCredential = verifyCallerCredential,
        ),
        acpOptionsRevisionSource = acpOptionsRevisionSource,
        recoveryGate = recoveryGate,
        revocationWakeSource = revocationWakeSource,
        isDraining = isDraining,
        acpRetryInitialBackoffMs = acpRetryInitialBackoffMs,
        acpRetryMaxBackoffMs = acpRetryMaxBackoffMs,
    )

    /**
     * Executes one authorized single-shot atomic read of the Agent's four TurnStore detail fields
     * via [TurnStore.readTurnDetailSnapshot] (§4.4 steps 1, 4).
     *
     * Never reads or returns cached state and returns strictly the store-atomic four-field
     * [TurnDetailSnapshot] for causal barrier verification.
     */
    suspend fun readPersonalDetailSnapshot(
        caller: UserContext,
        agentId: AgentId,
        lease: CloudBusinessSubscriptions.Lease? = null,
    ): AgentDetailSnapshotReadResult {
        currentCoroutineContext().ensureActive()
        if (isDraining()) {
            return AgentDetailSnapshotReadResult.Unavailable(AgentDetailUnavailableReason.BackendDraining)
        }
        checkRecoveryGateOpen()?.let { closedReason ->
            return AgentDetailSnapshotReadResult.Unavailable(closedReason)
        }
        val authorized = when (val decision = authorizer.authorize(caller, agentId, lease)) {
            is AgentDetailAccessDecision.Authorized -> decision
            AgentDetailAccessDecision.TargetMissing -> return AgentDetailSnapshotReadResult.TargetMissing
            AgentDetailAccessDecision.Forbidden -> return AgentDetailSnapshotReadResult.Forbidden
            is AgentDetailAccessDecision.CallerUnauthenticated ->
                return AgentDetailSnapshotReadResult.Unauthenticated(decision.detail)
            is AgentDetailAccessDecision.Unavailable ->
                return AgentDetailSnapshotReadResult.Unavailable(
                    AgentDetailUnavailableReason.AuthorizationUnavailable(decision.detail),
                )
        }
        return when (val storeRead = readAtomicTurnDetail(agentId)) {
            is AtomicTurnDetailRead.TargetDeleted -> AgentDetailSnapshotReadResult.TargetMissing
            is AtomicTurnDetailRead.Unavailable -> AgentDetailSnapshotReadResult.Unavailable(storeRead.reason)
            is AtomicTurnDetailRead.Ready -> AgentDetailSnapshotReadResult.Ready(
                owner = authorized.owner,
                turnDetail = storeRead.snapshot,
            )
        }
    }

    /**
     * Pure delegation to [evaluateAgentDetailSettlementBarrier] (which delegates directly to
     * [TurnDetailSnapshot.satisfiesSettlementIdleBarrier]), ensuring no alternate barrier rules exist.
     */
    fun evaluateSettlementBarrier(
        state: AgentDetailStreamState?,
        barrier: AgentDetailCommandBarrier,
    ): AgentDetailBarrierDecision = evaluateAgentDetailSettlementBarrier(state = state, barrier = barrier)

    /**
     * Opens one personal A52 detail stream as a cold [Flow] of [AgentDetailFrame]s (§4.3, §4.4).
     *
     * - Emits ZERO frames before the opening atomic [AgentDetailFrame] passes authorization and
     *   [reduceAgentDetailWireInput] (so HTTP 200 / keepalive is never committed on pre-snapshot failure).
     * - Maps pre-snapshot failures via [mapPreSnapshotFailure] and throws immediately.
     * - Invokes [onOutcome] on post-snapshot termination (`TargetDeleted`, `Revoked`, `Interrupted`)
     *   and completes/ends cleanly so the client observes round loss and reconnects for a fresh baseline.
     */
    fun openFlow(
        caller: UserContext,
        request: AgentDetailObservationRequest,
        mapPreSnapshotFailure: (AgentDetailPreSnapshotFailure) -> Throwable,
        onOutcome: ((AgentDetailStreamOutcome) -> Unit)? = null,
        onRoundReady: ((observationRoundToken: Long, subscription: AgentDetailSubscription) -> Unit)? = null,
    ): Flow<AgentDetailFrame> = channelFlow {
        val outcome = run(
            caller = caller,
            request = request,
            sink = AgentDetailFrameSink { frame, _ ->
                send(frame)
            },
            onRoundReady = onRoundReady,
        )
        onOutcome?.invoke(outcome)
        if (outcome is AgentDetailStreamOutcome.FailedBeforeSnapshot) {
            throw mapPreSnapshotFailure(outcome.failure)
        }
    }

    /**
     * Runs one complete personal A52 detail observation round strictly for [caller]'s own
     * [AgentDetailObservationRequest.agentId], returning the deterministic [AgentDetailStreamOutcome].
     */
    suspend fun run(
        caller: UserContext,
        request: AgentDetailObservationRequest,
        sink: AgentDetailFrameSink,
        onRoundReady: ((observationRoundToken: Long, subscription: AgentDetailSubscription) -> Unit)? = null,
    ): AgentDetailStreamOutcome {
        currentCoroutineContext().ensureActive()
        val roundToken = allocateRoundToken()
        val agentId = request.agentId

        if (isDraining()) {
            return AgentDetailStreamOutcome.FailedBeforeSnapshot(
                observationRoundToken = roundToken,
                failure = AgentDetailPreSnapshotFailure.Unavailable(AgentDetailUnavailableReason.BackendDraining),
            )
        }
        checkRecoveryGateOpen()?.let { closedReason ->
            return AgentDetailStreamOutcome.FailedBeforeSnapshot(
                observationRoundToken = roundToken,
                failure = AgentDetailPreSnapshotFailure.Unavailable(closedReason),
            )
        }
        when (val initialAuth = authorizer.authorize(caller, agentId, request.lease)) {
            is AgentDetailAccessDecision.Authorized -> Unit
            AgentDetailAccessDecision.TargetMissing ->
                return AgentDetailStreamOutcome.FailedBeforeSnapshot(
                    observationRoundToken = roundToken,
                    failure = AgentDetailPreSnapshotFailure.TargetMissing,
                )
            AgentDetailAccessDecision.Forbidden ->
                return AgentDetailStreamOutcome.FailedBeforeSnapshot(
                    observationRoundToken = roundToken,
                    failure = AgentDetailPreSnapshotFailure.Forbidden,
                )
            is AgentDetailAccessDecision.CallerUnauthenticated ->
                return AgentDetailStreamOutcome.FailedBeforeSnapshot(
                    observationRoundToken = roundToken,
                    failure = AgentDetailPreSnapshotFailure.Unauthenticated(initialAuth.detail),
                )
            is AgentDetailAccessDecision.Unavailable ->
                return AgentDetailStreamOutcome.FailedBeforeSnapshot(
                    observationRoundToken = roundToken,
                    failure = AgentDetailPreSnapshotFailure.Unavailable(
                        AgentDetailUnavailableReason.AuthorizationUnavailable(initialAuth.detail),
                    ),
                )
        }

        val subscription = try {
            invalidationDispatcher.subscribe(
                agentId = agentId,
                receiveHealthRecheckTicks = request.receiveHealthRecheckTicks,
            )
        } catch (_: BackendStopping) {
            return AgentDetailStreamOutcome.FailedBeforeSnapshot(
                observationRoundToken = roundToken,
                failure = AgentDetailPreSnapshotFailure.Unavailable(AgentDetailUnavailableReason.BackendDraining),
            )
        }

        try {
            val initialSharedState = subscription.initialObservationState
            if (initialSharedState is AgentDetailObservationState.Disrupted) {
                return AgentDetailStreamOutcome.FailedBeforeSnapshot(
                    observationRoundToken = roundToken,
                    failure = AgentDetailPreSnapshotFailure.Unavailable(
                        AgentDetailUnavailableReason.SharedObservationDisrupted(initialSharedState.reason),
                    ),
                )
            }

            return coroutineScope {
                val mailbox = DetailWakeMailbox()
                val collectors = ArrayList<Job>(6)

                // 1. Shared process-level AgentDetailInvalidationDispatcher (subscribed before first read).
                collectors += launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        while (true) {
                            val invalidation = subscription.receiveInvalidationOrNull()
                            if (invalidation == null) {
                                mailbox.signalUpstreamEnded(
                                    channel = "shared_detail_invalidation_dispatcher",
                                    detail = "AgentDetailInvalidationDispatcher subscription closed.",
                                )
                                break
                            }
                            when (invalidation) {
                                is AgentDetailInvalidation.Targeted,
                                is AgentDetailInvalidation.HealthRecheck,
                                -> mailbox.signalTurnRecheck()
                                is AgentDetailInvalidation.RebaselineRequired -> {
                                    if (invalidation.recoveredFromDisruption ||
                                        invalidation.reason is AgentDetailRebaselineReason.GenerationReplaced
                                    ) {
                                        mailbox.signalContinuityReset(invalidation.reason)
                                    } else {
                                        mailbox.signalRebaseline()
                                    }
                                }
                                is AgentDetailInvalidation.ObservationDisrupted ->
                                    mailbox.signalDisruption(invalidation.reason)
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        mailbox.signalUpstreamEnded(
                            channel = "shared_detail_invalidation_dispatcher",
                            detail = failure.message ?: failure::class.simpleName.orEmpty(),
                        )
                    }
                }

                // 2. Single-agent Turn channel (wake-only; never used as authoritative payload).
                if (request.attachSingleAgentTurnChannel) {
                    collectors += launch(start = CoroutineStart.UNDISPATCHED) {
                        var sawInitial = false
                        try {
                            turnStore.subscribeTurnState(agentId).collect {
                                if (!sawInitial) {
                                    sawInitial = true
                                    return@collect
                                }
                                mailbox.signalTurnRecheck()
                            }
                            mailbox.signalUpstreamEnded(
                                channel = "single_agent_turn_state",
                                detail = "Single-agent subscribeTurnState flow completed unexpectedly.",
                            )
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            mailbox.signalUpstreamEnded(
                                channel = "single_agent_turn_state",
                                detail = failure.message ?: failure::class.simpleName.orEmpty(),
                            )
                        }
                    }
                }

                // 3. Single-agent Controls channel (wake-only; filters unchanged 30s fallback repeats so
                //    legacy snapshot timeouts never turn into periodic polling).
                if (request.attachSingleAgentControlsChannel) {
                    collectors += launch(start = CoroutineStart.UNDISPATCHED) {
                        var lastObservedSnapshot: ControlsSnapshot? = null
                        try {
                            turnStore.subscribeControls(agentId).collect { snapshot ->
                                val previous = lastObservedSnapshot
                                lastObservedSnapshot = snapshot
                                if (previous != null && previous != snapshot) {
                                    mailbox.signalTurnRecheck()
                                }
                            }
                            mailbox.signalUpstreamEnded(
                                channel = "single_agent_controls",
                                detail = "Single-agent subscribeControls flow completed unexpectedly.",
                            )
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: TurnAgentDeletedException) {
                            // Trigger immediate authoritative readTurnDetailSnapshot/PG verification.
                            mailbox.signalTurnRecheck()
                        } catch (failure: Exception) {
                            mailbox.signalUpstreamEnded(
                                channel = "single_agent_controls",
                                detail = failure.message ?: failure::class.simpleName.orEmpty(),
                            )
                        }
                    }
                }

                // 4. Independent authoritative personal ACP options revision stream:
                //    - Missing proof, disconnect, or transient error publishes Unavailable and
                //      reconnects with bounded backoff without substituting Unbound or blocking
                //      the first four TurnStore fields.
                //    - Authorization/authentication/target failures still close the A52 stream.
                collectors += launch(start = CoroutineStart.UNDISPATCHED) {
                    var retryBackoffMs = acpRetryInitialBackoffMs
                    while (currentCoroutineContext().isActive && !isDraining()) {
                        try {
                            withContext(userContextElement(caller) + originalAgentCallerElement(caller)) {
                                acpOptionsRevisionSource.observePersonalAcpOptionsRevision(caller, agentId)
                                    .collect { revision ->
                                        currentCoroutineContext().ensureActive()
                                        retryBackoffMs = acpRetryInitialBackoffMs
                                        mailbox.updateAcpOptionsRevision(revision)
                                    }
                            }
                            // Stream ended unexpectedly; signal Unavailable and reconnect without
                            // fabricating Unbound or blocking the four TurnStore fields.
                            mailbox.markAcpOptionsUnavailable()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: StorageHandoff) {
                            mailbox.signalBackendDraining()
                            break
                        } catch (_: BackendStopping) {
                            mailbox.signalBackendDraining()
                            break
                        } catch (authRejected: AuthRejected) {
                            mailbox.signalAcpAuthFailure(
                                AcpSourceAuthFailure.Unauthenticated(
                                    authRejected.message ?: "Caller authentication rejected by ACP options source.",
                                ),
                            )
                            break
                        } catch (_: AgentNotFound) {
                            mailbox.signalAcpAuthFailure(AcpSourceAuthFailure.TargetMissing)
                            break
                        } catch (_: SecurityException) {
                            mailbox.signalAcpAuthFailure(AcpSourceAuthFailure.Forbidden)
                            break
                        } catch (rejected: BusinessRejected) {
                            when (rejected.code) {
                                BusinessErrorCode.UNAUTHENTICATED -> {
                                    mailbox.signalAcpAuthFailure(
                                        AcpSourceAuthFailure.Unauthenticated(
                                            rejected.message ?: "Caller unauthenticated in ACP options source.",
                                        ),
                                    )
                                    break
                                }
                                BusinessErrorCode.FORBIDDEN -> {
                                    mailbox.signalAcpAuthFailure(AcpSourceAuthFailure.Forbidden)
                                    break
                                }
                                BusinessErrorCode.AGENT_NOT_FOUND -> {
                                    mailbox.signalAcpAuthFailure(AcpSourceAuthFailure.TargetMissing)
                                    break
                                }
                                else -> mailbox.markAcpOptionsUnavailable()
                            }
                        } catch (_: Exception) {
                            mailbox.markAcpOptionsUnavailable()
                        }
                        if (!currentCoroutineContext().isActive || isDraining()) {
                            break
                        }
                        when (val decision = authorizer.authorize(caller, agentId, request.lease)) {
                            is AgentDetailAccessDecision.Authorized -> Unit
                            AgentDetailAccessDecision.TargetMissing -> {
                                mailbox.signalAcpAuthFailure(AcpSourceAuthFailure.TargetMissing)
                                break
                            }
                            AgentDetailAccessDecision.Forbidden -> {
                                mailbox.signalAcpAuthFailure(AcpSourceAuthFailure.Forbidden)
                                break
                            }
                            is AgentDetailAccessDecision.CallerUnauthenticated -> {
                                mailbox.signalAcpAuthFailure(AcpSourceAuthFailure.Unauthenticated(decision.detail))
                                break
                            }
                            is AgentDetailAccessDecision.Unavailable -> {
                                mailbox.markAcpOptionsUnavailable()
                            }
                        }
                        delay(retryBackoffMs)
                        retryBackoffMs = (retryBackoffMs * 2L).coerceAtMost(acpRetryMaxBackoffMs)
                    }
                }

                // 5. Process recovery gate watcher (closes round immediately if §3.5 recovery trips).
                if (recoveryGate != null) {
                    collectors += launch(start = CoroutineStart.UNDISPATCHED) {
                        recoveryGate.state.collect { gateState ->
                            if (gateState !is CloudTurnRecoveryGateState.Ready) {
                                mailbox.signalGateClosed(gateState)
                            }
                        }
                    }
                }

                // 6. Optional revocation & subscription lease liveness watchers.
                if (revocationWakeSource != null) {
                    collectors += launch(start = CoroutineStart.UNDISPATCHED) {
                        try {
                            revocationWakeSource.subscribeRevocations(caller).collect {
                                mailbox.signalAuthRecheck()
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            mailbox.signalAuthRecheck()
                        }
                    }
                }
                val lease = request.lease
                if (lease != null) {
                    collectors += launch(start = CoroutineStart.UNDISPATCHED) {
                        try {
                            lease.ended.await()
                            mailbox.signalAuthRecheck()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        }
                    }
                }

                try {
                    var streamState: AgentDetailStreamState =
                        AgentDetailStreamState.AwaitingFirstFrame(observationRoundToken = roundToken)
                    var pendingForceRebaseline = true
                    var pendingRead = true

                    while (currentCoroutineContext().isActive) {
                        if (!pendingRead) {
                            val batch = mailbox.awaitNextBatch()
                            val terminalFromBatch = checkTerminalWakeBatch(
                                batch = batch,
                                roundToken = roundToken,
                                streamState = streamState,
                            )
                            if (terminalFromBatch != null) {
                                return@coroutineScope terminalFromBatch
                            }
                            if (batch.authRecheckOnly) {
                                val authFailure = verifyAccessAsOutcome(
                                    caller = caller,
                                    agentId = agentId,
                                    lease = lease,
                                    roundToken = roundToken,
                                    streamState = streamState,
                                )
                                if (authFailure != null) {
                                    return@coroutineScope authFailure
                                }
                                continue
                            }
                            pendingForceRebaseline = pendingForceRebaseline || batch.rebaselineRequired
                            pendingRead = streamState is AgentDetailStreamState.AwaitingFirstFrame ||
                                batch.turnRecheckRequired ||
                                batch.rebaselineRequired ||
                                batch.acpRevisionDirty
                            if (!pendingRead) {
                                continue
                            }
                        }

                        val forceEmit = pendingForceRebaseline
                        pendingForceRebaseline = false
                        pendingRead = false

                        if (isDraining()) {
                            return@coroutineScope terminalDrainingOutcome(roundToken, streamState)
                        }
                        val preBatch = mailbox.pollPendingTerminalOnly()
                        if (preBatch != null) {
                            checkTerminalWakeBatch(preBatch, roundToken, streamState)?.let {
                                return@coroutineScope it
                            }
                        }
                        checkRecoveryGateOpen()?.let { closedReason ->
                            return@coroutineScope terminalUnavailableOutcome(roundToken, streamState, closedReason)
                        }
                        verifyAccessAsOutcome(caller, agentId, lease, roundToken, streamState)?.let {
                            return@coroutineScope it
                        }

                        val turnSnapshot = when (val storeRead = readAtomicTurnDetail(agentId)) {
                            is AtomicTurnDetailRead.Ready -> storeRead.snapshot
                            is AtomicTurnDetailRead.TargetDeleted ->
                                return@coroutineScope terminalTargetMissingOutcome(roundToken, streamState)
                            is AtomicTurnDetailRead.Unavailable ->
                                return@coroutineScope terminalUnavailableOutcome(roundToken, streamState, storeRead.reason)
                        }
                        val currentAcpRevision = mailbox.consumeAcpOptionsRevisionForSynthesis()
                        val candidateFrame = buildAgentDetailFrame(
                            turnDetail = turnSnapshot,
                            acpOptionsRevision = currentAcpRevision,
                        )

                        when (val step = reduceAgentDetailWireInput(streamState, AgentDetailWireInput.Frame(candidateFrame))) {
                            is AgentDetailStreamStep.Rejected ->
                                return@coroutineScope terminalRejectedOutcome(roundToken, streamState, step.reason)
                            is AgentDetailStreamStep.ReadyEstablished -> {
                                // Re-verify authorization and continuity right before opening frame emission.
                                if (isDraining()) {
                                    return@coroutineScope terminalDrainingOutcome(roundToken, streamState)
                                }
                                checkRecoveryGateOpen()?.let { closedReason ->
                                    return@coroutineScope terminalUnavailableOutcome(roundToken, streamState, closedReason)
                                }
                                mailbox.pollPendingTerminalOnly()?.let { midBatch ->
                                    checkTerminalWakeBatch(midBatch, roundToken, streamState)?.let {
                                        return@coroutineScope it
                                    }
                                }
                                verifyAccessAsOutcome(caller, agentId, lease, roundToken, streamState)?.let {
                                    return@coroutineScope it
                                }
                                sink.emit(candidateFrame, step.acpTransition)
                                streamState = step.state
                                onRoundReady?.invoke(roundToken, subscription)
                            }
                            is AgentDetailStreamStep.Updated -> {
                                val previousFrame = (streamState as AgentDetailStreamState.Ready).currentFrame
                                val shouldEmit = candidateFrame != previousFrame || forceEmit
                                if (shouldEmit) {
                                    if (isDraining()) {
                                        return@coroutineScope terminalDrainingOutcome(roundToken, streamState)
                                    }
                                    checkRecoveryGateOpen()?.let { closedReason ->
                                        return@coroutineScope terminalUnavailableOutcome(roundToken, streamState, closedReason)
                                    }
                                    mailbox.pollPendingTerminalOnly()?.let { midBatch ->
                                        checkTerminalWakeBatch(midBatch, roundToken, streamState)?.let {
                                            return@coroutineScope it
                                        }
                                    }
                                    verifyAccessAsOutcome(caller, agentId, lease, roundToken, streamState)?.let {
                                        return@coroutineScope it
                                    }
                                    sink.emit(candidateFrame, step.acpTransition)
                                    streamState = step.state
                                }
                            }
                            is AgentDetailStreamStep.KeepaliveIgnored,
                            is AgentDetailStreamStep.Closed,
                            -> error("Unexpected AgentDetailStreamStep for Frame input: $step")
                        }
                    }
                    awaitCancellation()
                } finally {
                    for (job in collectors) {
                        job.cancel()
                    }
                }
            }
        } finally {
            subscription.close()
        }
    }

    private fun allocateRoundToken(): Long {
        while (true) {
            val current = nextRoundToken.get()
            check(current < Long.MAX_VALUE) {
                "AgentDetailObservationService observationRoundToken sequence exhausted."
            }
            if (nextRoundToken.compareAndSet(current, current + 1L)) {
                return current
            }
        }
    }

    private fun checkRecoveryGateOpen(): AgentDetailUnavailableReason? {
        val gate = recoveryGate ?: return null
        val gateState = gate.state.value
        if (gateState !is CloudTurnRecoveryGateState.Ready) {
            return AgentDetailUnavailableReason.RecoveryGateClosed(gateState)
        }
        return null
    }

    private suspend fun readAtomicTurnDetail(agentId: AgentId): AtomicTurnDetailRead = try {
        AtomicTurnDetailRead.Ready(turnStore.readTurnDetailSnapshot(agentId))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: TurnAgentDeletedException) {
        AtomicTurnDetailRead.TargetDeleted
    } catch (corrupted: TurnCompanionCorruptedException) {
        recoveryGate?.reportCompanionCorruption(reason = corrupted.reason, agentId = corrupted.agentId)
        AtomicTurnDetailRead.Unavailable(
            AgentDetailUnavailableReason.CompanionCorrupted(
                agentId = corrupted.agentId,
                reason = corrupted.reason,
            ),
        )
    } catch (notAdmitted: TurnNotAdmittedException) {
        AtomicTurnDetailRead.Unavailable(
            AgentDetailUnavailableReason.ControlsVersionUnavailable(
                notAdmitted.message ?: "Controls version unavailable.",
            ),
        )
    } catch (failure: Exception) {
        AtomicTurnDetailRead.Unavailable(
            AgentDetailUnavailableReason.TurnStoreReadFailed(
                failure.message ?: failure::class.simpleName.orEmpty(),
            ),
        )
    }

    private suspend fun verifyAccessAsOutcome(
        caller: UserContext,
        agentId: AgentId,
        lease: CloudBusinessSubscriptions.Lease?,
        roundToken: Long,
        streamState: AgentDetailStreamState,
    ): AgentDetailStreamOutcome? = when (val decision = authorizer.authorize(caller, agentId, lease)) {
        is AgentDetailAccessDecision.Authorized -> null
        AgentDetailAccessDecision.TargetMissing -> terminalTargetMissingOutcome(roundToken, streamState)
        AgentDetailAccessDecision.Forbidden -> when (streamState) {
            is AgentDetailStreamState.AwaitingFirstFrame -> AgentDetailStreamOutcome.FailedBeforeSnapshot(
                observationRoundToken = roundToken,
                failure = AgentDetailPreSnapshotFailure.Forbidden,
            )
            is AgentDetailStreamState.Ready -> AgentDetailStreamOutcome.Revoked(
                observationRoundToken = roundToken,
                detail = "Personal ownership authorization no longer holds.",
            )
        }
        is AgentDetailAccessDecision.CallerUnauthenticated -> when (streamState) {
            is AgentDetailStreamState.AwaitingFirstFrame -> AgentDetailStreamOutcome.FailedBeforeSnapshot(
                observationRoundToken = roundToken,
                failure = AgentDetailPreSnapshotFailure.Unauthenticated(decision.detail),
            )
            is AgentDetailStreamState.Ready -> AgentDetailStreamOutcome.Revoked(
                observationRoundToken = roundToken,
                detail = decision.detail,
            )
        }
        is AgentDetailAccessDecision.Unavailable -> terminalUnavailableOutcome(
            roundToken = roundToken,
            streamState = streamState,
            reason = AgentDetailUnavailableReason.AuthorizationUnavailable(decision.detail),
        )
    }

    private fun checkTerminalWakeBatch(
        batch: DetailWakeBatch,
        roundToken: Long,
        streamState: AgentDetailStreamState,
    ): AgentDetailStreamOutcome? {
        if (batch.backendDraining) {
            return terminalDrainingOutcome(roundToken, streamState)
        }
        val acpAuthFailure = batch.acpAuthFailure
        if (acpAuthFailure != null) {
            return when (acpAuthFailure) {
                AcpSourceAuthFailure.TargetMissing ->
                    terminalTargetMissingOutcome(roundToken, streamState)
                AcpSourceAuthFailure.Forbidden -> when (streamState) {
                    is AgentDetailStreamState.AwaitingFirstFrame -> AgentDetailStreamOutcome.FailedBeforeSnapshot(
                        observationRoundToken = roundToken,
                        failure = AgentDetailPreSnapshotFailure.Forbidden,
                    )
                    is AgentDetailStreamState.Ready -> AgentDetailStreamOutcome.Revoked(
                        observationRoundToken = roundToken,
                        detail = "Personal ownership authorization rejected by ACP options source.",
                    )
                }
                is AcpSourceAuthFailure.Unauthenticated -> when (streamState) {
                    is AgentDetailStreamState.AwaitingFirstFrame -> AgentDetailStreamOutcome.FailedBeforeSnapshot(
                        observationRoundToken = roundToken,
                        failure = AgentDetailPreSnapshotFailure.Unauthenticated(acpAuthFailure.detail),
                    )
                    is AgentDetailStreamState.Ready -> AgentDetailStreamOutcome.Revoked(
                        observationRoundToken = roundToken,
                        detail = acpAuthFailure.detail,
                    )
                }
            }
        }
        val gateClosed = batch.gateClosedState
        if (gateClosed != null) {
            return terminalUnavailableOutcome(
                roundToken = roundToken,
                streamState = streamState,
                reason = AgentDetailUnavailableReason.RecoveryGateClosed(gateClosed),
            )
        }
        val disruption = batch.disruptionReason
        if (disruption != null) {
            return when (streamState) {
                is AgentDetailStreamState.AwaitingFirstFrame -> AgentDetailStreamOutcome.FailedBeforeSnapshot(
                    observationRoundToken = roundToken,
                    failure = AgentDetailPreSnapshotFailure.Unavailable(
                        AgentDetailUnavailableReason.SharedObservationDisrupted(disruption),
                    ),
                )
                is AgentDetailStreamState.Ready -> AgentDetailStreamOutcome.Interrupted(
                    observationRoundToken = roundToken,
                    reason = AgentDetailStreamInterruptReason.ObservationDisrupted(disruption),
                    lastFrame = streamState.currentFrame,
                )
            }
        }
        val continuityReset = batch.continuityResetReason
        if (continuityReset != null) {
            return when (streamState) {
                is AgentDetailStreamState.AwaitingFirstFrame -> AgentDetailStreamOutcome.FailedBeforeSnapshot(
                    observationRoundToken = roundToken,
                    failure = AgentDetailPreSnapshotFailure.Unavailable(
                        AgentDetailUnavailableReason.TurnStoreReadFailed(
                            "Observation continuity reset before opening frame: $continuityReset",
                        ),
                    ),
                )
                is AgentDetailStreamState.Ready -> AgentDetailStreamOutcome.Interrupted(
                    observationRoundToken = roundToken,
                    reason = AgentDetailStreamInterruptReason.GenerationOrContinuityReset(continuityReset),
                    lastFrame = streamState.currentFrame,
                )
            }
        }
        val endedChannel = batch.endedChannel
        if (endedChannel != null) {
            val detail = batch.endedDetail ?: "Upstream wake channel ended."
            return when (streamState) {
                is AgentDetailStreamState.AwaitingFirstFrame -> AgentDetailStreamOutcome.FailedBeforeSnapshot(
                    observationRoundToken = roundToken,
                    failure = AgentDetailPreSnapshotFailure.Unavailable(
                        AgentDetailUnavailableReason.TurnStoreReadFailed("$endedChannel: $detail"),
                    ),
                )
                is AgentDetailStreamState.Ready -> AgentDetailStreamOutcome.Interrupted(
                    observationRoundToken = roundToken,
                    reason = AgentDetailStreamInterruptReason.UpstreamWakeChannelEnded(
                        channel = endedChannel,
                        detail = detail,
                    ),
                    lastFrame = streamState.currentFrame,
                )
            }
        }
        return null
    }

    private fun terminalDrainingOutcome(
        roundToken: Long,
        streamState: AgentDetailStreamState,
    ): AgentDetailStreamOutcome = when (streamState) {
        is AgentDetailStreamState.AwaitingFirstFrame -> AgentDetailStreamOutcome.FailedBeforeSnapshot(
            observationRoundToken = roundToken,
            failure = AgentDetailPreSnapshotFailure.Unavailable(AgentDetailUnavailableReason.BackendDraining),
        )
        is AgentDetailStreamState.Ready -> AgentDetailStreamOutcome.Interrupted(
            observationRoundToken = roundToken,
            reason = AgentDetailStreamInterruptReason.BackendDraining,
            lastFrame = streamState.currentFrame,
        )
    }

    private fun terminalTargetMissingOutcome(
        roundToken: Long,
        streamState: AgentDetailStreamState,
    ): AgentDetailStreamOutcome = when (streamState) {
        is AgentDetailStreamState.AwaitingFirstFrame -> AgentDetailStreamOutcome.FailedBeforeSnapshot(
            observationRoundToken = roundToken,
            failure = AgentDetailPreSnapshotFailure.TargetMissing,
        )
        is AgentDetailStreamState.Ready -> AgentDetailStreamOutcome.TargetDeleted(
            observationRoundToken = roundToken,
            lastFrame = streamState.currentFrame,
        )
    }

    private fun terminalUnavailableOutcome(
        roundToken: Long,
        streamState: AgentDetailStreamState,
        reason: AgentDetailUnavailableReason,
    ): AgentDetailStreamOutcome = when (streamState) {
        is AgentDetailStreamState.AwaitingFirstFrame -> AgentDetailStreamOutcome.FailedBeforeSnapshot(
            observationRoundToken = roundToken,
            failure = AgentDetailPreSnapshotFailure.Unavailable(reason),
        )
        is AgentDetailStreamState.Ready -> AgentDetailStreamOutcome.Interrupted(
            observationRoundToken = roundToken,
            reason = AgentDetailStreamInterruptReason.Unavailable(reason),
            lastFrame = streamState.currentFrame,
        )
    }

    private fun terminalRejectedOutcome(
        roundToken: Long,
        streamState: AgentDetailStreamState,
        rejection: AgentDetailFrameRejection,
    ): AgentDetailStreamOutcome = when (streamState) {
        is AgentDetailStreamState.AwaitingFirstFrame -> AgentDetailStreamOutcome.FailedBeforeSnapshot(
            observationRoundToken = roundToken,
            failure = AgentDetailPreSnapshotFailure.ProtocolRejected(rejection),
        )
        is AgentDetailStreamState.Ready -> AgentDetailStreamOutcome.Interrupted(
            observationRoundToken = roundToken,
            reason = AgentDetailStreamInterruptReason.ProtocolRejected(rejection),
            lastFrame = streamState.currentFrame,
        )
    }

    private sealed interface AtomicTurnDetailRead {
        data class Ready(val snapshot: TurnDetailSnapshot) : AtomicTurnDetailRead
        data object TargetDeleted : AtomicTurnDetailRead
        data class Unavailable(val reason: AgentDetailUnavailableReason) : AtomicTurnDetailRead
    }
}

private fun isPersonalSelfCallerEligible(caller: UserContext): Boolean =
    reviewAgentAccess(caller, AgentAction.Personal) == AgentScope.Self &&
        caller.canAccessAgent(caller, AgentAction.Personal)

private data class DetailWakeBatch(
    val turnRecheckRequired: Boolean = false,
    val rebaselineRequired: Boolean = false,
    val acpRevisionDirty: Boolean = false,
    val authRecheckRequired: Boolean = false,
    val backendDraining: Boolean = false,
    val acpAuthFailure: AcpSourceAuthFailure? = null,
    val disruptionReason: AgentDetailDisruptionReason? = null,
    val continuityResetReason: AgentDetailRebaselineReason? = null,
    val gateClosedState: CloudTurnRecoveryGateState? = null,
    val endedChannel: String? = null,
    val endedDetail: String? = null,
) {
    val hasTerminalSignal: Boolean
        get() = backendDraining ||
            acpAuthFailure != null ||
            gateClosedState != null ||
            disruptionReason != null ||
            continuityResetReason != null ||
            endedChannel != null

    val authRecheckOnly: Boolean
        get() = authRecheckRequired &&
            !turnRecheckRequired &&
            !rebaselineRequired &&
            !acpRevisionDirty &&
            !hasTerminalSignal
}

/**
 * O(1) bounded coalescing wake mailbox merging shared dispatcher invalidations, single-agent
 * Turn/controls hints, independent personal ACP revision updates, recovery-gate closures, and
 * revocation signals without ever stalling upstream producers.
 */
private class DetailWakeMailbox {
    private val lock = Any()
    private val doorbell = Channel<Unit>(Channel.CONFLATED)

    private var turnRecheckRequired: Boolean = false
    private var rebaselineRequired: Boolean = false
    private var acpRevisionDirty: Boolean = false
    private var authRecheckRequired: Boolean = false
    private var backendDraining: Boolean = false
    private var acpAuthFailure: AcpSourceAuthFailure? = null
    private var currentAcpRevision: AcpOptionsRevision = AcpOptionsRevision.Unavailable
    private var lastAvailableAcpRevision: AcpOptionsRevision.Available? = null
    private var disruptionReason: AgentDetailDisruptionReason? = null
    private var continuityResetReason: AgentDetailRebaselineReason? = null
    private var gateClosedState: CloudTurnRecoveryGateState? = null
    private var endedChannel: String? = null
    private var endedDetail: String? = null

    fun consumeAcpOptionsRevisionForSynthesis(): AcpOptionsRevision = synchronized(lock) {
        acpRevisionDirty = false
        currentAcpRevision
    }

    fun signalTurnRecheck() {
        synchronized(lock) {
            turnRecheckRequired = true
        }
        doorbell.trySend(Unit)
    }

    fun signalRebaseline() {
        synchronized(lock) {
            rebaselineRequired = true
            turnRecheckRequired = true
        }
        doorbell.trySend(Unit)
    }

    fun signalAuthRecheck() {
        synchronized(lock) {
            authRecheckRequired = true
        }
        doorbell.trySend(Unit)
    }

    fun signalBackendDraining() {
        synchronized(lock) {
            backendDraining = true
        }
        doorbell.trySend(Unit)
    }

    fun signalAcpAuthFailure(failure: AcpSourceAuthFailure) {
        synchronized(lock) {
            if (acpAuthFailure == null) {
                acpAuthFailure = failure
            }
        }
        doorbell.trySend(Unit)
    }

    /**
     * Merges an authoritative [AcpOptionsRevision] emission from [AgentDetailAcpOptionsRevisionSource]:
     * - Same-bridge monotonicity: ignores regressed `configRev` for the same `bridgeId`.
     * - Bridge switch notification: accepts any new `bridgeId` even if `configRev` matches numerically.
     * - Preserves explicit distinction between [AcpOptionsRevision.Unbound] and
     *   [AcpOptionsRevision.Unavailable].
     */
    fun updateAcpOptionsRevision(incoming: AcpOptionsRevision) {
        val changed = synchronized(lock) {
            when (incoming) {
                is AcpOptionsRevision.Available -> {
                    val last = lastAvailableAcpRevision
                    if (last != null && last.bridgeId == incoming.bridgeId && incoming.configRev < last.configRev) {
                        false
                    } else {
                        val changedState = currentAcpRevision != incoming
                        lastAvailableAcpRevision = incoming
                        currentAcpRevision = incoming
                        if (changedState) {
                            acpRevisionDirty = true
                        }
                        changedState
                    }
                }
                AcpOptionsRevision.Unbound -> {
                    if (currentAcpRevision == AcpOptionsRevision.Unbound) {
                        false
                    } else {
                        currentAcpRevision = AcpOptionsRevision.Unbound
                        acpRevisionDirty = true
                        true
                    }
                }
                AcpOptionsRevision.Unavailable -> {
                    if (currentAcpRevision == AcpOptionsRevision.Unavailable) {
                        false
                    } else {
                        currentAcpRevision = AcpOptionsRevision.Unavailable
                        acpRevisionDirty = true
                        true
                    }
                }
            }
        }
        if (changed) {
            doorbell.trySend(Unit)
        }
    }

    fun markAcpOptionsUnavailable() {
        updateAcpOptionsRevision(AcpOptionsRevision.Unavailable)
    }

    fun signalDisruption(reason: AgentDetailDisruptionReason) {
        synchronized(lock) {
            if (disruptionReason == null) {
                disruptionReason = reason
            }
        }
        doorbell.trySend(Unit)
    }

    fun signalContinuityReset(reason: AgentDetailRebaselineReason) {
        synchronized(lock) {
            if (continuityResetReason == null) {
                continuityResetReason = reason
            }
        }
        doorbell.trySend(Unit)
    }

    fun signalGateClosed(gateState: CloudTurnRecoveryGateState) {
        synchronized(lock) {
            if (gateClosedState == null) {
                gateClosedState = gateState
            }
        }
        doorbell.trySend(Unit)
    }

    fun signalUpstreamEnded(channel: String, detail: String) {
        synchronized(lock) {
            if (endedChannel == null) {
                endedChannel = channel
                endedDetail = detail
            }
        }
        doorbell.trySend(Unit)
    }

    fun pollPendingTerminalOnly(): DetailWakeBatch? = synchronized(lock) {
        if (!backendDraining &&
            acpAuthFailure == null &&
            gateClosedState == null &&
            disruptionReason == null &&
            continuityResetReason == null &&
            endedChannel == null
        ) {
            return null
        }
        DetailWakeBatch(
            backendDraining = backendDraining,
            acpAuthFailure = acpAuthFailure,
            disruptionReason = disruptionReason,
            continuityResetReason = continuityResetReason,
            gateClosedState = gateClosedState,
            endedChannel = endedChannel,
            endedDetail = endedDetail,
        )
    }

    suspend fun awaitNextBatch(): DetailWakeBatch {
        while (true) {
            drainLockedOrNull()?.let { return it }
            doorbell.receive()
        }
    }

    private fun drainLockedOrNull(): DetailWakeBatch? = synchronized(lock) {
        val hasAny = turnRecheckRequired ||
            rebaselineRequired ||
            acpRevisionDirty ||
            authRecheckRequired ||
            backendDraining ||
            acpAuthFailure != null ||
            disruptionReason != null ||
            continuityResetReason != null ||
            gateClosedState != null ||
            endedChannel != null
        if (!hasAny) {
            return null
        }
        val batch = DetailWakeBatch(
            turnRecheckRequired = turnRecheckRequired,
            rebaselineRequired = rebaselineRequired,
            acpRevisionDirty = acpRevisionDirty,
            authRecheckRequired = authRecheckRequired,
            backendDraining = backendDraining,
            acpAuthFailure = acpAuthFailure,
            disruptionReason = disruptionReason,
            continuityResetReason = continuityResetReason,
            gateClosedState = gateClosedState,
            endedChannel = endedChannel,
            endedDetail = endedDetail,
        )
        turnRecheckRequired = false
        rebaselineRequired = false
        acpRevisionDirty = false
        authRecheckRequired = false
        batch
    }
}

private sealed interface AcpSourceAuthFailure {
    data object TargetMissing : AcpSourceAuthFailure
    data object Forbidden : AcpSourceAuthFailure
    data class Unauthenticated(val detail: String) : AcpSourceAuthFailure
}
