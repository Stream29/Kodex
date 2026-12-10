package io.github.stream29.kodex.utils.localstorage

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

public actual suspend fun preloadCachedNamespaceStore(
    store: ClientLocalStore,
    storageScope: LocalStorageScope,
    namespace: String,
    coroutineScope: CoroutineScope,
    debounceMillis: Long,
    onStorageError: () -> Unit,
): CachedNamespaceStore {
    validateNamespace(storageScope, namespace)
    require(debounceMillis > 0) { "Debounce time must be positive." }
    val initial = try {
        store.getNamespace(storageScope, namespace)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        runCatching(onStorageError)
        emptyMap()
    }
    return DebouncedNamespaceStore(store, storageScope, namespace, initial, coroutineScope, debounceMillis, onStorageError)
}

private class DebouncedNamespaceStore(
    private val store: ClientLocalStore,
    private val storageScope: LocalStorageScope,
    private val namespace: String,
    initial: Map<String, String>,
    scope: CoroutineScope,
    debounceMillis: Long,
    private val onStorageError: () -> Unit,
) : CachedNamespaceStore {
    private val state = MutableStateFlow(initial.toMap())
    override val entries: StateFlow<Map<String, String>> = state.asStateFlow()
    private val edits = Mutex()
    private val writes = Mutex()
    private val changed = Channel<Unit>(Channel.CONFLATED)
    private class Edit(val value: String?)
    private val pending = linkedMapOf<String, Edit>()

    init {
        scope.launch {
            for (signal in changed) {
                while (withTimeoutOrNull(debounceMillis) { changed.receive() } != null) {
                    // Restart the quiet period on a new edit.
                }
                flush()
            }
        }
    }

    override suspend fun put(key: String, value: String) {
        validateValue(value)
        update(key, value)
    }

    override suspend fun delete(key: String) = update(key, null)

    private suspend fun update(key: String, value: String?) {
        validateKey(key)
        edits.withLock {
            val next = if (value == null) state.value - key else state.value + (key to value)
            validateCapacity(next)
            state.value = next
            pending.remove(key)
            pending[key] = Edit(value)
            changed.trySend(Unit)
        }
    }

    override suspend fun flush(): Unit = withContext(NonCancellable) {
        writes.withLock {
            val batch = edits.withLock { pending.toMap() }
            for ((key, edit) in batch) {
                try {
                    if (edit.value == null) store.delete(storageScope, namespace, key)
                    else store.put(storageScope, namespace, key, edit.value)
                    edits.withLock { if (pending[key] === edit) pending.remove(key) }
                } catch (_: Exception) {
                    // Keep the optimistic value and the pending write for the next explicit flush/edit.
                    runCatching(onStorageError)
                }
            }
        }
    }
}
