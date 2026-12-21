package io.github.stream29.kodex.utils.localstorage

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

private val device = LocalStorageScope.Device

val commonLocalStoreTest by testSuite {
    test("validates names and isolates all scopes in pure in-memory store") {
        inMemoryClientLocalStore().use { store ->
            val backendA = LocalStorageScope.Backend("host-A")
            val backendB = LocalStorageScope.Backend("host-B")
            assertEquals(ClientLocalStoreDurability.InMemory, store.putWithDurability(device, "editor.drafts", "A:1", "device"))
            assertEquals(ClientLocalStoreDurability.InMemory, store.putWithDurability(backendA, "editor.drafts", "A:1", "backend"))
            assertEquals(ClientLocalStoreDurability.InMemory, store.probeDurability(device, "editor.drafts", "A:1"))
            assertEquals("device", store.get(device, "editor.drafts", "A:1"))
            assertEquals(mapOf("A:1" to "backend"), store.getNamespace(backendA, "editor.drafts"))
            assertEquals(emptyMap(), store.getNamespace(backendB, "editor.drafts"))
            assertFailsWith<LocalStorageValidationException> { store.getNamespace(device, "UI") }
            assertFailsWith<LocalStorageValidationException> { store.getNamespace(LocalStorageScope.Backend(""), "ui") }
            assertFailsWith<LocalStorageValidationException> { store.getNamespace(LocalStorageScope.Backend("a/b"), "ui") }
            assertFailsWith<LocalStorageValidationException> { store.delete(device, "ui", "/") }
            assertFailsWith<LocalStorageValidationException> { store.get(device, "ui", "x".repeat(MaxKeyLength + 1)) }
            assertEquals(ClientLocalStoreDurability.InMemory, store.deleteWithDurability(device, "editor.drafts", "A:1"))
            assertNull(store.get(device, "editor.drafts", "A:1"))
        }
    }

    test("enforces key and UTF-8 capacity limits without losing existing entries") {
        inMemoryClientLocalStore().use { store ->
            val exact = "é".repeat(MaxValueBytes / 2)
            assertFailsWith<LocalStorageValidationException> { store.put(device, "bytes", "big", exact + "x") }
            repeat(MaxNamespaceBytes / MaxValueBytes) { store.put(device, "bytes", "$it", exact) }
            assertFailsWith<LocalStorageCapacityException> { store.put(device, "bytes", "9", "x") }
            assertFailsWith<LocalStorageValidationException> { store.put(device, "bytes", "0", exact + "x") }
            assertEquals(exact, store.get(device, "bytes", "0"))
            // Replacing an existing entry at the capacity ceiling must succeed without double-counting.
            store.put(device, "bytes", "0", exact)
            repeat(MaxNamespaceKeys) { store.put(device, "keys", "$it", "") }
            assertFailsWith<LocalStorageCapacityException> { store.put(device, "keys", "$MaxNamespaceKeys", "") }
            assertEquals(MaxNamespaceKeys, store.getNamespace(device, "keys").size)
        }
    }

    test("closed store rejects subsequent reads and writes") {
        val store = inMemoryClientLocalStore()
        store.put(device, "ui.theme", "mode", "dark")
        store.close()
        assertFailsWith<IllegalStateException> { store.get(device, "ui.theme", "mode") }
        assertFailsWith<IllegalStateException> { store.put(device, "ui.theme", "mode", "light") }
    }
}
