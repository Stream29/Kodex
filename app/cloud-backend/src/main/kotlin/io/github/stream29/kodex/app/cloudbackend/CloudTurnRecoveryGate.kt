package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentturn.contract.CommittedPgTurn
import io.github.stream29.kodex.agentturn.contract.LiveBaselineMode
import io.github.stream29.kodex.agentturn.contract.LiveTurnCompanionCorruption
import io.github.stream29.kodex.agentturn.contract.LiveTurnPhase
import io.github.stream29.kodex.agentturn.contract.LiveTurnState
import io.github.stream29.kodex.agentturn.redis.LiveDiscoveryMaxRetainedCandidates
import io.github.stream29.kodex.agentturn.redis.RedisServerRunId
import io.github.stream29.kodex.agentturn.redis.RedisTurnStoreHandle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Process-local admission channel sharing the §3.5 recovery readiness barrier. */
internal enum class CloudAdmissionChannel {
    WorkerExecution,
    Watchdog,
    ApiControl,
}

/**
 * Process-local live observation generation bound to a verified Redis `run_id` (§3.5).
 *
 * [sequence] is strictly monotonic within this process (`>= 1`) and is strictly an observation and
 * recovery boundary coordinate — never persisted to Redis and never an Agent business epoch.
 */
internal data class LiveObservationGeneration(
    val sequence: Long,
    val runId: RedisServerRunId,
    val baselineMode: LiveBaselineMode,
) {
    init {
        require(sequence > 0L) {
            "LiveObservationGeneration.sequence must be positive, got $sequence."
        }
    }
}

/** Cause that closed admission and opened a §3.5 recovery attempt. */
internal sealed interface CloudRecoveryTrigger {
    data class InitialStartup(val runId: RedisServerRunId) : CloudRecoveryTrigger

    data class RunIdChanged(
        val previousRunId: RedisServerRunId,
        val nextRunId: RedisServerRunId,
    ) : CloudRecoveryTrigger {
        init {
            require(previousRunId != nextRunId) {
                "RunIdChanged requires distinct previousRunId and nextRunId."
            }
        }
    }

    data class SnapshotRestored(val observedRunId: RedisServerRunId?) : CloudRecoveryTrigger

    data class CompanionCorruption(
        val reason: LiveTurnCompanionCorruption,
        val agentId: AgentId? = null,
    ) : CloudRecoveryTrigger

    data class DiscoveryCircuitBreaker(
        val candidateCount: Long,
        val limit: Int,
    ) : CloudRecoveryTrigger {
        init {
            require(limit in 1..LiveDiscoveryMaxRetainedCandidates) {
                "DiscoveryCircuitBreaker.limit must be in 1..$LiveDiscoveryMaxRetainedCandidates, got $limit."
            }
            require(candidateCount > limit.toLong()) {
                "DiscoveryCircuitBreaker.candidateCount ($candidateCount) must exceed limit ($limit)."
            }
        }
    }
}

/**
 * Process-local fence token identifying one §3.5 recovery round.
 *
 * Every run-id change, snapshot restore, companion corruption, discovery circuit-breaker, or target
 * run-id binding advances [sequence] so an older recovery attempt can never reopen a newer
 * generation. Never persisted to Redis and never an Agent business epoch.
 */
internal data class CloudRecoveryAttempt(
    val sequence: Long,
    val targetRunId: RedisServerRunId?,
    val trigger: CloudRecoveryTrigger,
) {
    init {
        require(sequence > 0L) {
            "CloudRecoveryAttempt.sequence must be positive, got $sequence."
        }
    }
}

/**
 * One reconciled baseline entry pairing a proven PostgreSQL [CommittedPgTurn] with its resolved
 * [LiveTurnState] for §3.5 `ReplaceLiveBaseline` validation.
 *
 * Enforces §3.4–3.5 safety invariants structurally so a baseline can never fabricate `Idle` while
 * `cancellingHandoffPending == true` (even when `turnOpen == false`), guess `TurnClock(0)`, or
 * publish non-cancelling `Active` on a closed turn or pending cancelling handoff.
 */
internal data class VerifiedLiveBaselineEntry(
    val pg: CommittedPgTurn,
    val state: LiveTurnState,
) {
    init {
        require(state.turnClock == pg.turnClock) {
            "Verified baseline state turnClock (${state.turnClock}) must match proven PG turnClock (${pg.turnClock})."
        }
        when (state) {
            is LiveTurnState.Idle -> {
                require(!pg.cancellingHandoffPending) {
                    "Cannot project LiveTurnState.Idle while PG cancelling_handoff_pending is true (turnClock=${pg.turnClock.value})."
                }
            }
            is LiveTurnState.Active -> {
                val cancelling = state.phase is LiveTurnPhase.Cancelling
                if (pg.cancellingHandoffPending) {
                    require(cancelling) {
                        "PG cancelling_handoff_pending requires a Cancelling live phase, got ${state.phase}."
                    }
                }
                if (!cancelling) {
                    require(pg.turnOpen) {
                        "Non-cancelling Active baseline state requires pg.turnOpen == true (turnClock=${pg.turnClock.value})."
                    }
                }
            }
        }
    }
}

