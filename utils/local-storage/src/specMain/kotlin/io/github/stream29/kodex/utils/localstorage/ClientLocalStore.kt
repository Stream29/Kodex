package io.github.stream29.kodex.utils.localstorage

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

public sealed interface LocalStorageScope {
    public data object Device : LocalStorageScope
    public data class Backend(val backendKey: String) : LocalStorageScope
}

public enum class ClientLocalStoreDurability {
    Unknown,
    Persistent,
    InMemory,
}

public data class ClientLocalStoreReadResult(
    public val value: String?,
    public val durability: ClientLocalStoreDurability,
)

/** Exact requested addresses, including absent keys, and the medium of that same snapshot. */
public data class ClientLocalStoreSnapshot(
    public val values: Map<String, Map<String, String?>>,
    public val durability: ClientLocalStoreDurability,
)

/**
 * Client preferences and drafts, never credentials, authentication state, or evictable caches.
 *
 * Intentionally does not implement synchronous [AutoCloseable]; callers must close via [closeAsync]
 * or [useAsync]. Closing is idempotent, never deletes persisted data, immediately rejects new
 * supported reads and writes with [IllegalStateException], and shares the same completion or
 * failure across concurrent and subsequent [closeAsync] calls. The default [clearNamespaces]
 * rejects all calls with [UnsupportedOperationException] before admission, even for empty
 * targets or a closed store.
 */
public interface ClientLocalStore {
    public suspend fun get(scope: LocalStorageScope, namespace: String, key: String): String?
    public suspend fun getWithDurability(
        scope: LocalStorageScope,
        namespace: String,
        key: String,
    ): ClientLocalStoreReadResult = ClientLocalStoreReadResult(
        value = get(scope, namespace, key),
        durability = ClientLocalStoreDurability.Unknown,
    )
    /**
     * Reads exactly each namespace's own keys at one point in one physical store. Null means
     * confirmed absence; check membership before indexing. Empty groups are omitted. An open
     * store with no actual addresses returns empty values and Unknown without opening or probing.
     * Do not mutate inputs during capture; implementations capture before suspending.
     *
     * @throws UnsupportedOperationException by default, before any other checks.
     * @throws IllegalStateException on closed supporting stores, even for empty requests.
     * @throws LocalStorageValidationException for any invalid actual address, before submission.
     * @throws LocalStorageIOException on storage, communication or malformed result failure.
     * @throws CancellationException if cancelled while waiting.
     */
    public suspend fun getSnapshotWithDurability(
        scope: LocalStorageScope,
        keysByNamespace: Map<String, Set<String>>,
    ): ClientLocalStoreSnapshot =
        throw UnsupportedOperationException("Consistent snapshot reading is not supported.")

    public suspend fun getNamespace(scope: LocalStorageScope, namespace: String): Map<String, String>
    public suspend fun put(scope: LocalStorageScope, namespace: String, key: String, value: String)
    public suspend fun delete(scope: LocalStorageScope, namespace: String, key: String)

    public suspend fun putWithDurability(
        scope: LocalStorageScope,
        namespace: String,
        key: String,
        value: String,
    ): ClientLocalStoreDurability {
        put(scope, namespace, key, value)
        return ClientLocalStoreDurability.Unknown
    }

    public suspend fun deleteWithDurability(
        scope: LocalStorageScope,
        namespace: String,
        key: String,
    ): ClientLocalStoreDurability {
        delete(scope, namespace, key)
        return ClientLocalStoreDurability.Unknown
    }

    /**
     * Atomically clears whole namespaces in one physical store. Each scope in [targets] pairs
     * only with the distinct, exact names in its own set. There are no wildcards, prefixes or
     * cross-group combinations. Empty groups name no addresses, not the entire scope.
     *
     * Supporting stores check for closure first, then snapshot and validate all actual addresses
     * before writing. Empty groups require no validation. Callers must not mutate the map or sets
     * during capture; implementations must not reread them after suspension or on retry.
     *
     * An open supporting store returns [ClientLocalStoreDurability.Unknown] for an empty map or
     * all-empty groups without opening, executing, probing or attempting a compare-and-set.
     * This means no operation and no medium evidence, never an uncertain commit or a suppressed
     * failure or cancellation. Nonempty targets execute even with zero matches and report the
     * batch's actual medium: [ClientLocalStoreDurability.Persistent] or [ClientLocalStoreDurability.InMemory].
     *
     * Store write order, not user confirmation time, determines the boundary. All matching
     * earlier writes are removed, including invalid historical keys and unknown value formats;
     * later writes are unaffected. Closing need not revoke admitted work. A queued request may
     * still run after cancellation. Do not automatically replay a batch without a success receipt.
     *
     * @throws UnsupportedOperationException if using the default, before any checks or access.
     * @throws IllegalStateException if a supporting store is closed, even for empty targets.
     * @throws LocalStorageValidationException if any actual backend key or namespace is invalid;
     * the whole batch is rejected before submission.
     * @throws LocalStorageIOException on execution, constraint, space, I/O or communication
     * failure. This does not prove the batch did not commit.
     * @throws CancellationException if waiting is cancelled; this proves neither nonexecution nor rollback.
     */
    public suspend fun clearNamespaces(
        targets: Map<LocalStorageScope, Set<String>>,
    ): ClientLocalStoreDurability =
        throw UnsupportedOperationException("Atomic namespace clearing is not supported.")

