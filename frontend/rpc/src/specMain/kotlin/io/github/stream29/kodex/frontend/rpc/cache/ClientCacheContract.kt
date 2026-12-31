package io.github.stream29.kodex.frontend.rpc.cache

import io.github.stream29.kodex.env.protocol.parseNormalizedBackendEndpoint
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.rpc.models.AuthSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

public const val ClientCacheDatabaseName: String = "client-cache"
public const val ClientCacheDatabaseFileName: String = "client-cache.db"
public const val ClientCacheBrowserPoolDirectory: String = ".kodex-client-cache-v1"

/** Frozen logical budget and latency limits for the shared client SQLite cache. */
public object ClientCacheBudget {
    /** Maximum logical payload size per cached entry (2 MiB). */
    public const val MaxEntryBytes: Long = 2L * 1024L * 1024L

    /** Maximum number of live logical entries across the shared cache database. */
    public const val MaxEntries: Int = 128

    /** Maximum sum of logical entry payload bytes across the shared cache database (16 MiB). */
    public const val MaxTotalPayloadBytes: Long = 16L * 1024L * 1024L

    /** Fixed entry lifetime from write time (24 hours); hits never renew TTL. */
    public const val EntryTtlMillis: Long = 24L * 60L * 60L * 1000L

    /** Maximum foreground wait time for a bounded history cache read. */
    public const val ForegroundReadTimeoutMillis: Long = 16L

    /** Maximum cached work-group candidates returned for a single `WindowQuery.Older` lookup. */
    public const val MaxHistoryOlderCandidates: Int = 32

    /** Minimum combined `itemCount + progressNoteCount` required for sealed work-group admission. */
    public const val MinHistoryWorkGroupTotalCount: Int = 32
}

/**
 * Physical placement of `client-cache.db`, strictly isolated from `client-state.db`.
 *
 * Recovery policy is derived from the host placement rather than left to arbitrary callers:
 * browser OPFS uses `Rebuild` on its dedicated pool, while native multi-process files use
 * `Strict` so active database/WAL/SHM files are never deleted underneath another process.
 */
public sealed interface ClientCacheLocation {
    /** Ephemeral in-memory SQLite cache (for tests or explicitly non-persistent hosts). */
    public data object Memory : ClientCacheLocation

    /**
     * Browser OPFS persistent cache using an isolated pool, Worker, and leader lock separate from
     * `client-state.db`.
     */
    public data class BrowserPersistent(
        public val poolDirectory: String = ClientCacheBrowserPoolDirectory,
    ) : ClientCacheLocation {
        init {
            require(
                poolDirectory.isNotBlank() &&
                    '/' !in poolDirectory &&
                    '\\' !in poolDirectory &&
                    '\u0000' !in poolDirectory &&
                    poolDirectory != "." &&
                    poolDirectory != ".." &&
                    !poolDirectory.startsWith(".kodex-local-sqlite-v1"),
            ) {
                "Invalid browser client cache pool directory: '$poolDirectory'."
            }
        }
    }

    /**
     * Native/JVM persistent cache file (`.../client-cache.db`), resolved by the host from
     * `KODEX_CACHE_DIR`, Windows `%LOCALAPPDATA%\kodex\cache`, or `<KodexHome>/cache`.
     */
    public data class NativePersistent(
        public val filePath: String,
    ) : ClientCacheLocation {
        init {
            require(filePath.isNotBlank() && '\u0000' !in filePath) {
                "Native client cache file path must not be blank or contain NUL."
            }
            val baseName = filePath.substringAfterLast('/').substringAfterLast('\\')
            require(baseName.isNotEmpty() && !baseName.equals("client-state.db", ignoreCase = true)) {
                "Client cache database path must remain isolated from client-state.db."
            }
        }
    }
}

/** Configuration for opening the shared client SQLite cache store. */
public data class ClientCacheOpenConfig(
    public val location: ClientCacheLocation,
    public val maxEntries: Int = ClientCacheBudget.MaxEntries,
    public val maxTotalPayloadBytes: Long = ClientCacheBudget.MaxTotalPayloadBytes,
    public val entryTtlMillis: Long = ClientCacheBudget.EntryTtlMillis,
) {
    init {
        require(maxEntries in 1..ClientCacheBudget.MaxEntries) {
            "Client cache maxEntries must be in 1..${ClientCacheBudget.MaxEntries}, got $maxEntries."
        }
        require(maxTotalPayloadBytes in 1L..ClientCacheBudget.MaxTotalPayloadBytes) {
            "Client cache maxTotalPayloadBytes must be in 1..${ClientCacheBudget.MaxTotalPayloadBytes}, got $maxTotalPayloadBytes."
        }
        require(entryTtlMillis in 1L..ClientCacheBudget.EntryTtlMillis) {
            "Client cache entryTtlMillis must be in 1..${ClientCacheBudget.EntryTtlMillis}, got $entryTtlMillis."
        }
    }
}