/**
 * Externally produced verification evidence for [attempt] proving complete PG and Redis coverage
 * (§3.5 steps 3–5). [CloudTurnRecoveryGate] never mints this evidence itself.
 *
 * An empty Redis retained set alone never satisfies recovery: all three scan-completeness proofs
 * must hold and [unresolvedBlockingAgentIds] must be empty before the gate may reopen.
 */
internal data class CloudTurnRecoveryEvidence(
    val attempt: CloudRecoveryAttempt,
    val verifiedRunId: RedisServerRunId,
    val observedAtMs: Long,
    val pgUnclosedScanComplete: Boolean,
    val pgCancellingHandoffScanComplete: Boolean,
    val redisRetainedDiscoveryComplete: Boolean,
    val checkedCandidateCount: Int,
    val unresolvedBlockingAgentIds: Set<AgentId> = emptySet(),
) {
    init {
        require(attempt.targetRunId == verifiedRunId) {
            "Recovery evidence verifiedRunId must match attempt.targetRunId."
        }
        require(checkedCandidateCount >= 0) {
            "checkedCandidateCount must be non-negative, got $checkedCandidateCount."
        }
    }

    val missingProofs: Set<CloudRecoveryMissingProof>
        get() = buildSet {
            if (!pgUnclosedScanComplete) add(CloudRecoveryMissingProof.PgUnclosedScanIncomplete)
            if (!pgCancellingHandoffScanComplete) add(CloudRecoveryMissingProof.PgCancellingHandoffScanIncomplete)
            if (!redisRetainedDiscoveryComplete) add(CloudRecoveryMissingProof.RedisRetainedDiscoveryIncomplete)
            if (unresolvedBlockingAgentIds.isNotEmpty()) add(CloudRecoveryMissingProof.UnresolvedBlockingAgents)
        }

    val isCompleteAndClear: Boolean
        get() = pgUnclosedScanComplete &&
            pgCancellingHandoffScanComplete &&
            redisRetainedDiscoveryComplete &&
            unresolvedBlockingAgentIds.isEmpty()
}

/** Deterministic missing proof category blocking gate reopening (§3.5). */
internal enum class CloudRecoveryMissingProof {
    PgUnclosedScanIncomplete,
    PgCancellingHandoffScanIncomplete,
    RedisRetainedDiscoveryIncomplete,
    UnresolvedBlockingAgents,
}

/**
 * Externally produced replacement live baseline (`LiveBaselineMode.Replace`) bound to [attempt]
 * and [runId] (§3.5 step 6). Contains only internal runtime live coordinates; callers must still
 * apply tenant and owner authorization before exposing any agent to clients.
 */
internal data class CloudLiveReplacementBaseline(
    val attempt: CloudRecoveryAttempt,
    val runId: RedisServerRunId,
    val observedAtMs: Long,
    val entries: Map<AgentId, VerifiedLiveBaselineEntry>,
    val mode: LiveBaselineMode = LiveBaselineMode.Replace,
) {
    init {
        require(attempt.targetRunId == runId) {
            "Replacement baseline runId must match attempt.targetRunId."
        }
        require(mode == LiveBaselineMode.Replace) {
            "Recovery completion requires LiveBaselineMode.Replace, got $mode."
        }
    }
}

/** Reason why shared Worker/Watchdog/API admission is currently closed. */
internal sealed interface CloudTurnAdmissionClosedReason {
    data object Uninitialized : CloudTurnAdmissionClosedReason

    data class RunIdUnverified(
        val lastConfirmedRunId: RedisServerRunId,
    ) : CloudTurnAdmissionClosedReason

    data class Recovering(
        val attempt: CloudRecoveryAttempt,
        val blockingAgentIds: Set<AgentId>,
    ) : CloudTurnAdmissionClosedReason
}

/** Current admission decision shared by Worker, Watchdog, and API control routes (§3.5). */
internal sealed interface CloudTurnAdmissionState {
    data class Open(val generation: LiveObservationGeneration) : CloudTurnAdmissionState
    data class Closed(val reason: CloudTurnAdmissionClosedReason) : CloudTurnAdmissionState
}

/** Fail-closed exception thrown when an admission-gated path runs while the recovery barrier is closed. */
internal class CloudTurnRecoveryBlockedException(
    val channel: CloudAdmissionChannel,
    val reason: CloudTurnAdmissionClosedReason,
) : IllegalStateException("Cloud turn admission closed for $channel: $reason")

/** Observable state of [CloudTurnRecoveryGate] for Worker, Watchdog, API, and observers (§3.5). */
internal sealed interface CloudTurnRecoveryGateState {
    /** Startup fail-closed state before the first `run_id` probe and verified startup baseline. */
    data object Uninitialized : CloudTurnRecoveryGateState