    /**
     * Atomically moves [namespace] from [LocalStorageScope.Device] to the same name in [backend]
     * within one physical store. If the source is empty or the target contains any key (even
     * identical data), leaves both unchanged. Otherwise validates the entire source, copies it
     * unchanged, verifies exact equality of both key/value sets, then deletes the source.
     * Never merges entries or accesses other backends. Confirmed rollback leaves no changes.
     *
     * Each call decides from current contents, not prior attempts or receipts. The first eligible
     * commit takes the source. If the target later becomes empty and a source remains, a new
     * call may move it. A normal return reports only this batch's medium, including when skipped;
     * it proves neither a move nor recovery nor clearing.
     *
     * A queued request may still run after cancellation. Timeout, lost acknowledgement or
     * cancellation can leave the outcome unknown. Unless non-submission or rollback is confirmed,
     * do not assume no change, compensate or automatically replay the operation.
     *
     * @throws IllegalStateException if the store is closed.
     * @throws LocalStorageValidationException if the backend key or namespace is invalid.
     * @throws LocalStorageIOException if source data selected for moving is invalid or exceeds
     * limits, verification fails, or a storage or communication error occurs.
     * @throws CancellationException if the operation or wait is cancelled.
     */
    public suspend fun moveDeviceNamespaceIfBackendEmpty(
        backend: LocalStorageScope.Backend,
        namespace: String,
    ): ClientLocalStoreDurability

    public suspend fun probeDurability(
        scope: LocalStorageScope,
        namespace: String,
        key: String,
    ): ClientLocalStoreDurability {
        get(scope, namespace, key)
        return ClientLocalStoreDurability.Unknown
    }

    public suspend fun closeAsync()
}

/** Optional atomic single-key writes. A separate read and unconditional write are not a substitute. */
public interface ConditionalClientLocalStore : ClientLocalStore {
    /**
     * Reads the exact text for [compareAndSetWithDurability] and the medium of that same read.
     * A null result means exact comparison is unavailable (the default returns it without
     * reading). Only a non-null result with a null value proves absence. Present text must
     * round-trip through strict UTF-8, including every leading U+FEFF.
     *
     * @throws IllegalStateException if a supporting store is closed at admission.
     * @throws LocalStorageValidationException if the backend, namespace or key is invalid.
     * @throws LocalStorageIOException on storage or communication failure.
     * @throws LocalStorageIOException.InvalidResult for a malformed or oversized result.
     * @throws CancellationException if the read or wait is cancelled.
     */
    public suspend fun readForComparison(
        scope: LocalStorageScope,
        namespace: String,
        key: String,
    ): ClientLocalStoreReadResult? = null

    /**
     * Compares the complete stored text with [expected] exactly, without normalization or
     * reserialization. Null matches only absence. On a match, stores [value] or deletes the
     * key if null, in the same atomic operation. Never writes if exact comparison is unavailable.
     *
     * Returns null on mismatch with no changes, otherwise the actual batch medium, including
     * when deleting an already absent key. Failure or cancellation after submission does not
     * prove rollback; do not automatically replay the request.
     *
     * @throws IllegalStateException if the store is closed at admission.
     * @throws LocalStorageValidationException before comparison if the backend, namespace or key
     * is invalid, either string cannot be strictly UTF-8 encoded, or [value] exceeds 64 KiB.
     * @throws LocalStorageCapacityException if a matching write would exceed namespace limits.
     * @throws LocalStorageIOException on storage or communication failure.
     * @throws CancellationException if the operation or wait is cancelled.
     */
    public suspend fun compareAndSetWithDurability(
        scope: LocalStorageScope,
        namespace: String,
        key: String,
        expected: String?,
        value: String?,
    ): ClientLocalStoreDurability?
}

public suspend inline fun <S : ClientLocalStore, T> S.useAsync(
    block: (S) -> T,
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

public sealed interface ClientLocalStoreLocation {
    /** Browser: SQLite in OPFS, with in-memory fallback. */
    public data object Default : ClientLocalStoreLocation
    public data object Memory : ClientLocalStoreLocation
}

public class LocalStorageValidationException(message: String) : IllegalArgumentException(message)
public class LocalStorageCapacityException : IllegalStateException("Client local namespace capacity exceeded.")
/** [definitelyNotDispatched] proves only that this batch cannot execute, not that replay is safe. */
public open class LocalStorageIOException(
    message: String,
    public val definitelyNotDispatched: Boolean,
) : IllegalStateException(message) {
    public constructor(message: String) : this(message, false)

    /** Invalid responses must not be retried as transient read failures. */
    public class InvalidResult(message: String, definitelyNotDispatched: Boolean = false) :
        LocalStorageIOException(message, definitelyNotDispatched)
}

/** Opens lazily on first use. Closing the store never deletes persisted state. */
public expect fun openClientLocalStore(
    location: ClientLocalStoreLocation = ClientLocalStoreLocation.Default,
): ClientLocalStore

public expect fun inMemoryClientLocalStore(): ClientLocalStore
