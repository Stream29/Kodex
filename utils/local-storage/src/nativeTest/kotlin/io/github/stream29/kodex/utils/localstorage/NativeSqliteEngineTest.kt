package io.github.stream29.kodex.utils.localstorage

import de.infix.testBalloon.framework.core.testSuite
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.files.SystemTemporaryDirectory
import kotlinx.io.writeString
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

val nativeLocalStoreTest by testSuite {
    test("statically provides SQLite 3.54.1 and thread-safe configuration") {
        NativeSqliteEngine(ClientLocalStoreLocation.Memory).use { engine ->
            assertEquals(listOf(listOf("3.54.1")), engine.query("SELECT sqlite_version()", emptyList()))
            assertEquals(listOf(listOf("1", "1")), engine.query(
                "SELECT sqlite_compileoption_used('THREADSAFE=1'), sqlite_compileoption_used('OMIT_LOAD_EXTENSION')",
                emptyList(),
            ))
        }
    }

    test("WAL survives reopening and supports two writers") {
        withTemporaryDatabase { file ->
            val location = ClientLocalStoreLocation.File(file.toString())
            val scope = LocalStorageScope.Device
            openClientLocalStore(location).use { first ->
                assertFalse(SystemFileSystem.exists(file))
                first.put(scope, "ui", "literal", "A\u0000💾")
                openClientLocalStore(location).use { second ->
                    coroutineScope {
                        val writes = listOf(first, second).mapIndexed { writer, store ->
                            async {
                                repeat(25) { store.put(scope, "ui", "$writer:$it", "$it") }
                            }
                        }
                        writes.forEach { it.await() }
                    }
                    assertTrue(SystemFileSystem.exists(Path("${file}-wal")))
                }
            }
            NativeSqliteEngine(location).use { engine ->
                assertEquals(listOf(listOf("wal")), engine.query("PRAGMA journal_mode", emptyList()))
                assertEquals(listOf(listOf("2")), engine.query("PRAGMA synchronous", emptyList()))
                assertEquals(listOf(listOf("5000")), engine.query("PRAGMA busy_timeout", emptyList()))
                assertEquals(listOf(listOf("1")), engine.query("PRAGMA foreign_keys", emptyList()))
                val store = SqliteClientLocalStore(engine)
                assertEquals("A\u0000💾", store.get(scope, "ui", "literal"))
                assertEquals(51, store.getNamespace(scope, "ui").size)
            }
        }
    }

    test("SQLite enforces namespace capacity atomically") {
        openClientLocalStore(ClientLocalStoreLocation.Memory).use { checkCapacity(it) }
    }

    test("STRICT schema and scope combinations are enforced by SQLite") {
        NativeSqliteEngine(ClientLocalStoreLocation.Memory).use { engine ->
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

    test("corrupt database is not erased") {
        withTemporaryDatabase { file ->
            SystemFileSystem.sink(file).buffered().use { it.writeString("not a SQLite database".repeat(32)) }
            val scope = LocalStorageScope.Device
            openClientLocalStore(ClientLocalStoreLocation.File(file.toString())).use { store ->
                assertFailsWith<LocalStorageIOException> { store.getNamespace(scope, "ui") }
                assertFailsWith<LocalStorageIOException> { store.put(scope, "ui", "draft", "in memory") }
                assertEquals("not a SQLite database".length * 32L, SystemFileSystem.metadataOrNull(file)?.size)
            }
        }
    }
}

private suspend fun withTemporaryDatabase(block: suspend (Path) -> Unit) {
    val fs = SystemFileSystem
    val root = Path(SystemTemporaryDirectory, "kodex-local-state-${Uuid.random()}")
    fs.createDirectories(root)
    val file = Path(root, "client-state.db")
    try {
        block(file)
    } finally {
        fs.list(root).forEach { fs.delete(it) }
        fs.delete(root)
    }
}
