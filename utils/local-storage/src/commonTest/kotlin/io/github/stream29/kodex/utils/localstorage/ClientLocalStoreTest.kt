@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.utils.localstorage

import de.infix.testBalloon.framework.core.testSuite
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

private val device = LocalStorageScope.Device

val commonLocalStoreTest by testSuite {
    test("validates names and isolates all scopes") {
        inMemoryClientLocalStore().use { store ->
            val backend = LocalStorageScope.Backend("host-A")
            store.put(device, "editor.drafts", "A:1", "device")
            store.put(backend, "editor.drafts", "A:1", "backend")
            assertEquals("device", store.get(device, "editor.drafts", "A:1"))
            assertEquals(mapOf("A:1" to "backend"), store.getNamespace(backend, "editor.drafts"))
            assertEquals(emptyMap(), store.getNamespace(LocalStorageScope.Backend("host-B"), "editor.drafts"))
            assertFailsWith<LocalStorageValidationException> { store.getNamespace(device, "UI") }
            assertFailsWith<LocalStorageValidationException> { store.getNamespace(LocalStorageScope.Backend(""), "ui") }
            assertFailsWith<LocalStorageValidationException> { store.getNamespace(LocalStorageScope.Backend("a/b"), "ui") }
            assertFailsWith<LocalStorageValidationException> { store.delete(device, "ui", "/") }
            assertFailsWith<LocalStorageValidationException> { store.get(device, "ui", "x".repeat(129)) }
            store.delete(device, "editor.drafts", "A:1")
            assertNull(store.get(device, "editor.drafts", "A:1"))
        }
    }

    test("enforces key and UTF-8 limits without losing existing entries") {
        inMemoryClientLocalStore().use { checkCapacity(it) }
    }

    test("cache preloads, coalesces by key, and flushes") {
        runTest {
            inMemoryClientLocalStore().use { store ->
                store.put(device, "ui", "initial", "yes")
                val cache = preloadCachedNamespaceStore(store, device, "ui", backgroundScope)
                assertEquals(mapOf("initial" to "yes"), cache.entries.value)
                cache.put("width", "1")
                advanceTimeBy(200)
                cache.put("width", "2")
                advanceTimeBy(100)
                assertNull(store.get(device, "ui", "width"))
                advanceTimeBy(150)
                runCurrent()
                assertEquals("2", store.get(device, "ui", "width"))
                cache.delete("initial")
                withContext(NonCancellable) { cache.flush() }
                assertEquals(mapOf("width" to "2"), store.getNamespace(device, "ui"))
            }
        }
    }

    test("cache isolates preload and write failure and retains edits for a later flush") {
        runTest {
            inMemoryClientLocalStore().use { backing ->
                var available = false
                var warnings = 0
                val store = object : ClientLocalStore by backing {
                    override suspend fun getNamespace(scope: LocalStorageScope, namespace: String): Map<String, String> {
                        check(available)
                        return backing.getNamespace(scope, namespace)
                    }

                    override suspend fun put(scope: LocalStorageScope, namespace: String, key: String, value: String) {
                        check(available)
                        backing.put(scope, namespace, key, value)
                    }
                }
                val cache = preloadCachedNamespaceStore(store, device, "ui", backgroundScope, onStorageError = { warnings++ })
                cache.put("draft", "unsaved")
                cache.flush()
                assertEquals(mapOf("draft" to "unsaved"), cache.entries.value)
                assertEquals(2, warnings)
                available = true
                cache.flush()
                assertEquals("unsaved", backing.get(device, "ui", "draft"))
            }
        }
    }
}

internal suspend fun checkCapacity(store: ClientLocalStore) {
    val exact = "é".repeat(32_768)
    assertFailsWith<LocalStorageValidationException> { store.put(device, "bytes", "big", exact + "x") }
    repeat(8) { store.put(device, "bytes", "$it", exact) }
    assertFailsWith<LocalStorageCapacityException> { store.put(device, "bytes", "9", "x") }
    assertEquals(exact, store.get(device, "bytes", "0"))
    store.put(device, "bytes", "0", exact)
    repeat(256) { store.put(device, "keys", "$it", "") }
    assertFailsWith<LocalStorageCapacityException> { store.put(device, "keys", "256", "") }
    assertEquals(256, store.getNamespace(device, "keys").size)
}
