package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentsession.BackendStopping
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.postgres.CancellingHandoffScanMaxLimit
import io.github.stream29.kodex.agentturn.contract.LiveBaselineMode
import io.github.stream29.kodex.agentturn.redis.LiveDiscoveryMaxRetainedCandidates
import io.github.stream29.kodex.agentturn.redis.LiveRetainedCandidatesResult
import io.github.stream29.kodex.utils.coroutines.CoroutineCloseable
import io.github.stream29.kodex.utils.coroutines.StorageHandoff
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.coroutines.closeOnFailure
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Initial healthy-state process-level activity fingerprint check interval (§3.3). */
internal const val DefaultTurnRecoveryHealthFingerprintIntervalMs: Long = 500L

/** Initial retry backoff when probe/recovery stays blocked or Redis/PG is unreachable. */
internal const val DefaultTurnRecoveryInitialRetryBackoffMs: Long = 250L

/** Upper bound on retry backoff while recovery remains blocked. */
internal const val DefaultTurnRecoveryMaxRetryBackoffMs: Long = 5_000L

private const val MaxImmediateSupersededRetries: Int = 2

/** Validated runtime configuration for [CloudTurnRecoveryCoordinator]. */
internal data class CloudTurnRecoveryCoordinatorConfig(
    val healthFingerprintIntervalMs: Long = DefaultTurnRecoveryHealthFingerprintIntervalMs,
    val initialRetryBackoffMs: Long = DefaultTurnRecoveryInitialRetryBackoffMs,
    val maxRetryBackoffMs: Long = DefaultTurnRecoveryMaxRetryBackoffMs,
    val pgUnclosedPageSize: Int = 100,
    val pgHandoffPageSize: Int = 100,
    val maxRetainedCandidates: Int = LiveDiscoveryMaxRetainedCandidates,
) {
    init {
        require(healthFingerprintIntervalMs > 0L) {
            "healthFingerprintIntervalMs must be positive, got $healthFingerprintIntervalMs."
        }
        require(initialRetryBackoffMs > 0L) {
            "initialRetryBackoffMs must be positive, got $initialRetryBackoffMs."
        }
        require(maxRetryBackoffMs >= initialRetryBackoffMs) {
            "maxRetryBackoffMs ($maxRetryBackoffMs) must be >= initialRetryBackoffMs ($initialRetryBackoffMs)."
        }
        require(pgUnclosedPageSize in 1..CancellingHandoffScanMaxLimit) {
            "pgUnclosedPageSize must be in 1..$CancellingHandoffScanMaxLimit, got $pgUnclosedPageSize."
        }
        require(pgHandoffPageSize in 1..CancellingHandoffScanMaxLimit) {
            "pgHandoffPageSize must be in 1..$CancellingHandoffScanMaxLimit, got $pgHandoffPageSize."
        }
        require(maxRetainedCandidates in 1..LiveDiscoveryMaxRetainedCandidates) {
            "maxRetainedCandidates must be in 1..$LiveDiscoveryMaxRetainedCandidates, got $maxRetainedCandidates."
        }
    }
}

/**
 * Process-level retained activity fingerprint sampled atomically from `HKEYS watchdog:turn_states`
 * under a confirmed [LiveObservationGeneration] (§3.3). Never used as an admission source.
 */
internal data class CloudTurnActivityFingerprint(
    val generation: LiveObservationGeneration,
    val candidateAgentIds: Set<AgentId>,
    val observedAtMs: Long,
)

/** Result of executing one serialized step inside [CloudTurnRecoveryCoordinator]. */
internal sealed interface CloudTurnRecoveryStepOutcome {
    /** Healthy same-generation check or same-generation reconnect rediscovery completed under [generation]. */
    data class Healthy(
        val generation: LiveObservationGeneration,
        val fingerprint: CloudTurnActivityFingerprint,
        val baselineMode: LiveBaselineMode = LiveBaselineMode.Merge,
    ) : CloudTurnRecoveryStepOutcome

    /** Full §3.5 recovery completed and reopened [CloudTurnRecoveryGate] under [generation]. */
    data class Reopened(
        val generation: LiveObservationGeneration,
        val baseline: CloudLiveReplacementBaseline,
    ) : CloudTurnRecoveryStepOutcome

    /** Active recovery attempt remained blocked (incomplete scan, circuit-breaker, corruption, or unresolved agents). */
    data class Blocked(
        val attempt: CloudRecoveryAttempt,
        val missingProofs: Set<CloudRecoveryMissingProof>,
        val unresolvedBlockingAgentIds: Set<AgentId>,
        val issues: List<CloudRecoveryScanIssue>,
    ) : CloudTurnRecoveryStepOutcome

    /** Active recovery attempt was superseded or unbound; old attempt did not reopen the gate. */
    data class Superseded(
        val staleAttempt: CloudRecoveryAttempt,
        val currentAttempt: CloudRecoveryAttempt?,
    ) : CloudTurnRecoveryStepOutcome

    /** Confirmed [invalidatedGeneration] was suspended or revoked while rediscovery/fingerprint sampling ran. */
    data class GenerationInvalidated(
        val invalidatedGeneration: LiveObservationGeneration,
    ) : CloudTurnRecoveryStepOutcome

    /** Healthy check or rediscovery detected corruption and closed the gate for §3.5 recovery. */
    data class FaultTriggered(
        val attempt: CloudRecoveryAttempt,
        val reason: String,
    ) : CloudTurnRecoveryStepOutcome

