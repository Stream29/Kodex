package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentsession.BackendStopping
import io.github.stream29.kodex.agentsession.postgres.DefaultPersonalWatermarkBatchSize
import io.github.stream29.kodex.agentsession.postgres.MaxPersonalWatermarkBatchSize
import io.github.stream29.kodex.agentsession.postgres.PersonalDurableAggregateReader
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentturn.redis.RedisTurnStoreHandle
import io.github.stream29.kodex.app.backend.persistence.CloudCommitHints
import io.github.stream29.kodex.app.backend.persistence.PersonalProjectionHint
import io.github.stream29.kodex.app.backend.persistence.ProjectionHintRecheckReason
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentWatermark
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.utils.coroutines.CoroutineCloseable
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import kotlin.time.Duration
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Validated runtime configuration for [PersonalProjectionPump]. */
internal data class PersonalProjectionPumpConfig(
    val jointReaderConfig: JointProjectionReaderConfig = JointProjectionReaderConfig(),
    val bindingConfig: ProjectionOwnerBindingConfig = ProjectionOwnerBindingConfig(),
    val schedulerConfig: ProjectionOwnerSchedulerConfig = ProjectionOwnerSchedulerConfig(),
    val watermarkBatchSize: Int = DefaultPersonalWatermarkBatchSize,
    val hintRetryInitialBackoff: Duration = DefaultProjectionOwnerInitialRetryBackoff,
    val hintRetryMaxBackoff: Duration = DefaultProjectionOwnerMaxRetryBackoff,
) {
    init {
        require(watermarkBatchSize in 1..MaxPersonalWatermarkBatchSize) {
            "watermarkBatchSize must be in 1..$MaxPersonalWatermarkBatchSize, got $watermarkBatchSize."
        }
        require(hintRetryInitialBackoff > Duration.ZERO && hintRetryInitialBackoff < Duration.INFINITE) {
            "hintRetryInitialBackoff must be positive and finite, got $hintRetryInitialBackoff."
        }
        require(hintRetryMaxBackoff >= hintRetryInitialBackoff && hintRetryMaxBackoff < Duration.INFINITE) {
            "hintRetryMaxBackoff ($hintRetryMaxBackoff) must be finite and >= hintRetryInitialBackoff ($hintRetryInitialBackoff)."
        }
    }
}

/**
 * Per-API lifecycle coordinator binding personal 8-lane (`H_agent`) commit hints, merged lightweight
 * watermark checks, fair serialized owner scheduling, and authoritative RR/live consumption into one
 * host-managed runtime (§2.6, §3.3, §3.5, §4.2, U11).
 *
 * Invariants:
 * - Reuses the single process-shared [LiveChangeReader], [CloudTurnRecoveryGate], [PostgresDatabase],
 *   [RedisTurnStoreHandle], and [CloudCommitHints.subscribePersonalProjectionHints]; never opens
 *   extra Redis clients, never uses PostgreSQL `LISTEN`/`NOTIFY` (W70), and never touches tenant
 *   resource lanes (`h_resource`).
 * - Stores zero duplicate watermarks or progress copies: [PostgresOwnerWatermarkChecker] reads
 *   strictly from [ProjectionOwnerBindingRegistry.localWatermarkLookup] backed by each active
 *   owner's unique [JointOwnerCursor].
 * - Attaches the shared personal hint collector before running the owner's initial baseline cut to
 *   close the first-subscription gap, and triggers immediate lightweight verification on commit
 *   hints, disconnect, reconnect, and hint overflow without trailing delays.
 * - Preserves mandatory caller-supplied U13 [PersonalDurableAggregateReader] and U12
 *   [JointProjectionIncorporationSink]; never fabricates aggregates, empty successes, or U12 rings.
 * - Tracks bindings strictly by object identity (`===`); releasing the last active binding stops
 *   and joins both the hint collector and [ProjectionOwnerScheduler] background loops, and [close]
 *   tears down owned resources without closing borrowed host dependencies.
 */