    /**
     * Same-generation disconnect awaiting `INFO server` `run_id` re-verification: admission is
     * closed and live publication pauses, while [suspendedGeneration] is retained only until the
     * next probe proves either the same [lastConfirmedRunId] (`LiveBaselineMode.Merge`) or a
     * replacement run ID (`LiveBaselineMode.Replace`).
     */
    data class AwaitingRunIdVerification(
        val suspendedGeneration: LiveObservationGeneration,
        val lastConfirmedRunId: RedisServerRunId,
        val suspendedBaseline: CloudLiveReplacementBaseline,
    ) : CloudTurnRecoveryGateState

    /**
     * Admission is closed and all prior observation generations are revoked; only verified external
     * [CloudTurnRecoveryEvidence] and [CloudLiveReplacementBaseline] matching [attempt] may reopen.
     */
    data class Recovering(
        val attempt: CloudRecoveryAttempt,
        val revokedGeneration: LiveObservationGeneration? = null,
        val blockingAgentIds: Set<AgentId> = emptySet(),
    ) : CloudTurnRecoveryGateState

    /** Admission is open under [generation] with verified replacement baseline [replacementBaseline]. */
    data class Ready(
        val generation: LiveObservationGeneration,
        val replacementBaseline: CloudLiveReplacementBaseline,
    ) : CloudTurnRecoveryGateState
}

/**
 * Live observation completeness status synchronized with [CloudTurnRecoveryGate] (§3.3).
 *
 * Orthogonal to business Turn admission when the gate is `Ready`: in a verified running generation,
 * `HLEN watchdog:turn_states > limit` transitions observation to [CircuitBreakerOpen] without
 * closing business Turn admission, instructing readers to clear old fingerprints and suppress
 * truncated `ActiveSet` or fabricated `Idle` publication until a subsequent complete discovery
 * restores [Active]. Any gate closure, disconnect, run-id change, or corruption immediately moves
 * observation to [GateClosed].
 */
internal sealed interface CloudLiveObservationStatus {
    /** Gate is not `Ready`; both business admission and live observation are closed. */
    data object GateClosed : CloudLiveObservationStatus

    /**
     * Same-generation reconnect restored `Ready` (business Turn admission is open), and bounded
     * `HKEYS` rediscovery is still pending before readers may publish complete `ActiveSet`/`Idle`.
     */
    data class AwaitingCompleteDiscovery(
        val generation: LiveObservationGeneration,
    ) : CloudLiveObservationStatus

    /** Gate is `Ready` under [generation] and bounded live discovery (`HLEN <= limit`) is complete. */
    data class Active(
        val generation: LiveObservationGeneration,
    ) : CloudLiveObservationStatus

    /**
     * Gate remains `Ready` under [generation] (business Turn admission stays open per §3.3), while
     * `HLEN watchdog:turn_states` exceeded [limit]: live observation is paused/incomplete and must
     * not publish truncated `ActiveSet` or fabricated `Idle` until complete discovery succeeds.
     */
    data class CircuitBreakerOpen(
        val generation: LiveObservationGeneration,
        val candidateCount: Long,
        val limit: Int,
        val observedAtMs: Long,
    ) : CloudLiveObservationStatus {
        init {
            require(limit in 1..LiveDiscoveryMaxRetainedCandidates) {
                "CircuitBreakerOpen.limit must be in 1..$LiveDiscoveryMaxRetainedCandidates, got $limit."
            }
            require(candidateCount > limit.toLong()) {
                "CircuitBreakerOpen.candidateCount ($candidateCount) must exceed limit ($limit)."
            }
        }
    }
}

/** Outcome of probing Redis `INFO server` `run_id` through [CloudTurnRecoveryGate.probeRunGeneration]. */
internal sealed interface CloudRunGenerationProbeResult {
    /**
     * Same valid Redis run generation confirmed: admission is open and observers may re-wire,
     * re-acquire the full active set, and join strictly by `LiveTurnVersion` under [baselineMode]
     * (`LiveBaselineMode.Merge`) without resurrecting same-turn terminal `Idle`.
     */
    data class SameGeneration(
        val generation: LiveObservationGeneration,
        val baselineMode: LiveBaselineMode = LiveBaselineMode.Merge,
    ) : CloudRunGenerationProbeResult {
        init {
            require(baselineMode == LiveBaselineMode.Merge) {
                "SameGeneration reconnect must use LiveBaselineMode.Merge, got $baselineMode."
            }
        }
    }

    /**
     * Startup, run-id change, or active recovery requires full external §3.5 reconciliation and
     * `ReplaceLiveBaseline` for [attempt] before reopening.
     */
    data class RecoveryRequired(
        val attempt: CloudRecoveryAttempt,
        val revokedGeneration: LiveObservationGeneration?,
    ) : CloudRunGenerationProbeResult