    /**
     * Healthy-generation discovery hit `HLEN > limit` (§3.3): business Turn admission stayed open,
     * old fingerprint was cleared, and live observation is paused/incomplete until complete discovery succeeds.
     */
    data class ObservationCircuitBreakerOpen(
        val generation: LiveObservationGeneration,
        val candidateCount: Long,
        val limit: Int,
        val observedAtMs: Long,
    ) : CloudTurnRecoveryStepOutcome

    /** Gate was not in [CloudTurnRecoveryGateState.Recovering] when completion ran. */
    data class NotRecovering(val attempt: CloudRecoveryAttempt) : CloudTurnRecoveryStepOutcome

    /** Probing Redis `INFO server` `run_id` failed; gate stays closed. */
    data class RunIdUnavailable(
        val closedReason: CloudTurnAdmissionClosedReason,
        val cause: Throwable,
    ) : CloudTurnRecoveryStepOutcome

    /** Final or mid-scan `run_id` verification failed; gate stays closed. */
    data class RunIdVerificationFailed(
        val attempt: CloudRecoveryAttempt,
        val cause: Throwable,
    ) : CloudTurnRecoveryStepOutcome

    /** Unexpected failure during a step; gate stays fail-closed and coordinator will retry after backoff. */
    data class CycleFailed(val cause: Throwable) : CloudTurnRecoveryStepOutcome

    /** Coordinator stopped cleanly because backend drain/shutdown began. */
    data object Stopped : CloudTurnRecoveryStepOutcome
}

/** Structured lifecycle and observation events emitted by [CloudTurnRecoveryCoordinator]. */
internal sealed interface CloudTurnRecoveryCoordinatorEvent {
    /** Same-generation disconnect re-verified `run_id` and rediscovered the full retained candidate set (`Merge`). */
    data class SameGenerationRediscovered(
        val generation: LiveObservationGeneration,
        val candidateAgentIds: Set<AgentId>,
        val observedAtMs: Long,
        val baselineMode: LiveBaselineMode = LiveBaselineMode.Merge,
    ) : CloudTurnRecoveryCoordinatorEvent

    /** Healthy 500ms process-level activity fingerprint check succeeded without forcing full rebuild. */
    data class HealthFingerprintVerified(
        val fingerprint: CloudTurnActivityFingerprint,
        val changed: Boolean,
        val previousCandidateAgentIds: Set<AgentId>? = null,
    ) : CloudTurnRecoveryCoordinatorEvent

    /** Non-null per-agent change hint arrived on the shared active-turn invalidation channel. */
    data class SharedChannelHintObserved(
        val agentIds: Set<AgentId>,
    ) : CloudTurnRecoveryCoordinatorEvent

    /** Shared invalidation channel lost connectivity or completed unexpectedly; gate moved to unverified. */
    data class SharedChannelDisconnected(
        val cause: Throwable,
    ) : CloudTurnRecoveryCoordinatorEvent

    /** Full §3.5 recovery succeeded with verified external evidence and `ReplaceLiveBaseline`. */
    data class RecoveryReopened(
        val generation: LiveObservationGeneration,
        val baseline: CloudLiveReplacementBaseline,
    ) : CloudTurnRecoveryCoordinatorEvent

    /** Recovery remained fail-closed due to missing proof, circuit-breaker, corruption, or unresolved agents. */
    data class RecoveryBlocked(
        val attempt: CloudRecoveryAttempt,
        val missingProofs: Set<CloudRecoveryMissingProof>,
        val unresolvedBlockingAgentIds: Set<AgentId>,
        val issues: List<CloudRecoveryScanIssue>,
    ) : CloudTurnRecoveryCoordinatorEvent

    /** Recovery attempt was superseded by a newer fault or run-id change and did not reopen the gate. */
    data class RecoverySuperseded(
        val staleAttempt: CloudRecoveryAttempt,
        val currentAttempt: CloudRecoveryAttempt?,
    ) : CloudTurnRecoveryCoordinatorEvent

    /** Recovery attempt had no bound `targetRunId` yet and requires `probeRunGeneration`. */
    data class RecoveryAttemptUnbound(
        val attempt: CloudRecoveryAttempt,
    ) : CloudTurnRecoveryCoordinatorEvent

    /** Gate left `Recovering` before completion applied. */
    data class RecoveryNotActive(
        val attempt: CloudRecoveryAttempt,
    ) : CloudTurnRecoveryCoordinatorEvent

    /** Probing Redis `INFO server` `run_id` failed; gate stays closed. */
    data class RunIdUnavailable(
        val closedReason: CloudTurnAdmissionClosedReason,
        val cause: Throwable,
    ) : CloudTurnRecoveryCoordinatorEvent

    /** Mid-scan or pre-reopen `run_id` verification failed; gate stays closed. */
    data class RunIdVerificationFailed(
        val attempt: CloudRecoveryAttempt,
        val cause: Throwable,
    ) : CloudTurnRecoveryCoordinatorEvent

    /** Healthy check or rediscovery detected corruption and closed the gate for §3.5 recovery. */
    data class FaultTriggered(
        val attempt: CloudRecoveryAttempt,
        val reason: String,
    ) : CloudTurnRecoveryCoordinatorEvent

    /**
     * Healthy-generation discovery exceeded `HLEN > limit` (§3.3): live observation is explicitly
     * incomplete/paused and old fingerprints were cleared without closing business Turn admission
     * or publishing a truncated/empty candidate set.
     */
    data class ObservationCircuitBreakerOpened(
        val generation: LiveObservationGeneration,
        val candidateCount: Long,
        val limit: Int,
        val observedAtMs: Long,
    ) : CloudTurnRecoveryCoordinatorEvent

