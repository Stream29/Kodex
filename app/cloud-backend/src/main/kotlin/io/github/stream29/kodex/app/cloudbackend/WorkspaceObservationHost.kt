package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentsession.BackendStopping
import io.github.stream29.kodex.agentsession.postgres.PersonalDurableAggregateReader
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.utils.coroutines.CoroutineCloseable
import java.util.UUID
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/**
 * Mandatory strongly-typed U13/U14 capabilities required to install the single per-API U12
 * [WorkspaceObservationRuntime] on [CloudBackendAssembly] (§3.5, §4.1–4.3, U12).
 *
 * Deliberately provides zero default or stub implementations for principal resolution,
 * authorization, U13 same-RR aggregation, U14 encoders, or orthogonal resource coverage rebuilds.
 */
internal class WorkspaceObservationHostDependencies<A, E, F>(
    val callerResolver: WorkspaceOwnerCallerResolver,
    val authorizer: WorkspaceSubscriptionAuthorizer,
    val aggregateReader: PersonalDurableAggregateReader<A>,
    val deltaEncoder: WorkspaceDeltaEncoder<A, F>,
    val baselineEncoder: WorkspaceBaselineFrameEncoder<E>,
    val resourceCoverageRebuildHandler: WorkspaceResourceCoverageRebuildHandler,
    val config: WorkspaceObservationRuntimeConfig = WorkspaceObservationRuntimeConfig(),
    val streamIdGenerator: () -> String = { UUID.randomUUID().toString() },
    val snapshotIdGenerator: () -> String = { UUID.randomUUID().toString() },
    val onResourcePrincipalUnavailable: ((WorkspaceOwnerJournalEvent.ResourcePrincipalUnavailable) -> Unit)? = null,
)

/**
 * Non-generic host lifecycle and verified-principal revocation boundary retained by
 * [CloudBackendAssembly] without unchecked generic casts (§4.1–4.3, U12).
 */
internal interface WorkspaceObservationLifecycleHandle : CoroutineCloseable {
    val isClosed: Boolean

    fun activeOwners(): Set<ProjectionOwner>
    fun snapshot(): WorkspaceOwnerRegistrySnapshot
    fun replayBudgetSnapshot(): WorkspaceReplayBudgetSnapshot

    suspend fun revokeOwner(owner: ProjectionOwner): Boolean
    suspend fun revokeUser(tenantId: TenantId, userId: UserId): Boolean
    suspend fun revokeTenant(tenantId: TenantId): Int

    override suspend fun close()
}

/**
 * Strongly-typed single-instance U12 API host handle returned directly upon one-time installation
 * on [CloudBackendAssembly], exposing typed subscription entrypoints (`A, E, F`), verified
 * principal revocation, and diagnostics without unchecked generic casts (§4.1–4.3, U12).
 *
 * Closing tears down strictly the installed [WorkspaceObservationRuntime] (releasing all owners,
 * subscriptions, and replay-ring bytes) without closing the host-owned [CloudApiProjectionRuntime].
 */
