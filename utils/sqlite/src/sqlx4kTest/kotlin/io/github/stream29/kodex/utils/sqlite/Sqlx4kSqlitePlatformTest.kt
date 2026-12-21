package io.github.stream29.kodex.utils.sqlite

import de.infix.testBalloon.framework.core.testSuite
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.files.SystemTemporaryDirectory
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

@OptIn(ExperimentalUuidApi::class)
internal actual suspend fun withTempPersistentLocation(
    name: String,
    block: suspend (SqliteLocation.Persistent) -> Unit,
) {
    val dir = Path(SystemTemporaryDirectory, "kodex-sqlite-test-$name-${Uuid.random()}")
    SystemFileSystem.createDirectories(dir, mustCreate = false)
    val dbPath = Path(dir, "$name.db").toString()
    try {
        block(SqliteLocation.Persistent(name = name, nativeFilePath = dbPath))
    } finally {
        deleteTree(dir)
    }
}

internal actual suspend fun corruptPersistentDatabase(location: SqliteLocation.Persistent) {
    val path = Path(location.nativeFilePath)
    for (suffix in listOf("-wal", "-shm", "-journal")) {
        SystemFileSystem.delete(Path(location.nativeFilePath + suffix), mustExist = false)
    }
    SystemFileSystem.sink(path).buffered().use { sink ->
        sink.write("not a valid sqlite database header!!".encodeToByteArray())
        sink.flush()
    }
}

private fun deleteTree(path: Path) {
    val metadata = SystemFileSystem.metadataOrNull(path) ?: return
    if (metadata.isDirectory) {
        for (child in SystemFileSystem.list(path)) {
            deleteTree(child)
        }
    }
    SystemFileSystem.delete(path, mustExist = false)
}