    /**
     * Subsequent complete discovery (`HLEN <= limit`) succeeded under the same valid [generation],
     * restoring [CloudLiveObservationStatus.Active] after [ObservationCircuitBreakerOpened].
     */
    data class ObservationCircuitBreakerRecovered(
        val generation: LiveObservationGeneration,
        val candidateAgentIds: Set<AgentId>,
        val observedAtMs: Long,
        val baselineMode: LiveBaselineMode = LiveBaselineMode.Merge,
    ) : CloudTurnRecoveryCoordinatorEvent

    /** Same-generation rediscovery or healthy fingerprint read failed; gate suspended to unverified. */
    data class HealthCheckFailed(
        val generation: LiveObservationGeneration,
        val cause: Throwable,
    ) : CloudTurnRecoveryCoordinatorEvent
}

/**
 * Process-wide guard enforcing at most one active [CloudTurnRecoveryCoordinator] loop per
 * [CloudTurnRecoveryGate] instance (preventing duplicate recovery loops in one process).
 */
private object ActiveTurnRecoveryGateRegistry {
    private val lock = Any()
    private val activeGates = Collections.newSetFromMap(IdentityHashMap<CloudTurnRecoveryGate, Boolean>())

    fun tryAcquire(gate: CloudTurnRecoveryGate): Boolean = synchronized(lock) {
        activeGates.add(gate)
    }

    fun release(gate: CloudTurnRecoveryGate) {
        synchronized(lock) {
            activeGates.remove(gate)
        }
    }
}

/**
 * Single process-shared §3.3 / §3.5 recovery coordination loop managed by
 * [CloudTurnRecoveryStartupContext.scope].
 *
 * Responsibilities and invariants:
 * - Consumes the exact [CloudTurnRecoveryStartupContext] and a required [CloudTurnRecoveryScanOperations]
 *   (such as [CloudRecoveryStore]) without assembling reconciliation actions itself.
 * - Uses raw [CloudTurnRecoveryStartupContext.turnStore], [CloudTurnRecoveryStartupContext.isDraining],
 *   and [CloudTurnRecoveryStartupContext.ensureLifecycleAdmission]; never requests admission from
 *   [CloudTurnRecoveryGate] while the gate is closed.
 * - Enforces one active coordinator loop per [CloudTurnRecoveryGate] (no double loops).
 * - Startup immediately probes `INFO server` `run_id` and drives controlled full recovery via
 *   [CloudTurnRecoveryScanner.scanAndComplete]; never fabricates baselines, evidence, or ready signals.
 * - Distinguishes same-generation disconnect (`LiveBaselineMode.Merge` + atomic `HKEYS` rediscovery)
 *   and healthy-generation `HLEN > 1024` observation circuit-breaker (pauses live observation and
 *   clears old fingerprints without restricting business Turn admission per §3.3) from `run_id`
 *   change, snapshot restore, and companion corruption (`LiveBaselineMode.Replace` full
 *   reconciliation closing all three admission channels per §3.5).
 * - Subscribes to the shared `activeAgentIdInvalidations()` channel and performs process-level
 *   healthy-state activity fingerprint verification at [CloudTurnRecoveryCoordinatorConfig.healthFingerprintIntervalMs]
 *   (initial 500ms), with zero per-agent polling and zero unconditional per-round full rebuilds.
 * - Keeps the gate fail-closed on unknown/corrupted/circuit-breaker/incomplete evidence or superseded
 *   attempts, and respects coroutine cancellation, drain, and resource release.
 */