internal class WorkspaceObservationHostBinding<A, E, F> internal constructor(
    private val runtime: WorkspaceObservationRuntime<A, E, F>,
    private val onDetach: (WorkspaceObservationHostBinding<*, *, *>) -> Unit,
) : WorkspaceObservationLifecycleHandle {
    private val closeLock = Any()
    private val closeDone = CompletableDeferred<Unit>()
    private var closeStarted: Boolean = false
    private var closed: Boolean = false

    override val isClosed: Boolean
        get() = synchronized(closeLock) { closed } || runtime.isClosed

    val replayBudget: WorkspaceReplayBudget
        get() = runtime.replayBudget

    override fun activeOwners(): Set<ProjectionOwner> = runtime.activeOwners()

    fun getActiveObserverOrNull(owner: ProjectionOwner): WorkspaceOwnerObserver<A, F>? =
        runtime.getActiveObserverOrNull(owner)

    fun slotSnapshotOrNull(owner: ProjectionOwner): WorkspaceOwnerSlotSnapshot? =
        runtime.slotSnapshotOrNull(owner)

    override fun snapshot(): WorkspaceOwnerRegistrySnapshot = runtime.snapshot()

    override fun replayBudgetSnapshot(): WorkspaceReplayBudgetSnapshot = runtime.replayBudgetSnapshot()

    suspend fun runSubscription(
        caller: UserContext,
        requestedCursor: WorkspaceRequestedCursor = WorkspaceRequestedCursor.None,
        sink: WorkspaceOutboundFrameSink<E, A, F>,
        onHandleReady: ((WorkspaceSubscriptionHandle) -> Unit)? = null,
    ): WorkspaceSubscriptionOutcome {
        if (isClosed) throw BackendStopping()
        return runtime.runSubscription(
            caller = caller,
            requestedCursor = requestedCursor,
            sink = sink,
            onHandleReady = onHandleReady,
        )
    }

    suspend fun startSubscription(
        scope: CoroutineScope,
        caller: UserContext,
        requestedCursor: WorkspaceRequestedCursor = WorkspaceRequestedCursor.None,
        sink: WorkspaceOutboundFrameSink<E, A, F>,
        name: String? = null,
        onComplete: ((WorkspaceSubscriptionOutcome) -> Unit)? = null,
    ): WorkspaceSubscriptionStartResult {
        if (isClosed) throw BackendStopping()
        return runtime.startSubscription(
            scope = scope,
            caller = caller,
            requestedCursor = requestedCursor,
            sink = sink,
            name = name,
            onComplete = onComplete,
        )
    }

    override suspend fun revokeOwner(owner: ProjectionOwner): Boolean =
        runtime.revokeOwner(owner)

    override suspend fun revokeUser(tenantId: TenantId, userId: UserId): Boolean =
        runtime.revokeUser(tenantId = tenantId, userId = userId)

    /**
     * Revokes all currently registered shared observers belonging to a proven deleted [tenantId],
     * aggregating cleanup failures without skipping remaining owners.
     */
    override suspend fun revokeTenant(tenantId: TenantId): Int {
        val targets = runtime.activeOwners().filter { it.tenantId == tenantId }
        if (targets.isEmpty()) return 0
        var revokedCount = 0
        var primaryFailure: Throwable? = null
        for (owner in targets) {
            try {
                if (runtime.revokeOwner(owner)) {
                    revokedCount += 1
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                val existing = primaryFailure
                if (existing == null) {
                    primaryFailure = failure
                } else if (existing !== failure) {
                    existing.addSuppressed(failure)
                }
            }
        }
        primaryFailure?.let { throw it }
        return revokedCount
    }

    override suspend fun close() {
        val isCloseOwner = synchronized(closeLock) {
            closed = true
            if (closeStarted) {
                false
            } else {
                closeStarted = true
                true
            }
        }
        if (!isCloseOwner) {
            if (currentCoroutineContext()[HostBindingCloseContext]?.binding === this) {
                return
            }
            closeDone.await()
            return
        }
        try {
            withContext(NonCancellable + HostBindingCloseContext(this)) {
                onDetach(this@WorkspaceObservationHostBinding)
                runtime.close()
            }
        } finally {
            closeDone.complete(Unit)
        }
    }

    private class HostBindingCloseContext(
        val binding: WorkspaceObservationHostBinding<*, *, *>,
    ) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<HostBindingCloseContext>
    }
}

/**
 * Single-slot U12 API host lifecycle manager embedded in [CloudBackendAssembly] (§3.5, §4.1–4.3).
 *
 * Invariants:
 * - Strictly API-only (`runsApi == true`): Worker-only processes fail closed and allocate zero U12
 *   registries, budgets, or rings.
 * - Allows at most one installation strictly after U11 [CloudApiProjectionRuntime] is active,
 *   using caller-supplied real U13/U14 [WorkspaceObservationHostDependencies].
 * - Rejects installations once draining or closed; rolls back cleanly inside [NonCancellable] on
 *   failure, cancellation, or concurrent drain/close so no dangling runtime or budget leaks.
 * - Closes all U12 owners and subscriptions in [close] BEFORE [CloudBackendAssembly] tears down
 *   the borrowed U11 [CloudApiProjectionRuntime], without self-wait deadlocks.
 */