@OptIn(ExperimentalUuidApi::class)
val sqlx4kSqlitePlatformTest by testSuite {
    val schema = SqliteSchema(
        version = 1,
        createStatements = listOf("CREATE TABLE entries (id INTEGER PRIMARY KEY, val TEXT NOT NULL) STRICT"),
    )

    test("WAL mode persists across reopen and supports concurrent BEGIN IMMEDIATE writers without deadlock") {
        withTempPersistentLocation("wal-concurrent") { location ->
            val config = SqliteOpenConfig(
                location = location,
                schema = schema,
                durability = SqliteDurabilityPolicy.Full,
                recovery = SqliteRecoveryPolicy.Strict,
            )
            openSqliteDatabase(config).useAsync { db1 ->
                openSqliteDatabase(config).useAsync { db2 ->
                    assertEquals("wal", db1.query("PRAGMA journal_mode").single().getString(0).lowercase())
                    coroutineScope {
                        val writer1 = async {
                            for (i in 0 until 20) {
                                db1.exec(
                                    listOf(
                                        SqlStatement.Execute(
                                            "INSERT INTO entries (id, val) VALUES (?, ?)",
                                            listOf(SqlValue.Int64(i.toLong()), SqlValue.Text("w1-$i")),
                                        ),
                                    ),
                                    transactional = true,
                                )
                            }
                        }
                        val writer2 = async {
                            for (i in 100 until 120) {
                                db2.exec(
                                    listOf(
                                        SqlStatement.Execute(
                                            "INSERT INTO entries (id, val) VALUES (?, ?)",
                                            listOf(SqlValue.Int64(i.toLong()), SqlValue.Text("w2-$i")),
                                        ),
                                    ),
                                    transactional = true,
                                )
                            }
                        }
                        awaitAll(writer1, writer2)
                    }
                }
            }

            openSqliteDatabase(config).useAsync { reopened ->
                assertEquals(40L, reopened.query("SELECT COUNT(*) FROM entries").single().getLong(0))
            }
        }
    }

    test("opens and persists databases whose paths contain spaces and percent signs") {
        val root = Path(SystemTemporaryDirectory, "kodex-sqlite-special-${Uuid.random()}")
        val nested = Path(root, "dir with spaces", "sub%25folder")
        SystemFileSystem.createDirectories(nested, mustCreate = false)
        val dbFile = Path(nested, "client state%1.db").toString()
        try {
            val config = SqliteOpenConfig(
                location = SqliteLocation.Persistent(name = "special", nativeFilePath = dbFile),
                schema = schema,
                durability = SqliteDurabilityPolicy.Full,
                recovery = SqliteRecoveryPolicy.Strict,
            )
            openSqliteDatabase(config).useAsync { db ->
                db.execute("INSERT INTO entries (id, val) VALUES (?, ?)", listOf(SqlValue.Int64(1), SqlValue.Text("ok")))
            }
            assertTrue(SystemFileSystem.exists(Path(dbFile)), "Expected DB file at literal path: $dbFile")
            openSqliteDatabase(config).useAsync { reopened ->
                assertEquals("ok", reopened.query("SELECT val FROM entries WHERE id = 1").single().getString(0))
            }
        } finally {
            deleteTree(root)
        }
    }

    test("Rebuild never deletes database on constraint or SQL syntax errors") {
        withTempPersistentLocation("rebuild-guard") { location ->
            val config = SqliteOpenConfig(
                location = location,
                schema = schema,
                durability = SqliteDurabilityPolicy.Normal,
                recovery = SqliteRecoveryPolicy.Rebuild,
            )
            openSqliteDatabase(config).useAsync { db ->
                db.execute("INSERT INTO entries (id, val) VALUES (?, ?)", listOf(SqlValue.Int64(1), SqlValue.Text("keep")))
                assertFailsWith<SqliteConstraintException> {
                    db.execute("INSERT INTO entries (id, val) VALUES (?, ?)", listOf(SqlValue.Int64(1), SqlValue.Text("dup")))
                }
                assertFailsWith<SqliteIOException> {
                    db.query("SELECT * FROM non_existent_table_xyz")
                }
            }
            openSqliteDatabase(config).useAsync { reopened ->
                assertEquals("keep", reopened.query("SELECT val FROM entries WHERE id = 1").single().getString(0))
            }
        }
    }

    test("cancellation during transactional execution leaves connection clean for subsequent batches") {
        withTempPersistentLocation("tx-cancel") { location ->
            val config = SqliteOpenConfig(
                location = location,
                schema = schema,
                durability = SqliteDurabilityPolicy.Full,
                recovery = SqliteRecoveryPolicy.Strict,
            )
            openSqliteDatabase(config).useAsync { db ->
                db.execute("INSERT INTO entries (id, val) VALUES (?, ?)", listOf(SqlValue.Int64(1), SqlValue.Text("seed")))

                // Cancel a job running a heavy recursive CTE inside a transaction.
                val started = CompletableDeferred<Unit>()
                coroutineScope {
                    val heavy = launch {
                        started.complete(Unit)
                        db.exec(
                            listOf(
                                SqlStatement.Execute(
                                    "INSERT INTO entries (id, val) VALUES (?, ?)",
                                    listOf(SqlValue.Int64(2), SqlValue.Text("should-rollback-or-commit-cleanly")),
                                ),
                                SqlStatement.Query(
                                    "WITH RECURSIVE cnt(x) AS (VALUES(1) UNION ALL SELECT x+1 FROM cnt WHERE x<200000) SELECT SUM(x) FROM cnt",
                                ),
                            ),
                            transactional = true,
                        )
                    }
                    started.await()
                    heavy.cancel(CancellationException("test cancel"))
                    heavy.join()
                }

                // Subsequent transactional batch must succeed without "cannot start a transaction within a transaction".
                db.exec(
                    listOf(
                        SqlStatement.Execute(
                            "INSERT INTO entries (id, val) VALUES (?, ?)",
                            listOf(SqlValue.Int64(99), SqlValue.Text("after-cancel")),
                        ),
                    ),
                    transactional = true,
                )
                assertEquals("after-cancel", db.query("SELECT val FROM entries WHERE id = 99").single().getString(0))
            }
        }
    }
}
