package io.github.stream29.kodex.frontend.rpc.cache

import io.github.stream29.kodex.identity.TenantRole
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Ownership model for the [ClientCacheStore] attached to an authenticated frontend workspace.
 */
public sealed interface FrontendWorkspaceCacheSource {
    /**
     * `:frontend-rpc` opens a dedicated [ClientCacheStore] from [config] when the authenticated
     * workspace binds and closes it asynchronously on workspace teardown without clearing
     * persisted cache entries.
     */
    public data class Owned(
        public val config: ClientCacheOpenConfig,
    ) : FrontendWorkspaceCacheSource

    /**
     * Reuses a host-owned [ClientCacheStore] (for example, when a Web or Native host coordinates
     * explicit clear, post-exit logout revocation, and store shutdown across the workspace boundary).
     * Workspace teardown detaches its [BoundClientCacheAccount] without closing [store].
     */
    public data class Shared(
        public val store: ClientCacheStore,
    ) : FrontendWorkspaceCacheSource
}

/**
 * Host-facing control handle for the authenticated workspace's bound client cache.
 *
 * Exposes only the verified account scope and explicit clear, logout/expiry revocation,
 * role-change revocation, and local detach operations—never raw SQLite or arbitrary KV writes.
 */
public interface WorkspaceCacheHandle {
    /** Verified account scope derived from the authenticated session and canonical backend URL. */
    public val accountScope: ClientCacheAccountScope

    /** Business protocol negotiated by the authenticated session. */
    public val businessProtocol: String

    /** Tenant role observed when this workspace bound its cache account. */
    public val initialRole: TenantRole

    /**
     * Explicit account clear (for example, Web Profile local data clear).
     *
     * Immediately revokes in-memory cache bindings for [accountScope] so stale reads and writes
     * bypass until re-bind, and atomically rotates the persisted epoch while deleting all cached
     * versions for [accountScope]. Always executes a fresh storage transaction and reports honest
     * durability via [ClientCacheClearOutcome].
     */
    public suspend fun clearAccount(): ClientCacheClearOutcome

    /**
     * Known-account sign-out, authentication expiry, or authorization revocation.
     *
     * Immediately revokes in-memory cache bindings for [accountScope] and atomically rotates the
     * persisted epoch while deleting all cached versions for [accountScope].
     */
    public suspend fun revokeForSignOutOrExpiry(): ClientCacheClearOutcome

    /**
     * Role-change revocation. If [observedRole] differs from the workspace's active role, revokes
     * in-memory bindings and atomically rotates the persisted epoch while deleting all cached
     * versions for [accountScope]. Returns `null` when the role is unchanged.
     */
    public suspend fun revokeIfRoleChanged(observedRole: TenantRole): ClientCacheClearOutcome?

    /**
     * Local page or workspace teardown without rotating the persisted epoch or deleting persisted
     * cache data. Blocks subsequent reads and writebacks from this workspace.
     */
    public fun detach()
}

/**
 * Thread-safe single-workspace slot bridging host UI/exit actions (Web clear/sign-out/expiry,
 * Native TUI sign-out) to the [WorkspaceCacheHandle] bound inside `httpFrontendServices`.
 */
public class WorkspaceCacheSlot {
    private val activeHandle = MutableStateFlow<WorkspaceCacheHandle?>(null)
    private val boundScope = MutableStateFlow<ClientCacheAccountScope?>(null)

    /** Currently bound workspace cache handle, or `null` before bind or after teardown. */
    public val current: WorkspaceCacheHandle?
        get() = activeHandle.value

    /**
     * Most recently verified [ClientCacheAccountScope] bound through this slot, retained after
     * workspace detach so post-exit host cleanup (`finally`) can clear the exact signed-out account
     * on a host-owned [ClientCacheStore].
     */
    public val lastBoundAccountScope: ClientCacheAccountScope?
        get() = boundScope.value

    public fun bind(handle: WorkspaceCacheHandle) {
        boundScope.value = handle.accountScope
        activeHandle.value = handle
    }

    public fun unbind(handle: WorkspaceCacheHandle) {
        activeHandle.compareAndSet(expect = handle, update = null)
    }

    public suspend fun clearAccount(): ClientCacheClearOutcome =
        activeHandle.value?.clearAccount()
            ?: ClientCacheClearOutcome.Unconfirmed("No active workspace cache binding.")

