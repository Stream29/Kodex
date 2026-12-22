package io.github.stream29.kodex.utils.localstorage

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

/**
 * Client preferences and drafts, never credentials, authentication state, or evictable caches.
 *
 * Intentionally does not implement synchronous [AutoCloseable]; callers must close via [closeAsync]
 * or [useAsync]. Closing is idempotent, never deletes persisted data, immediately rejects new reads
 * and writes with [IllegalStateException], and shares the same completion or failure across
 * concurrent and subsequent [closeAsync] calls.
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
public class LocalStorageIOException(message: String) : IllegalStateException(message)

/** Opens lazily on first use. Closing the store never deletes persisted state. */
public expect fun openClientLocalStore(
    location: ClientLocalStoreLocation = ClientLocalStoreLocation.Default,
): ClientLocalStore

public expect fun inMemoryClientLocalStore(): ClientLocalStore