/** Physical medium confirmed by a completed SQLite cache operation. */
public enum class ClientCacheDurability {
    Persistent,
    InMemory,
}

/**
 * Honest durability receipt for an explicit clear or account revocation.
 *
 * Only [Cleared] with [ClientCacheDurability.Persistent] confirms persistent deletion.
 * Failures, disabled/closed stores, and in-memory fallbacks never report persistent deletion.
 */
public sealed interface ClientCacheClearOutcome {
    public val confirmedPersistent: Boolean

    public data class Cleared(
        public val durability: ClientCacheDurability,
    ) : ClientCacheClearOutcome {
        override val confirmedPersistent: Boolean
            get() = durability == ClientCacheDurability.Persistent
    }

    public data class Unconfirmed(
        public val reason: String,
    ) : ClientCacheClearOutcome {
        override val confirmedPersistent: Boolean
            get() = false
    }
}

/**
 * Account isolation boundary for shared client caching: credential-free canonical backend address,
 * `backendInstanceId`, `tenantId`, and `userId`.
 *
 * Role changes are handled by revoking and clearing this account scope rather than silently
 * swapping cache keys.
 */
public data class ClientCacheAccountScope(
    public val backendAddress: String,
    public val backendInstanceId: String,
    public val tenantId: TenantId,
    public val userId: UserId,
) {
    init {
        val canonical = normalizeBackendAddress(backendAddress)
        require(backendAddress == canonical) {
            "ClientCacheAccountScope.backendAddress must be canonical and credential-free."
        }
        require(
            backendInstanceId.isNotBlank() &&
                backendInstanceId.length <= 256 &&
                backendInstanceId.none { ch -> ch.isWhitespace() || ch.isISOControl() },
        ) {
            "Invalid ClientCacheAccountScope.backendInstanceId."
        }
    }

    public companion object {
        /** Normalizes a backend URL into its canonical, credential-free HTTP base URL. */
        public fun normalizeBackendAddress(rawBackendUrl: String): String =
            parseNormalizedBackendEndpoint(rawBackendUrl, stripAgentConnectSuffix = true).httpBaseUrl

        /** Constructs a canonical [ClientCacheAccountScope] by normalizing [rawBackendUrl]. */
        public fun of(
            rawBackendUrl: String,
            backendInstanceId: String,
            tenantId: TenantId,
            userId: UserId,
        ): ClientCacheAccountScope = ClientCacheAccountScope(
            backendAddress = normalizeBackendAddress(rawBackendUrl),
            backendInstanceId = backendInstanceId,
            tenantId = tenantId,
            userId = userId,
        )

        /**
         * Derives an account cache scope from an authenticated [AuthSession] and host [rawBackendUrl].
         * Returns `null` if the session is unauthenticated, missing subject identity, or if the
         * backend URL cannot be canonically normalized without credentials.
         */
        public fun fromSession(
            rawBackendUrl: String,
            session: AuthSession,
        ): ClientCacheAccountScope? {
            if (!session.authenticated) return null
            val instanceId = session.backendInstanceId ?: return null
            val tenantId = session.tenantId ?: return null
            val userId = session.userId ?: return null
            return try {
                of(
                    rawBackendUrl = rawBackendUrl,
                    backendInstanceId = instanceId,
                    tenantId = tenantId,
                    userId = userId,
                )
            } catch (_: IllegalArgumentException) {
                null
            }
        }
    }
}

/**
 * Opaque fencing token captured during a bound cache lookup.
 *
 * Ties response verification, conditional writeback, and quarantine back to the exact
 * [BoundClientCacheAccount] instance, account scope, business protocol, and SQLite epoch observed
 * before the remote request started.
 */
public class ClientCacheEpochToken internal constructor(
    internal val bindingRef: Any,
    internal val scopeKey: String,
    internal val businessProtocol: String,
    internal val epoch: String,
) {
    override fun equals(other: Any?): Boolean =
        this === other || (
            other is ClientCacheEpochToken &&
                bindingRef === other.bindingRef &&
                scopeKey == other.scopeKey &&
                businessProtocol == other.businessProtocol &&
                epoch == other.epoch
            )

    override fun hashCode(): Int {
        var result = bindingRef.hashCode()
        result = 31 * result + scopeKey.hashCode()
        result = 31 * result + businessProtocol.hashCode()
        result = 31 * result + epoch.hashCode()
        return result
    }

    override fun toString(): String = "ClientCacheEpochToken(redacted)"
}

