@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.environment.host

import io.github.stream29.kodex.env.protocol.StdioMcpDispatchAdmission
import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.oshai.kotlinlogging.Level
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.backend.http.IpAttemptLimiter
import io.github.stream29.kodex.acp.contract.AcpPromptCommit
import io.github.stream29.kodex.env.protocol.AcpBridgeState
import io.github.stream29.kodex.env.protocol.AcpCallBinding
import io.github.stream29.kodex.env.protocol.AcpCallIdentity
import io.github.stream29.kodex.env.protocol.AcpLocalAcquireMode
import io.github.stream29.kodex.env.protocol.AcpLocalAcquireOutcome
import io.github.stream29.kodex.env.protocol.AcpLocalCancelStatus
import io.github.stream29.kodex.env.protocol.AcpLocalConfigOutcome
import io.github.stream29.kodex.env.protocol.AcpLocalProbeOutcome
import io.github.stream29.kodex.env.protocol.AcpLocalPromptAuthorization
import io.github.stream29.kodex.env.protocol.AcpLocalStageOutcome
import io.github.stream29.kodex.env.protocol.AcpLocalTarget
import io.github.stream29.kodex.env.protocol.AcpRawByteChunk
import io.github.stream29.kodex.env.protocol.MaxAcpLocalOperationTimeoutMillis
import io.github.stream29.kodex.env.protocol.MaxAcpLocalProbeTimeoutMillis
import io.github.stream29.kodex.env.protocol.MaxAcpLocalStagePayloadBytes
import io.github.stream29.kodex.env.protocol.encodeAcpRawChunks
import kotlinx.coroutines.channels.Channel
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.DisconnectReason
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.currentUser
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.MaxReplicaTerminalPullCalls
import io.github.stream29.kodex.env.protocol.MaxReplicaTerminalPullExecutions
import io.github.stream29.kodex.env.protocol.NotDispatchedReason
import io.github.stream29.kodex.env.protocol.RemoteCallState
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Clock
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private val hubLogger = KotlinLogging.logger {}

internal const val DbHeartbeatPersistMinIntervalMillis: Long = 30_000L
internal const val SessionCleanupTimeoutMillis = 2_000L
private const val InFlightHandshakeDrainTimeoutMillis = 5_000L

/**
 * Authoritative external pre-seal gate executed under the pre-seal controller's lock so WebSocket
 * admission and Live publication linearize strictly with pre-seal transitions (`P1-5`).
 */
public interface ExternalPresealGate {
    public val isSealed: Boolean
    public fun <T> withGateLock(block: (sealed: Boolean) -> T): T
    public fun <T> withCommitWindowLock(block: (sealed: Boolean) -> T): T = withGateLock(block)
    public fun tryEnterCommitWindow(): Boolean = !isSealed
    public fun exitCommitWindow() {}
}

public object NoOpPresealGate : ExternalPresealGate {
    public override val isSealed: Boolean = false
    public override fun <T> withGateLock(block: (sealed: Boolean) -> T): T = block(false)
}

internal class InFlightHandshake(parent: Job?) {
    val handshakeJob = Job(parent)
    val done = CompletableDeferred<Unit>()
}