internal class CloudTurnRecoveryCoordinator(
    private val context: CloudTurnRecoveryStartupContext,
    operations: CloudTurnRecoveryScanOperations,
    private val config: CloudTurnRecoveryCoordinatorConfig = CloudTurnRecoveryCoordinatorConfig(),
    private val onEvent: ((CloudTurnRecoveryCoordinatorEvent) -> Unit)? = null,
) : CoroutineCloseable {
    private val scanner = CloudTurnRecoveryScanner(
        gate = context.gate,
        turnStore = context.turnStore,
        operations = operations,
        pgUnclosedPageSize = config.pgUnclosedPageSize,
        pgHandoffPageSize = config.pgHandoffPageSize,
        maxRetainedCandidates = config.maxRetainedCandidates,
    )

    private val lifecycleLock = Any()
    private val started = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val inFlightAttemptSequence = AtomicLong(0L)
    private val wakeChannel = Channel<Unit>(Channel.CONFLATED)
    private val initialCycle = CompletableDeferred<CloudTurnRecoveryStepOutcome>()
    private val mutableActivityFingerprint = MutableStateFlow<CloudTurnActivityFingerprint?>(null)

    private var coordinatorScope: CoroutineScope? = null
    private var loopJob: Job? = null

    /** Single shared gate driven by this coordinator (sole source of admission readiness). */
    val gate: CloudTurnRecoveryGate
        get() = context.gate

    /** Live observation completeness status synchronized with [gate] (§3.3; never a second admission source). */
    val observationStatus: StateFlow<CloudLiveObservationStatus>
        get() = context.gate.observationStatus

    /** Latest process-level healthy retained-candidate fingerprint; cleared when generation is revoked. */
    val lastActivityFingerprint: StateFlow<CloudTurnActivityFingerprint?> = mutableActivityFingerprint.asStateFlow()

    /**
     * Starts the single recovery coordination loop under a child scope of [CloudTurnRecoveryStartupContext.scope].
     *
     * @throws IllegalStateException if this coordinator is already started or closed, or if another
     *   active coordinator is already bound to [CloudTurnRecoveryStartupContext.gate].
     */
    fun start(): Job = synchronized(lifecycleLock) {
        check(!closed.get()) { "CloudTurnRecoveryCoordinator is closed." }
        check(loopJob == null) { "CloudTurnRecoveryCoordinator is already running." }
        check(ActiveTurnRecoveryGateRegistry.tryAcquire(context.gate)) {
            "CloudTurnRecoveryGate already has an active CloudTurnRecoveryCoordinator."
        }
        try {
            val childScope = context.scope.supervisorChildScope(CoroutineName("cloud-turn-recovery-coordinator"))
            coordinatorScope = childScope
            started.set(true)
            val job = childScope.launch(CoroutineName("cloud-turn-recovery-loop")) {
                runCoordinatorLoop(childScope)
            }
            loopJob = job
            job.invokeOnCompletion {
                ActiveTurnRecoveryGateRegistry.release(context.gate)
            }
            job
        } catch (failure: Throwable) {
            started.set(false)
            coordinatorScope = null
            loopJob = null
            ActiveTurnRecoveryGateRegistry.release(context.gate)
            throw failure
        }
    }

    /**
     * Suspends until the first startup probe and controlled recovery cycle finishes (or the
     * coordinator stops/cancels). Never fabricates a `Ready` or `Reopened` outcome.
     */
    suspend fun awaitInitialCycle(): CloudTurnRecoveryStepOutcome {
        check(started.get()) {
            "CloudTurnRecoveryCoordinator.start() must be called before awaitInitialCycle()."
        }
        return initialCycle.await()
    }

    /** Reports a shared-channel or Redis disconnect to [gate] and wakes immediate verification. */
    fun reportDisconnect(): CloudTurnRecoveryGateState {
        val state = context.gate.reportDisconnect()
        signalWake()
        return state
    }

    /** Wakes the single coordination loop immediately without bypassing [gate]. */
    fun requestImmediateCheck() {
        signalWake()
    }

    /**
     * Cancels and joins the coordinator's child scope, closes internal wake channels, clears cached
     * process-level fingerprint state, and releases the active-gate registration.
     */
    override suspend fun close() {
        val scopeToClose = synchronized(lifecycleLock) {
            closed.set(true)
            coordinatorScope
        }
        wakeChannel.close()
        try {
            scopeToClose?.cancelAndJoin()
        } finally {
            clearActivityFingerprint()
            if (!initialCycle.isCompleted) {
                if (isLifecycleStopped()) {
                    initialCycle.complete(CloudTurnRecoveryStepOutcome.Stopped)
                } else {
                    initialCycle.cancel(CancellationException("CloudTurnRecoveryCoordinator closed."))
                }
            }
            ActiveTurnRecoveryGateRegistry.release(context.gate)
        }
    }

    private suspend fun runCoordinatorLoop(scope: CoroutineScope) {
        val channelObserverJob = scope.launch(CoroutineName("cloud-turn-recovery-channel")) {
            runSharedChannelObserver()
        }
        val gateObserverJob = scope.launch(
            CoroutineName("cloud-turn-recovery-gate-watch"),
            start = CoroutineStart.UNDISPATCHED,
        ) {
            runGateStateObserver()
        }
        try {
            var retryBackoffMs = config.initialRetryBackoffMs
            var consecutiveSuperseded = 0
            while (currentCoroutineContext().isActive && !closed.get() && !isLifecycleStopped()) {
                wakeChannel.tryReceive()
                val outcome = try {
                    executeOneCycle()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: StorageHandoff) {
                    CloudTurnRecoveryStepOutcome.Stopped
                } catch (failure: Exception) {
                    if (isLifecycleStopped() || closed.get()) {
                        CloudTurnRecoveryStepOutcome.Stopped
                    } else {
                        context.gate.reportDisconnect()
                        serverLogger.warn(failure.forDiagnosticLog()) {
                            "Cloud turn recovery coordinator cycle failed; gate stays fail-closed."
                        }
                        CloudTurnRecoveryStepOutcome.CycleFailed(failure)
                    }
                }
                if (!initialCycle.isCompleted) {
                    initialCycle.complete(outcome)
                }
                if (outcome is CloudTurnRecoveryStepOutcome.Stopped || closed.get() || isLifecycleStopped()) {
                    break
                }
                val waitMs = when (outcome) {
                    is CloudTurnRecoveryStepOutcome.Healthy,
                    is CloudTurnRecoveryStepOutcome.Reopened,
                    is CloudTurnRecoveryStepOutcome.ObservationCircuitBreakerOpen,
                    -> {
                        retryBackoffMs = config.initialRetryBackoffMs
                        consecutiveSuperseded = 0
                        if (context.gate.state.value !is CloudTurnRecoveryGateState.Ready) {
                            0L
                        } else {
                            config.healthFingerprintIntervalMs
                        }
                    }
                    is CloudTurnRecoveryStepOutcome.Superseded -> {
                        consecutiveSuperseded += 1
                        if (consecutiveSuperseded <= MaxImmediateSupersededRetries) {
                            0L
                        } else {
                            val backoff = retryBackoffMs
                            retryBackoffMs = nextBackoffMs(retryBackoffMs)
                            backoff
                        }
                    }
                    is CloudTurnRecoveryStepOutcome.GenerationInvalidated -> {
                        consecutiveSuperseded += 1
                        if (consecutiveSuperseded <= MaxImmediateSupersededRetries) {
                            0L
                        } else {
                            val backoff = retryBackoffMs
                            retryBackoffMs = nextBackoffMs(retryBackoffMs)
                            backoff
                        }
                    }
                    is CloudTurnRecoveryStepOutcome.FaultTriggered -> {
                        consecutiveSuperseded = 0
                        0L
                    }
                    is CloudTurnRecoveryStepOutcome.Blocked,
                    is CloudTurnRecoveryStepOutcome.RunIdUnavailable,
                    is CloudTurnRecoveryStepOutcome.RunIdVerificationFailed,
                    is CloudTurnRecoveryStepOutcome.NotRecovering,
                    is CloudTurnRecoveryStepOutcome.CycleFailed,
                    -> {
                        consecutiveSuperseded = 0
                        val backoff = retryBackoffMs
                        retryBackoffMs = nextBackoffMs(retryBackoffMs)
                        backoff
                    }
                    CloudTurnRecoveryStepOutcome.Stopped -> 0L
                }
                if (waitMs > 0L) {
                    val received = withTimeoutOrNull(waitMs) { wakeChannel.receiveCatching() }
                    if (received != null && received.isClosed) {
                        break
                    }
                } else {
                    currentCoroutineContext().ensureActive()
                }
            }
        } finally {
            wakeChannel.close()
            withContext(NonCancellable) {
                channelObserverJob.cancelAndJoin()
                gateObserverJob.cancelAndJoin()
            }
            clearActivityFingerprint()
            if (!initialCycle.isCompleted) {
                if (isLifecycleStopped()) {
                    initialCycle.complete(CloudTurnRecoveryStepOutcome.Stopped)
                } else {
                    initialCycle.cancel(
                        CancellationException("CloudTurnRecoveryCoordinator exited before initial cycle completed."),
                    )
                }
            }
            ActiveTurnRecoveryGateRegistry.release(context.gate)
        }
    }

    private suspend fun executeOneCycle(): CloudTurnRecoveryStepOutcome {
        currentCoroutineContext().ensureActive()
        if (closed.get() || isLifecycleStopped()) {
            return CloudTurnRecoveryStepOutcome.Stopped
        }
        return when (val state = context.gate.state.value) {
            CloudTurnRecoveryGateState.Uninitialized -> {
                clearActivityFingerprint()
                probeAndDispatch(isHealthyTick = false)
            }
            is CloudTurnRecoveryGateState.AwaitingRunIdVerification -> {
                probeAndDispatch(isHealthyTick = false)
            }
            is CloudTurnRecoveryGateState.Recovering -> {
                executeRecoveryAttempt(state.attempt)
            }
            is CloudTurnRecoveryGateState.Ready -> {
                probeAndDispatch(isHealthyTick = true)
            }
        }
    }

    private suspend fun probeAndDispatch(isHealthyTick: Boolean): CloudTurnRecoveryStepOutcome {
        if (closed.get() || isLifecycleStopped()) {
            return CloudTurnRecoveryStepOutcome.Stopped
        }
        return when (val probe = context.gate.probeRunGeneration()) {
            is CloudRunGenerationProbeResult.SameGeneration -> {
                if (isHealthyTick) {
                    verifyHealthyActivityFingerprint(probe.generation)
                } else {
                    performSameGenerationRediscovery(probe.generation, probe.baselineMode)
                }
            }
            is CloudRunGenerationProbeResult.RecoveryRequired -> {
                executeRecoveryAttempt(probe.attempt)
            }
            is CloudRunGenerationProbeResult.RunIdUnavailable -> {
                emitEvent(CloudTurnRecoveryCoordinatorEvent.RunIdUnavailable(probe.closedReason, probe.cause))
                CloudTurnRecoveryStepOutcome.RunIdUnavailable(probe.closedReason, probe.cause)
            }
        }
    }

    private suspend fun performSameGenerationRediscovery(
        generation: LiveObservationGeneration,
        baselineMode: LiveBaselineMode,
    ): CloudTurnRecoveryStepOutcome {
        if (closed.get() || isLifecycleStopped()) {
            return CloudTurnRecoveryStepOutcome.Stopped
        }
        val discovery = try {
            context.turnStore.listRetainedTurnCandidates(config.maxRetainedCandidates)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (closed.get() || isLifecycleStopped()) {
                return CloudTurnRecoveryStepOutcome.Stopped
            }
            context.gate.reportDisconnect()
            emitEvent(CloudTurnRecoveryCoordinatorEvent.HealthCheckFailed(generation, failure))
            serverLogger.warn(failure.forDiagnosticLog()) {
                "Same-generation retained rediscovery failed for generation=${generation.sequence}; gate suspended."
            }
            return CloudTurnRecoveryStepOutcome.CycleFailed(failure)
        }
        return handleDiscoveryUnderGeneration(
            generation = generation,
            discovery = discovery,
            rediscovery = true,
            baselineMode = baselineMode,
        )
    }

    private suspend fun verifyHealthyActivityFingerprint(
        generation: LiveObservationGeneration,
    ): CloudTurnRecoveryStepOutcome {
        if (closed.get() || isLifecycleStopped()) {
            return CloudTurnRecoveryStepOutcome.Stopped
        }
        val discovery = try {
            context.turnStore.listRetainedTurnCandidates(config.maxRetainedCandidates)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (closed.get() || isLifecycleStopped()) {
                return CloudTurnRecoveryStepOutcome.Stopped
            }
            context.gate.reportDisconnect()
            emitEvent(CloudTurnRecoveryCoordinatorEvent.HealthCheckFailed(generation, failure))
            serverLogger.warn(failure.forDiagnosticLog()) {
                "Healthy activity fingerprint check failed for generation=${generation.sequence}; gate suspended."
            }
            return CloudTurnRecoveryStepOutcome.CycleFailed(failure)
        }
        return handleDiscoveryUnderGeneration(
            generation = generation,
            discovery = discovery,
            rediscovery = false,
            baselineMode = LiveBaselineMode.Merge,
        )
    }

    private fun handleDiscoveryUnderGeneration(
        generation: LiveObservationGeneration,
        discovery: LiveRetainedCandidatesResult,
        rediscovery: Boolean,
        baselineMode: LiveBaselineMode,
    ): CloudTurnRecoveryStepOutcome = when (discovery) {
        is LiveRetainedCandidatesResult.Complete -> {
            val wasCircuitBreakerOpen =
                (context.gate.observationStatus.value as? CloudLiveObservationStatus.CircuitBreakerOpen)
                    ?.generation == generation
            if (!context.gate.markObservationComplete(generation)) {
                // Generation was revoked or suspended while the Redis read was in flight.
                clearActivityFingerprint()
                CloudTurnRecoveryStepOutcome.GenerationInvalidated(invalidatedGeneration = generation)
            } else {
                val previous = mutableActivityFingerprint.value?.takeIf { it.generation == generation }
                val next = CloudTurnActivityFingerprint(
                    generation = generation,
                    candidateAgentIds = discovery.agentIds,
                    observedAtMs = discovery.observedAtMs,
                )
                mutableActivityFingerprint.value = next
                when {
                    wasCircuitBreakerOpen -> {
                        serverLogger.info {
                            "Cloud turn live observation circuit-breaker cleared for generation=${generation.sequence}: candidates=${discovery.agentIds.size}."
                        }
                        emitEvent(
                            CloudTurnRecoveryCoordinatorEvent.ObservationCircuitBreakerRecovered(
                                generation = generation,
                                candidateAgentIds = discovery.agentIds,
                                observedAtMs = discovery.observedAtMs,
                                baselineMode = baselineMode,
                            ),
                        )
                    }
                    rediscovery -> {
                        emitEvent(
                            CloudTurnRecoveryCoordinatorEvent.SameGenerationRediscovered(
                                generation = generation,
                                candidateAgentIds = discovery.agentIds,
                                observedAtMs = discovery.observedAtMs,
                                baselineMode = baselineMode,
                            ),
                        )
                    }
                    else -> {
                        val previousIds = if (previous != null && previous.candidateAgentIds != discovery.agentIds) {
                            previous.candidateAgentIds
                        } else {
                            null
                        }
                        emitEvent(
                            CloudTurnRecoveryCoordinatorEvent.HealthFingerprintVerified(
                                fingerprint = next,
                                changed = previousIds != null,
                                previousCandidateAgentIds = previousIds,
                            ),
                        )
                    }
                }
                CloudTurnRecoveryStepOutcome.Healthy(
                    generation = generation,
                    fingerprint = next,
                    baselineMode = baselineMode,
                )
            }
        }
        is LiveRetainedCandidatesResult.CircuitBreakerTripped -> {
            clearActivityFingerprint()
            val alreadyOpen =
                (context.gate.observationStatus.value as? CloudLiveObservationStatus.CircuitBreakerOpen)
                    ?.generation == generation
            if (!context.gate.reportObservationCircuitBreaker(
                    generation = generation,
                    candidateCount = discovery.candidateCount,
                    limit = discovery.limit,
                    observedAtMs = discovery.observedAtMs,
                )
            ) {
                CloudTurnRecoveryStepOutcome.GenerationInvalidated(invalidatedGeneration = generation)
            } else {
                emitEvent(
                    CloudTurnRecoveryCoordinatorEvent.ObservationCircuitBreakerOpened(
                        generation = generation,
                        candidateCount = discovery.candidateCount,
                        limit = discovery.limit,
                        observedAtMs = discovery.observedAtMs,
                    ),
                )
                if (!alreadyOpen) {
                    serverLogger.error {
                        "Cloud turn live observation circuit-breaker opened for generation=${generation.sequence}: " +
                            "candidates=${discovery.candidateCount} > limit=${discovery.limit}; live observation paused while business Turn admission remains open."
                    }
                } else {
                    serverLogger.warn {
                        "Cloud turn live observation circuit-breaker remains open for generation=${generation.sequence}: " +
                            "candidates=${discovery.candidateCount} > limit=${discovery.limit}."
                    }
                }
                CloudTurnRecoveryStepOutcome.ObservationCircuitBreakerOpen(
                    generation = generation,
                    candidateCount = discovery.candidateCount,
                    limit = discovery.limit,
                    observedAtMs = discovery.observedAtMs,
                )
            }
        }
        is LiveRetainedCandidatesResult.Corrupted -> {
            clearActivityFingerprint()
            val attempt = context.gate.reportCompanionCorruption(reason = discovery.reason)
            emitEvent(
                CloudTurnRecoveryCoordinatorEvent.FaultTriggered(
                    attempt = attempt,
                    reason = "retained_index_corrupted",
                ),
            )
            serverLogger.error {
                "Cloud turn live discovery detected corruption (${discovery.reason}); admission closed for §3.5 recovery."
            }
            CloudTurnRecoveryStepOutcome.FaultTriggered(
                attempt = attempt,
                reason = "retained_index_corrupted",
            )
        }
    }

    private suspend fun executeRecoveryAttempt(attempt: CloudRecoveryAttempt): CloudTurnRecoveryStepOutcome {
        clearActivityFingerprint()
        if (closed.get() || isLifecycleStopped()) {
            return CloudTurnRecoveryStepOutcome.Stopped
        }
        val effectiveAttempt = if (attempt.targetRunId == null) {
            when (val probe = context.gate.probeRunGeneration()) {
                is CloudRunGenerationProbeResult.SameGeneration ->
                    return performSameGenerationRediscovery(probe.generation, probe.baselineMode)
                is CloudRunGenerationProbeResult.RecoveryRequired ->
                    probe.attempt
                is CloudRunGenerationProbeResult.RunIdUnavailable -> {
                    emitEvent(CloudTurnRecoveryCoordinatorEvent.RunIdUnavailable(probe.closedReason, probe.cause))
                    return CloudTurnRecoveryStepOutcome.RunIdUnavailable(probe.closedReason, probe.cause)
                }
            }
        } else {
            attempt
        }

        inFlightAttemptSequence.set(effectiveAttempt.sequence)
        // Drain any wake signal emitted by this coordinator's own probe transition before scanning.
        wakeChannel.tryReceive()

        return when (val cycle = scanner.scanAndComplete(effectiveAttempt)) {
            is CloudTurnRecoveryCycleResult.Completed -> handleCompletion(effectiveAttempt, cycle.completion)
            is CloudTurnRecoveryCycleResult.NotCompleted -> handleIncompleteScan(effectiveAttempt, cycle.scan)
        }
    }

    private fun handleCompletion(
        attempt: CloudRecoveryAttempt,
        completion: CloudRecoveryCompletionResult,
    ): CloudTurnRecoveryStepOutcome = when (completion) {
        is CloudRecoveryCompletionResult.Reopened -> {
            // Do not synthesize a retained-set fingerprint from replacement baseline entries;
            // the next healthy fingerprint tick samples authoritative HKEYS watchdog:turn_states.
            clearActivityFingerprint()
            emitEvent(CloudTurnRecoveryCoordinatorEvent.RecoveryReopened(completion.generation, completion.baseline))
            CloudTurnRecoveryStepOutcome.Reopened(completion.generation, completion.baseline)
        }
        is CloudRecoveryCompletionResult.Superseded -> {
            emitEvent(CloudTurnRecoveryCoordinatorEvent.RecoverySuperseded(attempt, completion.currentAttempt))
            CloudTurnRecoveryStepOutcome.Superseded(attempt, completion.currentAttempt)
        }
        CloudRecoveryCompletionResult.NotRecovering -> {
            emitEvent(CloudTurnRecoveryCoordinatorEvent.RecoveryNotActive(attempt))
            CloudTurnRecoveryStepOutcome.NotRecovering(attempt)
        }
        is CloudRecoveryCompletionResult.RunIdUnbound -> {
            emitEvent(CloudTurnRecoveryCoordinatorEvent.RecoveryAttemptUnbound(completion.currentAttempt))
            CloudTurnRecoveryStepOutcome.Superseded(attempt, completion.currentAttempt)
        }
        is CloudRecoveryCompletionResult.Blocked -> {
            emitEvent(
                CloudTurnRecoveryCoordinatorEvent.RecoveryBlocked(
                    attempt = completion.currentAttempt,
                    missingProofs = completion.missingProofs,
                    unresolvedBlockingAgentIds = completion.unresolvedBlockingAgentIds,
                    issues = emptyList(),
                ),
            )
            CloudTurnRecoveryStepOutcome.Blocked(
                attempt = completion.currentAttempt,
                missingProofs = completion.missingProofs,
                unresolvedBlockingAgentIds = completion.unresolvedBlockingAgentIds,
                issues = emptyList(),
            )
        }
        is CloudRecoveryCompletionResult.RunIdVerificationFailed -> {
            emitEvent(
                CloudTurnRecoveryCoordinatorEvent.RunIdVerificationFailed(completion.currentAttempt, completion.cause),
            )
            CloudTurnRecoveryStepOutcome.RunIdVerificationFailed(completion.currentAttempt, completion.cause)
        }
    }

    private fun handleIncompleteScan(
        attempt: CloudRecoveryAttempt,
        scan: CloudTurnRecoveryScanOutcome,
    ): CloudTurnRecoveryStepOutcome = when (scan) {
        is CloudTurnRecoveryScanOutcome.Blocked -> {
            val missingProofs = scan.evidence?.missingProofs ?: emptySet()
            emitEvent(
                CloudTurnRecoveryCoordinatorEvent.RecoveryBlocked(
                    attempt = scan.attempt,
                    missingProofs = missingProofs,
                    unresolvedBlockingAgentIds = scan.unresolvedBlockingAgentIds,
                    issues = scan.issues,
                ),
            )
            CloudTurnRecoveryStepOutcome.Blocked(
                attempt = scan.attempt,
                missingProofs = missingProofs,
                unresolvedBlockingAgentIds = scan.unresolvedBlockingAgentIds,
                issues = scan.issues,
            )
        }
        is CloudTurnRecoveryScanOutcome.Superseded -> {
            emitEvent(CloudTurnRecoveryCoordinatorEvent.RecoverySuperseded(scan.staleAttempt, scan.currentAttempt))
            CloudTurnRecoveryStepOutcome.Superseded(scan.staleAttempt, scan.currentAttempt)
        }
        is CloudTurnRecoveryScanOutcome.AttemptUnbound -> {
            emitEvent(CloudTurnRecoveryCoordinatorEvent.RecoveryAttemptUnbound(scan.attempt))
            CloudTurnRecoveryStepOutcome.Superseded(attempt, scan.attempt)
        }
        is CloudTurnRecoveryScanOutcome.RunIdVerificationFailed -> {
            emitEvent(CloudTurnRecoveryCoordinatorEvent.RunIdVerificationFailed(scan.attempt, scan.cause))
            CloudTurnRecoveryStepOutcome.RunIdVerificationFailed(scan.attempt, scan.cause)
        }
        is CloudTurnRecoveryScanOutcome.ReadyToComplete -> {
            // CloudTurnRecoveryScanner.scanAndComplete handles ReadyToComplete via gate.completeRecovery;
            // defensively stay blocked without fabricating reopening.
            CloudTurnRecoveryStepOutcome.Blocked(
                attempt = attempt,
                missingProofs = emptySet(),
                unresolvedBlockingAgentIds = emptySet(),
                issues = emptyList(),
            )
        }
    }

    /**
     * Passive shared-channel observer on `RedisTurnStoreHandle.activeAgentIdInvalidations()`.
     * Never runs recovery scans or probes itself; forwards reconnect/overflow/disconnect signals
     * into [CloudTurnRecoveryGate.reportDisconnect] and wakes the single coordination loop.
     */
    private suspend fun runSharedChannelObserver() {
        var retryBackoffMs = config.initialRetryBackoffMs
        while (currentCoroutineContext().isActive && !closed.get() && !isLifecycleStopped()) {
            var subscribedOnce = false
            try {
                context.turnStore.activeAgentIdInvalidations()
                    .takeWhile { !closed.get() && !isLifecycleStopped() }
                    .collect { hintedIds ->
                        retryBackoffMs = config.initialRetryBackoffMs
                        if (hintedIds == null) {
                            if (!subscribedOnce) {
                                subscribedOnce = true
                                if (context.gate.state.value is CloudTurnRecoveryGateState.Ready) {
                                    signalWake()
                                }
                            } else {
                                context.gate.reportDisconnect()
                                signalWake()
                            }
                        } else {
                            emitEvent(CloudTurnRecoveryCoordinatorEvent.SharedChannelHintObserved(hintedIds))
                        }
                    }
                if (closed.get() || isLifecycleStopped()) {
                    return
                }
                context.gate.reportDisconnect()
                emitEvent(
                    CloudTurnRecoveryCoordinatorEvent.SharedChannelDisconnected(
                        IllegalStateException("Shared activeAgentIdInvalidations channel ended unexpectedly."),
                    ),
                )
                signalWake()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (closed.get() || isLifecycleStopped()) {
                    return
                }
                context.gate.reportDisconnect()
                emitEvent(CloudTurnRecoveryCoordinatorEvent.SharedChannelDisconnected(failure))
                serverLogger.warn(failure.forDiagnosticLog()) {
                    "Cloud turn recovery shared invalidation channel failed; retrying after ${retryBackoffMs}ms."
                }
                signalWake()
            }
            if (closed.get() || isLifecycleStopped()) {
                return
            }
            delay(retryBackoffMs)
            retryBackoffMs = nextBackoffMs(retryBackoffMs)
        }
    }

    /**
     * Passive observer of [CloudTurnRecoveryGate.state] so external fault triggers
     * (`reportDisconnect`, `reportCompanionCorruption`, `reportSnapshotRestored`,
     * `reportDiscoveryCircuitBreaker`) wake the single loop immediately without waiting for the
     * 500ms healthy interval.
     */
    private suspend fun runGateStateObserver() {
        var previousState: CloudTurnRecoveryGateState? = null
        context.gate.state.collect { state ->
            if (state !is CloudTurnRecoveryGateState.Ready) {
                clearActivityFingerprint()
            }
            val shouldWake = when (state) {
                is CloudTurnRecoveryGateState.Ready,
                CloudTurnRecoveryGateState.Uninitialized,
                -> false
                is CloudTurnRecoveryGateState.AwaitingRunIdVerification ->
                    previousState is CloudTurnRecoveryGateState.Ready
                is CloudTurnRecoveryGateState.Recovering ->
                    previousState is CloudTurnRecoveryGateState.Ready ||
                        state.attempt.sequence > inFlightAttemptSequence.get()
            }
            previousState = state
            if (shouldWake) {
                signalWake()
            }
        }
    }

    private fun isLifecycleStopped(): Boolean {
        if (context.isDraining()) return true
        return try {
            context.ensureLifecycleAdmission()
            false
        } catch (_: BackendStopping) {
            true
        }
    }

    private fun clearActivityFingerprint() {
        mutableActivityFingerprint.value = null
    }

    private fun signalWake() {
        wakeChannel.trySend(Unit)
    }

    private fun nextBackoffMs(currentMs: Long): Long =
        (currentMs * 2L).coerceAtMost(config.maxRetryBackoffMs)

    private fun emitEvent(event: CloudTurnRecoveryCoordinatorEvent) {
        val listener = onEvent ?: return
        try {
            listener(event)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            serverLogger.warn(failure.forDiagnosticLog()) {
                "Cloud turn recovery coordinator event listener failed for ${event::class.simpleName}."
            }
        }
    }
}

/**
 * Binds and starts the process's single [CloudTurnRecoveryCoordinator] for [context] and the
 * caller-supplied [operations] (for example, [CloudRecoveryStore]).
 *
 * When [awaitInitialAttempt] is `true`, suspends until the startup `probeRunGeneration()` and
 * first controlled recovery cycle finish before returning (still never fabricating readiness if
 * blocked). The coordinator's lifetime remains bound to [CloudTurnRecoveryStartupContext.scope].
 */
internal suspend fun bindCloudTurnRecoveryCoordinator(
    context: CloudTurnRecoveryStartupContext,
    operations: CloudTurnRecoveryScanOperations,
    config: CloudTurnRecoveryCoordinatorConfig = CloudTurnRecoveryCoordinatorConfig(),
    onEvent: ((CloudTurnRecoveryCoordinatorEvent) -> Unit)? = null,
    awaitInitialAttempt: Boolean = false,
): CloudTurnRecoveryCoordinator {
    val coordinator = CloudTurnRecoveryCoordinator(
        context = context,
        operations = operations,
        config = config,
        onEvent = onEvent,
    )
    return coordinator.closeOnFailure {
        it.start()
        if (awaitInitialAttempt) {
            it.awaitInitialCycle()
        }
        it
    }
}
