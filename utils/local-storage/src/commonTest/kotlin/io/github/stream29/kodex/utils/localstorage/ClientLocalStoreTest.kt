package io.github.stream29.kodex.utils.localstorage

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.utils.sqlite.SqliteDurabilityPolicy
import io.github.stream29.kodex.utils.sqlite.SqliteLocation
import io.github.stream29.kodex.utils.sqlite.SqliteOpenConfig
import io.github.stream29.kodex.utils.sqlite.SqliteRecoveryPolicy
import io.github.stream29.kodex.utils.sqlite.SqliteSchema
import io.github.stream29.kodex.utils.sqlite.execute
import io.github.stream29.kodex.utils.sqlite.openSqliteDatabase
import io.github.stream29.kodex.utils.sqlite.useAsync
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

private val device = LocalStorageScope.Device

internal expect suspend fun withTempLocalStoreLocation(
    block: suspend (SqliteLocation.Persistent) -> Unit,
)

val commonLocalStoreTest by testSuite {
    test("validates names and isolates all scopes in pure in-memory store") {
        inMemoryClientLocalStore().use { store ->
            checkScopesAndValidation(store)
        }
    }

    test("enforces key and UTF-8 limits without losing existing entries in pure in-memory store") {
        inMemoryClientLocalStore().use { checkCapacity(it) }
    }

    test("SQLite Memory store validates scopes, enforces CTE capacity limits, and reports InMemory durability") {
        val store = openClientLocalStore(ClientLocalStoreLocation.Memory) as SqliteClientLocalStore
        try {
            assertEquals(
                ClientLocalStoreDurability.InMemory,
                store.putWithDurability(device, "ui.theme", "mode", "dark"),
            )
            assertEquals(
                ClientLocalStoreDurability.InMemory,
                store.probeDurability(device, "ui.theme", "mode"),
            )
            assertEquals(
                ClientLocalStoreDurability.InMemory,
                store.deleteWithDurability(device, "ui.theme", "mode"),
            )
            checkScopesAndValidation(store)
            checkCapacity(store)
        } finally {
            store.closeAsync()
        }
        assertFailsWith<IllegalStateException> {
            store.get(device, "ui.theme", "mode")
        }
    }

    test("SQLite Persistent store persists across reopen and maps underlying SQLite errors to LocalStorageIOException") {
        withTempLocalStoreLocation { location ->
            val backendA = LocalStorageScope.Backend("550e8400-e29b-41d4-a716-446655440001")
            val backendB = LocalStorageScope.Backend("550e8400-e29b-41d4-a716-446655440002")

            val first = openClientLocalStoreForTest(location)
            try {
                assertEquals(
                    ClientLocalStoreDurability.Persistent,
                    first.putWithDurability(backendA, "composer.drafts", "new-session", "draft-A"),
                )
                assertEquals(
                    ClientLocalStoreDurability.Persistent,
                    first.putWithDurability(backendB, "composer.drafts", "new-session", "draft-B"),
                )
                assertEquals(
                    ClientLocalStoreDurability.Persistent,
                    first.putWithDurability(device, "ui.sidebars", "layout", """{"v":1}"""),
                )
                // Replacement update must succeed and keep capacity accounting accurate.
                first.put(backendA, "composer.drafts", "new-session", "draft-A-updated")
            } finally {
                first.closeAsync()
            }

            val reopened = openClientLocalStoreForTest(location)
            try {
                assertEquals("draft-A-updated", reopened.get(backendA, "composer.drafts", "new-session"))
                assertEquals("draft-B", reopened.get(backendB, "composer.drafts", "new-session"))
                assertEquals("""{"v":1}""", reopened.get(device, "ui.sidebars", "layout"))
                assertEquals(
                    ClientLocalStoreDurability.Persistent,
                    reopened.deleteWithDurability(backendB, "composer.drafts", "new-session"),
                )
                assertNull(reopened.get(backendB, "composer.drafts", "new-session"))
            } finally {
                reopened.closeAsync()
            }

            // Bump user_version to an unsupported future schema; Strict must surface LocalStorageIOException
            // (never LocalStorageCapacityException) without deleting persisted data.
            openSqliteDatabase(
                SqliteOpenConfig(
                    location = location,
                    schema = ClientLocalStoreSchema,
                    durability = SqliteDurabilityPolicy.Full,
                    recovery = SqliteRecoveryPolicy.Strict,
                ),
            ).useAsync { raw ->
                raw.execute("PRAGMA user_version = 99")
            }
            val rejected = openClientLocalStoreForTest(location)
            try {
                assertFailsWith<LocalStorageIOException> {
                    rejected.get(backendA, "composer.drafts", "new-session")
                }
            } finally {
                rejected.closeAsync()
            }

            // Restore user_version=1 and confirm Strict left existing data untouched.
            openSqliteDatabase(
                SqliteOpenConfig(
                    location = location,
                    schema = SqliteSchema(version = 99, createStatements = listOf(CreateSchema)),
                    durability = SqliteDurabilityPolicy.Full,
                    recovery = SqliteRecoveryPolicy.Strict,
                ),
            ).useAsync { raw ->
                raw.execute("PRAGMA user_version = 1")
            }
            val restored = openClientLocalStoreForTest(location)
            try {
                assertEquals("draft-A-updated", restored.get(backendA, "composer.drafts", "new-session"))
            } finally {
                restored.closeAsync()
            }
        }
    }
}

private suspend fun checkScopesAndValidation(store: ClientLocalStore) {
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
