package io.github.stream29.kodex.app.web

import io.github.stream29.kodex.cli.settings.BrowserDataClearUi
import io.github.stream29.kodex.frontend.component.widgets.ui.UiTextRole
import io.github.stream29.kodex.frontend.rpc.cache.ClientCacheAccountScope
import io.github.stream29.kodex.frontend.rpc.cache.ClientCacheBrowserPoolDirectory
import io.github.stream29.kodex.frontend.rpc.cache.ClientCacheClearOutcome
import io.github.stream29.kodex.frontend.rpc.cache.ClientCacheDurability
import io.github.stream29.kodex.frontend.rpc.cache.ClientCacheLocation
import io.github.stream29.kodex.frontend.rpc.cache.ClientCacheOpenConfig
import io.github.stream29.kodex.frontend.rpc.cache.ClientCacheStore
import io.github.stream29.kodex.frontend.rpc.cache.FrontendWorkspaceCache
import io.github.stream29.kodex.frontend.rpc.cache.WorkspaceCacheSlot
import io.github.stream29.kodex.frontend.rpc.cache.openClientCacheStore
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.utils.localstorage.ClientLocalStoreDurability
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Opens the Web client SQLite cache store in its dedicated OPFS pool (`client-cache.db`,
 * `.kodex-client-cache-v1`), completely isolated from `client-state.db` (`client_local_kv`),
 * with its own Worker, leader lock, `Normal` durability, `Rebuild` recovery, incremental vacuum,
 * and no `pagehide` write drain.
 */
internal fun openWebClientCacheStore(): ClientCacheStore = openClientCacheStore(
    config = ClientCacheOpenConfig(
        location = ClientCacheLocation.BrowserPersistent(
            poolDirectory = ClientCacheBrowserPoolDirectory,
        ),
    ),
)

/**
 * Builds the canonical, credential-free account cache scope for an authenticated Web workspace.
 * Returns `null` (bypassing cache cleanly) if the host backend address or subject identity is
 * unavailable or invalid.
 */
internal fun resolveBrowserCacheAccountScope(
    rawBackendAddress: String?,
    backendInstanceId: String,
    tenantId: TenantId,
    userId: UserId,
    logWarning: (String) -> Unit = ::logBrowserPersistenceWarning,
): ClientCacheAccountScope? {
    val address = rawBackendAddress ?: return null
    return try {
        ClientCacheAccountScope.of(
            rawBackendUrl = address,
            backendInstanceId = backendInstanceId,
            tenantId = tenantId,
            userId = userId,
        )
    } catch (failure: IllegalArgumentException) {
        logWarning("Skipping client cache for invalid account scope: ${failure.browserDiagnostic()}")
        null
    }
}

internal sealed interface LocalBrowserDataClearOutcome {
    data class Cleared(val durability: ClientLocalStoreDurability) : LocalBrowserDataClearOutcome
    data class Failed(val diagnostic: String) : LocalBrowserDataClearOutcome
}

/**
 * Coordinates the Web host's shared [ClientCacheStore] across one authenticated workspace
 * lifecycle without coupling cache failures, clears, or teardown to `client-state.db`.
 */
