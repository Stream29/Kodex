package io.github.stream29.kodex.utils.localstorage

import kotlinx.coroutines.flow.MutableStateFlow

public actual fun inMemoryClientLocalStore(): ClientLocalStore = InMemoryClientLocalStore()

internal class InMemoryClientLocalStore : ClientLocalStore {
    private data class Namespace(val scope: LocalStorageScope, val name: String)
    private val state = MutableStateFlow<Map<Namespace, Map<String, String>>?>(emptyMap())

    override suspend fun get(scope: LocalStorageScope, namespace: String, key: String): String? {
        validateKey(key)
        return getNamespace(scope, namespace)[key]
    }

    override suspend fun getWithDurability(
        scope: LocalStorageScope,
        namespace: String,
        key: String,
    ): ClientLocalStoreReadResult = ClientLocalStoreReadResult(
        value = get(scope, namespace, key),
        durability = ClientLocalStoreDurability.InMemory,
    )

    override suspend fun getNamespace(scope: LocalStorageScope, namespace: String): Map<String, String> {
        validateNamespace(scope, namespace)
        return snapshot()[Namespace(scope, namespace)].orEmpty().toMap()
    }

    override suspend fun put(scope: LocalStorageScope, namespace: String, key: String, value: String) {
        validateKey(key)
        validateValue(value)
        update(scope, namespace) { (it + (key to value)).also(::validateCapacity) }
    }

    override suspend fun putWithDurability(
        scope: LocalStorageScope,
        namespace: String,
        key: String,
        value: String,
    ): ClientLocalStoreDurability {
        put(scope, namespace, key, value)
        return ClientLocalStoreDurability.InMemory
    }

    override suspend fun delete(scope: LocalStorageScope, namespace: String, key: String) {
        validateKey(key)
        update(scope, namespace) { it - key }
    }

    override suspend fun deleteWithDurability(
        scope: LocalStorageScope,
        namespace: String,
        key: String,
    ): ClientLocalStoreDurability {
        delete(scope, namespace, key)
        return ClientLocalStoreDurability.InMemory
    }

    override suspend fun probeDurability(
        scope: LocalStorageScope,
        namespace: String,
        key: String,
    ): ClientLocalStoreDurability = getWithDurability(scope, namespace, key).durability

    override suspend fun closeAsync() {
        state.value = null
    }

    private fun snapshot() = checkNotNull(state.value) { "Client local store is closed." }

    private fun update(scope: LocalStorageScope, namespace: String, edit: (Map<String, String>) -> Map<String, String>) {
        validateNamespace(scope, namespace)
        val address = Namespace(scope, namespace)
        do {
            val current = snapshot()
            val next = edit(current[address].orEmpty())
            val updated = if (next.isEmpty()) current - address else current + (address to next)
        } while (!state.compareAndSet(current, updated))
    }
}
