package io.github.stream29.kodex.utils.localstorage

import de.infix.testBalloon.framework.core.testSuite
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
}

internal suspend fun checkCapacity(store: ClientLocalStore) {
    val exact = "é".repeat(MaxValueBytes / 2)
    assertFailsWith<LocalStorageValidationException> { store.put(device, "bytes", "big", exact + "x") }
    repeat(MaxNamespaceBytes / MaxValueBytes) { store.put(device, "bytes", "$it", exact) }
    assertFailsWith<LocalStorageCapacityException> { store.put(device, "bytes", "9", "x") }
    assertFailsWith<LocalStorageValidationException> { store.put(device, "bytes", "0", exact + "x") }
    assertEquals(exact, store.get(device, "bytes", "0"))
    store.put(device, "bytes", "0", exact)
    repeat(MaxNamespaceKeys) { store.put(device, "keys", "$it", "") }
    assertFailsWith<LocalStorageCapacityException> { store.put(device, "keys", "$MaxNamespaceKeys", "") }
    assertEquals(MaxNamespaceKeys, store.getNamespace(device, "keys").size)
}