internal class BrowserWorkspaceCacheCoordinator private constructor(
    private val store: ClientCacheStore?,
    private val accountScope: ClientCacheAccountScope?,
    private val logWarning: (String) -> Unit,
) {
    val slot: WorkspaceCacheSlot = WorkspaceCacheSlot()
    private var sessionClearOutcome: ClientCacheClearOutcome? = null
    private var exitClearAttempted: Boolean = false

    val didAttemptExitClear: Boolean
        get() = exitClearAttempted

    val verifiedAccountScope: ClientCacheAccountScope?
        get() = slot.lastBoundAccountScope ?: accountScope

    val workspaceCache: FrontendWorkspaceCache? = if (store != null && accountScope != null) {
        FrontendWorkspaceCache.shared(
            rawBackendUrl = accountScope.backendAddress,
            store = store,
            slot = slot,
            onAuthExpiredClear = { _, outcome ->
                recordSessionClearOutcome("Authentication expiry", outcome)
            },
            onRoleChangedClear = { _, _, outcome ->
                recordSessionClearOutcome("Role change", outcome)
            },
        )
    } else {
        null
    }

    /**
     * Synchronously blocks further reads and writebacks on this workspace without clearing
     * persisted cache entries.
     */
    fun detach() {
        slot.detach()
    }

    /**
     * Explicit Profile clear for this account's cache partition only. Always reports honest
     * durability and never throws into `client-state.db` clear handling.
     */
    suspend fun clearAccountExplicitly(): ClientCacheClearOutcome = try {
        when {
            slot.current != null -> slot.clearAccount()
            store != null && accountScope != null ->
                slot.revokeOnStore(store, fallbackScope = accountScope)
            accountScope == null ->
                ClientCacheClearOutcome.Unconfirmed("No verified account scope is available for cache clear.")
            else ->
                ClientCacheClearOutcome.Unconfirmed("Client cache store is unavailable for this workspace.")
        }
    } catch (cancelled: CancellationException) {
        currentCoroutineContext().ensureActive()
        ClientCacheClearOutcome.Unconfirmed(cancelled.browserDiagnostic())
    } catch (failure: Throwable) {
        ClientCacheClearOutcome.Unconfirmed(failure.browserDiagnostic())
    }

    /**
     * Completes Web cache teardown under [NonCancellable]: detaches the local binding, revokes and
     * clears the verified account partition when [clearReasonLabel] is non-null (sign-out,
     * password change, role change, or expiry), preserves persisted cache on normal close
     * (`clearReasonLabel == null`), and closes the dedicated [ClientCacheStore] asynchronously.
     */
    suspend fun finishWorkspaceLifecycle(clearReasonLabel: String?) {
        withContext(NonCancellable) {
            slot.detach()
            val activeStore = store
            if (clearReasonLabel != null) {
                exitClearAttempted = true
                if (activeStore == null) {
                    if (accountScope != null) {
                        logClientCacheClearOutcome(
                            clearReasonLabel,
                            ClientCacheClearOutcome.Unconfirmed("Client cache store was unavailable."),
                            logWarning,
                        )
                    }
                } else if (sessionClearOutcome !is ClientCacheClearOutcome.Cleared) {
                    val outcome = try {
                        slot.revokeOnStore(activeStore, fallbackScope = accountScope)
                    } catch (failure: Throwable) {
                        ClientCacheClearOutcome.Unconfirmed(failure.browserDiagnostic())
                    }
                    logClientCacheClearOutcome(clearReasonLabel, outcome, logWarning)
                }
            }
            if (activeStore != null) {
                try {
                    activeStore.closeAsync()
                } catch (closeFailure: Throwable) {
                    logWarning("Could not close client cache store: ${closeFailure.browserDiagnostic()}")
                }
            }
        }
    }

    private fun recordSessionClearOutcome(reasonLabel: String, outcome: ClientCacheClearOutcome) {
        exitClearAttempted = true
        val existing = sessionClearOutcome
        if (existing == null ||
            (!existing.confirmedPersistent && outcome.confirmedPersistent) ||
            (existing is ClientCacheClearOutcome.Unconfirmed && outcome is ClientCacheClearOutcome.Cleared)
        ) {
            sessionClearOutcome = outcome
        }
        logClientCacheClearOutcome(reasonLabel, outcome, logWarning)
    }

    companion object {
        fun open(
            accountScope: ClientCacheAccountScope?,
            openCacheStore: () -> ClientCacheStore,
            logWarning: (String) -> Unit = ::logBrowserPersistenceWarning,
        ): BrowserWorkspaceCacheCoordinator {
            if (accountScope == null) {
                return BrowserWorkspaceCacheCoordinator(
                    store = null,
                    accountScope = null,
                    logWarning = logWarning,
                )
            }
            val store = try {
                openCacheStore()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                logWarning("Could not open client cache store: ${failure.browserDiagnostic()}")
                null
            }
            return BrowserWorkspaceCacheCoordinator(
                store = store,
                accountScope = accountScope,
                logWarning = logWarning,
            )
        }
    }
}

/**
 * Fallback revocation when a workspace exited without an explicit exit reason and a subsequent
 * session check discovers that the previously verified session is no longer signed in, changed
 * account, or changed role.
 */
