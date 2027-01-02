package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentsession.BackendStopping
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.utils.coroutines.CoroutineCloseable
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Default listener-free linger window before tearing down an idle owner observer (§4.2: 5s). */
internal val DefaultWorkspaceOwnerLingerDuration: Duration = 5.seconds

/** Validated lifecycle configuration for [WorkspaceOwnerRegistry] (§4.2). */
internal data class WorkspaceOwnerRegistryConfig(
    val lingerDuration: Duration = DefaultWorkspaceOwnerLingerDuration,
    val maxOwners: Int? = null,
) {
    init {
        require(lingerDuration >= Duration.ZERO && lingerDuration < Duration.INFINITE) {
            "lingerDuration must be non-negative and finite, got $lingerDuration."
        }
        if (maxOwners != null) {
            require(maxOwners > 0) {
                "maxOwners must be positive when configured, got $maxOwners."
            }
        }
    }
}

/**
 * Mandatory suspending factory constructing the single shared per-owner workspace observer for one
 * full [ProjectionOwner] sharing the process-wide [WorkspaceReplayBudget] (§4.2).
 *
 * The registry never fabricates a default observer, never builds an owner replay ring itself, and
 * never caches caller authorization or business watermarks.
 */
internal fun interface WorkspaceOwnerFactory<O : CoroutineCloseable> {
    suspend fun create(
        owner: ProjectionOwner,
        replayBudget: WorkspaceReplayBudget,
    ): O
}

/** Fail-closed rejection thrown when configured [WorkspaceOwnerRegistryConfig.maxOwners] is reached. */
internal class WorkspaceOwnerCapacityExceededException(
    val activeOwnerCount: Int,
    val maxOwners: Int,
) : IllegalStateException(
    "WorkspaceOwnerRegistry owner capacity exceeded: active=$activeOwnerCount, max=$maxOwners.",
)

/** Lifecycle phase of one registered [ProjectionOwner] slot inside [WorkspaceOwnerRegistry]. */
internal enum class WorkspaceOwnerSlotPhase {
    Creating,
    Active,
    Closing,
}

/** Read-only point-in-time diagnostic view of one registered [ProjectionOwner] slot. */
internal data class WorkspaceOwnerSlotSnapshot(
    val owner: ProjectionOwner,
    val phase: WorkspaceOwnerSlotPhase,
    val activeLeaseCount: Int,
    val pendingAcquirerCount: Int,
    val lingering: Boolean,
)

/** Read-only point-in-time diagnostic view of [WorkspaceOwnerRegistry] and its shared replay budget. */
internal data class WorkspaceOwnerRegistrySnapshot(
    val closed: Boolean,
    val ownerCount: Int,
    val activeOwnerCount: Int,
    val lingeringOwnerCount: Int,
    val creatingOwnerCount: Int,
    val closingOwnerCount: Int,
    val replayBudget: WorkspaceReplayBudgetSnapshot,
)

/**
 * Identity-scoped subscriber lease holding one active reference to a [ProjectionOwner]'s shared
 * instance [instance] inside [WorkspaceOwnerRegistry] (§4.2).
 *
 * Releasing the last lease starts the configured linger timer (default 5s) or immediate teardown
 * when `lingerDuration == Duration.ZERO` or draining/closing. Repeated [revoke]/[close] calls on an
 * old or superseded lease are idempotent and never disturb a newer instance for [owner].
 */
internal interface WorkspaceOwnerLease<out O : CoroutineCloseable> : CoroutineCloseable {
    val owner: ProjectionOwner
    val instance: O
    val isActive: Boolean

    /**
     * Immediately releases this lease by object identity (`===`). Returns `true` iff this call
     * transitioned the lease from active to revoked.
     */
    fun revoke(): Boolean

    /**
     * Releases this lease by object identity (`===`). If releasing this lease triggered immediate
     * teardown (zero linger or closing/draining), awaits teardown completion outside locks without
     * self-waiting; when lingering normally, returns immediately after arming the linger timer.
     */
    override suspend fun close()
}

