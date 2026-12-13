package io.github.stream29.kodex.utils.localstorage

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
    /** Native: ~/.kodex/client-state.db. Browser: SQLite in OPFS, with in-memory fallback. */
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