internal suspend fun revokeBrowserCacheAccountAfterSessionLoss(
    openCacheStore: () -> ClientCacheStore,
    accountScope: ClientCacheAccountScope,
    reasonLabel: String,
    logWarning: (String) -> Unit = ::logBrowserPersistenceWarning,
) {
    withContext(NonCancellable) {
        val store = try {
            openCacheStore()
        } catch (failure: Throwable) {
            logClientCacheClearOutcome(
                reasonLabel,
                ClientCacheClearOutcome.Unconfirmed("Could not open client cache store: ${failure.browserDiagnostic()}"),
                logWarning,
            )
            return@withContext
        }
        try {
            val outcome = try {
                store.clearAccount(accountScope)
            } catch (failure: Throwable) {
                ClientCacheClearOutcome.Unconfirmed(failure.browserDiagnostic())
            }
            logClientCacheClearOutcome(reasonLabel, outcome, logWarning)
        } finally {
            try {
                store.closeAsync()
            } catch (closeFailure: Throwable) {
                logWarning("Could not close client cache store: ${closeFailure.browserDiagnostic()}")
            }
        }
    }
}

/**
 * Formats independent clear receipts for `client-state.db` (drafts/tabs/preferences) and
 * `client-cache.db` (cached history summaries).
 *
 * Reports overall persistent deletion success ([UiTextRole.Supporting]) only when BOTH stores
 * confirm [ClientLocalStoreDurability.Persistent] and [ClientCacheDurability.Persistent].
 */
internal fun formatBrowserDataClearFeedback(
    localOutcome: LocalBrowserDataClearOutcome,
    cacheOutcome: ClientCacheClearOutcome,
    targets: String,
): BrowserDataClearUi.Feedback {
    val localPersistent = localOutcome is LocalBrowserDataClearOutcome.Cleared &&
        localOutcome.durability == ClientLocalStoreDurability.Persistent
    val cachePersistent = cacheOutcome.confirmedPersistent
    if (localPersistent && cachePersistent) {
        return BrowserDataClearUi.Feedback(
            "Kodex cleared local browser data and cached history summaries from persistent storage. " +
                "Open workspaces may save data again.\n\n$targets",
            UiTextRole.Supporting,
        )
    }
    val localLine = when (localOutcome) {
        is LocalBrowserDataClearOutcome.Cleared -> when (localOutcome.durability) {
            ClientLocalStoreDurability.Persistent ->
                "Local browser data (drafts, tabs and preferences): cleared from persistent storage."
            ClientLocalStoreDurability.InMemory ->
                "Local browser data (drafts, tabs and preferences): cleared only the current in-memory copy; persistent records may remain."
            ClientLocalStoreDurability.Unknown ->
                "Local browser data (drafts, tabs and preferences): finished, but Kodex can’t confirm that persistent records were cleared."
        }
        is LocalBrowserDataClearOutcome.Failed ->
            "Local browser data (drafts, tabs and preferences): couldn’t confirm the clear result.\n${localOutcome.diagnostic}"
    }
    val cacheLine = when (cacheOutcome) {
        is ClientCacheClearOutcome.Cleared -> when (cacheOutcome.durability) {
            ClientCacheDurability.Persistent ->
                "Cached history summaries: cleared from persistent storage."
            ClientCacheDurability.InMemory ->
                "Cached history summaries: cleared only the current in-memory copy; persistent records may remain."
        }
        is ClientCacheClearOutcome.Unconfirmed ->
            "Cached history summaries: couldn’t confirm that persistent records were cleared (${protectBrowserDiagnostic(cacheOutcome.reason)})."
    }
    return BrowserDataClearUi.Feedback(
        "$localLine\n$cacheLine\n\n$targets",
        UiTextRole.Error,
    )
}

internal fun logClientCacheClearOutcome(
    reasonLabel: String,
    outcome: ClientCacheClearOutcome,
    logWarning: (String) -> Unit = ::logBrowserPersistenceWarning,
) {
    when (outcome) {
        is ClientCacheClearOutcome.Cleared -> when (outcome.durability) {
            ClientCacheDurability.Persistent -> Unit
            ClientCacheDurability.InMemory -> logWarning(
                "$reasonLabel cleared only the current in-memory client cache copy. Persistent cache records may remain.",
            )
        }
        is ClientCacheClearOutcome.Unconfirmed -> logWarning(
            "$reasonLabel could not confirm that client cache records were cleared from persistent storage: " +
                protectBrowserDiagnostic(outcome.reason),
        )
    }
}