    /**
     * Sampling Redis `run_id` failed (missing/malformed `INFO server`, ACL/timeout/disconnect);
     * admission remains closed without fabricating same-generation continuity.
     */
    data class RunIdUnavailable(
        val cause: Throwable,
        val closedReason: CloudTurnAdmissionClosedReason,
    ) : CloudRunGenerationProbeResult
}

/** Outcome of attempting to reopen [CloudTurnRecoveryGate] with external recovery proof and baseline. */
internal sealed interface CloudRecoveryCompletionResult {
    /** Gate reopened under a brand-new [generation] backed by verified [baseline]. */
    data class Reopened(
        val generation: LiveObservationGeneration,
        val baseline: CloudLiveReplacementBaseline,
    ) : CloudRecoveryCompletionResult

    /** Completion was rejected because [evidence]/[baseline] belonged to an older attempt or run_id changed. */
    data class Superseded(
        val currentAttempt: CloudRecoveryAttempt?,
    ) : CloudRecoveryCompletionResult

    /** Gate was not in [CloudTurnRecoveryGateState.Recovering]. */
    data object NotRecovering : CloudRecoveryCompletionResult

    /** Recovery attempt has no bound `targetRunId` yet; call [CloudTurnRecoveryGate.probeRunGeneration] first. */
    data class RunIdUnbound(
        val currentAttempt: CloudRecoveryAttempt,
    ) : CloudRecoveryCompletionResult

    /** Evidence was incomplete or still had unresolved blocking agents; gate stays closed. */
    data class Blocked(
        val currentAttempt: CloudRecoveryAttempt,
        val missingProofs: Set<CloudRecoveryMissingProof>,
        val unresolvedBlockingAgentIds: Set<AgentId>,
    ) : CloudRecoveryCompletionResult

    /** Final `readServerRunId` re-check before reopening failed; gate stays closed. */
    data class RunIdVerificationFailed(
        val currentAttempt: CloudRecoveryAttempt,
        val cause: Throwable,
    ) : CloudRecoveryCompletionResult
}

/**
 * In-process shared recovery admission and live-observation generation barrier for Worker,
 * Watchdog, API control admission, and live observers (§3.5).
 *
 * Responsibilities are strictly bounded to the barrier state machine:
 * - Starts fail-closed ([CloudTurnRecoveryGateState.Uninitialized]).
 * - Reuses the existing [RedisTurnStoreHandle.readServerRunId] channel without creating clients or
 *   adding Redis keys, TTLs, polling, or business epochs.
 * - Distinguishes same-generation disconnect (`LiveBaselineMode.Merge`) from run-id change,
 *   snapshot restore, companion corruption, and discovery circuit-breaker (`LiveBaselineMode.Replace`).
 * - Revokes old observation generations and closes admission immediately on fault; rejects stale
 *   recovery attempts and never self-issues recovery evidence or replacement baselines.
 */
