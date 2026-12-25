package io.github.stream29.kodex.utils.localstorage

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow

public actual fun inMemoryClientLocalStore(): ClientLocalStore = InMemoryClientLocalStore()

internal class InMemoryClientLocalStore : ConditionalClientLocalStore {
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

    override suspend fun readForComparison(
        scope: LocalStorageScope,
        namespace: String,
        key: String,
    ): ClientLocalStoreReadResult? {
        val read = getWithDurability(scope, namespace, key)
        currentCoroutineContext().ensureActive()
        val text = read.value ?: return read
        val bytes = try {
            text.encodeToByteArray(throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            return null
        }
        return read.takeIf { bytes.decodeComparisonText() == text }
    }

    override suspend fun getSnapshotWithDurability(
        scope: LocalStorageScope,
        keysByNamespace: Map<String, Set<String>>,
    ): ClientLocalStoreSnapshot {
        val table = snapshot()
        val values = buildMap {
            for ((name, keys) in keysByNamespace) {
                if (keys.isEmpty()) continue
                validateNamespace(scope, name)
                val entries = table[Namespace(scope, name)].orEmpty()
                put(name, keys.associateWith { entries[it.also(::validateKey)] })
            }
        }
        currentCoroutineContext().ensureActive()
        return ClientLocalStoreSnapshot(
            values,
            if (values.isEmpty()) ClientLocalStoreDurability.Unknown else ClientLocalStoreDurability.InMemory,
        )
    }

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

    override suspend fun compareAndSetWithDurability(
        scope: LocalStorageScope,
        namespace: String,
        key: String,
        expected: String?,
        value: String?,
    ): ClientLocalStoreDurability? {
        snapshot()
        validateNamespace(scope, namespace)
        validateKey(key)
        validateConditionalValues(expected, value)
        val context = currentCoroutineContext()
        return update(scope, namespace) { entries ->
            context.ensureActive()
            when {
                entries[key] != expected -> null
                value == null -> entries - key
                else -> (entries + (key to value)).also(::validateCapacity)
            }
        }
    }

    override suspend fun clearNamespaces(
        targets: Map<LocalStorageScope, Set<String>>,
    ): ClientLocalStoreDurability {
        var current = snapshot()
        val addresses = buildSet {
            for ((scope, names) in targets) {
                for (name in names) {
                    validateNamespace(scope, name)
                    add(Namespace(scope, name))
                }
            }
        }
        if (addresses.isEmpty()) return ClientLocalStoreDurability.Unknown
        while (true) {
            currentCoroutineContext().ensureActive()
            if (state.compareAndSet(current, current - addresses)) return ClientLocalStoreDurability.InMemory
            current = snapshot()
        }
    }

    override suspend fun moveDeviceNamespaceIfBackendEmpty(
        backend: LocalStorageScope.Backend,
        namespace: String,
    ): ClientLocalStoreDurability {
        var current = snapshot()
        validateNamespace(backend, namespace)
        val source = Namespace(LocalStorageScope.Device, namespace)
        val target = Namespace(backend, namespace)
        while (true) {
            currentCoroutineContext().ensureActive()
            val entries = current[source]
            if (entries.isNullOrEmpty() || !current[target].isNullOrEmpty()) return ClientLocalStoreDurability.InMemory
            // Writes validate and replace private maps; sharing the same map preserves every entry.
            val updated = current.toMutableMap()
            updated[target] = entries
            updated.remove(source)
            if (state.compareAndSet(current, updated)) return ClientLocalStoreDurability.InMemory
            current = snapshot()
        }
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

    private fun update(
        scope: LocalStorageScope,
        namespace: String,
        edit: (Map<String, String>) -> Map<String, String>?,
    ): ClientLocalStoreDurability? {
        validateNamespace(scope, namespace)
        val address = Namespace(scope, namespace)
        do {
            val current = snapshot()
            val next = edit(current[address].orEmpty()) ?: return null
            val updated = if (next.isEmpty()) current - address else current + (address to next)
        } while (!state.compareAndSet(current, updated))
        return ClientLocalStoreDurability.InMemory
    }
}