    public suspend fun revokeForSignOutOrExpiry(): ClientCacheClearOutcome =
        activeHandle.value?.revokeForSignOutOrExpiry()
            ?: ClientCacheClearOutcome.Unconfirmed("No active workspace cache binding.")

    public suspend fun revokeIfRoleChanged(observedRole: TenantRole): ClientCacheClearOutcome? =
        activeHandle.value?.revokeIfRoleChanged(observedRole)

    /**
     * Clears via the active [WorkspaceCacheHandle] if still bound; otherwise clears
     * [lastBoundAccountScope] or [fallbackScope] directly on [store]. Returns
     * [ClientCacheClearOutcome.Unconfirmed] without touching storage if no verified account scope
     * is available (such as an offline logout with unverifiable identity).
     */
    public suspend fun revokeOnStore(
        store: ClientCacheStore,
        fallbackScope: ClientCacheAccountScope? = null,
    ): ClientCacheClearOutcome {
        activeHandle.value?.let { return it.revokeForSignOutOrExpiry() }
        val target = boundScope.value ?: fallbackScope
            ?: return ClientCacheClearOutcome.Unconfirmed("No verified account scope is available for cache clear.")
        return store.clearAccount(target)
    }

    public fun detach() {
        activeHandle.value?.detach()
    }
}

/**
 * Host-supplied cache placement and lifecycle hooks injected into `httpFrontendServices`.
 *
 * [backendAddress] must be the host's canonical, credential-free backend HTTP base URL. If
 * `withFrontendApplication` also supplies a non-null `backendUrl`, `:frontend-rpc` verifies that
 * both normalize to the same canonical address before binding the cache.
 */
public class FrontendWorkspaceCache(
    public val backendAddress: String,
    public val source: FrontendWorkspaceCacheSource,
    public val onBound: (WorkspaceCacheHandle) -> Unit = {},
    public val onUnbound: (WorkspaceCacheHandle) -> Unit = {},
    public val onAuthExpiredClear: ((ClientCacheAccountScope, ClientCacheClearOutcome) -> Unit)? = null,
    public val onRoleChangedClear: ((ClientCacheAccountScope, TenantRole, ClientCacheClearOutcome) -> Unit)? = null,
) {
    init {
        val canonical = ClientCacheAccountScope.normalizeBackendAddress(backendAddress)
        require(backendAddress == canonical) {
            "FrontendWorkspaceCache.backendAddress must be canonical and credential-free."
        }
    }

    public companion object {
        /**
         * Creates a workspace cache configuration where `:frontend-rpc` opens and owns a
         * [ClientCacheStore] at [location] for the lifetime of this authenticated workspace.
         */
        public fun owned(
            rawBackendUrl: String,
            location: ClientCacheLocation,
            slot: WorkspaceCacheSlot? = null,
            onAuthExpiredClear: ((ClientCacheAccountScope, ClientCacheClearOutcome) -> Unit)? = null,
            onRoleChangedClear: ((ClientCacheAccountScope, TenantRole, ClientCacheClearOutcome) -> Unit)? = null,
        ): FrontendWorkspaceCache = FrontendWorkspaceCache(
            backendAddress = ClientCacheAccountScope.normalizeBackendAddress(rawBackendUrl),
            source = FrontendWorkspaceCacheSource.Owned(ClientCacheOpenConfig(location)),
            onBound = { handle -> slot?.bind(handle) },
            onUnbound = { handle -> slot?.unbind(handle) },
            onAuthExpiredClear = onAuthExpiredClear,
            onRoleChangedClear = onRoleChangedClear,
        )

        /**
         * Creates a workspace cache configuration reusing a host-owned [ClientCacheStore].
         */
        public fun shared(
            rawBackendUrl: String,
            store: ClientCacheStore,
            slot: WorkspaceCacheSlot? = null,
            onAuthExpiredClear: ((ClientCacheAccountScope, ClientCacheClearOutcome) -> Unit)? = null,
            onRoleChangedClear: ((ClientCacheAccountScope, TenantRole, ClientCacheClearOutcome) -> Unit)? = null,
        ): FrontendWorkspaceCache = FrontendWorkspaceCache(
            backendAddress = ClientCacheAccountScope.normalizeBackendAddress(rawBackendUrl),
            source = FrontendWorkspaceCacheSource.Shared(store),
            onBound = { handle -> slot?.bind(handle) },
            onUnbound = { handle -> slot?.unbind(handle) },
            onAuthExpiredClear = onAuthExpiredClear,
            onRoleChangedClear = onRoleChangedClear,
        )
    }
}