internal class CloudTurnRecoveryGate(
    private val readServerRunId: suspend () -> RedisServerRunId,
) {
    constructor(turnStore: RedisTurnStoreHandle) : this(turnStore::readServerRunId)

    private val stateLock = Any()
    private val probeMutex = Mutex()
    private var stateVersion: Long = 0L
    private var nextAttemptSequence: Long = 0L
    private var nextGenerationSequence: Long = 0L
    private val mutableState = MutableStateFlow<CloudTurnRecoveryGateState>(CloudTurnRecoveryGateState.Uninitialized)
    private val mutableObservationStatus =
        MutableStateFlow<CloudLiveObservationStatus>(CloudLiveObservationStatus.GateClosed)

    val state: StateFlow<CloudTurnRecoveryGateState> = mutableState.asStateFlow()
    val observationStatus: StateFlow<CloudLiveObservationStatus> = mutableObservationStatus.asStateFlow()

    fun admissionState(): CloudTurnAdmissionState = synchronized(stateLock) {
        toAdmissionStateLocked(mutableState.value)
    }

    fun isAdmissionOpen(): Boolean = admissionState() is CloudTurnAdmissionState.Open

    fun isLiveObservationComplete(): Boolean = synchronized(stateLock) {
        mutableObservationStatus.value is CloudLiveObservationStatus.Active
    }

    fun requireAdmissionOpen(channel: CloudAdmissionChannel): LiveObservationGeneration =
        when (val current = admissionState()) {
            is CloudTurnAdmissionState.Open -> current.generation
            is CloudTurnAdmissionState.Closed -> throw CloudTurnRecoveryBlockedException(channel, current.reason)
        }

    fun currentObservationGenerationOrNull(): LiveObservationGeneration? = synchronized(stateLock) {
        (mutableState.value as? CloudTurnRecoveryGateState.Ready)?.generation
    }

    fun isObservationGenerationValid(generation: LiveObservationGeneration): Boolean = synchronized(stateLock) {
        val current = mutableState.value as? CloudTurnRecoveryGateState.Ready ?: return@synchronized false
        current.generation == generation
    }

    fun currentReplacementBaseline(generation: LiveObservationGeneration): CloudLiveReplacementBaseline? =
        synchronized(stateLock) {
            val current = mutableState.value as? CloudTurnRecoveryGateState.Ready ?: return@synchronized null
            if (current.generation == generation) current.replacementBaseline else null
        }

    /**
     * Marks a Redis disconnect while ready: immediately suspends admission until
     * [probeRunGeneration] re-verifies whether the server kept the same `run_id`
     * (`LiveBaselineMode.Merge`) or replaced it (`LiveBaselineMode.Replace`).
     */
    fun reportDisconnect(): CloudTurnRecoveryGateState = synchronized(stateLock) {
        val current = mutableState.value
        if (current is CloudTurnRecoveryGateState.Ready) {
            val suspended = CloudTurnRecoveryGateState.AwaitingRunIdVerification(
                suspendedGeneration = current.generation,
                lastConfirmedRunId = current.generation.runId,
                suspendedBaseline = current.replacementBaseline,
            )
            updateStateLocked(suspended)
            suspended
        } else {
            current
        }
    }

    /** Immediately closes admission, revokes any prior observation generation, and opens a fresh recovery attempt. */
    fun reportCompanionCorruption(
        reason: LiveTurnCompanionCorruption,
        agentId: AgentId? = null,
    ): CloudRecoveryAttempt = enterRecoveryLocked(
        trigger = CloudRecoveryTrigger.CompanionCorruption(reason = reason, agentId = agentId),
        explicitRunId = null,
        preserveReadyRunId = true,
    ).first

    /** Immediately closes admission, revokes any prior observation generation, and opens a fresh recovery attempt. */
    fun reportSnapshotRestored(
        observedRunId: RedisServerRunId? = null,
    ): CloudRecoveryAttempt = enterRecoveryLocked(
        trigger = CloudRecoveryTrigger.SnapshotRestored(observedRunId = observedRunId),
        explicitRunId = observedRunId,
        preserveReadyRunId = false,
    ).first

    /**
     * Records a healthy-generation §3.3 observation circuit-breaker (`HLEN > limit`) under
     * [generation] without closing business Turn admission or revoking [generation].
     *
     * Returns `true` iff [generation] is still the active `Ready` generation; returns `false`
     * without mutating state if the gate has already closed or advanced to another generation.
     */
    fun reportObservationCircuitBreaker(
        generation: LiveObservationGeneration,
        candidateCount: Long,
        limit: Int,
        observedAtMs: Long,
    ): Boolean {
        val degraded = CloudLiveObservationStatus.CircuitBreakerOpen(
            generation = generation,
            candidateCount = candidateCount,
            limit = limit,
            observedAtMs = observedAtMs,
        )
        return synchronized(stateLock) {
            val current = mutableState.value as? CloudTurnRecoveryGateState.Ready ?: return@synchronized false
            if (current.generation != generation) return@synchronized false
            mutableObservationStatus.value = degraded
            true
        }
    }

    /**
     * Marks bounded live discovery complete (`HLEN <= limit`) under the active `Ready`
     * [generation], restoring [CloudLiveObservationStatus.Active] from
     * [CloudLiveObservationStatus.AwaitingCompleteDiscovery] or
     * [CloudLiveObservationStatus.CircuitBreakerOpen].
     *
     * Returns `true` iff [generation] is still the active `Ready` generation; returns `false`
     * without mutating state if [generation] was suspended or revoked concurrently.
     */
    fun markObservationComplete(generation: LiveObservationGeneration): Boolean = synchronized(stateLock) {
        val current = mutableState.value as? CloudTurnRecoveryGateState.Ready ?: return@synchronized false
        if (current.generation != generation) return@synchronized false
        if (mutableObservationStatus.value !is CloudLiveObservationStatus.Active) {
            mutableObservationStatus.value = CloudLiveObservationStatus.Active(generation)
        }
        true
    }

    /**
     * Immediately closes admission, revokes any prior observation generation, and opens a fresh
     * §3.5 recovery attempt. Reserved for recovery-blocking paths; healthy running generations
     * hitting `HLEN > limit` must use [reportObservationCircuitBreaker] per §3.3.
     */
    fun reportDiscoveryCircuitBreaker(
        candidateCount: Long,
        limit: Int,
    ): CloudRecoveryAttempt = enterRecoveryLocked(
        trigger = CloudRecoveryTrigger.DiscoveryCircuitBreaker(candidateCount = candidateCount, limit = limit),
        explicitRunId = null,
        preserveReadyRunId = true,
    ).first

    /**
     * Samples the authoritative Redis `run_id` over the shared client channel and classifies
     * same-generation continuity (`LiveBaselineMode.Merge`) vs replacement recovery
     * (`LiveBaselineMode.Replace`). Never fabricates a `run_id` on read failure and propagates
     * [CancellationException].
     */
    suspend fun probeRunGeneration(): CloudRunGenerationProbeResult = probeMutex.withLock {
        val preVersion = synchronized(stateLock) { stateVersion }
        val sampledRunId = try {
            readServerRunId()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            val closedReason = synchronized(stateLock) {
                val current = mutableState.value
                if (current is CloudTurnRecoveryGateState.Ready) {
                    val suspended = CloudTurnRecoveryGateState.AwaitingRunIdVerification(
                        suspendedGeneration = current.generation,
                        lastConfirmedRunId = current.generation.runId,
                        suspendedBaseline = current.replacementBaseline,
                    )
                    updateStateLocked(suspended)
                    CloudTurnAdmissionClosedReason.RunIdUnverified(current.generation.runId)
                } else {
                    (toAdmissionStateLocked(current) as CloudTurnAdmissionState.Closed).reason
                }
            }
            return@withLock CloudRunGenerationProbeResult.RunIdUnavailable(
                cause = failure,
                closedReason = closedReason,
            )
        }

        synchronized(stateLock) {
            val current = mutableState.value
            if (stateVersion != preVersion) {
                when (current) {
                    is CloudTurnRecoveryGateState.Recovering ->
                        return@synchronized CloudRunGenerationProbeResult.RecoveryRequired(
                            attempt = current.attempt,
                            revokedGeneration = current.revokedGeneration,
                        )
                    is CloudTurnRecoveryGateState.AwaitingRunIdVerification ->
                        return@synchronized CloudRunGenerationProbeResult.RunIdUnavailable(
                            cause = IllegalStateException(
                                "Redis disconnect occurred while run_id probe was in flight; re-probe required.",
                            ),
                            closedReason = CloudTurnAdmissionClosedReason.RunIdUnverified(current.lastConfirmedRunId),
                        )
                    CloudTurnRecoveryGateState.Uninitialized,
                    is CloudTurnRecoveryGateState.Ready,
                    -> Unit
                }
            }
            when (current) {
                CloudTurnRecoveryGateState.Uninitialized -> {
                    val attempt = allocateAttemptLocked(
                        targetRunId = sampledRunId,
                        trigger = CloudRecoveryTrigger.InitialStartup(sampledRunId),
                    )
                    updateStateLocked(CloudTurnRecoveryGateState.Recovering(attempt = attempt))
                    CloudRunGenerationProbeResult.RecoveryRequired(
                        attempt = attempt,
                        revokedGeneration = null,
                    )
                }
                is CloudTurnRecoveryGateState.Ready -> {
                    if (current.generation.runId == sampledRunId) {
                        CloudRunGenerationProbeResult.SameGeneration(
                            generation = current.generation,
                            baselineMode = LiveBaselineMode.Merge,
                        )
                    } else {
                        val revoked = current.generation
                        val attempt = allocateAttemptLocked(
                            targetRunId = sampledRunId,
                            trigger = CloudRecoveryTrigger.RunIdChanged(
                                previousRunId = revoked.runId,
                                nextRunId = sampledRunId,
                            ),
                        )
                        updateStateLocked(
                            CloudTurnRecoveryGateState.Recovering(
                                attempt = attempt,
                                revokedGeneration = revoked,
                            ),
                        )
                        CloudRunGenerationProbeResult.RecoveryRequired(
                            attempt = attempt,
                            revokedGeneration = revoked,
                        )
                    }
                }
                is CloudTurnRecoveryGateState.AwaitingRunIdVerification -> {
                    if (current.lastConfirmedRunId == sampledRunId) {
                        val restored = CloudTurnRecoveryGateState.Ready(
                            generation = current.suspendedGeneration,
                            replacementBaseline = current.suspendedBaseline,
                        )
                        updateStateLocked(
                            next = restored,
                            observationStatus = CloudLiveObservationStatus.AwaitingCompleteDiscovery(restored.generation),
                        )
                        CloudRunGenerationProbeResult.SameGeneration(
                            generation = current.suspendedGeneration,
                            baselineMode = LiveBaselineMode.Merge,
                        )
                    } else {
                        val revoked = current.suspendedGeneration
                        val attempt = allocateAttemptLocked(
                            targetRunId = sampledRunId,
                            trigger = CloudRecoveryTrigger.RunIdChanged(
                                previousRunId = current.lastConfirmedRunId,
                                nextRunId = sampledRunId,
                            ),
                        )
                        updateStateLocked(
                            CloudTurnRecoveryGateState.Recovering(
                                attempt = attempt,
                                revokedGeneration = revoked,
                            ),
                        )
                        CloudRunGenerationProbeResult.RecoveryRequired(
                            attempt = attempt,
                            revokedGeneration = revoked,
                        )
                    }
                }
                is CloudTurnRecoveryGateState.Recovering -> {
                    val existingTarget = current.attempt.targetRunId
                    when {
                        existingTarget == sampledRunId -> {
                            CloudRunGenerationProbeResult.RecoveryRequired(
                                attempt = current.attempt,
                                revokedGeneration = current.revokedGeneration,
                            )
                        }
                        existingTarget == null -> {
                            val boundAttempt = allocateAttemptLocked(
                                targetRunId = sampledRunId,
                                trigger = current.attempt.trigger,
                            )
                            updateStateLocked(
                                CloudTurnRecoveryGateState.Recovering(
                                    attempt = boundAttempt,
                                    revokedGeneration = current.revokedGeneration,
                                    blockingAgentIds = current.blockingAgentIds,
                                ),
                            )
                            CloudRunGenerationProbeResult.RecoveryRequired(
                                attempt = boundAttempt,
                                revokedGeneration = current.revokedGeneration,
                            )
                        }
                        else -> {
                            val supersededAttempt = allocateAttemptLocked(
                                targetRunId = sampledRunId,
                                trigger = CloudRecoveryTrigger.RunIdChanged(
                                    previousRunId = existingTarget,
                                    nextRunId = sampledRunId,
                                ),
                            )
                            updateStateLocked(
                                CloudTurnRecoveryGateState.Recovering(
                                    attempt = supersededAttempt,
                                    revokedGeneration = current.revokedGeneration,
                                ),
                            )
                            CloudRunGenerationProbeResult.RecoveryRequired(
                                attempt = supersededAttempt,
                                revokedGeneration = current.revokedGeneration,
                            )
                        }
                    }
                }
            }
        }
    }

    /**
     * Completes the active recovery round and reopens admission under a brand-new
     * [LiveObservationGeneration] only when:
     * 1. Both [evidence] and [baseline] belong to the exact current [CloudRecoveryAttempt] (older
     *    recovery rounds are rejected as [CloudRecoveryCompletionResult.Superseded]).
     * 2. [evidence] proves complete PG (`turn_status <> 'parked'`, `cancelling_handoff_pending`) and Redis
     *    retained scans with zero unresolved blocking agents.
     * 3. A final `readServerRunId` re-check immediately before reopening confirms Redis is still
     *    serving the exact `targetRunId` without an intervening restart or superseding fault.
     */
    suspend fun completeRecovery(
        evidence: CloudTurnRecoveryEvidence,
        baseline: CloudLiveReplacementBaseline,
    ): CloudRecoveryCompletionResult {
        require(evidence.attempt == baseline.attempt && evidence.verifiedRunId == baseline.runId) {
            "Recovery evidence and replacement baseline must match the same attempt and runId."
        }
        return probeMutex.withLock {
            val precheck = synchronized(stateLock) {
                val current = mutableState.value as? CloudTurnRecoveryGateState.Recovering
                    ?: return@synchronized CloudRecoveryCompletionResult.NotRecovering
                if (current.attempt != evidence.attempt) {
                    return@synchronized CloudRecoveryCompletionResult.Superseded(current.attempt)
                }
                val targetRunId = current.attempt.targetRunId
                    ?: return@synchronized CloudRecoveryCompletionResult.RunIdUnbound(current.attempt)
                if (evidence.verifiedRunId != targetRunId) {
                    return@synchronized CloudRecoveryCompletionResult.Superseded(current.attempt)
                }
                if (!evidence.isCompleteAndClear) {
                    updateStateLocked(
                        current.copy(blockingAgentIds = evidence.unresolvedBlockingAgentIds),
                    )
                    return@synchronized CloudRecoveryCompletionResult.Blocked(
                        currentAttempt = current.attempt,
                        missingProofs = evidence.missingProofs,
                        unresolvedBlockingAgentIds = evidence.unresolvedBlockingAgentIds,
                    )
                }
                null
            }
            if (precheck != null) return@withLock precheck

            val liveRunId = try {
                readServerRunId()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                val currentAttempt = synchronized(stateLock) {
                    (mutableState.value as? CloudTurnRecoveryGateState.Recovering)?.attempt
                }
                return@withLock if (currentAttempt == null || currentAttempt != evidence.attempt) {
                    CloudRecoveryCompletionResult.Superseded(currentAttempt)
                } else {
                    CloudRecoveryCompletionResult.RunIdVerificationFailed(
                        currentAttempt = currentAttempt,
                        cause = failure,
                    )
                }
            }

            synchronized(stateLock) {
                val current = mutableState.value as? CloudTurnRecoveryGateState.Recovering
                    ?: return@synchronized CloudRecoveryCompletionResult.NotRecovering
                if (current.attempt != evidence.attempt) {
                    return@synchronized CloudRecoveryCompletionResult.Superseded(current.attempt)
                }
                if (liveRunId != evidence.verifiedRunId) {
                    val supersededAttempt = allocateAttemptLocked(
                        targetRunId = liveRunId,
                        trigger = CloudRecoveryTrigger.RunIdChanged(
                            previousRunId = evidence.verifiedRunId,
                            nextRunId = liveRunId,
                        ),
                    )
                    updateStateLocked(
                        CloudTurnRecoveryGateState.Recovering(
                            attempt = supersededAttempt,
                            revokedGeneration = current.revokedGeneration,
                        ),
                    )
                    return@synchronized CloudRecoveryCompletionResult.Superseded(supersededAttempt)
                }
                val newGeneration = allocateGenerationLocked(
                    runId = liveRunId,
                    baselineMode = LiveBaselineMode.Replace,
                )
                updateStateLocked(
                    CloudTurnRecoveryGateState.Ready(
                        generation = newGeneration,
                        replacementBaseline = baseline,
                    ),
                )
                CloudRecoveryCompletionResult.Reopened(
                    generation = newGeneration,
                    baseline = baseline,
                )
            }
        }
    }

    private fun enterRecoveryLocked(
        trigger: CloudRecoveryTrigger,
        explicitRunId: RedisServerRunId?,
        preserveReadyRunId: Boolean,
    ): Pair<CloudRecoveryAttempt, LiveObservationGeneration?> = synchronized(stateLock) {
        val current = mutableState.value
        val revoked: LiveObservationGeneration? = when (current) {
            is CloudTurnRecoveryGateState.Ready -> current.generation
            is CloudTurnRecoveryGateState.AwaitingRunIdVerification -> current.suspendedGeneration
            is CloudTurnRecoveryGateState.Recovering -> current.revokedGeneration
            CloudTurnRecoveryGateState.Uninitialized -> null
        }
        val targetRunId = explicitRunId ?: when (current) {
            is CloudTurnRecoveryGateState.Ready -> if (preserveReadyRunId) current.generation.runId else null
            is CloudTurnRecoveryGateState.Recovering -> if (preserveReadyRunId) current.attempt.targetRunId else null
            is CloudTurnRecoveryGateState.AwaitingRunIdVerification,
            CloudTurnRecoveryGateState.Uninitialized,
            -> null
        }
        val attempt = allocateAttemptLocked(targetRunId = targetRunId, trigger = trigger)
        updateStateLocked(
            CloudTurnRecoveryGateState.Recovering(
                attempt = attempt,
                revokedGeneration = revoked,
            ),
        )
        attempt to revoked
    }

    private fun allocateAttemptLocked(
        targetRunId: RedisServerRunId?,
        trigger: CloudRecoveryTrigger,
    ): CloudRecoveryAttempt {
        check(nextAttemptSequence < Long.MAX_VALUE) {
            "CloudTurnRecoveryGate recovery attempt sequence is exhausted."
        }
        nextAttemptSequence += 1L
        return CloudRecoveryAttempt(
            sequence = nextAttemptSequence,
            targetRunId = targetRunId,
            trigger = trigger,
        )
    }

    private fun allocateGenerationLocked(
        runId: RedisServerRunId,
        baselineMode: LiveBaselineMode,
    ): LiveObservationGeneration {
        check(nextGenerationSequence < Long.MAX_VALUE) {
            "CloudTurnRecoveryGate observation generation sequence is exhausted."
        }
        nextGenerationSequence += 1L
        return LiveObservationGeneration(
            sequence = nextGenerationSequence,
            runId = runId,
            baselineMode = baselineMode,
        )
    }

    private fun toAdmissionStateLocked(state: CloudTurnRecoveryGateState): CloudTurnAdmissionState = when (state) {
        CloudTurnRecoveryGateState.Uninitialized ->
            CloudTurnAdmissionState.Closed(CloudTurnAdmissionClosedReason.Uninitialized)
        is CloudTurnRecoveryGateState.AwaitingRunIdVerification ->
            CloudTurnAdmissionState.Closed(CloudTurnAdmissionClosedReason.RunIdUnverified(state.lastConfirmedRunId))
        is CloudTurnRecoveryGateState.Recovering ->
            CloudTurnAdmissionState.Closed(
                CloudTurnAdmissionClosedReason.Recovering(
                    attempt = state.attempt,
                    blockingAgentIds = state.blockingAgentIds,
                ),
            )
        is CloudTurnRecoveryGateState.Ready ->
            CloudTurnAdmissionState.Open(state.generation)
    }

    private fun updateStateLocked(
        next: CloudTurnRecoveryGateState,
        observationStatus: CloudLiveObservationStatus = defaultObservationStatusLocked(next),
    ) {
        stateVersion += 1L
        mutableState.value = next
        mutableObservationStatus.value = observationStatus
    }

    private fun defaultObservationStatusLocked(state: CloudTurnRecoveryGateState): CloudLiveObservationStatus =
        when (state) {
            CloudTurnRecoveryGateState.Uninitialized,
            is CloudTurnRecoveryGateState.AwaitingRunIdVerification,
            is CloudTurnRecoveryGateState.Recovering,
            -> CloudLiveObservationStatus.GateClosed
            is CloudTurnRecoveryGateState.Ready ->
                CloudLiveObservationStatus.Active(state.generation)
        }
}