/**
 * Workspace-level shared SQLite cache store owned by `:frontend-rpc` and configured by Web or
 * Native hosts.
 *
 * Intentionally exposes only account lifecycle, explicit clear, async close, and typed structured
 * domain ports—never a raw key-value byte write surface.
 *
 * Opens SQLite asynchronously; reads before readiness bypass immediately without blocking.
 * Closing stops accepting new operations, releases resources via [closeAsync], and never deletes
 * persisted cache records.
 */
public interface ClientCacheStore {
    /**
     * Binds an authenticated workspace to [scope] and [businessProtocol] without blocking.
     *
     * Lazily acquires the account's existing random epoch inside a single transaction
     * (`INSERT OR IGNORE` then `SELECT`) so parallel tabs or TUI processes never overwrite it.
     */
    public fun bindAccount(
        scope: ClientCacheAccountScope,
        businessProtocol: String,
        initialRole: TenantRole? = null,
    ): BoundClientCacheAccount

    /**
     * Synchronously revokes all in-process bindings for [scope], discards their pending writes,
     * and atomically rotates the account epoch while deleting all cached projections and versions
     * for [scope] in one SQLite transaction.
     */
    public suspend fun clearAccount(scope: ClientCacheAccountScope): ClientCacheClearOutcome

    /**
     * Synchronously revokes all in-process bindings across every account in this store, discards
     * pending writes, and atomically rotates all stored epochs while deleting all cached entries.
     *
     * Callers must use [clearAccount] for single-account clear/logout and must not call this for
     * offline logouts whose account identity cannot be verified.
     */
    public suspend fun clearAll(): ClientCacheClearOutcome

    /**
     * Idempotently stops accepting new operations, detaches active bindings without clearing
     * persisted data, and closes the underlying SQLite handle asynchronously.
     */
    public suspend fun closeAsync()
}

/**
 * Authenticated workspace handle bound to one [ClientCacheAccountScope], one [businessProtocol],
 * and one immutable captured account epoch.
 *
 * Once revoked, detached, or epoch-mismatched, this handle permanently bypasses all reads and
 * drops all writes until the workspace explicitly creates a new binding.
 */
public interface BoundClientCacheAccount {
    public val scope: ClientCacheAccountScope
    public val businessProtocol: String
    public val initialRole: TenantRole?

    /** Typed History structure cache port for `WindowQuery.Older` consumers. */
    public val history: HistorySummaryCachePort

    /** Typed Context Inspection structure-manifest cache port on the same shared store. */
    public val contextAxis: ContextAxisCachePort

    /**
     * Non-blocking fast check that [epochToken] belongs to this binding and that neither this
     * binding nor the backing store has been revoked, detached, epoch-mismatched, or closed.
     */
    public fun isEpochTokenCurrent(epochToken: ClientCacheEpochToken): Boolean

    /**
     * Stops further reads and writes for this local page or workspace instance without rotating
     * the persisted epoch or deleting persisted cache entries.
     */
    public fun detach()

    /**
     * Revokes this account binding and atomically rotates the account's epoch while deleting all
     * cached records for [scope] across all protocol and projection versions.
     */
    public suspend fun revoke(): ClientCacheClearOutcome

    /**
     * If [initialRole] is known and differs from [observedRole], immediately revokes this account
     * and atomically clears all cached entries for [scope]. Returns `null` when the role has not
     * changed or [initialRole] was not captured.
     */
    public suspend fun revokeIfRoleChanged(observedRole: TenantRole): ClientCacheClearOutcome?
}

public suspend inline fun <T> ClientCacheStore.useAsync(
    block: (ClientCacheStore) -> T,
): T {
    var primaryFailure: Throwable? = null
    return try {
        block(this)
    } catch (failure: Throwable) {
        primaryFailure = failure
        throw failure
    } finally {
        withContext(NonCancellable) {
            try {
                closeAsync()
            } catch (closeFailure: Throwable) {
                val existing = primaryFailure
                if (existing != null) {
                    if (existing !== closeFailure) {
                        existing.addSuppressed(closeFailure)
                    }
                } else {
                    throw closeFailure
                }
            }
        }
    }
}

/**
 * Opens the shared client SQLite cache store. Database initialization proceeds asynchronously in
 * the background so workspace startup never blocks on SQLite readiness.
 */
public expect fun openClientCacheStore(
    config: ClientCacheOpenConfig,
    parentScope: CoroutineScope? = null,
): ClientCacheStore
