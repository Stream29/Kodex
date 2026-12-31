package io.github.stream29.kodex.frontend.rpc.cache

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.rpc.models.AuthSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val WorkspaceCacheLogger = KotlinLogging.logger {}

/**
 * Binds an authenticated workspace to the shared client SQLite cache inside `httpFrontendServices`.
 *
 * Returns `null` (bypassing cache cleanly) when [session] lacks verified subject fields, when
 * [session.businessProtocol] is blank, or when [contextBackendUrl] conflicts with
 * [cache.backendAddress].
 */
internal fun openWorkspaceCacheRuntime(
    cache: FrontendWorkspaceCache,
    contextBackendUrl: String?,
    session: AuthSession,
    workspaceScope: CoroutineScope,
): WorkspaceCacheRuntime? {
    if (!session.authenticated) return null
    val initialRole = session.role ?: return null
    val businessProtocol = session.businessProtocol.takeIf { protocol ->
        protocol.isNotBlank() && protocol.none { ch -> ch.isWhitespace() || ch.isISOControl() }
    } ?: return null

    if (contextBackendUrl != null) {
        val normalizedContextUrl = try {
            ClientCacheAccountScope.normalizeBackendAddress(contextBackendUrl)
        } catch (_: IllegalArgumentException) {
            WorkspaceCacheLogger.warn { "Skipping workspace cache bind: invalid application backendUrl." }
            return null
        }
        if (normalizedContextUrl != cache.backendAddress) {
            WorkspaceCacheLogger.warn {
                "Skipping workspace cache bind: host cache backendAddress does not match application backendUrl."
            }
            return null
        }
    }

    val accountScope = ClientCacheAccountScope.fromSession(cache.backendAddress, session) ?: run {
        WorkspaceCacheLogger.warn { "Skipping workspace cache bind: authenticated session lacks complete cache subject." }
        return null
    }

    val (store, ownsStore) = when (val source = cache.source) {
        is FrontendWorkspaceCacheSource.Owned ->
            openClientCacheStore(source.config, parentScope = workspaceScope) to true
        is FrontendWorkspaceCacheSource.Shared ->
            source.store to false
    }

    val bound = store.bindAccount(
        scope = accountScope,
        businessProtocol = businessProtocol,
        initialRole = initialRole,
    )

    return WorkspaceCacheRuntime(
        store = store,
        ownsStore = ownsStore,
        bound = bound,
        initialRole = initialRole,
        workspaceScope = workspaceScope,
        onUnbound = cache.onUnbound,
        onAuthExpiredClear = cache.onAuthExpiredClear,
        onRoleChangedClear = cache.onRoleChangedClear,
    )
}

