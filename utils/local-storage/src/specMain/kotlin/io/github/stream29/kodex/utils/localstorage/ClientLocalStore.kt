package io.github.stream29.kodex.utils.localstorage

public sealed interface LocalStorageScope {
    public data object Device : LocalStorageScope
    public data class Backend(val backendKey: String) : LocalStorageScope
}

public enum class ClientLocalStoreDurability {
    Unknown,
    Persistent,
    InMemory,
}

/** Client preferences and drafts, never credentials, authentication state, or evictable caches. */
public interface ClientLocalStore : AutoCloseable {
    public suspend fun get(scope: LocalStorageScope, namespace: String, key: String): String?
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