internal class WorkspaceObservationHostSlot(
    private val runsApi: Boolean,
    private val parentScope: CoroutineScope,
    private val isDraining: () -> Boolean,
    private val requireApiProjectionRuntime: () -> CloudApiProjectionRuntime,
) : CoroutineCloseable {
    private val stateLock = Any()
    private val closeDone = CompletableDeferred<Unit>()
    private var installedOnce: Boolean = false
    private var closingOrClosed: Boolean = false
    private var closeStarted: Boolean = false
    private var activeHandle: WorkspaceObservationLifecycleHandle? = null
    private var pendingCloseHandle: WorkspaceObservationLifecycleHandle? = null

    val isClosed: Boolean
        get() = synchronized(stateLock) { closingOrClosed }

    /** Non-generic lifecycle and revocation handle while active, or `null` before install / on drain / after close. */
    val activeLifecycleHandle: WorkspaceObservationLifecycleHandle?
        get() = if (isDraining()) {
            null
        } else {
            synchronized(stateLock) {
                if (closingOrClosed) null else activeHandle
            }
        }

    /**
     * Installs the single API-process U12 [WorkspaceObservationRuntime] once after U11 activation
     * and returns its strongly-typed [WorkspaceObservationHostBinding].
     *
     * @throws IllegalStateException if `!runsApi`, U11 is not active, or already installed.
     * @throws BackendStopping if draining, closed, or parent scope is inactive.
     */
    suspend fun <A, E, F> install(
        dependencies: WorkspaceObservationHostDependencies<A, E, F>,
    ): WorkspaceObservationHostBinding<A, E, F> {
        currentCoroutineContext().ensureActive()
        check(runsApi) {
            "WorkspaceObservationRuntime is only available on API-enabled processes."
        }
        if (isDraining() || isClosed) {
            throw BackendStopping()
        }
        val apiRuntime = requireApiProjectionRuntime()
        synchronized(stateLock) {
            if (closingOrClosed || isDraining() || !parentScope.isActive) {
                throw BackendStopping()
            }
            check(!installedOnce) {
                "WorkspaceObservationRuntime has already been installed for this CloudBackendAssembly."
            }
            installedOnce = true
        }

        val runtime = WorkspaceObservationRuntime(
            parentScope = parentScope,
            apiRuntime = apiRuntime,
            callerResolver = dependencies.callerResolver,
            authorizer = dependencies.authorizer,
            aggregateReader = dependencies.aggregateReader,
            deltaEncoder = dependencies.deltaEncoder,
            baselineEncoder = dependencies.baselineEncoder,
            resourceCoverageRebuildHandler = dependencies.resourceCoverageRebuildHandler,
            config = dependencies.config,
            isDraining = { isDraining() || isClosed },
            streamIdGenerator = dependencies.streamIdGenerator,
            snapshotIdGenerator = dependencies.snapshotIdGenerator,
            onResourcePrincipalUnavailable = dependencies.onResourcePrincipalUnavailable,
        )
        val binding = WorkspaceObservationHostBinding(
            runtime = runtime,
            onDetach = ::detachByIdentity,
        )

        val published = synchronized(stateLock) {
            if (closingOrClosed || isDraining() || !parentScope.isActive) {
                false
            } else {
                activeHandle = binding
                true
            }
        }
        if (!published) {
            val cause = BackendStopping()
            closeBindingOnFailure(binding, cause)
            throw cause
        }
        if (isDraining() || isClosed || !currentCoroutineContext().isActive) {
            val cause: Throwable = if (isDraining() || isClosed) {
                BackendStopping()
            } else {
                CancellationException("WorkspaceObservationRuntime installation cancelled.")
            }
            detachByIdentity(binding)
            closeBindingOnFailure(binding, cause)
            throw cause
        }
        return binding
    }

    /** Immediately rejects new installations and signals installed subscriptions that drain began. */
    fun beginDrain() {
        synchronized(stateLock) {
            closingOrClosed = true
        }
    }

    suspend fun revokeOwner(owner: ProjectionOwner): Boolean =
        currentHandleForRevocation()?.revokeOwner(owner) ?: false

    suspend fun revokeUser(tenantId: TenantId, userId: UserId): Boolean =
        currentHandleForRevocation()?.revokeUser(tenantId = tenantId, userId = userId) ?: false

    suspend fun revokeTenant(tenantId: TenantId): Int =
        currentHandleForRevocation()?.revokeTenant(tenantId) ?: 0

    /**
     * Permanently closes the installed [WorkspaceObservationRuntime] (if any) before U11 teardown.
     * Idempotent and self-wait safe.
     */
    override suspend fun close() {
        val handleToClose: WorkspaceObservationLifecycleHandle?
        val isCloseOwner: Boolean
        synchronized(stateLock) {
            closingOrClosed = true
            if (closeStarted) {
                handleToClose = null
                isCloseOwner = false
            } else {
                closeStarted = true
                isCloseOwner = true
                handleToClose = activeHandle.also { activeHandle = null }
                pendingCloseHandle = handleToClose
            }
        }
        if (!isCloseOwner) {
            if (currentCoroutineContext()[HostSlotCloseContext]?.slot === this) {
                return
            }
            closeDone.await()
            return
        }
        try {
            withContext(NonCancellable + HostSlotCloseContext(this)) {
                handleToClose?.close()
            }
        } finally {
            synchronized(stateLock) {
                if (pendingCloseHandle === handleToClose) {
                    pendingCloseHandle = null
                }
            }
            closeDone.complete(Unit)
        }
    }

    private fun detachByIdentity(handle: WorkspaceObservationLifecycleHandle) {
        synchronized(stateLock) {
            if (activeHandle === handle) {
                activeHandle = null
            }
        }
    }

    private fun currentHandleForRevocation(): WorkspaceObservationLifecycleHandle? =
        synchronized(stateLock) {
            activeHandle ?: pendingCloseHandle
        }

    private class HostSlotCloseContext(
        val slot: WorkspaceObservationHostSlot,
    ) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<HostSlotCloseContext>
    }
}

private suspend fun closeBindingOnFailure(
    binding: WorkspaceObservationHostBinding<*, *, *>,
    primary: Throwable,
) {
    withContext(NonCancellable) {
        try {
            binding.close()
        } catch (cleanup: Throwable) {
            if (cleanup !== primary) {
                primary.addSuppressed(cleanup)
            }
        }
    }
}