/**
 * Per-API bounded lifecycle registry sharing one instance [O] per full [ProjectionOwner] and one
 * process-wide [WorkspaceReplayBudget] (§4.2, §4.3, §3.3, §3.5, U12).
 *
 * Invariants:
 * - Keys strictly by full [ProjectionOwner] (`tenantId + ownerUserId`); never caches authorization,
 *   caller roles, or business watermarks and never constructs per-owner replay rings itself.
 * - Coalesces concurrent first subscriptions for the same [ProjectionOwner] onto one factory call;
 *   cancelling one waiter never aborts creation while other waiters remain, while cancelling the
 *   last waiter cancels creation and closes any produced instance without leaking it.
 * - Arms a bounded 5s no-listener linger timer upon releasing the last lease; a re-subscription
 *   during linger cancels the timer by identity and reuses the live instance.
 * - On teardown (linger expiry, [revokeOwner], or [close]), captures actual `Job`s under lock,
 *   cancels by object identity, awaits `Job`s and closes the real upstream [O] strictly outside
 *   locks (never self-waiting), and removes the slot strictly by object identity (`===`) only after
 *   upstream close exits.
 * - Serializes same-owner rebind behind in-flight cleanup without blocking unrelated owners.
 */
internal class WorkspaceOwnerRegistry<O : CoroutineCloseable>(
    parentScope: CoroutineScope,
    private val factory: WorkspaceOwnerFactory<O>,
    val replayBudget: WorkspaceReplayBudget = WorkspaceReplayBudget(),
    private val config: WorkspaceOwnerRegistryConfig = WorkspaceOwnerRegistryConfig(),
    private val isDraining: () -> Boolean = { false },
) : CoroutineCloseable {
    private val registryScope: CoroutineScope =
        parentScope.supervisorChildScope(CoroutineName("workspace-owner-registry"))
    private val stateLock = Any()
    private val slots = LinkedHashMap<ProjectionOwner, OwnerSlot<O>>()
    private var closed: Boolean = false

    init {
        registryScope.coroutineContext.job.invokeOnCompletion {
            synchronized(stateLock) {
                closed = true
            }
        }
    }

    val isClosed: Boolean
        get() = synchronized(stateLock) { closed || !registryScope.isActive }

    /** Read-only snapshot of the single per-API shared [WorkspaceReplayBudget]. */
    fun replayBudgetSnapshot(): WorkspaceReplayBudgetSnapshot = replayBudget.snapshot()

    /** Snapshot of currently registered [ProjectionOwner]s with active or lingering instances. */
    fun activeOwners(): Set<ProjectionOwner> = synchronized(stateLock) {
        val result = LinkedHashSet<ProjectionOwner>()
        for ((owner, slot) in slots) {
            if (slot.phase == WorkspaceOwnerSlotPhase.Active) {
                result.add(owner)
            }
        }
        result
    }

    /** Read-only lookup of the currently active shared instance for [owner] without mutating leases or linger. */
    fun getActiveOrNull(owner: ProjectionOwner): O? = synchronized(stateLock) {
        val slot = slots[owner] ?: return@synchronized null
        if (slot.phase == WorkspaceOwnerSlotPhase.Active) slot.instance else null
    }

    /** Read-only diagnostic snapshot for [owner], or `null` when not currently registered. */
    fun slotSnapshotOrNull(owner: ProjectionOwner): WorkspaceOwnerSlotSnapshot? = synchronized(stateLock) {
        val slot = slots[owner] ?: return@synchronized null
        WorkspaceOwnerSlotSnapshot(
            owner = owner,
            phase = slot.phase,
            activeLeaseCount = slot.activeLeases.size,
            pendingAcquirerCount = slot.pendingWaiters.size,
            lingering = slot.lingerJob != null,
        )
    }

    /** Read-only diagnostic snapshot of registry occupancy and shared replay budget. */
    fun snapshot(): WorkspaceOwnerRegistrySnapshot {
        val budgetSnapshot = replayBudget.snapshot()
        return synchronized(stateLock) {
            var activeCount = 0
            var lingeringCount = 0
            var creatingCount = 0
            var closingCount = 0
            for (slot in slots.values) {
                when (slot.phase) {
                    WorkspaceOwnerSlotPhase.Creating -> creatingCount += 1
                    WorkspaceOwnerSlotPhase.Active -> {
                        activeCount += 1
                        if (slot.lingerJob != null) {
                            lingeringCount += 1
                        }
                    }
                    WorkspaceOwnerSlotPhase.Closing -> closingCount += 1
                }
            }
            WorkspaceOwnerRegistrySnapshot(
                closed = closed || !registryScope.isActive,
                ownerCount = slots.size,
                activeOwnerCount = activeCount,
                lingeringOwnerCount = lingeringCount,
                creatingOwnerCount = creatingCount,
                closingOwnerCount = closingCount,
                replayBudget = budgetSnapshot,
            )
        }
    }

    /**
     * Acquires an identity-scoped lease on [owner]'s single shared instance [O].
     *
     * - Reuses an active or lingering instance (cancelling any armed linger timer by identity).
     * - Coalesces concurrent first subscribes onto a single [WorkspaceOwnerFactory.create] invocation.
     * - Serializes behind any in-flight cleanup for the same [owner] strictly outside locks without
     *   blocking unrelated owners.
     *
     * @throws BackendStopping if this registry is closed, draining, or its parent scope is inactive.
     * @throws WorkspaceOwnerCapacityExceededException if [WorkspaceOwnerRegistryConfig.maxOwners] is reached.
     * @throws IllegalStateException if called re-entrantly for the same [owner] from inside its own
     *   [WorkspaceOwnerFactory.create] or [CoroutineCloseable.close] execution.
     */
    suspend fun acquire(owner: ProjectionOwner): WorkspaceOwnerLease<O> {
        while (true) {
            currentCoroutineContext().ensureActive()
            val selfCreationSlot = currentCoroutineContext()[OwnerCreationContext]?.slot
            val selfTeardownSlot = currentCoroutineContext()[OwnerTeardownContext]?.slot
            val step = synchronized(stateLock) {
                if (closed || isDraining() || !registryScope.isActive) {
                    throw BackendStopping()
                }
                when (val existing = slots[owner]) {
                    null -> {
                        val limit = config.maxOwners
                        if (limit != null && slots.size >= limit) {
                            throw WorkspaceOwnerCapacityExceededException(
                                activeOwnerCount = slots.size,
                                maxOwners = limit,
                            )
                        }
                        val createdSlot = OwnerSlot<O>(owner)
                        val waiter = WaiterToken()
                        createdSlot.pendingWaiters.add(waiter)
                        val creationJob = createCreationJobLocked(createdSlot)
                        slots[owner] = createdSlot
                        AcquireStep.StartCreationAndAwait(
                            slot = createdSlot,
                            waiter = waiter,
                            creationJob = creationJob,
                        )
                    }
                    else -> when (existing.phase) {
                        WorkspaceOwnerSlotPhase.Active -> {
                            val inst = checkNotNull(existing.instance) {
                                "Active OwnerSlot for $owner must carry an instance."
                            }
                            val lingerToCancel = existing.lingerJob.also { existing.lingerJob = null }
                            val lease = LeaseHandle(registry = this, slot = existing, instance = inst)
                            existing.activeLeases.add(lease)
                            AcquireStep.Acquired(lease = lease, lingerToCancel = lingerToCancel)
                        }
                        WorkspaceOwnerSlotPhase.Creating -> {
                            check(selfCreationSlot !== existing) {
                                "Cannot re-entrantly acquire owner=$owner from inside its own factory.create."
                            }
                            val waiter = WaiterToken()
                            existing.pendingWaiters.add(waiter)
                            AcquireStep.AwaitCreation(slot = existing, waiter = waiter)
                        }
                        WorkspaceOwnerSlotPhase.Closing -> {
                            check(selfTeardownSlot !== existing) {
                                "Cannot acquire owner=$owner from inside its own closing teardown."
                            }
                            AcquireStep.AwaitClosing(slot = existing)
                        }
                    }
                }
            }

            when (step) {
                is AcquireStep.Acquired -> {
                    step.lingerToCancel?.cancel()
                    return step.lease
                }
                is AcquireStep.AwaitClosing -> {
                    step.slot.teardownDone.await()
                }
                is AcquireStep.StartCreationAndAwait -> {
                    step.creationJob.start()
                    awaitCreationAndMintLease(step.slot, step.waiter)?.let { return it }
                }
                is AcquireStep.AwaitCreation -> {
                    awaitCreationAndMintLease(step.slot, step.waiter)?.let { return it }
                }
            }
        }
    }

    /**
     * Immediately evicts [owner]'s currently registered slot (whether creating, active, lingering,
     * or already closing), cancelling its actual Jobs by identity, awaiting them outside locks, and
     * closing the real upstream [O].
     *
     * Returns `true` if a slot existed for [owner] at call time and was evicted/awaited; returns
     * `false` if [owner] was not registered. Never disturbs any newer instance registered later.
     */
    suspend fun revokeOwner(owner: ProjectionOwner): Boolean {
        currentCoroutineContext().ensureActive()
        val targetSlot = synchronized(stateLock) { slots[owner] } ?: return false
        evictSlot(targetSlot, propagateTeardownFailure = true)
        return true
    }

    /**
     * Permanently closes this registry, revoking all active/lingering/creating slots, cancelling
     * their Jobs by identity, closing every real upstream [O] outside locks under [NonCancellable],
     * and cancelling/joining [registryScope].
     */
    override suspend fun close() {
        val slotsToClose = synchronized(stateLock) {
            closed = true
            slots.values.toList()
        }
        val selfTeardownSlot = currentCoroutineContext()[OwnerTeardownContext]?.slot
        val selfCreationSlot = currentCoroutineContext()[OwnerCreationContext]?.slot
        var primaryFailure: Throwable? = null
        withContext(NonCancellable) {
            for (slot in slotsToClose) {
                try {
                    evictSlot(slot, propagateTeardownFailure = true)
                } catch (failure: Throwable) {
                    val existing = primaryFailure
                    if (existing == null) primaryFailure = failure
                    else if (existing !== failure) existing.addSuppressed(failure)
                }
            }
            if (selfTeardownSlot == null && selfCreationSlot == null) {
                try {
                    registryScope.cancelAndJoin()
                } catch (failure: Throwable) {
                    val existing = primaryFailure
                    if (existing == null) primaryFailure = failure
                    else if (existing !== failure) existing.addSuppressed(failure)
                }
            } else {
                registryScope.coroutineContext.job.cancel()
            }
        }
        primaryFailure?.let { throw it }
    }

    private suspend fun awaitCreationAndMintLease(
        slot: OwnerSlot<O>,
        waiter: WaiterToken,
    ): WorkspaceOwnerLease<O>? {
        val outcome = try {
            slot.creationDeferred.await()
        } catch (failure: Throwable) {
            cancelWaiterAfterAbort(slot, waiter)
            throw failure
        }

        when (outcome) {
            is CreationOutcome.Failed -> {
                removeWaiterAfterFailure(slot, waiter)
                throw outcome.cause
            }
            is CreationOutcome.Cancelled -> {
                removeWaiterAfterFailure(slot, waiter)
                if (isClosed || isDraining()) {
                    throw BackendStopping()
                }
                slot.teardownDone.await()
                return null
            }
            is CreationOutcome.Created -> {
                val mint = synchronized(stateLock) {
                    slot.pendingWaiters.remove(waiter)
                    when {
                        closed || isDraining() || !registryScope.isActive -> {
                            val transition = maybeTriggerPostWaiterTransitionLocked(slot)
                            MintStep.Stopping(
                                jobToCancel = transition.jobToCancel,
                                jobToStart = transition.jobToStart,
                            )
                        }
                        slots[slot.owner] === slot && slot.phase == WorkspaceOwnerSlotPhase.Active -> {
                            val lingerToCancel = slot.lingerJob.also { slot.lingerJob = null }
                            val lease = LeaseHandle(registry = this, slot = slot, instance = outcome.instance)
                            slot.activeLeases.add(lease)
                            MintStep.Minted(lease = lease, lingerToCancel = lingerToCancel)
                        }
                        else -> MintStep.RetryAfterClose
                    }
                }
                return when (mint) {
                    is MintStep.Minted -> {
                        mint.lingerToCancel?.cancel()
                        mint.lease
                    }
                    is MintStep.Stopping -> {
                        mint.jobToCancel?.cancel()
                        mint.jobToStart?.start()
                        throw BackendStopping()
                    }
                    MintStep.RetryAfterClose -> {
                        slot.teardownDone.await()
                        null
                    }
                }
            }
        }
    }

    private fun cancelWaiterAfterAbort(
        slot: OwnerSlot<O>,
        waiter: WaiterToken,
    ) {
        var jobToCancel: Job? = null
        var jobToStart: Job? = null
        synchronized(stateLock) {
            slot.pendingWaiters.remove(waiter)
            when (slot.phase) {
                WorkspaceOwnerSlotPhase.Creating -> {
                    if (slot.pendingWaiters.isEmpty()) {
                        slot.phase = WorkspaceOwnerSlotPhase.Closing
                        jobToCancel = slot.creationJob
                    }
                }
                WorkspaceOwnerSlotPhase.Active -> {
                    val transition = maybeTriggerPostWaiterTransitionLocked(slot)
                    jobToCancel = transition.jobToCancel
                    jobToStart = transition.jobToStart
                }
                WorkspaceOwnerSlotPhase.Closing -> Unit
            }
        }
        jobToCancel?.cancel()
        jobToStart?.start()
    }

    private fun removeWaiterAfterFailure(
        slot: OwnerSlot<O>,
        waiter: WaiterToken,
    ) {
        synchronized(stateLock) {
            slot.pendingWaiters.remove(waiter)
        }
    }

    private fun maybeTriggerPostWaiterTransitionLocked(slot: OwnerSlot<O>): TransitionJobs {
        if (slot.phase != WorkspaceOwnerSlotPhase.Active || slots[slot.owner] !== slot) {
            return TransitionJobs.None
        }
        if (slot.activeLeases.isNotEmpty() || slot.pendingWaiters.isNotEmpty()) {
            return TransitionJobs.None
        }
        if (closed || isDraining() || !registryScope.isActive || config.lingerDuration == Duration.ZERO) {
            slot.phase = WorkspaceOwnerSlotPhase.Closing
            val existingLinger = slot.lingerJob.also { slot.lingerJob = null }
            return TransitionJobs(
                jobToCancel = existingLinger,
                jobToStart = ensureTeardownJobLocked(slot),
            )
        }
        if (slot.lingerJob != null) {
            return TransitionJobs.None
        }
        return TransitionJobs(
            jobToCancel = null,
            jobToStart = createLingerJobLocked(slot),
        )
    }

    private fun createCreationJobLocked(slot: OwnerSlot<O>): Job {
        lateinit var job: Job
        job = registryScope.launch(
            context = CoroutineName("workspace-owner-create-${slot.owner.tenantId.value}-${slot.owner.ownerUserId.value}"),
            start = CoroutineStart.LAZY,
        ) {
            runSlotCreation(slot, job)
        }
        slot.creationJob = job
        job.invokeOnCompletion { cause ->
            onCreationJobCompleted(slot, job, cause)
        }
        return job
    }

    private suspend fun runSlotCreation(
        slot: OwnerSlot<O>,
        myJob: Job,
    ) {
        val createdInstance = try {
            withContext(OwnerCreationContext(slot)) {
                factory.create(slot.owner, replayBudget)
            }
        } catch (cancelled: CancellationException) {
            finalizeFailedCreation(slot = slot, myJob = myJob, outcome = CreationOutcome.Cancelled(cancelled))
            return
        } catch (failure: Throwable) {
            finalizeFailedCreation(slot = slot, myJob = myJob, outcome = CreationOutcome.Failed(failure))
            return
        }

        val decision = synchronized(stateLock) {
            if (slot.creationJob === myJob) {
                slot.creationJob = null
            }
            val canActivate = !closed &&
                !isDraining() &&
                registryScope.isActive &&
                slots[slot.owner] === slot &&
                slot.phase == WorkspaceOwnerSlotPhase.Creating &&
                slot.pendingWaiters.isNotEmpty()
            if (canActivate) {
                slot.instance = createdInstance
                slot.phase = WorkspaceOwnerSlotPhase.Active
                true
            } else {
                slot.instance = createdInstance
                slot.phase = WorkspaceOwnerSlotPhase.Closing
                false
            }
        }
        if (decision) {
            slot.creationDeferred.complete(CreationOutcome.Created(createdInstance))
        } else {
            // All waiters left or registry/owner was revoked while factory.create was in flight:
            // close the produced instance immediately so upstream resources never leak.
            withContext(NonCancellable) {
                runTeardownIfUnclaimed(
                    slot = slot,
                    expectedJob = myJob,
                    propagateFailure = false,
                )
            }
            slot.creationDeferred.complete(CreationOutcome.Cancelled(null))
        }
    }

    private fun finalizeFailedCreation(
        slot: OwnerSlot<O>,
        myJob: Job,
        outcome: CreationOutcome<O>,
    ) {
        synchronized(stateLock) {
            if (slot.creationJob === myJob) {
                slot.creationJob = null
            }
            slot.phase = WorkspaceOwnerSlotPhase.Closing
            slot.pendingWaiters.clear()
            if (slots[slot.owner] === slot) {
                slots.remove(slot.owner)
            }
        }
        slot.creationDeferred.complete(outcome)
        slot.teardownDone.complete(Unit)
    }

    private fun onCreationJobCompleted(
        slot: OwnerSlot<O>,
        completedJob: Job,
        cause: Throwable?,
    ) {
        var shouldComplete = false
        synchronized(stateLock) {
            if (slot.creationJob === completedJob) {
                slot.creationJob = null
            }
            val abandonedBeforeStart = slot.instance == null &&
                !slot.teardownStarted &&
                (slot.phase == WorkspaceOwnerSlotPhase.Creating || slot.phase == WorkspaceOwnerSlotPhase.Closing)
            if (abandonedBeforeStart) {
                slot.phase = WorkspaceOwnerSlotPhase.Closing
                slot.pendingWaiters.clear()
                if (slots[slot.owner] === slot) {
                    slots.remove(slot.owner)
                }
                shouldComplete = true
            }
        }
        if (shouldComplete) {
            slot.creationDeferred.complete(CreationOutcome.Cancelled(cause))
            slot.teardownDone.complete(Unit)
        }
    }

    private fun createLingerJobLocked(slot: OwnerSlot<O>): Job {
        lateinit var job: Job
        job = registryScope.launch(
            context = CoroutineName("workspace-owner-linger-${slot.owner.tenantId.value}-${slot.owner.ownerUserId.value}"),
            start = CoroutineStart.LAZY,
        ) {
            runSlotLinger(slot, job)
        }
        slot.lingerJob = job
        job.invokeOnCompletion {
            synchronized(stateLock) {
                if (slot.lingerJob === job) {
                    slot.lingerJob = null
                }
            }
        }
        return job
    }

    private suspend fun runSlotLinger(
        slot: OwnerSlot<O>,
        myJob: Job,
    ) {
        delay(config.lingerDuration)
        val shouldTeardown = synchronized(stateLock) {
            if (slots[slot.owner] !== slot ||
                slot.phase != WorkspaceOwnerSlotPhase.Active ||
                slot.lingerJob !== myJob ||
                slot.activeLeases.isNotEmpty() ||
                slot.pendingWaiters.isNotEmpty()
            ) {
                false
            } else {
                slot.lingerJob = null
                slot.phase = WorkspaceOwnerSlotPhase.Closing
                true
            }
        }
        if (!shouldTeardown) return
        withContext(NonCancellable) {
            runTeardownIfUnclaimed(
                slot = slot,
                expectedJob = myJob,
                propagateFailure = false,
            )
        }
    }

    private fun ensureTeardownJobLocked(slot: OwnerSlot<O>): Job? {
        if (slot.teardownStarted || slot.teardownJob != null || !registryScope.isActive) {
            return null
        }
        lateinit var job: Job
        job = registryScope.launch(
            context = CoroutineName("workspace-owner-close-${slot.owner.tenantId.value}-${slot.owner.ownerUserId.value}"),
            start = CoroutineStart.LAZY,
        ) {
            withContext(NonCancellable) {
                runTeardownIfUnclaimed(
                    slot = slot,
                    expectedJob = job,
                    propagateFailure = false,
                )
            }
        }
        slot.teardownJob = job
        job.invokeOnCompletion {
            synchronized(stateLock) {
                if (slot.teardownJob === job) {
                    slot.teardownJob = null
                }
            }
        }
        return job
    }

    private fun revokeLease(lease: LeaseHandle<O>): Boolean {
        val slot = lease.slot
        var lingerToCancel: Job? = null
        var jobToStart: Job? = null
        val revoked = synchronized(stateLock) {
            if (lease.revoked) return@synchronized false
            lease.revoked = true
            slot.activeLeases.remove(lease)
            if (slots[slot.owner] === slot &&
                slot.phase == WorkspaceOwnerSlotPhase.Active &&
                slot.activeLeases.isEmpty() &&
                slot.pendingWaiters.isEmpty()
            ) {
                if (closed || isDraining() || !registryScope.isActive || config.lingerDuration == Duration.ZERO) {
                    slot.phase = WorkspaceOwnerSlotPhase.Closing
                    lingerToCancel = slot.lingerJob.also { slot.lingerJob = null }
                    jobToStart = ensureTeardownJobLocked(slot)
                } else if (slot.lingerJob == null) {
                    jobToStart = createLingerJobLocked(slot)
                }
            }
            true
        }
        lingerToCancel?.cancel()
        jobToStart?.start()
        return revoked
    }

    private suspend fun closeLease(lease: LeaseHandle<O>) {
        revokeLease(lease)
        val slot = lease.slot
        val shouldAwaitImmediateTeardown = synchronized(stateLock) {
            slot.phase == WorkspaceOwnerSlotPhase.Closing
        }
        if (!shouldAwaitImmediateTeardown) {
            return
        }
        if (currentCoroutineContext()[OwnerTeardownContext]?.slot === slot) {
            return
        }
        val currentJob = currentCoroutineContext().job
        withContext(NonCancellable) {
            val (needsInlineTeardown, capturedTeardownJob) = synchronized(stateLock) {
                val teardownJob = slot.teardownJob
                val inline = !slot.teardownStarted && slot.creationJob == null && teardownJob == null
                inline to teardownJob
            }
            if (needsInlineTeardown) {
                runTeardownIfUnclaimed(slot = slot, expectedJob = null, propagateFailure = true)
            } else {
                slot.teardownDone.await()
                if (capturedTeardownJob != null && capturedTeardownJob !== currentJob) {
                    capturedTeardownJob.join()
                }
            }
        }
    }

    private fun isLeaseActive(lease: LeaseHandle<O>): Boolean = synchronized(stateLock) {
        val slot = lease.slot
        !closed &&
            !lease.revoked &&
            slots[slot.owner] === slot &&
            slot.phase == WorkspaceOwnerSlotPhase.Active &&
            lease in slot.activeLeases
    }

    private suspend fun evictSlot(
        slot: OwnerSlot<O>,
        propagateTeardownFailure: Boolean,
    ) {
        val isSelfTeardown = currentCoroutineContext()[OwnerTeardownContext]?.slot === slot
        val isSelfCreation = currentCoroutineContext()[OwnerCreationContext]?.slot === slot
        val currentJob = currentCoroutineContext().job

        val capturedLingerJob: Job?
        val capturedCreationJob: Job?
        val capturedTeardownJob: Job?
        val alreadyStartedTeardown: Boolean
        synchronized(stateLock) {
            for (lease in slot.activeLeases) {
                lease.revoked = true
            }
            slot.activeLeases.clear()
            slot.pendingWaiters.clear()
            capturedLingerJob = slot.lingerJob.also { slot.lingerJob = null }
            capturedCreationJob = slot.creationJob
            capturedTeardownJob = slot.teardownJob
            slot.phase = WorkspaceOwnerSlotPhase.Closing
            alreadyStartedTeardown = slot.teardownStarted
        }

        withContext(NonCancellable) {
            capturedLingerJob?.cancel()
            capturedCreationJob?.cancel()
            if (isSelfTeardown || isSelfCreation) {
                return@withContext
            }
            if (capturedLingerJob != null && capturedLingerJob !== currentJob) {
                capturedLingerJob.join()
            }
            if (capturedCreationJob != null && capturedCreationJob !== currentJob) {
                capturedCreationJob.join()
            }
            if (!alreadyStartedTeardown) {
                runTeardownIfUnclaimed(
                    slot = slot,
                    expectedJob = null,
                    propagateFailure = propagateTeardownFailure,
                )
            }
            slot.teardownDone.await()
            if (capturedTeardownJob != null && capturedTeardownJob !== currentJob) {
                capturedTeardownJob.join()
            }
            if (propagateTeardownFailure) {
                val failure = synchronized(stateLock) { slot.teardownFailure }
                if (failure != null) {
                    throw failure
                }
            }
        }
    }

    private suspend fun runTeardownIfUnclaimed(
        slot: OwnerSlot<O>,
        expectedJob: Job?,
        propagateFailure: Boolean,
    ) {
        val (claimed, instanceToClose) = synchronized(stateLock) {
            if (slot.teardownStarted) {
                false to null
            } else {
                slot.teardownStarted = true
                true to slot.instance
            }
        }
        if (!claimed) {
            return
        }
        var closeFailure: Throwable? = null
        try {
            if (instanceToClose != null) {
                withContext(OwnerTeardownContext(slot)) {
                    instanceToClose.close()
                }
            }
        } catch (failure: Throwable) {
            closeFailure = failure
            if (!propagateFailure) {
                serverLogger.warn(failure.forDiagnosticLog()) {
                    "Failed to close workspace owner observer for ${slot.owner.tenantId.value}/${slot.owner.ownerUserId.value}."
                }
            }
        } finally {
            synchronized(stateLock) {
                if (expectedJob != null) {
                    if (slot.lingerJob === expectedJob) slot.lingerJob = null
                    if (slot.teardownJob === expectedJob) slot.teardownJob = null
                    if (slot.creationJob === expectedJob) slot.creationJob = null
                }
                slot.instance = null
                for (lease in slot.activeLeases) {
                    lease.revoked = true
                }
                slot.activeLeases.clear()
                slot.pendingWaiters.clear()
                if (closeFailure != null && slot.teardownFailure == null) {
                    slot.teardownFailure = closeFailure
                }
                if (slots[slot.owner] === slot) {
                    slots.remove(slot.owner)
                }
            }
            slot.creationDeferred.complete(CreationOutcome.Cancelled(null))
            slot.teardownDone.complete(Unit)
        }
        if (propagateFailure && closeFailure != null) {
            throw closeFailure
        }
    }

    private class WaiterToken

    private class OwnerSlot<O : CoroutineCloseable>(
        val owner: ProjectionOwner,
    ) {
        var phase: WorkspaceOwnerSlotPhase = WorkspaceOwnerSlotPhase.Creating
        var instance: O? = null
        val activeLeases = LinkedHashSet<LeaseHandle<O>>()
        val pendingWaiters = LinkedHashSet<WaiterToken>()

        var creationJob: Job? = null
        var lingerJob: Job? = null
        var teardownJob: Job? = null
        var teardownStarted: Boolean = false
        var teardownFailure: Throwable? = null

        val creationDeferred = CompletableDeferred<CreationOutcome<O>>()
        val teardownDone = CompletableDeferred<Unit>()
    }

    private class LeaseHandle<O : CoroutineCloseable>(
        private val registry: WorkspaceOwnerRegistry<O>,
        val slot: OwnerSlot<O>,
        override val instance: O,
    ) : WorkspaceOwnerLease<O> {
        var revoked: Boolean = false

        override val owner: ProjectionOwner
            get() = slot.owner

        override val isActive: Boolean
            get() = registry.isLeaseActive(this)

        override fun revoke(): Boolean = registry.revokeLease(this)

        override suspend fun close() = registry.closeLease(this)
    }

    private sealed interface AcquireStep<O : CoroutineCloseable> {
        data class Acquired<O : CoroutineCloseable>(
            val lease: LeaseHandle<O>,
            val lingerToCancel: Job?,
        ) : AcquireStep<O>

        data class StartCreationAndAwait<O : CoroutineCloseable>(
            val slot: OwnerSlot<O>,
            val waiter: WaiterToken,
            val creationJob: Job,
        ) : AcquireStep<O>

        data class AwaitCreation<O : CoroutineCloseable>(
            val slot: OwnerSlot<O>,
            val waiter: WaiterToken,
        ) : AcquireStep<O>

        data class AwaitClosing<O : CoroutineCloseable>(
            val slot: OwnerSlot<O>,
        ) : AcquireStep<O>
    }

    private data class TransitionJobs(
        val jobToCancel: Job?,
        val jobToStart: Job?,
    ) {
        companion object {
            val None: TransitionJobs = TransitionJobs(jobToCancel = null, jobToStart = null)
        }
    }

    private sealed interface MintStep<out O : CoroutineCloseable> {
        data class Minted<out O : CoroutineCloseable>(
            val lease: WorkspaceOwnerLease<O>,
            val lingerToCancel: Job?,
        ) : MintStep<O>

        data class Stopping(
            val jobToCancel: Job?,
            val jobToStart: Job?,
        ) : MintStep<Nothing>

        data object RetryAfterClose : MintStep<Nothing>
    }

    private sealed interface CreationOutcome<out O : CoroutineCloseable> {
        data class Created<out O : CoroutineCloseable>(val instance: O) : CreationOutcome<O>
        data class Failed(val cause: Throwable) : CreationOutcome<Nothing>
        data class Cancelled(val cause: Throwable?) : CreationOutcome<Nothing>
    }

    private class OwnerCreationContext(
        val slot: OwnerSlot<*>,
    ) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<OwnerCreationContext>
    }

    private class OwnerTeardownContext(
        val slot: OwnerSlot<*>,
    ) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<OwnerTeardownContext>
    }
}