/** One live socket per environment, fenced by both the durable generation and its replica lease. */
public class EnvironmentChannel(
    internal val stateLock: Any,
    internal val onStdioConnected: (EnvironmentId, ConnectionGeneration, (EnvironmentControlFrame.McpStdioConfigSync) -> Boolean) -> Unit,
    internal val onStdioDisconnected: (EnvironmentId) -> Unit,
    internal val onStdioState: (EnvironmentId, EnvironmentControlFrame.McpStdioStatePush) -> Unit,
    internal val admitStdio: (EnvironmentId, StdioMcpDispatchAdmission, EnvironmentOperation) -> Boolean,
    internal val store: EnvironmentStore,
    internal val auth: EnvironmentAuthPort,
    internal val injector: EnvironmentEnvInjector,
    internal val onRevoked: OnEnvironmentRevoked,
    internal val owners: EnvironmentOwnerDirectory,
    public val commands: EnvironmentCommandStore,
    internal val replicaId: String,
    internal val config: EnvironmentHubConfig,
    internal val clock: Clock,
    internal val diagnostics: EnvironmentDiagnostics,
    streams: BoundedByteStreamFactory,
    rateLimiter: IpAttemptLimiter,
    newEnrollmentToken: () -> String,
    internal val timeSource: TimeSource.WithComparableMarks = TimeSource.Monotonic,
    internal val admitAcpPreparation: (suspend (LiveAgentSession, key: String, payload: String, ttlMillis: Long) -> String)? = null,
    internal val onAcpMonitorTick: (suspend (LiveAgentSession) -> Unit)? = null,
    presealGate: ExternalPresealGate = NoOpPresealGate,
    internal val onEnvironmentStateChanged: () -> Unit = {},
    internal val onEnvironmentUnsettled: (String) -> Unit = {},
) {
    public val inventory: EnvironmentInventory = EnvironmentInventory(this, rateLimiter, newEnrollmentToken)
    public val backendInstanceId: BackendInstanceId = auth.backendInstanceId
    public val fileTransfers: FileTransferHub = FileTransferHub(streams, owners, diagnostics)
    private val admissionLocks: ConcurrentHashMap<EnvironmentId, Mutex> = ConcurrentHashMap()
    internal val sessions = SessionRegistry(stateLock, onStdioConnected, onStdioDisconnected, presealGate)
    internal val liveSessions get() = sessions.liveSessions
    internal val relayByteBudget: RelayByteBudget = RelayByteBudget(maxBytes = DefaultControlOutgoingMaxBytes)
    internal val terminalPullCallPermits: Semaphore = Semaphore(MaxReplicaTerminalPullCalls)
    internal val terminalPullExecutionPermits: Semaphore = Semaphore(MaxReplicaTerminalPullExecutions)
    internal val unresolvedPublishReconciliations: MutableMap<EnvironmentId, ConnectionGeneration> = mutableMapOf()
    internal val unconfirmedFenceTokens: MutableMap<String, UnconfirmedHandshakeFence> = mutableMapOf()
    private val activeHandshakeLockTokens: MutableSet<String> = mutableSetOf()
    private val fenceReconcileScope: CoroutineScope = CoroutineScope(SupervisorJob() + store.ioDispatcher)
    private val fenceReconcileJobs: MutableMap<String, Job> = mutableMapOf()
    private var fenceReconcilersClosed: Boolean = false

    @Volatile
    internal var doubleUnknownReconcilePollMillis: Long = HandshakeDoubleUnknownPollIntervalMillis

    @Volatile
    internal var doubleUnknownReconcileMaxMillis: Long = HandshakeDoubleUnknownMaxReconcileMillis

    @Volatile
    internal var backgroundFenceReconcilePollMillis: Long = HandshakeBackgroundFenceReconcilePollMillis

    @Volatile
    internal var onAfterReserveBeforeClaimForTest: (suspend (EnvironmentId) -> Unit)? = null

    internal fun registerUnresolvedPublishReconciliation(id: EnvironmentId, generation: ConnectionGeneration) {
        synchronized(stateLock) {
            unresolvedPublishReconciliations[id] = generation
        }
    }

    internal fun clearUnresolvedPublishReconciliation(id: EnvironmentId, generation: ConnectionGeneration) {
        synchronized(stateLock) {
            if (unresolvedPublishReconciliations[id] == generation) {
                unresolvedPublishReconciliations.remove(id)
            }
        }
    }

    internal fun unresolvedPublishReconciliationGeneration(id: EnvironmentId): ConnectionGeneration? =
        synchronized(stateLock) { unresolvedPublishReconciliations[id] }

    internal fun activePublishReconciliationGeneration(id: EnvironmentId): ConnectionGeneration? =
        synchronized(stateLock) {
            unresolvedPublishReconciliations[id]
                ?: unconfirmedFenceTokens.values.firstOrNull {
                    it.environmentId == id && it.needsPgRollback && !it.pgRollbackDone.get() && it.targetGeneration != null
                }?.targetGeneration
        }

    internal fun markHandshakeLockActive(lockToken: String) {
        synchronized(stateLock) {
            activeHandshakeLockTokens.add(lockToken)
        }
    }

    internal fun markHandshakeLockInactive(lockToken: String) {
        synchronized(stateLock) {
            activeHandshakeLockTokens.remove(lockToken)
        }
    }

    internal fun isHandshakeLockActive(lockToken: String): Boolean = synchronized(stateLock) {
        lockToken in activeHandshakeLockTokens
    }

    internal fun registerUnconfirmedFenceToken(
        environmentId: EnvironmentId,
        lockToken: String,
        targetGeneration: ConnectionGeneration?,
        previousGeneration: ConnectionGeneration?,
        targetOwner: EnvironmentOwner?,
        expectedEnvOwner: ResourceOwner?,
        needsPgRollback: Boolean,
        abortConfirmed: Boolean = false,
        ownerCheckedPostAbort: Boolean = false,
        pendingPromotion: PendingLivePromotion? = null,
    ): UnconfirmedHandshakeFence = synchronized(stateLock) {
        val existing = unconfirmedFenceTokens[lockToken]
        if (existing != null) {
            if (abortConfirmed) existing.abortConfirmed.set(true)
            if (ownerCheckedPostAbort) existing.ownerCheckedPostAbort.set(true)
            if (pendingPromotion != null) existing.pendingPromotion = pendingPromotion
            existing
        } else {
            UnconfirmedHandshakeFence(
                environmentId = environmentId,
                lockToken = lockToken,
                targetGeneration = targetGeneration,
                previousGeneration = previousGeneration,
                targetOwner = targetOwner,
                expectedEnvOwner = expectedEnvOwner,
                needsPgRollback = needsPgRollback,
                abortConfirmed = AtomicBoolean(abortConfirmed),
                ownerCheckedPostAbort = AtomicBoolean(ownerCheckedPostAbort || (!needsPgRollback && targetOwner == null)),
                pgRollbackDone = AtomicBoolean(!needsPgRollback),
                lockReleasedConfirmed = AtomicBoolean(false),
                pendingPromotion = pendingPromotion,
            ).also { unconfirmedFenceTokens[lockToken] = it }
        }
    }

    internal fun snapshotUnconfirmedFenceTokens(): List<UnconfirmedHandshakeFence> = synchronized(stateLock) {
        unconfirmedFenceTokens.values.toList()
    }

    internal fun hasUnconfirmedFenceToken(lockToken: String): Boolean = synchronized(stateLock) {
        lockToken in unconfirmedFenceTokens
    }

    internal fun unconfirmedFenceTokenCount(): Int = synchronized(stateLock) {
        unconfirmedFenceTokens.size
    }

    /**
     * Returns `true` when any process-level unconfirmed handshake fence token still awaits
     * authoritative settlement (abort, post-abort owner/PG recovery, or lock release), independent
     * of local `Publishing` slot or `activeCommitWindows` counts (`P1-5 D2`).
     */
    public fun hasUnconfirmedHandshakeFences(): Boolean = synchronized(stateLock) {
        unconfirmedFenceTokens.isNotEmpty()
    }

    /**
     * Atomically transitions a waiting [PendingLivePromotion] to [PromotionState.Closed] under
     * [stateLock] — the exact same lock that linearizes [SessionRegistry.tryPromotePendingFenceLive].
     * Returns [PromotionState.Promoted] ONLY if [promotion.session] has ALREADY been published as
     * `SessionPhase.Live` in `liveSessions`.
     */
    internal fun closePendingPromotion(promotion: PendingLivePromotion?): PromotionState {
        if (promotion == null) return PromotionState.Closed
        val finalState = synchronized(stateLock) {
            when (promotion.state.get()) {
                PromotionState.Waiting -> {
                    promotion.state.set(PromotionState.Closed)
                    if (promotion.session.phase == SessionPhase.Publishing ||
                        promotion.session.phase == SessionPhase.Staging
                    ) {
                        promotion.session.phase = SessionPhase.Closed
                    }
                    PromotionState.Closed
                }
                PromotionState.Promoted -> PromotionState.Promoted
                PromotionState.Closed -> PromotionState.Closed
            }
        }
        if (finalState == PromotionState.Closed) {
            promotion.outcome.complete(null)
        }
        return finalState
    }

    internal fun removeConfirmedFenceToken(lockToken: String) {
        val removed = synchronized(stateLock) {
            unconfirmedFenceTokens.remove(lockToken)
        }
        closePendingPromotion(removed?.pendingPromotion)
    }

    internal fun launchBackgroundFenceReconciler(
        lockToken: String,
        block: suspend CoroutineScope.() -> Unit,
    ) {
        val jobToStart: Job = synchronized(stateLock) {
            if (fenceReconcilersClosed) return
            val existing = fenceReconcileJobs[lockToken]
            if (existing != null && existing.isActive) return
            val createdJob = fenceReconcileScope.launch(start = CoroutineStart.LAZY) {
                try {
                    block()
                } finally {
                    val self = coroutineContext[Job]
                    synchronized(stateLock) {
                        if (fenceReconcileJobs[lockToken] === self) {
                            fenceReconcileJobs.remove(lockToken)
                        }
                    }
                }
            }
            fenceReconcileJobs[lockToken] = createdJob
            createdJob
        }
        jobToStart.start()
    }

    internal suspend fun cancelFenceReconcilers() {
        val (jobs, pendingPromotions) = synchronized(stateLock) {
            fenceReconcilersClosed = true
            val currentJobs = fenceReconcileJobs.values.toList().also { fenceReconcileJobs.clear() }
            val promotions = unconfirmedFenceTokens.values.mapNotNull { it.pendingPromotion }
            currentJobs to promotions
        }
        for (promotion in pendingPromotions) {
            closePendingPromotion(promotion)
        }
        fenceReconcileScope.cancel()
        withTimeoutOrNull(SessionCleanupTimeoutMillis) {
            for (job in jobs) job.join()
        }
    }

    @Volatile
    public var terminalPullRelay: TerminalOutputPullRelayPort? = null

    public val isAcceptingConnections: Boolean get() = sessions.isAcceptingConnections
    public val isPresealed: Boolean get() = sessions.isPresealed
    public fun closeAdmission(): Unit = sessions.closeAdmission()
    public fun presealAdmission(): Unit = sessions.presealAdmission()
    public fun reopenPresealAdmission(): Unit = sessions.reopenPresealAdmission()

    /** Number of currently published live daemon WebSocket sessions retained for settlement. */
    public fun liveSessionCount(): Int = synchronized(stateLock) {
        liveSessions.values.count { it.phase == SessionPhase.Live }
    }

    /** Number of sessions currently executing post-detach settlement/cleanup outside [stateLock]. */
    public fun detachingSessionCount(): Int = sessions.detachingSessionCount()

    /** Number of in-flight environment/ACP calls awaiting settlement across live sessions. */
    public fun pendingCallCount(): Int = synchronized(stateLock) {
        liveSessions.values.sumOf { live ->
            if (live.closed) {
                0
            } else {
                live.pendingCalls.size +
                    live.acpAcquires.size +
                    live.acpProbes.size +
                    live.acpLocalCalls.size +
                    live.admittingRelayKeys.size
            }
        }
    }

    internal class PublishedSession(
        val previous: LiveAgentSession?,
        val detachedPrevious: DetachedSession?,
        val fencedBeforeCommit: Boolean = false,
    )

    internal enum class PromotionState {
        Waiting,
        Promoted,
        Closed,
    }

    internal class PendingLivePromotion(
        val session: LiveAgentSession,
        val fencedBeforeCommit: Boolean,
        val state: AtomicReference<PromotionState> = AtomicReference(PromotionState.Waiting),
        val outcome: CompletableDeferred<LiveAgentSession?> = CompletableDeferred(),
    )

    internal class UnconfirmedHandshakeFence(
        val environmentId: EnvironmentId,
        val lockToken: String,
        val targetGeneration: ConnectionGeneration?,
        val previousGeneration: ConnectionGeneration?,
        val targetOwner: EnvironmentOwner?,
        val expectedEnvOwner: ResourceOwner?,
        val needsPgRollback: Boolean,
        val abortConfirmed: AtomicBoolean = AtomicBoolean(false),
        val ownerCheckedPostAbort: AtomicBoolean = AtomicBoolean(false),
        val pgRollbackDone: AtomicBoolean = AtomicBoolean(false),
        val lockReleasedConfirmed: AtomicBoolean = AtomicBoolean(false),
        val targetClaimConfirmedWithoutLive: AtomicBoolean = AtomicBoolean(false),
        @Volatile var pendingPromotion: PendingLivePromotion? = null,
        val reconcileMutex: Mutex = Mutex(),
    )

    internal class ReservedPublisher(
        val handshake: InFlightHandshake,
        val session: LiveAgentSession,
        val lockToken: String,
        val previousGeneration: ConnectionGeneration? = null,
        val claimFencedBeforeSend: AtomicBoolean = AtomicBoolean(false),
        val lockAbortedConfirmed: AtomicBoolean = AtomicBoolean(false),
        val settled: CompletableDeferred<Unit> = CompletableDeferred(),
    )

    internal class SessionRegistry(
        val stateLock: Any,
        private val onStdioConnected: (EnvironmentId, ConnectionGeneration, (EnvironmentControlFrame.McpStdioConfigSync) -> Boolean) -> Unit,
        private val onStdioDisconnected: (EnvironmentId) -> Unit,
        private val presealGate: ExternalPresealGate = NoOpPresealGate,
    ) {
        private var acceptingConnections = true
        private var presealed = false
        private var detachingSessions = 0
        private val inFlightHandshakes = linkedSetOf<InFlightHandshake>()
        private val reservedPublishers: MutableMap<EnvironmentId, ReservedPublisher> = mutableMapOf()
        internal val liveSessions: MutableMap<EnvironmentId, LiveAgentSession> = mutableMapOf()

        public val isAcceptingConnections: Boolean get() = synchronized(stateLock) { acceptingConnections }
        public val isPresealed: Boolean
            get() = presealGate.withGateLock { externalSealed ->
                synchronized(stateLock) { presealed || externalSealed }
            }

        public fun detachingSessionCount(): Int = synchronized(stateLock) { detachingSessions }

        internal fun completeDetachSettlement() {
            synchronized(stateLock) {
                detachingSessions = (detachingSessions - 1).coerceAtLeast(0)
            }
        }

        private inline fun <T> withUnifiedAdmissionLock(crossinline block: (externalSealed: Boolean) -> T): T =
            presealGate.withGateLock { externalSealed ->
                synchronized(stateLock) { block(externalSealed) }
            }

        /**
         * Atomically enters a bounded pre-seal commit window for an active unpublished [handshake]
         * (`P1-5`). Rejects immediately once pre-seal is active or pending, or admission is closed.
         */
        internal fun tryBeginCommitWindow(handshake: InFlightHandshake): Boolean =
            withUnifiedAdmissionLock { externalSealed ->
                if (!acceptingConnections || presealed || externalSealed ||
                    !handshake.handshakeJob.isActive || handshake !in inFlightHandshakes
                ) {
                    return@withUnifiedAdmissionLock false
                }
                presealGate.tryEnterCommitWindow()
            }

        internal fun endCommitWindow() {
            presealGate.exitCommitWindow()
        }

        /**
         * Synchronous non-suspending gate executed inside PG `registerHandshakeAttempt` right
         * before JDBC `COMMIT` by a caller already holding an active commit window (`P1-5`).
         * Uses [withUnifiedAdmissionLock] (`sealedFlag || presealPending`) so a racing pre-seal
         * aborts PG cleanly BEFORE `COMMIT` with zero visible generation bump.
         */
        internal fun canCommitInWindow(handshake: InFlightHandshake): Boolean =
            withUnifiedAdmissionLock { externalSealed ->
                acceptingConnections &&
                    !presealed &&
                    !externalSealed &&
                    handshake.handshakeJob.isActive &&
                    handshake in inFlightHandshakes
            }

        internal fun beginHandshakeAdmission(parent: Job?): InFlightHandshake? =
            withUnifiedAdmissionLock { externalSealed ->
                if (!acceptingConnections || presealed || externalSealed) return@withUnifiedAdmissionLock null
                InFlightHandshake(parent).also { inFlightHandshakes.add(it) }
            }

        /**
         * Unified pre-seal admission check BEFORE PG `registerHandshake()` or BEFORE Live
         * publication (`P1-5`). Neither first-time nor replacement handshakes may cross pre-seal.
         */
        internal fun canProceedUnpublished(handshake: InFlightHandshake): Boolean =
            withUnifiedAdmissionLock { externalSealed ->
                acceptingConnections &&
                    !presealed &&
                    !externalSealed &&
                    handshake.handshakeJob.isActive &&
                    handshake in inFlightHandshakes
            }

        // A lease can be visible to local callers before the claim response comes back.
        internal fun stageSession(session: LiveAgentSession): Boolean =
            withUnifiedAdmissionLock { externalSealed ->
                if (!acceptingConnections || presealed || externalSealed) return@withUnifiedAdmissionLock false
                check(session.phase == SessionPhase.Staging && session.environmentId !in liveSessions)
                liveSessions[session.environmentId] = session
                true
            }

        /** Stages a connection under the unified pre-seal gate; always rejects if sealed. */
        internal fun stageSession(handshake: InFlightHandshake, session: LiveAgentSession): Boolean =
            withUnifiedAdmissionLock { externalSealed ->
                if (!acceptingConnections || presealed || externalSealed ||
                    !handshake.handshakeJob.isActive || handshake !in inFlightHandshakes
                ) {
                    return@withUnifiedAdmissionLock false
                }
                check(session.phase == SessionPhase.Staging && session.environmentId !in liveSessions)
                liveSessions[session.environmentId] = session
                true
            }

        /**
         * Publishes a staged session to [SessionPhase.Live] under the unified pre-seal
         * gate (`P1-5`): strictly linearizable with `AdmissionPresealController.sealedFlag`.
         */
        internal fun tryPublishAdmittedSession(handshake: InFlightHandshake, session: LiveAgentSession): Boolean =
            withUnifiedAdmissionLock { externalSealed ->
                if (!acceptingConnections || presealed || externalSealed || !handshake.handshakeJob.isActive ||
                    session.phase != SessionPhase.Staging || liveSessions[session.environmentId] !== session
                ) return@withUnifiedAdmissionLock false
                if (!inFlightHandshakes.remove(handshake)) return@withUnifiedAdmissionLock false
                session.phase = SessionPhase.Live
                onStdioConnected(session.environmentId, session.generation, session.outgoing::enqueueConfigSync)
                true
            }

        /**
         * Atomically reserves a non-preemptible local publication slot (`SessionPhase.Publishing`)
         * with its distributed [lockToken] strictly BEFORE `owners.claimWithHandshakeLock` (`P1-5 B/D2`):
         * - Uses [withUnifiedAdmissionLock] (`phase == Open` ONLY): zero new reservations may enter
         *   once `PresealPending` or `Sealed` begins.
         * - Records `(handshake, created, lockToken, claimFencedBeforeSend, lockAbortedConfirmed, settled)`
         *   in [reservedPublishers] so commit-window drain timeout can locally fence unsent claims
         *   and transition the Redis lock `active:<token>` -> `aborted:<token>` before `Sealed`,
         *   while an authoritatively confirmed Redis claim finishes pure in-memory [commitReservedLive].
         */
        internal fun tryReservePublishInCommitWindow(
            handshake: InFlightHandshake,
            created: LiveAgentSession,
            lockToken: String,
            previousGeneration: ConnectionGeneration? = null,
        ): ReservedPublisher? = withUnifiedAdmissionLock { externalSealed ->
            if (!acceptingConnections || presealed || externalSealed ||
                !handshake.handshakeJob.isActive ||
                created.phase != SessionPhase.Staging ||
                handshake !in inFlightHandshakes ||
                created.environmentId in reservedPublishers
            ) {
                return@withUnifiedAdmissionLock null
            }
            if (!inFlightHandshakes.remove(handshake)) return@withUnifiedAdmissionLock null
            created.phase = SessionPhase.Publishing
            ReservedPublisher(handshake, created, lockToken, previousGeneration).also {
                reservedPublishers[created.environmentId] = it
            }
        }

        internal fun snapshotReservedPublishers(): List<ReservedPublisher> = synchronized(stateLock) {
            reservedPublishers.values.toList()
        }

        internal fun markReservedLockAborted(lockToken: String) {
            synchronized(stateLock) {
                reservedPublishers.values.firstOrNull { it.lockToken == lockToken }?.lockAbortedConfirmed?.set(true)
            }
        }

        /**
         * Pure in-memory, non-failing, non-cancellable Live publication of a session previously
         * reserved via [tryReservePublishInCommitWindow], invoked ONLY after Redis
         * `claimWithHandshakeLock` explicitly returns `true` or authoritative read-back confirms
         * `owner == targetOwner` (`P1-5 B/D2`). Detaches local `previous` ONLY here.
         */
        internal fun commitReservedLive(
            created: LiveAgentSession,
            authoritativeRedisClaimConfirmed: Boolean,
        ): PublishedSession {
            require(authoritativeRedisClaimConfirmed) {
                "Cannot promote reserved Publishing session without authoritative Redis claim confirmation."
            }
            return synchronized(stateLock) {
                val reserved = reservedPublishers[created.environmentId]
                check(reserved != null && reserved.session === created && created.phase == SessionPhase.Publishing) {
                    "Expected reserved Publishing session for ${created.environmentId}/${created.generation}."
                }
                val fencedBeforeCommit = reserved.claimFencedBeforeSend.get()
                reservedPublishers.remove(created.environmentId)
                val previous = liveSessions[created.environmentId]
                val detachedPrevious = if (previous != null && !previous.closed) {
                    detachLocked(
                        live = previous,
                        disconnect = EnvironmentDisconnect(DisconnectReason.GenerationSuperseded),
                        requireCurrent = false,
                    )
                } else {
                    null
                }
                liveSessions[created.environmentId] = created
                created.phase = SessionPhase.Live
                onStdioConnected(created.environmentId, created.generation, created.outgoing::enqueueConfigSync)
                PublishedSession(
                    previous = previous,
                    detachedPrevious = detachedPrevious,
                    fencedBeforeCommit = fencedBeforeCommit,
                )
            }
        }

        /**
         * Detaches a reserved `Publishing` slot from [reservedPublishers] while keeping
         * [created.phase] in [SessionPhase.Publishing] so the background fence reconciler can
         * still promote the live socket to [SessionPhase.Live] if Redis later confirms `Found(targetOwner)`
         * (`P1-5 B`). Returns whether this reservation had been locally fenced before commit.
         */
        internal fun detachReservedPublishForFencePromotion(created: LiveAgentSession): Boolean =
            synchronized(stateLock) {
                val reserved = reservedPublishers[created.environmentId]
                val fenced = if (reserved != null && reserved.session === created) {
                    reservedPublishers.remove(created.environmentId)
                    reserved.claimFencedBeforeSend.get()
                } else {
                    false
                }
                fenced
            }

        /**
         * Atomically transitions [promotion] from [PromotionState.Waiting] to [PromotionState.Promoted]
         * AND publishes `promotion.session` (`SessionPhase.Publishing` -> `SessionPhase.Live`) inside a
         * single [stateLock] critical section (`P1-5 B`). Returns `null` if the parked socket already
         * closed/cancelled before promotion, forcing the caller onto Scheme B without ever detaching
         * an unpublished session or releasing Redis `targetOwner`.
         */
        internal fun tryPromotePendingFenceLive(
            promotion: PendingLivePromotion,
            authoritativeRedisClaimConfirmed: Boolean,
        ): PublishedSession? {
            require(authoritativeRedisClaimConfirmed) {
                "Cannot promote fence session without authoritative Redis claim confirmation."
            }
            val published = synchronized(stateLock) {
                if (promotion.state.get() != PromotionState.Waiting) {
                    return@synchronized null
                }
                val created = promotion.session
                if (created.closed || created.phase != SessionPhase.Publishing) {
                    promotion.state.set(PromotionState.Closed)
                    return@synchronized null
                }
                val previous = liveSessions[created.environmentId]
                val detachedPrevious = if (previous != null && !previous.closed && previous !== created) {
                    detachLocked(
                        live = previous,
                        disconnect = EnvironmentDisconnect(DisconnectReason.GenerationSuperseded),
                        requireCurrent = false,
                    )
                } else {
                    null
                }
                liveSessions[created.environmentId] = created
                created.phase = SessionPhase.Live
                promotion.state.set(PromotionState.Promoted)
                onStdioConnected(created.environmentId, created.generation, created.outgoing::enqueueConfigSync)
                PublishedSession(
                    previous = previous,
                    detachedPrevious = detachedPrevious,
                    fencedBeforeCommit = promotion.fencedBeforeCommit,
                )
            }
            if (published == null) {
                promotion.outcome.complete(null)
            }
            return published
        }

        /**
         * Releases a local publish reservation when `claimWithHandshakeLock` returned `false`,
         * was locally fenced before send, or reconciled as non-owner/unconfirmable, leaving any
         * existing local `previous` session completely untouched (`P1-5 B/D2`).
         */
        internal fun abortReservedPublish(created: LiveAgentSession, completeSettled: Boolean = true) {
            synchronized(stateLock) {
                val reserved = reservedPublishers[created.environmentId]
                if (reserved != null && reserved.session === created) {
                    reservedPublishers.remove(created.environmentId)
                    if (completeSettled) {
                        reserved.settled.complete(Unit)
                    }
                }
                if (created.phase == SessionPhase.Publishing || created.phase == SessionPhase.Staging) {
                    created.phase = SessionPhase.Closed
                }
            }
        }

        internal fun finishHandshakeAdmission(handshake: InFlightHandshake) {
            synchronized(stateLock) {
                inFlightHandshakes.remove(handshake)
                val iterator = reservedPublishers.entries.iterator()
                while (iterator.hasNext()) {
                    val entry = iterator.next()
                    if (entry.value.handshake === handshake) {
                        entry.value.settled.complete(Unit)
                        iterator.remove()
                    }
                }
            }
            handshake.handshakeJob.cancel()
            handshake.done.complete(Unit)
        }

        /**
         * Pre-seal new WebSocket handshakes without flipping [isAcceptingConnections] into normal drain.
         * Cancels ALL unpublished handshakes (both first-time and replacement) immediately so no
         * handshake can publish a new Live session after pre-seal (`P1-5`).
         */
        public fun presealAdmission() {
            val toCancel = withUnifiedAdmissionLock { _ ->
                presealed = true
                inFlightHandshakes.toList()
            }
            for (handshake in toCancel) handshake.handshakeJob.cancel()
        }

        /** Re-opens WebSocket handshake admission after an authorized reversible pre-seal revoke. */
        public fun reopenPresealAdmission() {
            withUnifiedAdmissionLock { externalSealed ->
                if (acceptingConnections && !externalSealed) {
                    presealed = false
                }
            }
        }

        /** Stop accepting sockets without interrupting work on already published connections. */
        public fun closeAdmission() {
            val handshakes = synchronized(stateLock) {
                acceptingConnections = false
                inFlightHandshakes.toList()
            }
            for (handshake in handshakes) handshake.handshakeJob.cancel()
        }

        fun detach(
            live: LiveAgentSession, disconnect: EnvironmentDisconnect, requireCurrent: Boolean = false,
        ): DetachedSession? = synchronized(stateLock) {
            detachLocked(live, disconnect, requireCurrent)
        }

        private fun detachLocked(
            live: LiveAgentSession, disconnect: EnvironmentDisconnect, requireCurrent: Boolean,
        ): DetachedSession? {
            if (live.closed || (requireCurrent && liveSessions[live.environmentId] !== live)) return null
            val diagnostic = disconnect.describe(live.environmentId, live.generation)
            val wasLive = live.phase == SessionPhase.Live
            live.disconnect = disconnect
            live.phase = SessionPhase.Closed
            val unsentCallIds = live.outgoing.closeAndCollectUnsentCallIds()
            if (liveSessions[live.environmentId] === live) {
                liveSessions.remove(live.environmentId)
                if (wasLive) onStdioDisconnected(live.environmentId)
            }
            val acpAcquires = live.acpAcquires.values.toList()
            live.acpAcquires.clear()
            val acpProbes = live.acpProbes.values.toList()
            live.acpProbes.clear()
            val acpLocalCalls = live.acpLocalCalls.values.toList()
            live.acpLocalCalls.clear()
            live.acpMonitorWakeup.close()
            val notSent = RemoteCallState.FailedNotDispatched(NotDispatchedReason.EnvironmentOffline, diagnostic)
            val unknown = RemoteCallState.FailedDisconnectedUnknownOutcome(live.generation, disconnect.reason, diagnostic)
            val relayFailures = mutableListOf<Pair<String, RemoteCallState>>()
            for (key in live.admittingRelayKeys) relayFailures.add(key to notSent)
            live.admittingRelayKeys.clear()
            val failedHandles = live.pendingCalls.map { (callId, handle) ->
                handle.unsentOnDetach = callId in unsentCallIds
                val failedState = if (handle.unsentOnDetach) notSent else unknown
                handle.relayKey?.let { relayFailures.add(it to failedState) }
                handle to failedState
            }
            live.pendingCalls.clear()
            detachingSessions++
            return DetachedSession(
                failedHandles,
                if (disconnect.reason == DisconnectReason.GenerationSuperseded) emptyList() else relayFailures,
                acpAcquires,
                acpProbes,
                acpLocalCalls,
            )
        }

        suspend fun drain(detach: suspend (LiveAgentSession) -> Unit) {
            val (sessions, handshakes, reservedEntries) = synchronized(stateLock) {
                acceptingConnections = false
                Triple(
                    liveSessions.values.toList(),
                    inFlightHandshakes.toList(),
                    reservedPublishers.values.toList(),
                )
            }
            for (handshake in handshakes) handshake.handshakeJob.cancel()
            for (live in sessions) detach(live)
            val allHandshakes = handshakes + reservedEntries.map { it.handshake }
            val drained = withTimeoutOrNull(InFlightHandshakeDrainTimeoutMillis) {
                for (handshake in allHandshakes) handshake.done.await()
            }
            if (drained == null) hubLogger.warn {
                "Timed out draining ${allHandshakes.count { !it.done.isCompleted }} environment handshakes."
            }
            for (reserved in reservedEntries) {
                if (reserved.session.phase == SessionPhase.Live) {
                    detach(reserved.session)
                }
            }
        }
    }

    internal fun liveSession(id: EnvironmentId): LiveAgentSession? = synchronized(stateLock) { liveSessions[id] }

    public fun currentLiveSession(id: EnvironmentId): LiveAgentSession? = synchronized(stateLock) {
        liveSessions[id]?.takeIf { it.phase == SessionPhase.Live }
    }

    @Volatile
    internal var callDiagnosticObserverForTest: ((Level, String) -> Unit)? = null

    internal inline fun logCallLifecycleDebug(logger: KLogger, crossinline message: () -> String) {
        val observer = callDiagnosticObserverForTest
        if (observer != null) {
            val text = message()
            observer(Level.DEBUG, text)
            logger.debug { text }
        } else {
            logger.debug { message() }
        }
    }

    internal inline fun logCallResultDropWarn(logger: KLogger, crossinline message: () -> String) {
        val observer = callDiagnosticObserverForTest
        if (observer != null) {
            val text = message()
            observer(Level.WARN, text)
            logger.warn { text }
        } else {
            logger.warn { message() }
        }
    }

    @Volatile
    public var onAcpEnvironmentDisconnected: (suspend (environmentId: String, generation: Long) -> Unit)? = null

    @Volatile
    public var onAcpTerminated: ((EnvironmentId, Long, String) -> Unit)? = null

    public fun requestAcpTermination(id: EnvironmentId, generation: ConnectionGeneration, bridgeId: String) {
        val live = synchronized(stateLock) {
            liveSessions[id]?.takeIf { it.phase == SessionPhase.Live && it.generation == generation }
        } ?: return
        live.outgoing.enqueueAcpClose(bridgeId)
    }

    internal fun acceptAcpState(live: LiveAgentSession, frame: EnvironmentControlFrame.AcpBridgeStatePush) {
        if (frame.generation != live.generation) return
        if (frame.state === AcpBridgeState.Terminated) {
            onAcpTerminated?.invoke(live.environmentId, frame.generation.value, frame.bridgeId)
        }
    }

    /** Sends an independent, short-lived, credential-free config probe to the Daemon. */
    public suspend fun probeAcpLocal(
        live: LiveAgentSession,
        probeId: String,
        command: String,
        args: List<String>,
        cwd: String,
        timeoutMs: Long = MaxAcpLocalProbeTimeoutMillis,
    ): AcpLocalProbeOutcome {
        val boundedTimeout = timeoutMs.coerceIn(1L, MaxAcpLocalProbeTimeoutMillis)
        val frame = EnvironmentControlFrame.AcpLocalProbe(
            generation = live.generation,
            probeId = probeId,
            command = command,
            args = args,
            cwd = cwd,
            timeoutMillis = boundedTimeout,
        )
        val frameBytes = estimateControlFrameBytes(frame)
        var registered: PendingAcpProbe? = null
        while (registered == null) {
            val precheck = synchronized(stateLock) {
                when {
                    live.phase != SessionPhase.Live || liveSessions[live.environmentId] !== live ->
                        AcpLocalProbeOutcome.Disconnected
                    probeId in live.acpProbes -> AcpLocalProbeOutcome.Failed("duplicate", "Duplicate ACP probe ID.")
                    else -> null
                }
            }
            if (precheck != null) return precheck
            if (!live.outgoing.awaitControlCapacity(frameBytes)) return AcpLocalProbeOutcome.Disconnected
            currentCoroutineContext().ensureActive()
            val rejected = synchronized(stateLock) {
                when {
                    live.phase != SessionPhase.Live || liveSessions[live.environmentId] !== live ->
                        AcpLocalProbeOutcome.Disconnected
                    probeId in live.acpProbes -> AcpLocalProbeOutcome.Failed("duplicate", "Duplicate ACP probe ID.")
                    else -> when (live.outgoing.tryEnqueueControl(frame, frameBytes)) {
                        ControlEnqueueResult.Enqueued -> {
                            registered = PendingAcpProbe(live, probeId).also { live.acpProbes[probeId] = it }
                            null
                        }
                        ControlEnqueueResult.Closed -> AcpLocalProbeOutcome.Disconnected
                        ControlEnqueueResult.NeedSpace -> null
                    }
                }
            }
            if (rejected != null) return rejected
        }
        val pending = checkNotNull(registered)
        onEnvironmentStateChanged()
        return try {
            withTimeoutOrNull(boundedTimeout) { pending.deferred.await() } ?: AcpLocalProbeOutcome.TimedOut
        } catch (cancel: CancellationException) {
            withContext(NonCancellable) {
                val removed = synchronized(stateLock) {
                    if (live.acpProbes[probeId] === pending) {
                        live.acpProbes.remove(probeId)
                        live.outgoing.removeUnsentAcpProbe(probeId)
                        true
                    } else {
                        false
                    }
                }
                if (removed) onEnvironmentStateChanged()
            }
            throw cancel
        } finally {
            val removed = synchronized(stateLock) {
                live.acpProbes.remove(probeId, pending)
            }
            if (removed) onEnvironmentStateChanged()
        }
    }

    internal fun acceptAcpProbeResult(
        live: LiveAgentSession,
        frame: EnvironmentControlFrame.AcpLocalProbeResult,
    ) {
        val pending = synchronized(stateLock) {
            if (live.phase != SessionPhase.Live || liveSessions[live.environmentId] !== live ||
                live.generation != frame.generation
            ) return@synchronized null
            live.acpProbes.remove(frame.probeId)
        } ?: return
        onEnvironmentStateChanged()
        pending.deferred.complete(frame.outcome)
    }

    private suspend fun notifyAcpDisconnected(live: LiveAgentSession) {
        onAcpEnvironmentDisconnected?.invoke(live.environmentId.value, live.generation.value)
    }

    public fun admissionLockFor(environmentId: EnvironmentId): Mutex =
        admissionLocks.computeIfAbsent(environmentId) { Mutex() }

    public suspend fun boundOwner(environmentId: EnvironmentId): EnvironmentOwner? {
        val caller = currentUser()
        val owner = owners.current(environmentId)?.takeIf { it.permits(caller) } ?: return null
        val registered = withContext(store.ioDispatcher) { store.bindEnvironment(caller, environmentId) }
        return owner.takeIf { registered?.owner == it.envOwner }
    }

    public suspend fun activeGeneration(environmentId: EnvironmentId): ConnectionGeneration? =
        boundOwner(environmentId)?.generation

    public suspend fun isCurrentDirectoryOwner(id: EnvironmentId, generation: ConnectionGeneration): Boolean =
        withContext(store.ioDispatcher) { store.isCurrentGeneration(id, generation) } && activeGeneration(id) == generation

    public suspend fun kodexHome(environmentId: EnvironmentId): String? = boundOwner(environmentId)?.kodexHome

    public suspend fun dispatchCall(
        environmentId: EnvironmentId,
        operation: EnvironmentOperation,
        agentId: AgentId? = null,
        callId: ExecutionCallId? = null,
        invocationId: String? = null,
        stdioAdmission: StdioMcpDispatchAdmission? = null,
        expectedGeneration: ConnectionGeneration? = null,
    ): RemoteCallState = executeDispatchCall(
        environmentId = environmentId,
        operation = operation,
        agentId = agentId,
        callId = callId,
        invocationId = invocationId,
        exactSession = null,
        stdioAdmission = stdioAdmission,
        expectedGeneration = expectedGeneration,
    )

    /**
     * Bounded periodic PG re-verification for active daemon connections: detaches any live socket
     * whose environment or daemon token was revoked out-of-band (e.g. via admin CLI `env revoke`
     * or `token revoke`).
     */
    public suspend fun reverifyActiveConnections() {
        val snapshot = synchronized(stateLock) { liveSessions.values.filter { !it.closed }.toList() }
        if (snapshot.isEmpty()) return
        val checks = snapshot.map { ActiveConnectionAuthCheck(it.environmentId, it.tokenId) }
        val revoked = withContext(store.ioDispatcher) { auth.findRevokedConnections(checks) }
        if (revoked.isEmpty()) return
        for (live in snapshot) {
            if (ActiveConnectionAuthCheck(live.environmentId, live.tokenId) in revoked) {
                detachSession(
                    live,
                    DisconnectReason.EnvironmentRevoked,
                    requireCurrent = true,
                    revokeAllEnvironmentCredentials = true,
                )
            }
        }
    }

    public suspend fun disconnectRevokedToken(tokenId: String) {
        val snapshot = synchronized(stateLock) { liveSessions.values.filter { !it.closed && it.tokenId == tokenId } }
        for (live in snapshot) {
            detachSession(
                live,
                DisconnectReason.EnvironmentRevoked,
                requireCurrent = true,
                revokeAllEnvironmentCredentials = true,
            )
        }
        if (snapshot.isNotEmpty()) inventory.refreshEnvironments()
    }

    public suspend fun closeAll() {
        withContext(NonCancellable) {
            try {
                sessions.drain { detachSession(it, DisconnectReason.SocketClosed) }
            } finally {
                cancelFenceReconcilers()
            }
        }
    }

    /** Acquires or reuses one Daemon-owned per-Agent ACP attachment on this exact live socket. */
    @OptIn(ExperimentalCoroutinesApi::class)
    public suspend fun acquireAcpLocal(
        live: LiveAgentSession,
        target: AcpLocalTarget,
        mode: AcpLocalAcquireMode,
    ): AcpLocalAcquireOutcome {
        val call = target.call
        val frame = EnvironmentControlFrame.AcpLocalAcquire(target, mode)
        val frameBytes = estimateControlFrameBytes(frame)
        var registered: PendingAcpAcquire? = null
        while (registered == null) {
            val precheck = synchronized(stateLock) {
                when {
                    live.phase != SessionPhase.Live || liveSessions[live.environmentId] !== live ||
                        live.generation != call.generation || call.environmentId != live.environmentId ->
                        AcpLocalAcquireOutcome.Disconnected
                    call.callId in live.acpAcquires -> AcpLocalAcquireOutcome.Stale
                    else -> null
                }
            }
            if (precheck != null) return precheck
            if (!live.outgoing.awaitControlCapacity(frameBytes)) return AcpLocalAcquireOutcome.Disconnected
            if (boundOwner(live.environmentId) != live.owner(replicaId)) return AcpLocalAcquireOutcome.Disconnected
            currentCoroutineContext().ensureActive()
            val rejected = synchronized(stateLock) {
                when {
                    live.phase != SessionPhase.Live || liveSessions[live.environmentId] !== live ||
                        live.generation != call.generation || call.environmentId != live.environmentId ->
                        AcpLocalAcquireOutcome.Disconnected
                    call.callId in live.acpAcquires -> AcpLocalAcquireOutcome.Stale
                    else -> when (live.outgoing.tryEnqueueControl(frame, frameBytes)) {
                        ControlEnqueueResult.Enqueued -> {
                            registered = PendingAcpAcquire(live, call).also { live.acpAcquires[call.callId] = it }
                            null
                        }
                        ControlEnqueueResult.Closed -> AcpLocalAcquireOutcome.Disconnected
                        ControlEnqueueResult.NeedSpace -> null
                    }
                }
            }
            if (rejected != null) return rejected
        }
        val pending = checkNotNull(registered)
        onEnvironmentStateChanged()
        return try {
            pending.deferred.await()
        } catch (cancel: CancellationException) {
            withContext(NonCancellable) {
                var attachmentGeneration: Long? = null
                var removedAcquire = false
                val shouldRelease = synchronized(stateLock) {
                    if (live.acpAcquires[call.callId] === pending) {
                        live.acpAcquires.remove(call.callId)
                        removedAcquire = true
                        val unsent = live.outgoing.removeUnsentAcpAcquire(call.callId)
                        !unsent && !live.closed
                    } else if (pending.deferred.isCompleted && !pending.deferred.isCancelled && !live.closed) {
                        val acquired = pending.deferred.getCompleted() as? AcpLocalAcquireOutcome.Acquired
                        if (acquired != null) {
                            attachmentGeneration = acquired.binding.attachmentGeneration
                            true
                        } else {
                            false
                        }
                    } else {
                        false
                    }
                }
                if (removedAcquire) onEnvironmentStateChanged()
                if (shouldRelease) {
                    live.outgoing.enqueuePriorityControl(
                        EnvironmentControlFrame.AcpLocalRelease(
                            call = call,
                            attachmentGeneration = attachmentGeneration,
                            retireAfterUse = false,
                        ),
                    )
                }
            }
            throw cancel
        }
    }

    /** Sends a non-blocking priority release or retire-after-use notice for one local ACP call. */
    public fun releaseAcpLocal(
        live: LiveAgentSession,
        call: AcpCallIdentity,
        attachmentGeneration: Long? = null,
        retireAfterUse: Boolean = false,
    ): Boolean {
        val current = synchronized(stateLock) {
            if (live.phase != SessionPhase.Live || liveSessions[live.environmentId] !== live ||
                live.generation != call.generation || call.environmentId != live.environmentId
            ) {
                return@synchronized false
            }
            true
        }
        if (!current) return false
        val removed = synchronized(stateLock) {
            val existing = live.acpLocalCalls[call.callId] ?: return@synchronized null
            if (existing.binding.call != call) return@synchronized null
            if (attachmentGeneration != null && existing.binding.attachmentGeneration != attachmentGeneration) {
                return@synchronized null
            }
            live.acpLocalCalls.remove(call.callId)
        }
        if (removed != null) {
            closeLocalCallHandle(removed)
            onEnvironmentStateChanged()
        }
        return live.outgoing.enqueuePriorityControl(
            EnvironmentControlFrame.AcpLocalRelease(call, attachmentGeneration, retireAfterUse),
        )
    }

    internal fun acceptAcpAcquireResult(
        live: LiveAgentSession,
        frame: EnvironmentControlFrame.AcpLocalAcquireResult,
    ) {
        val pending = synchronized(stateLock) {
            if (live.phase != SessionPhase.Live || liveSessions[live.environmentId] !== live ||
                live.generation != frame.call.generation
            ) {
                return@synchronized null
            }
            val current = live.acpAcquires[frame.call.callId] ?: return@synchronized null
            if (current.ownerSession !== live || current.call != frame.call) return@synchronized null
            live.acpAcquires.remove(frame.call.callId)
            current
        }
        if (pending == null) {
            hubLogger.warn {
                "Dropping unmatched AcpLocalAcquireResult on '${live.environmentId.safeDiagnosticId()}' " +
                    "generation=${live.generation.value} callId=${frame.call.callId.safeDiagnosticId()}"
            }
            return
        }
        onEnvironmentStateChanged()
        pending.deferred.complete(frame.outcome)
    }

    /** Registers one bound local ACP call to receive ordered event chunks without blocking the WS reader. */
    public fun registerAcpLocalCall(
        live: LiveAgentSession,
        binding: AcpCallBinding,
    ): Channel<EnvironmentControlFrame.AcpLocalEventChunk>? {
        var added = false
        val channel = synchronized(stateLock) {
            if (live.phase != SessionPhase.Live || liveSessions[live.environmentId] !== live ||
                live.generation != binding.call.generation || binding.call.environmentId != live.environmentId
            ) {
                return@synchronized null
            }
            val existing = live.acpLocalCalls[binding.call.callId]
            if (existing != null) {
                return@synchronized if (existing.binding == binding) existing.events else null
            }
            added = true
            LocalAcpCallHandle(live, binding).also { live.acpLocalCalls[binding.call.callId] = it }.events
        }
        if (added) onEnvironmentStateChanged()
        return channel
    }

    /** Unregisters and settles any remaining waiters for one local ACP call. */
    public fun unregisterAcpLocalCall(
        live: LiveAgentSession,
        callId: ExecutionCallId,
        attachmentGeneration: Long,
    ) {
        val removed = synchronized(stateLock) {
            val current = live.acpLocalCalls[callId] ?: return@synchronized null
            if (current.binding.attachmentGeneration != attachmentGeneration) return@synchronized null
            live.acpLocalCalls.remove(callId)
        } ?: return
        closeLocalCallHandle(removed)
        onEnvironmentStateChanged()
    }

    private fun closeLocalCallHandle(removed: LocalAcpCallHandle) {
        removed.events.close()
        removed.stageWaiters.forEach { (id, waiter) -> waiter.complete(AcpLocalStageOutcome.Stale(id)) }
        removed.stageWaiters.clear()
        removed.cancelWaiters.values.forEach { it.complete(AcpLocalCancelStatus.Stale) }
        removed.cancelWaiters.clear()
        removed.configWaiters.values.forEach { it.complete(AcpLocalConfigOutcome.Stale) }
        removed.configWaiters.clear()
    }

    /**
     * Forwards one ordered prompt stage chunk to Daemon.
     *
     * Registers the stage waiter on `chunkSeq == 1`, returns `null` for accepted non-final chunks,
     * and awaits Daemon's [AcpLocalStageOutcome] when [chunk.isLastChunk] is true (with bounded timeout).
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    public suspend fun stageAcpPromptChunk(
        live: LiveAgentSession,
        binding: AcpCallBinding,
        stageId: String,
        chunkSeq: Long,
        chunk: AcpRawByteChunk,
        validationTimeoutMs: Long = MaxAcpLocalOperationTimeoutMillis,
    ): AcpLocalStageOutcome? {
        require(chunkSeq > 0L) { "ACP stage chunkSeq must be positive." }
        var earlyOutcome: AcpLocalStageOutcome? = null
        var waiter: CompletableDeferred<AcpLocalStageOutcome>? = null
        var addedLocalCall = false
        synchronized(stateLock) {
            if (live.phase != SessionPhase.Live || liveSessions[live.environmentId] !== live ||
                live.generation != binding.call.generation || binding.call.environmentId != live.environmentId
            ) {
                earlyOutcome = AcpLocalStageOutcome.Stale(stageId)
                return@synchronized
            }
            val existing = live.acpLocalCalls[binding.call.callId]
            val handle = when {
                existing == null -> {
                    addedLocalCall = true
                    LocalAcpCallHandle(live, binding).also { live.acpLocalCalls[binding.call.callId] = it }
                }
                existing.binding == binding -> existing
                else -> {
                    earlyOutcome = AcpLocalStageOutcome.Stale(stageId)
                    return@synchronized
                }
            }
            if (chunkSeq == 1L) {
                if (stageId in handle.stageWaiters) {
                    earlyOutcome = AcpLocalStageOutcome.Rejected(
                        stageId, "duplicate", "Duplicate ACP stageId '$stageId'.", retryable = false,
                    )
                    return@synchronized
                }
                waiter = CompletableDeferred<AcpLocalStageOutcome>().also { handle.stageWaiters[stageId] = it }
            } else {
                val active = handle.stageWaiters[stageId]
                if (active == null) {
                    earlyOutcome = AcpLocalStageOutcome.Stale(stageId)
                    return@synchronized
                }
                if (active.isCompleted && !active.isCancelled) {
                    handle.stageWaiters.remove(stageId, active)
                    earlyOutcome = active.getCompleted()
                    return@synchronized
                }
                waiter = active
            }
        }
        if (addedLocalCall) onEnvironmentStateChanged()
        earlyOutcome?.let { return it }
        val activeWaiter = checkNotNull(waiter)
        if (boundOwner(live.environmentId) != live.owner(replicaId)) {
            synchronized(stateLock) {
                live.acpLocalCalls[binding.call.callId]?.stageWaiters?.remove(stageId, activeWaiter)
            }
            abortAcpStage(live, binding.call, binding.attachmentGeneration, stageId)
            return AcpLocalStageOutcome.Stale(stageId)
        }
        val frame = EnvironmentControlFrame.AcpLocalPromptStageChunk(
            call = binding.call,
            attachmentGeneration = binding.attachmentGeneration,
            stageId = stageId,
            chunkSeq = chunkSeq,
            chunkOffset = chunk.chunkOffset,
            totalBytes = chunk.totalBytes,
            isLastChunk = chunk.isLastChunk,
            payloadBase64 = chunk.payloadBase64,
        )
        val sent = try {
            live.outgoing.sendControl(frame)
        } catch (cancel: CancellationException) {
            withContext(NonCancellable) {
                synchronized(stateLock) {
                    live.acpLocalCalls[binding.call.callId]?.stageWaiters?.remove(stageId, activeWaiter)
                }
                abortAcpStage(live, binding.call, binding.attachmentGeneration, stageId)
            }
            throw cancel
        }
        if (!sent) {
            synchronized(stateLock) {
                live.acpLocalCalls[binding.call.callId]?.stageWaiters?.remove(stageId, activeWaiter)
            }
            return AcpLocalStageOutcome.Stale(stageId)
        }
        if (!chunk.isLastChunk) return null
        val boundedTimeout = validationTimeoutMs.coerceIn(1L, MaxAcpLocalOperationTimeoutMillis)
        return try {
            withTimeoutOrNull(boundedTimeout) { activeWaiter.await() }
                ?: run {
                    abortAcpStage(live, binding.call, binding.attachmentGeneration, stageId)
                    AcpLocalStageOutcome.Rejected(
                        stageId, "timeout", "Timed out waiting for Daemon ACP stage validation.", retryable = true,
                    )
                }
        } catch (cancel: CancellationException) {
            withContext(NonCancellable) {
                abortAcpStage(live, binding.call, binding.attachmentGeneration, stageId)
            }
            throw cancel
        } finally {
            synchronized(stateLock) {
                live.acpLocalCalls[binding.call.callId]?.stageWaiters?.remove(stageId, activeWaiter)
            }
        }
    }

    /** Sends chunked prompt parts for pre-commit validation on Daemon. */
    public suspend fun stageAcpPrompt(
        live: LiveAgentSession,
        binding: AcpCallBinding,
        stageId: String,
        payloadBytes: ByteArray,
    ): AcpLocalStageOutcome {
        val chunks = encodeAcpRawChunks(payloadBytes, MaxAcpLocalStagePayloadBytes)
        var seq = 0L
        for (chunk in chunks) {
            val outcome = stageAcpPromptChunk(live, binding, stageId, ++seq, chunk)
            if (outcome != null) return outcome
        }
        return AcpLocalStageOutcome.Stale(stageId)
    }

    /** Sends a non-blocking priority abort to free staged prompt bytes on Daemon. */
    public fun abortAcpStage(
        live: LiveAgentSession,
        call: AcpCallIdentity,
        attachmentGeneration: Long,
        stageId: String,
    ): Boolean {
        val staleWaiter = synchronized(stateLock) {
            if (live.phase != SessionPhase.Live || liveSessions[live.environmentId] !== live ||
                live.generation != call.generation || call.environmentId != live.environmentId
            ) {
                return@synchronized null
            }
            live.acpLocalCalls[call.callId]?.takeIf {
                it.binding.call == call && it.binding.attachmentGeneration == attachmentGeneration
            }?.stageWaiters?.remove(stageId)
        }
        staleWaiter?.complete(AcpLocalStageOutcome.Stale(stageId))
        val current = synchronized(stateLock) {
            live.phase == SessionPhase.Live && liveSessions[live.environmentId] === live &&
                live.generation == call.generation && call.environmentId == live.environmentId
        }
        if (!current) return false
        return live.outgoing.enqueuePriorityControl(
            EnvironmentControlFrame.AcpLocalPromptStageAbort(call, attachmentGeneration, stageId),
        )
    }

    /** Sends the small post-commit authorization frame to begin `session/prompt` or native `/compact`. */
    public suspend fun authorizeAcpPrompt(
        live: LiveAgentSession,
        binding: AcpCallBinding,
        stageId: String,
        commit: AcpPromptCommit,
        writeTimeoutMs: Long = MaxAcpLocalOperationTimeoutMillis,
        isCompact: Boolean = false,
    ): Boolean {
        if (boundOwner(live.environmentId) != live.owner(replicaId)) return false
        val valid = synchronized(stateLock) {
            val handle = live.acpLocalCalls[binding.call.callId]
            live.phase == SessionPhase.Live && liveSessions[live.environmentId] === live &&
                live.generation == binding.call.generation && handle?.binding == binding
        }
        if (!valid) return false
        return live.outgoing.sendControl(
            EnvironmentControlFrame.AcpLocalPromptAuthorize(
                AcpLocalPromptAuthorization(binding, stageId, commit, writeTimeoutMs, isCompact),
            ),
        )
    }

    /** Sends a priority cooperative cancel bypassing the normal 8-slot FIFO. */
    public suspend fun cancelAcpPrompt(
        live: LiveAgentSession,
        binding: AcpCallBinding,
        cancelSeq: Int,
        cancelUnfencedConfirmed: Boolean,
    ): AcpLocalCancelStatus {
        val waiter = CompletableDeferred<AcpLocalCancelStatus>()
        val queued = synchronized(stateLock) {
            val handle = live.acpLocalCalls[binding.call.callId] ?: return@synchronized false
            if (live.phase != SessionPhase.Live || liveSessions[live.environmentId] !== live ||
                live.generation != binding.call.generation || handle.binding != binding || cancelSeq in handle.cancelWaiters
            ) {
                return@synchronized false
            }
            handle.cancelWaiters[cancelSeq] = waiter
            val enqueued = live.outgoing.enqueuePriorityControl(
                EnvironmentControlFrame.AcpLocalPromptCancel(binding, cancelSeq, cancelUnfencedConfirmed),
            )
            if (!enqueued) {
                handle.cancelWaiters.remove(cancelSeq, waiter)
            }
            enqueued
        }
        if (!queued) return AcpLocalCancelStatus.Stale
        return try {
            withTimeoutOrNull(io.github.stream29.kodex.env.protocol.MaxAcpLocalCancelWriteMillis) { waiter.await() }
                ?: AcpLocalCancelStatus.Stale
        } finally {
            synchronized(stateLock) {
                live.acpLocalCalls[binding.call.callId]?.cancelWaiters?.remove(cancelSeq, waiter)
            }
        }
    }

    /** Sends one serialized live config option write and awaits its reply. */
    public suspend fun writeAcpConfig(
        live: LiveAgentSession,
        binding: AcpCallBinding,
        opId: String,
        configId: String,
        value: String,
        timeoutMs: Long = MaxAcpLocalOperationTimeoutMillis,
    ): AcpLocalConfigOutcome {
        val waiter = CompletableDeferred<AcpLocalConfigOutcome>()
        var addedLocalCall = false
        val registered = synchronized(stateLock) {
            if (live.phase != SessionPhase.Live || liveSessions[live.environmentId] !== live ||
                live.generation != binding.call.generation || binding.call.environmentId != live.environmentId
            ) {
                return@synchronized false
            }
            val existing = live.acpLocalCalls[binding.call.callId]
            val handle = when {
                existing == null -> {
                    addedLocalCall = true
                    LocalAcpCallHandle(live, binding).also { live.acpLocalCalls[binding.call.callId] = it }
                }
                existing.binding == binding -> existing
                else -> return@synchronized false
            }
            if (opId in handle.configWaiters) return@synchronized false
            handle.configWaiters[opId] = waiter
            true
        }
        if (addedLocalCall) onEnvironmentStateChanged()
        if (!registered) return AcpLocalConfigOutcome.Stale
        val boundedTimeout = timeoutMs.coerceIn(1L, MaxAcpLocalOperationTimeoutMillis)
        try {
            if (boundOwner(live.environmentId) != live.owner(replicaId)) return AcpLocalConfigOutcome.Disconnected
            val sent = live.outgoing.sendControl(
                EnvironmentControlFrame.AcpLocalConfigWrite(binding, opId, configId, value, boundedTimeout),
            )
            if (!sent) return AcpLocalConfigOutcome.Disconnected
            return withTimeoutOrNull(boundedTimeout) { waiter.await() }
                ?: AcpLocalConfigOutcome.Rejected(
                    "timeout", "Timed out waiting for Daemon ACP config write '$configId'.", retryable = false,
                )
        } finally {
            synchronized(stateLock) {
                live.acpLocalCalls[binding.call.callId]?.configWaiters?.remove(opId, waiter)
            }
        }
    }

    /** Queues a coalesced monotonic cumulative chunk credit return without blocking behind normal FIFO. */
    public fun sendAcpLocalEventAck(
        live: LiveAgentSession,
        call: AcpCallIdentity,
        attachmentGeneration: Long,
        ackedChunks: Long,
    ): Boolean {
        val current = synchronized(stateLock) {
            live.phase == SessionPhase.Live && liveSessions[live.environmentId] === live &&
                live.generation == call.generation && call.environmentId == live.environmentId
        }
        if (!current) return false
        return live.outgoing.enqueueAcpLocalAck(call, attachmentGeneration, ackedChunks)
    }

    /** Signals the relay cancel monitor to run a coalesced ACP lease/retire/credit check promptly. */
    public fun wakeAcpMonitor(live: LiveAgentSession) {
        live.acpMonitorWakeup.trySend(Unit)
    }

    internal fun acceptAcpStageResult(
        live: LiveAgentSession,
        frame: EnvironmentControlFrame.AcpLocalPromptStageResult,
    ) {
        val waiter = synchronized(stateLock) {
            val handle = currentLocalCall(live, frame.call, frame.attachmentGeneration) ?: return@synchronized null
            handle.stageWaiters.remove(frame.outcome.stageId)
        }
        waiter?.complete(frame.outcome)
    }

    internal fun acceptAcpCancelAck(
        live: LiveAgentSession,
        frame: EnvironmentControlFrame.AcpLocalPromptCancelAck,
    ) {
        val waiter = synchronized(stateLock) {
            val handle = currentLocalCall(live, frame.call, frame.attachmentGeneration) ?: return@synchronized null
            handle.cancelWaiters.remove(frame.cancelSeq)
        }
        waiter?.complete(frame.status)
    }

    internal fun acceptAcpConfigResult(
        live: LiveAgentSession,
        frame: EnvironmentControlFrame.AcpLocalConfigWriteResult,
    ) {
        val waiter = synchronized(stateLock) {
            val handle = currentLocalCall(live, frame.call, frame.attachmentGeneration) ?: return@synchronized null
            handle.configWaiters.remove(frame.opId)
        }
        waiter?.complete(frame.outcome)
    }

    internal fun acceptAcpEventChunk(
        live: LiveAgentSession,
        frame: EnvironmentControlFrame.AcpLocalEventChunk,
    ) {
        val handle = synchronized(stateLock) {
            currentLocalCall(live, frame.call, frame.attachmentGeneration)
        } ?: return
        val sent = handle.events.trySend(frame)
        if (sent.isFailure && !sent.isClosed) {
            handle.events.close(CancellationException("ACP local event handoff buffer overflow"))
            hubLogger.warn {
                "Closing slow or overflowing ACP local event handoff for callId=${frame.call.callId.safeDiagnosticId()} " +
                    "on '${live.environmentId.safeDiagnosticId()}' generation=${live.generation.value}"
            }
        }
    }

    private fun currentLocalCall(
        live: LiveAgentSession,
        call: AcpCallIdentity,
        attachmentGeneration: Long,
    ): LocalAcpCallHandle? {
        if (live.phase != SessionPhase.Live || liveSessions[live.environmentId] !== live ||
            live.generation != call.generation
        ) {
            return null
        }
        val handle = live.acpLocalCalls[call.callId] ?: return null
        return handle.takeIf {
            it.ownerSession === live && it.binding.call == call && it.binding.attachmentGeneration == attachmentGeneration
        }
    }

    internal class DetachedSession(
        val failedHandles: List<Pair<PendingCallHandle, RemoteCallState>>,
        val relayFailures: List<Pair<String, RemoteCallState>>,
        val acpAcquires: List<PendingAcpAcquire> = emptyList(),
        val acpProbes: List<PendingAcpProbe> = emptyList(),
        val acpLocalCalls: List<LocalAcpCallHandle> = emptyList(),
    ) {
        inline fun settle(live: LiveAgentSession, observe: (PendingCallHandle, RemoteCallState, Boolean) -> Unit) {
            live.sessionJob?.cancel()
            for ((handle, state) in failedHandles) observe(handle, state, handle.deferred.complete(state))
            for (acquire in acpAcquires) acquire.deferred.complete(AcpLocalAcquireOutcome.Disconnected)
            for (probe in acpProbes) probe.deferred.complete(AcpLocalProbeOutcome.Disconnected)
            val closedCause = CancellationException("Environment disconnected.")
            for (call in acpLocalCalls) {
                call.events.close(closedCause)
                call.stageWaiters.forEach { (id, waiter) -> waiter.complete(AcpLocalStageOutcome.Stale(id)) }
                call.stageWaiters.clear()
                call.cancelWaiters.values.forEach { it.complete(AcpLocalCancelStatus.Stale) }
                call.cancelWaiters.clear()
                call.configWaiters.values.forEach { it.complete(AcpLocalConfigOutcome.Disconnected) }
                call.configWaiters.clear()
            }
        }
    }

    internal suspend fun detachSession(
        live: LiveAgentSession,
        reason: DisconnectReason,
        details: String? = null,
        requireCurrent: Boolean = false,
        revokeAllEnvironmentCredentials: Boolean = false,
    ) {
        val disconnect = EnvironmentDisconnect(reason, details)
        val detached = sessions.detach(live, disconnect, requireCurrent) ?: return
        settleDetachedSession(live, detached, reason, revokeAllEnvironmentCredentials)
    }

    internal suspend fun settleDetachedSession(
        live: LiveAgentSession,
        detached: DetachedSession,
        reason: DisconnectReason,
        revokeAllEnvironmentCredentials: Boolean,
    ) {
        onEnvironmentStateChanged()
        // Revoke only generation-bound AgentCli credentials (e.g. ACP bridges). Remote terminal
        // credentials (connectionGeneration == null) survive short WS disconnects until exit/kill/TTL.
        try {
            withContext(NonCancellable) {
                detached.settle(live) { handle, failedState, firstCompletion ->
                    val classification = when (failedState) {
                        is RemoteCallState.FailedNotDispatched -> "unsent"
                        else -> "unknown_outcome"
                    }
                    logCallLifecycleDebug(hubLogger) {
                        "Removed pending environment call: env='${live.environmentId.safeDiagnosticId()}' " +
                            "generation=${live.generation.value} callId=${handle.callId.safeDiagnosticId()} " +
                            "reason=session_detached disconnectReason=${reason.name} " +
                            "classification=$classification firstCompletion=$firstCompletion"
                    }
                }
                try {
                    if (detached.relayFailures.isNotEmpty()) {
                        cleanup(live, "flush relayed call failures", disconnectFlushTimeout(recheck)) {
                            flushRelayedCallFailures(live, detached.relayFailures)
                        }
                    }
                    releaseOwner(live)
                    cleanup(live, "revoke credentials") {
                        injector.revokeByEnvironment(
                            live.environmentId,
                            if (revokeAllEnvironmentCredentials) null else live.generation,
                        )
                    }
                    cleanup(live, "notify ACP disconnect") { notifyAcpDisconnected(live) }
                } finally {
                    try {
                        if (!closeSocket(live.wsSession, EnvironmentClose(1001, reason.name))) {
                            onEnvironmentUnsettled("environment_detach_socket_close_unconfirmed")
                        }
                    } finally {
                        live.socketCloseDone.complete(Unit)
                    }
                }
            }
        } finally {
            sessions.completeDetachSettlement()
            onEnvironmentStateChanged()
        }
    }

    internal suspend fun releaseOwner(live: LiveAgentSession) {
        cleanup(live, "release owner") {
            owners.release(live.environmentId, live.owner(replicaId))
        }
    }

    private suspend fun cleanup(
        live: LiveAgentSession, operation: String, timeoutMillis: Long = SessionCleanupTimeoutMillis,
        block: suspend () -> Unit,
    ): Boolean {
        val opCode = operation.lowercase().replace(' ', '_')
        return try {
            if (withTimeoutOrNull(timeoutMillis) { block() } == null) {
                hubLogger.warn { "Timed out trying to $operation for ${live.environmentId}/${live.generation}." }
                onEnvironmentUnsettled("environment_detach_timeout_$opCode")
                false
            } else {
                true
            }
        } catch (failure: Exception) {
            hubLogger.warn(diagnostics.forLog(failure)) { "Failed to $operation for ${live.environmentId}/${live.generation}." }
            onEnvironmentUnsettled("environment_detach_failed_$opCode")
            false
        }
    }
}
