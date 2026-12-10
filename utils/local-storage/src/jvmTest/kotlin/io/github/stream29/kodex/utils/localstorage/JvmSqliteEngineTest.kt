package io.github.stream29.kodex.utils.localstorage

import de.infix.testBalloon.framework.core.testSuite
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

val jvmLocalStoreTest by testSuite {
    test("SQLite enforces namespace capacity atomically") {
        openClientLocalStore(ClientLocalStoreLocation.Memory).use { checkCapacity(it) }
    }

    test("STRICT schema and scope combinations are enforced by SQLite") {
        JvmSqliteEngine(ClientLocalStoreLocation.Memory).use { engine ->
            assertEquals(listOf(listOf("1")), engine.query(ReadSchemaVersion, emptyList()))
            assertEquals(listOf(listOf("1")), engine.query(
                "SELECT strict FROM pragma_table_list WHERE name='client_local_kv'", emptyList(),
            ))
            assertFailsWith<LocalStorageIOException> {
                engine.query("INSERT INTO client_local_kv VALUES ('device', 'invalid', 'ui', 'k', 'v', 1)", emptyList())
            }
            assertFailsWith<LocalStorageIOException> {
                engine.query("INSERT INTO client_local_kv VALUES ('device', '', 'ui', 'k', 'v', 'not-an-integer')", emptyList())
            }
        }
    }

    test("JDBC file survives close and reopen") {
        val root = Files.createTempDirectory("kodex-local-state")
        try {
            val file = ClientLocalStoreLocation.File(root.resolve("client-state.db").toString())
            openClientLocalStore(file).use { it.put(LocalStorageScope.Device, "ui", "literal", "a\u0000💾") }
            openClientLocalStore(file).use { assertEquals("a\u0000💾", it.get(LocalStorageScope.Device, "ui", "literal")) }
        } finally {
            root.toFile().deleteRecursively()
        }
    }
}
