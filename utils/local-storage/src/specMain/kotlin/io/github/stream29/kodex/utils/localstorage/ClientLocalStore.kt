package io.github.stream29.kodex.utils.localstorage

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow

public sealed interface LocalStorageScope {
    public data object Device : LocalStorageScope
    public data class Backend(val backendKey: String) : LocalStorageScope
}

/** Client preferences and drafts, never credentials, authentication state, or evictable caches. */
public interface ClientLocalStore : AutoCloseable {
    public suspend fun get(scope: LocalStorageScope, namespace: String, key: String): String?
    public suspend fun getNamespace(scope: LocalStorageScope, namespace: String): Map<String, String>
    public suspend fun put(scope: LocalStorageScope, namespace: String, key: String, value: String)
    public suspend fun delete(scope: LocalStorageScope, namespace: String, key: String)
}

public sealed interface ClientLocalStoreLocation {
    /** Native/JVM: ~/.kodex/client-state.db. Browser: SQLite in OPFS, with in-memory fallback. */
    public data object Default : ClientLocalStoreLocation
    public data class File(val path: String) : ClientLocalStoreLocation
    public data object Memory : ClientLocalStoreLocation
    /** Browser only; the authenticated loopback host owns the database and backend identity. */
    public data object Loopback : ClientLocalStoreLocation
}

public class LocalStorageValidationException(message: String) : IllegalArgumentException(message)
public class LocalStorageCapacityException : IllegalStateException("Client local namespace capacity exceeded.")
public class LocalStorageIOException(message: String) : IllegalStateException(message)

/** Opens lazily on first use. Closing the store never deletes persisted state. */
public expect fun openClientLocalStore(
    location: ClientLocalStoreLocation = ClientLocalStoreLocation.Default,
): ClientLocalStore

public expect fun inMemoryClientLocalStore(): ClientLocalStore

public interface CachedNamespaceStore {
    public val entries: StateFlow<Map<String, String>>
    public suspend fun put(key: String, value: String)
    public suspend fun delete(key: String)

    /** Attempts outstanding writes even during cancellation; failed entries remain available in memory. */
    public suspend fun flush()
}

/**
 * Preloads once before returning. The coroutine scope owns the debounce job; flush before closing
 * the underlying store. [onStorageError] is a value-free diagnostic, not a retry hook.
 */
public expect suspend fun preloadCachedNamespaceStore(
    store: ClientLocalStore,
    storageScope: LocalStorageScope,
    namespace: String,
    coroutineScope: CoroutineScope,
    debounceMillis: Long = 250,
    onStorageError: () -> Unit = { println("Client local storage I/O failed.") },
): CachedNamespaceStore