internal class WorkspaceCacheRuntime(
    private val store: ClientCacheStore,
    private val ownsStore: Boolean,
    private val bound: BoundClientCacheAccount,
    private val initialRole: TenantRole,
    private val workspaceScope: CoroutineScope,
    private val onUnbound: (WorkspaceCacheHandle) -> Unit,
    private val onAuthExpiredClear: ((ClientCacheAccountScope, ClientCacheClearOutcome) -> Unit)?,
    private val onRoleChangedClear: ((ClientCacheAccountScope, TenantRole, ClientCacheClearOutcome) -> Unit)?,
) {
    private val lastObservedRole = MutableStateFlow(initialRole)
    private val authExpiredExecutionClaimed = MutableStateFlow(false)
    private val authExpiredDeferred = MutableStateFlow<CompletableDeferred<ClientCacheClearOutcome>?>(null)
    private val unboundNotified = MutableStateFlow(false)
    private val teardownFinished = MutableStateFlow(false)

    val historyCache: HistorySummaryCachePort
        get() = bound.history

    val contextAxisCache: ContextAxisCachePort
        get() = bound.contextAxis

    val handle: WorkspaceCacheHandle = object : WorkspaceCacheHandle {
        override val accountScope: ClientCacheAccountScope
            get() = bound.scope

        override val businessProtocol: String
            get() = bound.businessProtocol

        override val initialRole: TenantRole
            get() = this@WorkspaceCacheRuntime.initialRole

        override suspend fun clearAccount(): ClientCacheClearOutcome =
            bound.revoke()

        override suspend fun revokeForSignOutOrExpiry(): ClientCacheClearOutcome {
            bound.detach()
            val pending = authExpiredDeferred.value
            if (pending != null) {
                val existingOutcome = executeAuthExpiredRevocationOnce(pending)
                if (existingOutcome is ClientCacheClearOutcome.Cleared) {
                    return existingOutcome
                }
            }
            return bound.revoke()
        }

        override suspend fun revokeIfRoleChanged(observedRole: TenantRole): ClientCacheClearOutcome? {
            val prior = lastObservedRole.getAndUpdate { observedRole }
            if (observedRole == prior && observedRole == this@WorkspaceCacheRuntime.initialRole) {
                return null
            }
            bound.detach()
            val outcome = bound.revoke()
            notifyRoleChangedClear(observedRole, outcome)
            return outcome
        }

        override fun detach() {
            this@WorkspaceCacheRuntime.detach()
        }
    }

    /**
     * Synchronously blocks further reads/writes on this workspace binding and schedules a
     * single-flight account revocation and clear when `401 UNAUTHENTICATED` is observed.
     * If [workspaceScope] is already cancelling, [finishTeardown] executes the revocation before
     * closing any owned store.
     */
    fun triggerAuthExpiredRevocation() {
        bound.detach()
        val deferred = CompletableDeferred<ClientCacheClearOutcome>()
        if (!authExpiredDeferred.compareAndSet(expect = null, update = deferred)) return
        workspaceScope.launch(start = CoroutineStart.UNDISPATCHED) {
            executeAuthExpiredRevocationOnce(deferred)
        }
    }

    /**
     * Revokes this account binding and clears cached entries when a live session check discovers
     * that the session is no longer signed in or no longer matches the workspace subject.
     * Never throws storage failures so the primary auth/subject rejection always surfaces.
     */
    suspend fun revokeForAuthOrSubjectChange() {
        bound.detach()
        val outcome = withContext(NonCancellable) {
            try {
                bound.revoke()
            } catch (failure: Throwable) {
                WorkspaceCacheLogger.warn(failure) { "Failed to clear client cache after session/subject change." }
                ClientCacheClearOutcome.Unconfirmed(
                    failure.message ?: "Failed to clear client cache after session/subject change.",
                )
            }
        }
        notifyAuthExpiredClear(outcome)
    }

    /**
     * Revokes this account binding and clears all cached versions when Profile role refresh
     * observes a role change, before publishing the updated role to the workspace identity flow.
     * Never throws storage failures so the role check itself is not blocked by cache errors.
     */
    suspend fun revokeForRoleChange(observedRole: TenantRole) {
        lastObservedRole.value = observedRole
        bound.detach()
        val outcome = withContext(NonCancellable) {
            try {
                bound.revoke()
            } catch (failure: Throwable) {
                WorkspaceCacheLogger.warn(failure) { "Failed to clear client cache after role change." }
                ClientCacheClearOutcome.Unconfirmed(
                    failure.message ?: "Failed to clear client cache after role change.",
                )
            }
        }
        notifyRoleChangedClear(observedRole, outcome)
    }

    /**
     * Detaches the local binding without clearing persistent storage and notifies `onUnbound` once.
     */
    fun detach() {
        bound.detach()
        if (unboundNotified.compareAndSet(expect = false, update = true)) {
            try {
                onUnbound(handle)
            } catch (failure: Throwable) {
                WorkspaceCacheLogger.warn(failure) { "Workspace cache onUnbound callback failed." }
            }
        }
    }

    /**
     * Completes teardown on workspace close: ensures any triggered `401` revocation finishes,
     * detaches the local binding without deleting persisted cache data on normal close, and closes
     * the underlying [ClientCacheStore] when owned by `:frontend-rpc`.
     */
    suspend fun finishTeardown() {
        if (!teardownFinished.compareAndSet(expect = false, update = true)) return
        detach()
        val pendingAuthExpired = authExpiredDeferred.value
        if (pendingAuthExpired != null) {
            executeAuthExpiredRevocationOnce(pendingAuthExpired)
        }
        if (ownsStore) {
            store.closeAsync()
        }
    }

    private suspend fun executeAuthExpiredRevocationOnce(
        deferred: CompletableDeferred<ClientCacheClearOutcome>,
    ): ClientCacheClearOutcome {
        if (!authExpiredExecutionClaimed.compareAndSet(expect = false, update = true)) {
            return deferred.await()
        }
        val outcome = withContext(NonCancellable) {
            try {
                bound.revoke()
            } catch (failure: Throwable) {
                WorkspaceCacheLogger.warn(failure) { "Failed to clear client cache on authentication expiry." }
                ClientCacheClearOutcome.Unconfirmed(
                    failure.message ?: "Failed to clear client cache on authentication expiry.",
                )
            }
        }
        deferred.complete(outcome)
        notifyAuthExpiredClear(outcome)
        return outcome
    }

    private fun notifyAuthExpiredClear(outcome: ClientCacheClearOutcome) {
        val callback = onAuthExpiredClear ?: return
        try {
            callback(bound.scope, outcome)
        } catch (failure: Throwable) {
            WorkspaceCacheLogger.warn(failure) { "Workspace cache onAuthExpiredClear callback failed." }
        }
    }

    private fun notifyRoleChangedClear(observedRole: TenantRole, outcome: ClientCacheClearOutcome) {
        val callback = onRoleChangedClear ?: return
        try {
            callback(bound.scope, observedRole, outcome)
        } catch (failure: Throwable) {
            WorkspaceCacheLogger.warn(failure) { "Workspace cache onRoleChangedClear callback failed." }
        }
    }
}