internal class PersonalProjectionPump(
    parentScope: CoroutineScope,
    database: PostgresDatabase,
    gate: CloudTurnRecoveryGate,
    liveReader: LiveChangeReader,
    turnStore: RedisTurnStoreHandle,
    private val subscribePersonalHints: () -> Flow<PersonalProjectionHint>,
    private val config: PersonalProjectionPumpConfig = PersonalProjectionPumpConfig(),
    timeSource: TimeSource.WithComparableMarks = TimeSource.Monotonic,
    private val isDraining: () -> Boolean = { false },
    dispatcher: CoroutineDispatcher = database.ioDispatcher,
) : CoroutineCloseable {
    constructor(
        parentScope: CoroutineScope,
        database: PostgresDatabase,
        gate: CloudTurnRecoveryGate,
        liveReader: LiveChangeReader,
        turnStore: RedisTurnStoreHandle,
        commitHints: CloudCommitHints,
        config: PersonalProjectionPumpConfig = PersonalProjectionPumpConfig(),
        timeSource: TimeSource.WithComparableMarks = TimeSource.Monotonic,
        isDraining: () -> Boolean = { false },
        dispatcher: CoroutineDispatcher = database.ioDispatcher,
    ) : this(
        parentScope = parentScope,
        database = database,
        gate = gate,
        liveReader = liveReader,
        turnStore = turnStore,
        subscribePersonalHints = commitHints::subscribePersonalProjectionHints,
        config = config,
        timeSource = timeSource,
        isDraining = isDraining,
        dispatcher = dispatcher,
    )

    private val pumpScope: CoroutineScope =
        parentScope.supervisorChildScope(CoroutineName("personal-projection-pump"))
    private val stateLock = Any()
    private val activeLeases = LinkedHashSet<PumpBindingLease>()
    private var activeHintCollector: HintCollectorRuntime? = null
    private var closed: Boolean = false

    private val jointReader: JointProjectionReader = JointProjectionReader(
        database = database,
        gate = gate,
        liveReader = liveReader,
        turnStore = turnStore,
        config = config.jointReaderConfig,
        dispatcher = dispatcher,
    )

    private val registry: ProjectionOwnerBindingRegistry = ProjectionOwnerBindingRegistry(
        jointReader = jointReader,
        liveReader = liveReader,
        config = config.bindingConfig,
    )

    private val watermarkChecker: PostgresOwnerWatermarkChecker = registry.createWatermarkChecker(
        database = database,
        batchSize = config.watermarkBatchSize,
        dispatcher = dispatcher,
    )

    private val scheduler: ProjectionOwnerScheduler = ProjectionOwnerScheduler(
        parentScope = pumpScope,
        watermarkChecker = watermarkChecker,
        consumer = registry.consumer,
        config = config.schedulerConfig,
        timeSource = timeSource,
        isDraining = ::isPumpDraining,
    )

    init {
        pumpScope.coroutineContext.job.invokeOnCompletion {
            val collectorToClose: HintCollectorRuntime?
            val bindingsToRevoke: List<ProjectionOwnerBinding<*>>
            synchronized(stateLock) {
                closed = true
                collectorToClose = activeHintCollector.also { activeHintCollector = null }
                collectorToClose?.cancelled = true
                bindingsToRevoke = activeLeases.mapNotNull { lease ->
                    lease.revoked = true
                    lease.delegateBinding
                }
                activeLeases.clear()
            }
            collectorToClose?.attached?.complete(Unit)
            for (binding in bindingsToRevoke) {
                runCatching { binding.revoke() }
            }
        }
    }

    val isClosed: Boolean
        get() = synchronized(stateLock) { closed || !pumpScope.isActive }

    /** Snapshot of currently bound personal [ProjectionOwner]s (delegated directly from [registry]). */
    fun activeOwners(): Set<ProjectionOwner> = registry.activeOwners()

    /** Read-only view of [owner]'s confirmed local `H_agent` from its unique [JointOwnerCursor]. */
    fun currentWatermarkOrNull(owner: ProjectionOwner): AgentWatermark? =
        registry.localWatermarkLookup.currentWatermarkOrNull(owner)

    /**
     * Ensures the shared personal hint collector is attached, then binds [caller] via
     * [ProjectionOwnerBindingRegistry.bindOwner] using the caller's mandatory U13 [aggregateReader]
     * and U12 [sink].
     *
     * Rolls back the pump lease (and tears down the hint collector if last) on non-established
     * outcomes, failure, cancellation, or concurrent drain/close.
     *
     * @throws BackendStopping if this pump is closed, draining, or its parent scope is inactive.
     */
    suspend fun <A> bindOwner(
        caller: UserContext,
        aggregateReader: PersonalDurableAggregateReader<A>,
        sink: JointProjectionIncorporationSink<A>,
    ): ProjectionOwnerBindResult<A> {
        currentCoroutineContext().ensureActive()
        val owner = ProjectionOwner(tenantId = caller.tenantId, ownerUserId = caller.userId)
        val lease = PumpBindingLease(owner)
        val collector: HintCollectorRuntime
        var startedNewCollector = false
        synchronized(stateLock) {
            if (closed || isPumpDraining() || !pumpScope.isActive) {
                throw BackendStopping()
            }
            activeLeases.add(lease)
            val existing = activeHintCollector
            if (existing != null) {
                collector = existing
            } else {
                startedNewCollector = true
                collector = createHintCollectorLocked()
            }
        }

        val bindResult = try {
            if (startedNewCollector) {
                collector.start()
            }
            collector.awaitAttached()
            currentCoroutineContext().ensureActive()
            if (isLeaseInactiveOrDraining(lease)) {
                throw BackendStopping()
            }
            registry.bindOwner(
                caller = caller,
                scheduler = scheduler,
                aggregateReader = aggregateReader,
                sink = sink,
            )
        } catch (failure: Throwable) {
            withContext(NonCancellable) {
                closeLease(lease)
            }
            throw failure
        }

        return when (bindResult) {
            is ProjectionOwnerBindResult.Bound -> {
                val wrapped = PumpOwnerBinding(
                    pump = this,
                    lease = lease,
                    delegate = bindResult.binding,
                )
                val (keepActive, hintConfirmed) = synchronized(stateLock) {
                    if (closed || isPumpDraining() || lease.revoked || lease !in activeLeases) {
                        false to false
                    } else {
                        lease.delegateBinding = bindResult.binding
                        true to (activeHintCollector?.confirmed == true)
                    }
                }
                if (!keepActive) {
                    withContext(NonCancellable) {
                        closeBindingAndLease(bindResult.binding, lease)
                    }
                    throw BackendStopping()
                }
                // If the hint channel is currently disconnected/unconfirmed, wake an immediate
                // lightweight watermark check so commits after H_1 do not wait for the 250ms tick.
                if (!hintConfirmed) {
                    scheduler.notifyNotificationDisconnected()
                }
                ProjectionOwnerBindResult.Bound(
                    binding = wrapped,
                    initialOutcome = bindResult.initialOutcome,
                )
            }

            is ProjectionOwnerBindResult.NotEstablished -> {
                withContext(NonCancellable) {
                    closeLease(lease)
                }
                bindResult
            }
        }
    }

    /** Immediately wakes consumption for a bound [owner] without any trailing window (§2.6). */
    fun requestOwnerCheck(owner: ProjectionOwner): Boolean {
        if (isClosed || isPumpDraining()) return false
        return scheduler.notifyCommitHint(owner)
    }

    /** Immediately triggers a merged lightweight personal-watermark check across bound owners (§2.6). */
    fun requestImmediateWatermarkCheck() {
        if (isClosed || isPumpDraining()) return
        scheduler.notifyNotificationReconnected()
    }

    /**
     * Stops and joins the hint collector, closes all active owner bindings in [registry], closes
     * [scheduler], and cancels/joins [pumpScope]. Never closes borrowed host resources.
     */
    override suspend fun close() {
        val collectorToClose: HintCollectorRuntime?
        synchronized(stateLock) {
            closed = true
            collectorToClose = activeHintCollector.also { activeHintCollector = null }
            collectorToClose?.cancelled = true
            for (lease in activeLeases) {
                lease.revoked = true
            }
            activeLeases.clear()
        }
        collectorToClose?.attached?.complete(Unit)
        var primary: Throwable? = null
        withContext(NonCancellable) {
            primary = runCleanup(primary) { collectorToClose?.scope?.cancelAndJoin() }
            primary = runCleanup(primary) { registry.close() }
            primary = runCleanup(primary) { scheduler.close() }
            primary = runCleanup(primary) { pumpScope.cancelAndJoin() }
        }
        primary?.let { throw it }
    }

    private fun isPumpDraining(): Boolean = isDraining()

    private fun isLeaseInactiveOrDraining(lease: PumpBindingLease): Boolean = synchronized(stateLock) {
        closed || isPumpDraining() || !pumpScope.isActive || lease.revoked || lease !in activeLeases
    }

    private fun createHintCollectorLocked(): HintCollectorRuntime {
        val collectorScope = pumpScope.supervisorChildScope(CoroutineName("personal-projection-hint-runtime"))
        val runtime = HintCollectorRuntime(scope = collectorScope)
        activeHintCollector = runtime
        collectorScope.coroutineContext.job.invokeOnCompletion {
            synchronized(stateLock) {
                runtime.cancelled = true
                if (activeHintCollector === runtime) {
                    activeHintCollector = null
                }
            }
            runtime.attached.complete(Unit)
        }
        return runtime
    }

    private fun isCurrentCollector(runtime: HintCollectorRuntime): Boolean = synchronized(stateLock) {
        !closed && !isPumpDraining() && !runtime.cancelled && activeHintCollector === runtime
    }

    private fun setHintCollectorConfirmed(runtime: HintCollectorRuntime, confirmed: Boolean) {
        synchronized(stateLock) {
            if (activeHintCollector === runtime && !runtime.cancelled) {
                runtime.confirmed = confirmed
            }
        }
    }

    private suspend fun runHintCollector(runtime: HintCollectorRuntime) {
        var retryBackoff = config.hintRetryInitialBackoff
        while (currentCoroutineContext().isActive && isCurrentCollector(runtime)) {
            var completedNormally = false
            try {
                val hintFlow = subscribePersonalHints()
                hintFlow.collect { hint ->
                    currentCoroutineContext().ensureActive()
                    if (!isCurrentCollector(runtime)) {
                        throw CancellationException("Personal projection hint collector superseded.")
                    }
                    retryBackoff = config.hintRetryInitialBackoff
                    handlePersonalHint(runtime, hint)
                }
                completedNormally = true
            } catch (cancelled: CancellationException) {
                currentCoroutineContext().ensureActive()
                if (!isCurrentCollector(runtime)) return
                setHintCollectorConfirmed(runtime, confirmed = false)
                scheduler.notifyNotificationDisconnected()
                serverLogger.warn(cancelled.forDiagnosticLog()) {
                    "Personal projection hint collector timed out; rechecking watermarks and retrying after $retryBackoff."
                }
            } catch (failure: IllegalStateException) {
                if (!isCurrentCollector(runtime)) return
                synchronized(stateLock) {
                    if (runtime.fatalSubscriptionFailure == null) {
                        runtime.fatalSubscriptionFailure = failure
                    }
                }
                setHintCollectorConfirmed(runtime, confirmed = false)
                scheduler.notifyNotificationDisconnected()
                serverLogger.error(failure.forDiagnosticLog()) {
                    "Personal projection hint subscription rejected; stopping hint collector."
                }
                throw failure
            } catch (failure: Exception) {
                if (!isCurrentCollector(runtime)) return
                setHintCollectorConfirmed(runtime, confirmed = false)
                scheduler.notifyNotificationDisconnected()
                serverLogger.warn(failure.forDiagnosticLog()) {
                    "Personal projection hint collector failed; rechecking watermarks and retrying after $retryBackoff."
                }
            }
            if (!isCurrentCollector(runtime)) return
            if (completedNormally) {
                setHintCollectorConfirmed(runtime, confirmed = false)
                scheduler.notifyNotificationDisconnected()
                return
            }
            delay(retryBackoff)
            retryBackoff = nextRetryBackoff(retryBackoff)
        }
    }

    private fun handlePersonalHint(
        runtime: HintCollectorRuntime,
        hint: PersonalProjectionHint,
    ) {
        when (hint) {
            is PersonalProjectionHint.Owners -> {
                scheduler.notifyCommitHints(hint.owners)
            }

            is PersonalProjectionHint.RecheckAll -> when (hint.reason) {
                ProjectionHintRecheckReason.SubscriptionConfirmed -> {
                    setHintCollectorConfirmed(runtime, confirmed = true)
                    scheduler.notifyNotificationReconnected()
                }

                ProjectionHintRecheckReason.NotificationDisconnected -> {
                    setHintCollectorConfirmed(runtime, confirmed = false)
                    scheduler.notifyNotificationDisconnected()
                }

                ProjectionHintRecheckReason.NotificationReconnected -> {
                    setHintCollectorConfirmed(runtime, confirmed = true)
                    scheduler.notifyNotificationReconnected()
                }

                ProjectionHintRecheckReason.Overflow -> {
                    scheduler.notifyNotificationReconnected()
                }
            }
        }
    }

    private fun revokeLease(lease: PumpBindingLease): Boolean {
        val detachedCollector: HintCollectorRuntime?
        synchronized(stateLock) {
            if (lease.revoked) return false
            lease.revoked = true
            lease.delegateBinding = null
            activeLeases.remove(lease)
            detachedCollector = if (activeLeases.isEmpty()) {
                activeHintCollector.also { activeHintCollector = null }?.also { collector ->
                    collector.cancelled = true
                }
            } else {
                null
            }
            if (detachedCollector != null) {
                lease.stopCollector = detachedCollector
            }
        }
        if (detachedCollector != null) {
            detachedCollector.attached.complete(Unit)
            detachedCollector.scope.coroutineContext.job.cancel()
        }
        return true
    }

    private suspend fun closeLease(lease: PumpBindingLease) {
        revokeLease(lease)
        val collectorToJoin = synchronized(stateLock) { lease.stopCollector }
        try {
            if (collectorToJoin != null) {
                withContext(NonCancellable) {
                    collectorToJoin.scope.cancelAndJoin()
                }
            }
        } finally {
            synchronized(stateLock) {
                if (lease.stopCollector === collectorToJoin) {
                    lease.stopCollector = null
                }
            }
        }
    }

    private suspend fun closeBindingAndLease(
        binding: ProjectionOwnerBinding<*>,
        lease: PumpBindingLease,
    ) {
        var primary: Throwable? = null
        withContext(NonCancellable) {
            primary = runCleanup(primary) { binding.close() }
            primary = runCleanup(primary) { closeLease(lease) }
        }
        primary?.let { throw it }
    }

    private fun isHintStreamConfirmed(): Boolean = synchronized(stateLock) {
        activeHintCollector?.confirmed == true
    }

    private fun nextRetryBackoff(current: Duration): Duration {
        if (current >= config.hintRetryMaxBackoff) return config.hintRetryMaxBackoff
        val doubled = current * 2
        return if (doubled >= config.hintRetryMaxBackoff || doubled < current) {
            config.hintRetryMaxBackoff
        } else {
            doubled
        }
    }

    private suspend fun runCleanup(
        primary: Throwable?,
        action: suspend () -> Unit,
    ): Throwable? = try {
        action()
        primary
    } catch (failure: Throwable) {
        if (primary == null) {
            failure
        } else {
            if (primary !== failure) primary.addSuppressed(failure)
            primary
        }
    }

    private inner class HintCollectorRuntime(
        val scope: CoroutineScope,
    ) {
        val attached = CompletableDeferred<Unit>()
        var started: Boolean = false
        var cancelled: Boolean = false
        var confirmed: Boolean = false
        var fatalSubscriptionFailure: Throwable? = null

        fun start() {
            val shouldLaunch = synchronized(stateLock) {
                if (started || cancelled || closed || activeHintCollector !== this) {
                    false
                } else {
                    started = true
                    true
                }
            }
            if (!shouldLaunch) {
                attached.complete(Unit)
                return
            }
            try {
                val job = scope.launch(
                    context = CoroutineName("personal-projection-hints"),
                    start = CoroutineStart.UNDISPATCHED,
                ) {
                    runHintCollector(this@HintCollectorRuntime)
                }
                val cancelNow = synchronized(stateLock) {
                    cancelled || closed || activeHintCollector !== this@HintCollectorRuntime
                }
                if (cancelNow) {
                    job.cancel()
                }
            } finally {
                attached.complete(Unit)
            }
        }

        suspend fun awaitAttached() {
            attached.await()
            val fatal = synchronized(stateLock) { fatalSubscriptionFailure }
            if (fatal != null) {
                throw fatal
            }
        }
    }

    private class PumpBindingLease(
        val owner: ProjectionOwner,
    ) {
        var revoked: Boolean = false
        var delegateBinding: ProjectionOwnerBinding<*>? = null
        var stopCollector: HintCollectorRuntime? = null
    }

    private class PumpOwnerBinding<out A>(
        private val pump: PersonalProjectionPump,
        private val lease: PumpBindingLease,
        private val delegate: ProjectionOwnerBinding<A>,
    ) : ProjectionOwnerBinding<A> {
        override val owner: ProjectionOwner
            get() = lease.owner

        override val isActive: Boolean
            get() = delegate.isActive && !pump.isLeaseInactiveOrDraining(lease)

        override fun state(): ProjectionOwnerBindingState = delegate.state()

        override fun snapshot(): JointOwnerSnapshot = delegate.snapshot()

        override suspend fun rebuildBaseline(): JointInitialBaselineOutcome<A> {
            if (pump.isLeaseInactiveOrDraining(lease)) {
                throw BackendStopping()
            }
            val outcome = delegate.rebuildBaseline()
            if (outcome is JointInitialBaselineOutcome.Established &&
                !pump.isLeaseInactiveOrDraining(lease) &&
                !pump.isHintStreamConfirmed()
            ) {
                pump.scheduler.notifyNotificationDisconnected()
            }
            return outcome
        }

        override fun revoke(): Boolean {
            val revokedDelegate = delegate.revoke()
            val revokedLease = pump.revokeLease(lease)
            return revokedDelegate || revokedLease
        }

        override suspend fun close() {
            pump.closeBindingAndLease(delegate, lease)
        }
    }
}
