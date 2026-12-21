package io.github.stream29.kodex.utils.sqlite

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal expect suspend fun withTempPersistentLocation(
    name: String,
    block: suspend (SqliteLocation.Persistent) -> Unit,
)

internal expect suspend fun corruptPersistentDatabase(location: SqliteLocation.Persistent)

private val basicSchemaV1 = SqliteSchema(
    version = 1,
    createStatements = listOf(
        """
        CREATE TABLE items (
            id INTEGER PRIMARY KEY,
            i_val INTEGER,
            f_val REAL,
            t_val TEXT,
            b_val BLOB
        ) STRICT
        """.trimIndent(),
    ),
)

private val dynamicSchemaV1 = SqliteSchema(
    version = 1,
    createStatements = listOf(
        """
        CREATE TABLE dyn (
            id INTEGER PRIMARY KEY,
            val ANY
        )
        """.trimIndent(),
    ),
)

private fun memoryConfig(
    schema: SqliteSchema = basicSchemaV1,
    durability: SqliteDurabilityPolicy = SqliteDurabilityPolicy.Full,
    recovery: SqliteRecoveryPolicy = SqliteRecoveryPolicy.Strict,
    incrementalVacuum: Boolean = false,
): SqliteOpenConfig = SqliteOpenConfig(
    location = SqliteLocation.Memory,
    schema = schema,
    durability = durability,
    recovery = recovery,
    incrementalVacuum = incrementalVacuum,
)

val sqliteContractTest by testSuite {
    test("round-trips all 5 SqlValue types including extremes, Infinity, -0.0, NUL text, and empty/binary blobs") {
        assertFailsWith<IllegalArgumentException> {
            SqlValue.Float64(Double.NaN)
        }
        assertEquals(
            SqlValue.Blob(byteArrayOf(1, 2, 3)),
            SqlValue.Blob(byteArrayOf(1, 2, 3)),
        )
        assertEquals(
            SqlValue.Blob(byteArrayOf(1, 2, 3)).hashCode(),
            SqlValue.Blob(byteArrayOf(1, 2, 3)).hashCode(),
        )
        assertNotEquals(
            SqlValue.Blob(byteArrayOf(1, 2, 3)),
            SqlValue.Blob(byteArrayOf(1, 2, 4)),
        )

        val nulAndUtf8 = "prefix\u0000中文测试\u0000suffix"
        val binaryBlob = byteArrayOf(0, 1, 2, 127, -128, -1, 42)

        openSqliteDatabase(memoryConfig()).useAsync { db ->
            val batch = db.exec(
                listOf(
                    SqlStatement.Execute(
                        "INSERT INTO items (id, i_val, f_val, t_val, b_val) VALUES (?, ?, ?, ?, ?)",
                        listOf(
                            SqlValue.Int64(0L),
                            SqlValue.Null,
                            SqlValue.Null,
                            SqlValue.Null,
                            SqlValue.Null,
                        ),
                    ),
                    SqlStatement.Execute(
                        "INSERT INTO items (id, i_val, f_val, t_val, b_val) VALUES (?, ?, ?, ?, ?)",
                        listOf(
                            SqlValue.Int64(1L),
                            SqlValue.Int64(Long.MIN_VALUE),
                            SqlValue.Float64(-0.0),
                            SqlValue.Text(""),
                            SqlValue.Blob(byteArrayOf()),
                        ),
                    ),
                    SqlStatement.Execute(
                        "INSERT INTO items (id, i_val, f_val, t_val, b_val) VALUES (?, ?, ?, ?, ?)",
                        listOf(
                            SqlValue.Int64(2L),
                            SqlValue.Int64(Long.MAX_VALUE),
                            SqlValue.Float64(3.141592653589793),
                            SqlValue.Text(nulAndUtf8),
                            SqlValue.Blob(binaryBlob),
                        ),
                    ),
                    SqlStatement.Execute(
                        "INSERT INTO items (id, i_val, f_val, t_val, b_val) VALUES (?, ?, ?, ?, ?)",
                        listOf(
                            SqlValue.Int64(3L),
                            SqlValue.Int64(0L),
                            SqlValue.Float64(Double.POSITIVE_INFINITY),
                            SqlValue.Text("pos-inf"),
                            SqlValue.Null,
                        ),
                    ),
                    SqlStatement.Execute(
                        "INSERT INTO items (id, i_val, f_val, t_val, b_val) VALUES (?, ?, ?, ?, ?)",
                        listOf(
                            SqlValue.Int64(4L),
                            SqlValue.Int64(-1L),
                            SqlValue.Float64(Double.NEGATIVE_INFINITY),
                            SqlValue.Text("neg-inf"),
                            SqlValue.Null,
                        ),
                    ),
                ),
                transactional = true,
            )
            assertEquals(SqliteDurability.InMemory, batch.durability)
            assertEquals(5, batch.results.size)
            assertTrue(batch.results.all { it.isEmpty() })

            // Row 0 has NULL in all payload columns; subsequent rows have non-null typed values.
            val rows = db.query("SELECT id, i_val, f_val, t_val, b_val FROM items ORDER BY id")
            assertEquals(5, rows.size)

            val r0 = rows[0]
            assertEquals(5, r0.columnCount)
            assertFalse(r0.isNull(0))
            assertEquals(0L, r0.getLong(0))
            assertTrue(r0.isNull(1))
            assertNull(r0.getLongOrNull(1))
            assertNull(r0.getDoubleOrNull(2))
            assertNull(r0.getStringOrNull(3))
            assertNull(r0.getBlobOrNull(4))
            assertFailsWith<IllegalStateException> { r0.getLong(1) }
            assertFailsWith<IllegalStateException> { r0.getDouble(2) }
            assertFailsWith<IllegalStateException> { r0.getString(3) }
            assertFailsWith<IllegalStateException> { r0.getBlob(4) }
            assertFailsWith<IndexOutOfBoundsException> { r0.isNull(-1) }
            assertFailsWith<IndexOutOfBoundsException> { r0.isNull(5) }

            val r1 = rows[1]
            assertEquals(Long.MIN_VALUE, r1.getLong(1))
            assertEquals(0.0.toBits(), r1.getDouble(2).toBits())
            assertEquals("", r1.getString(3))
            assertFalse(r1.isNull(4))
            assertContentEquals(byteArrayOf(), r1.getBlob(4))

            val r2 = rows[2]
            assertEquals(Long.MAX_VALUE, r2.getLong(1))
            assertEquals(3.141592653589793, r2.getDouble(2))
            assertEquals(nulAndUtf8, r2.getString(3))
            val readBlob = r2.getBlob(4)
            assertContentEquals(binaryBlob, readBlob)
            // Verify defensive copy: mutating returned ByteArray does not mutate cached row data.
            readBlob[0] = 99
            assertContentEquals(binaryBlob, r2.getBlob(4))

            val r3 = rows[3]
            assertEquals(0L, r3.getLong(1))
            assertEquals(Double.POSITIVE_INFINITY, r3.getDouble(2))

            val r4 = rows[4]
            assertEquals(-1L, r4.getLong(1))
            assertEquals(Double.NEGATIVE_INFINITY, r4.getDouble(2))

            // Parameterless SQL containing \, #, and /* inside literals must bypass parameter scanning.
            val literalRow = db.query("""SELECT 'a\b#c/*d*/?'""").single()
            assertEquals("""a\b#c/*d*/?""", literalRow.getString(0))
        }
    }

    test("explicit SqlRow getters handle heterogeneous rows starting with NULL") {
        openSqliteDatabase(memoryConfig(schema = dynamicSchemaV1)).useAsync { db ->
            db.exec(
                listOf(
                    SqlStatement.Execute("INSERT INTO dyn (id, val) VALUES (?, ?)", listOf(SqlValue.Int64(0), SqlValue.Null)),
                    SqlStatement.Execute("INSERT INTO dyn (id, val) VALUES (?, ?)", listOf(SqlValue.Int64(1), SqlValue.Int64(1234567890123L))),
                    SqlStatement.Execute("INSERT INTO dyn (id, val) VALUES (?, ?)", listOf(SqlValue.Int64(2), SqlValue.Float64(2.5))),
                    SqlStatement.Execute("INSERT INTO dyn (id, val) VALUES (?, ?)", listOf(SqlValue.Int64(3), SqlValue.Text("hello"))),
                    SqlStatement.Execute("INSERT INTO dyn (id, val) VALUES (?, ?)", listOf(SqlValue.Int64(4), SqlValue.Blob(byteArrayOf(0x0A, 0x0B)))),
                ),
                transactional = true,
            )
            val rows = db.query("SELECT id, val FROM dyn ORDER BY id")
            assertEquals(5, rows.size)
            assertTrue(rows[0].isNull(1))
            assertEquals(1234567890123L, rows[1].getLong(1))
            assertEquals(2.5, rows[2].getDouble(1))
            assertEquals("hello", rows[3].getString(1))
            assertContentEquals(byteArrayOf(0x0A, 0x0B), rows[4].getBlob(1))
        }
    }

    test("transactional batch commits atomically and rolls back completely on constraint violations") {
        openSqliteDatabase(memoryConfig()).useAsync { db ->
            val inserted = db.exec(
                listOf(
                    SqlStatement.Execute(
                        "INSERT INTO items (id, t_val) VALUES (?, ?)",
                        listOf(SqlValue.Int64(1), SqlValue.Text("one")),
                    ),
                    SqlStatement.Query(
                        "INSERT INTO items (id, t_val) VALUES (?, ?) RETURNING id, t_val",
                        listOf(SqlValue.Int64(2), SqlValue.Text("two")),
                    ),
                ),
                transactional = true,
            )
            assertEquals(2, inserted.results.size)
            assertTrue(inserted.results[0].isEmpty())
            assertEquals(2L, inserted.results[1].single().getLong(0))
            assertEquals("two", inserted.results[1].single().getString(1))

            // Mid-batch primary key conflict must roll back row 3 as well.
            assertFailsWith<SqliteConstraintException> {
                db.exec(
                    listOf(
                        SqlStatement.Execute(
                            "INSERT INTO items (id, t_val) VALUES (?, ?)",
                            listOf(SqlValue.Int64(3), SqlValue.Text("three")),
                        ),
                        SqlStatement.Execute(
                            "INSERT INTO items (id, t_val) VALUES (?, ?)",
                            listOf(SqlValue.Int64(1), SqlValue.Text("duplicate")),
                        ),
                    ),
                    transactional = true,
                )
            }
            assertEquals(2L, db.query("SELECT COUNT(*) FROM items").single().getLong(0))

            // STRICT type violation must also roll back and map to SqliteConstraintException.
            assertFailsWith<SqliteConstraintException> {
                db.exec(
                    listOf(
                        SqlStatement.Execute(
                            "INSERT INTO items (id, t_val) VALUES (?, ?)",
                            listOf(SqlValue.Int64(4), SqlValue.Text("four")),
                        ),
                        SqlStatement.Execute(
                            "INSERT INTO items (id, i_val) VALUES (?, ?)",
                            listOf(SqlValue.Int64(5), SqlValue.Text("not-an-int")),
                        ),
                    ),
                    transactional = true,
                )
            }
            assertEquals(2L, db.query("SELECT COUNT(*) FROM items").single().getLong(0))
        }
    }

    test("schema lifecycle supports v1->v2 migration, Strict rejection of future versions, and Rebuild recovery") {
        val schemaV1 = SqliteSchema(
            version = 1,
            createStatements = listOf("CREATE TABLE kv (k TEXT PRIMARY KEY, v TEXT NOT NULL) STRICT"),
        )
        val schemaV2Migrated = SqliteSchema(
            version = 2,
            createStatements = listOf("CREATE TABLE kv (k TEXT PRIMARY KEY, v TEXT NOT NULL, extra INTEGER NOT NULL DEFAULT 7) STRICT"),
            migrations = listOf(
                SqliteMigration(
                    fromVersion = 1,
                    toVersion = 2,
                    statements = listOf("ALTER TABLE kv ADD COLUMN extra INTEGER NOT NULL DEFAULT 7"),
                ),
            ),
        )
        val schemaV99 = SqliteSchema(
            version = 99,
            createStatements = listOf("CREATE TABLE kv (k TEXT PRIMARY KEY, v TEXT NOT NULL) STRICT"),
        )

        withTempPersistentLocation("schema-lifecycle") { location ->
            // 1. Create v1
            openSqliteDatabase(
                SqliteOpenConfig(
                    location = location,
                    schema = schemaV1,
                    durability = SqliteDurabilityPolicy.Full,
                    recovery = SqliteRecoveryPolicy.Strict,
                ),
            ).useAsync { db ->
                val res = db.exec(
                    listOf(
                        SqlStatement.Execute(
                            "INSERT INTO kv (k, v) VALUES (?, ?)",
                            listOf(SqlValue.Text("alpha"), SqlValue.Text("1")),
                        ),
                    ),
                    transactional = true,
                )
                assertEquals(SqliteDurability.Persistent, res.durability)
            }

            // 2. Migrate v1 -> v2 under Strict
            openSqliteDatabase(
                SqliteOpenConfig(
                    location = location,
                    schema = schemaV2Migrated,
                    durability = SqliteDurabilityPolicy.Full,
                    recovery = SqliteRecoveryPolicy.Strict,
                ),
            ).useAsync { db ->
                assertEquals(2L, db.query("PRAGMA user_version").single().getLong(0))
                val row = db.query("SELECT v, extra FROM kv WHERE k = ?", listOf(SqlValue.Text("alpha"))).single()
                assertEquals("1", row.getString(0))
                assertEquals(7L, row.getLong(1))
                // Bump to future v99 to simulate downgrade/future DB.
                db.execute("PRAGMA user_version = 99")
            }

            // 3. Strict rejects v99 without modifying existing data
            assertFailsWith<SqliteIOException> {
                openSqliteDatabase(
                    SqliteOpenConfig(
                        location = location,
                        schema = schemaV2Migrated,
                        durability = SqliteDurabilityPolicy.Full,
                        recovery = SqliteRecoveryPolicy.Strict,
                    ),
                ).useAsync { db ->
                    db.query("SELECT COUNT(*) FROM kv")
                }
            }
            // Reopen at v99 proves Strict left the DB intact.
            openSqliteDatabase(
                SqliteOpenConfig(
                    location = location,
                    schema = schemaV99,
                    durability = SqliteDurabilityPolicy.Full,
                    recovery = SqliteRecoveryPolicy.Strict,
                ),
            ).useAsync { db ->
                assertEquals("1", db.query("SELECT v FROM kv WHERE k = ?", listOf(SqlValue.Text("alpha"))).single().getString(0))
            }

            // 4. Rebuild wipes incompatible v99 and recreates clean v1
            openSqliteDatabase(
                SqliteOpenConfig(
                    location = location,
                    schema = schemaV1,
                    durability = SqliteDurabilityPolicy.Normal,
                    recovery = SqliteRecoveryPolicy.Rebuild,
                ),
            ).useAsync { db ->
                assertEquals(1L, db.query("PRAGMA user_version").single().getLong(0))
                assertEquals(0L, db.query("SELECT COUNT(*) FROM kv").single().getLong(0))
                db.execute("INSERT INTO kv (k, v) VALUES (?, ?)", listOf(SqlValue.Text("rebuilt"), SqlValue.Text("ok")))
            }

            // 5. Corrupt database: Strict fails without deleting, Rebuild recreates cleanly
            corruptPersistentDatabase(location)
            assertFailsWith<SqliteIOException> {
                openSqliteDatabase(
                    SqliteOpenConfig(
                        location = location,
                        schema = schemaV1,
                        durability = SqliteDurabilityPolicy.Full,
                        recovery = SqliteRecoveryPolicy.Strict,
                    ),
                ).useAsync { db ->
                    db.query("SELECT COUNT(*) FROM kv")
                }
            }
            openSqliteDatabase(
                SqliteOpenConfig(
                    location = location,
                    schema = schemaV1,
                    durability = SqliteDurabilityPolicy.Normal,
                    recovery = SqliteRecoveryPolicy.Rebuild,
                ),
            ).useAsync { db ->
                assertEquals(1L, db.query("PRAGMA user_version").single().getLong(0))
                assertEquals(0L, db.query("SELECT COUNT(*) FROM kv").single().getLong(0))
                db.execute("INSERT INTO kv (k, v) VALUES (?, ?)", listOf(SqlValue.Text("after-corrupt"), SqlValue.Text("healthy")))
            }
            openSqliteDatabase(
                SqliteOpenConfig(
                    location = location,
                    schema = schemaV1,
                    durability = SqliteDurabilityPolicy.Normal,
                    recovery = SqliteRecoveryPolicy.Strict,
                ),
            ).useAsync { db ->
                assertEquals(
                    "healthy",
                    db.query("SELECT v FROM kv WHERE k = ?", listOf(SqlValue.Text("after-corrupt"))).single().getString(0),
                )
            }
        }
    }

    test("physically isolates state and cache databases when cache triggers Rebuild") {
        val stateSchema = SqliteSchema(
            version = 1,
            createStatements = listOf("CREATE TABLE state_kv (k TEXT PRIMARY KEY, v TEXT NOT NULL) STRICT"),
        )
        val cacheSchemaV1 = SqliteSchema(
            version = 1,
            createStatements = listOf("CREATE TABLE cache_kv (k TEXT PRIMARY KEY, v TEXT NOT NULL) STRICT"),
        )
        val cacheSchemaV2NoMigration = SqliteSchema(
            version = 2,
            createStatements = listOf("CREATE TABLE cache_kv (k TEXT PRIMARY KEY, v TEXT NOT NULL) STRICT"),
        )

        withTempPersistentLocation("state-iso") { stateLoc ->
            withTempPersistentLocation("cache-iso") { cacheLoc ->
                val stateDb = openSqliteDatabase(
                    SqliteOpenConfig(
                        location = stateLoc,
                        schema = stateSchema,
                        durability = SqliteDurabilityPolicy.Full,
                        recovery = SqliteRecoveryPolicy.Strict,
                    ),
                )
                val cacheDbV1 = openSqliteDatabase(
                    SqliteOpenConfig(
                        location = cacheLoc,
                        schema = cacheSchemaV1,
                        durability = SqliteDurabilityPolicy.Normal,
                        recovery = SqliteRecoveryPolicy.Rebuild,
                        incrementalVacuum = true,
                    ),
                )
                try {
                    stateDb.execute("INSERT INTO state_kv (k, v) VALUES (?, ?)", listOf(SqlValue.Text("theme"), SqlValue.Text("dark")))
                    cacheDbV1.execute("INSERT INTO cache_kv (k, v) VALUES (?, ?)", listOf(SqlValue.Text("entry"), SqlValue.Text("stale")))
                    cacheDbV1.closeAsync()

                    // Reopen cache at v2 with no migration while stateDb remains open -> cache rebuilds.
                    openSqliteDatabase(
                        SqliteOpenConfig(
                            location = cacheLoc,
                            schema = cacheSchemaV2NoMigration,
                            durability = SqliteDurabilityPolicy.Normal,
                            recovery = SqliteRecoveryPolicy.Rebuild,
                            incrementalVacuum = true,
                        ),
                    ).useAsync { cacheDbV2 ->
                        assertEquals(0L, cacheDbV2.query("SELECT COUNT(*) FROM cache_kv").single().getLong(0))
                        assertEquals(2L, cacheDbV2.query("PRAGMA user_version").single().getLong(0))
                    }
                    assertEquals(
                        "dark",
                        stateDb.query("SELECT v FROM state_kv WHERE k = ?", listOf(SqlValue.Text("theme"))).single().getString(0),
                    )
                } finally {
                    cacheDbV1.closeAsync()
                    stateDb.closeAsync()
                }

                // Reopen state after close to confirm persistence remained intact.
                openSqliteDatabase(
                    SqliteOpenConfig(
                        location = stateLoc,
                        schema = stateSchema,
                        durability = SqliteDurabilityPolicy.Full,
                        recovery = SqliteRecoveryPolicy.Strict,
                    ),
                ).useAsync { reopenedState ->
                    assertEquals(
                        "dark",
                        reopenedState.query("SELECT v FROM state_kv WHERE k = ?", listOf(SqlValue.Text("theme"))).single().getString(0),
                    )
                }
            }
        }
    }

    test("incrementalVacuum sets auto_vacuum=2 and shrinks page_count with freelist_count=0") {
        val schema = SqliteSchema(
            version = 1,
            createStatements = listOf("CREATE TABLE blobs (id INTEGER PRIMARY KEY, payload BLOB NOT NULL) STRICT"),
        )
        withTempPersistentLocation("inc-vacuum") { location ->
            openSqliteDatabase(
                SqliteOpenConfig(
                    location = location,
                    schema = schema,
                    durability = SqliteDurabilityPolicy.Normal,
                    recovery = SqliteRecoveryPolicy.Rebuild,
                    incrementalVacuum = true,
                ),
            ).useAsync { db ->
                assertEquals(2L, db.query("PRAGMA auto_vacuum").single().getLong(0))
                val payload = ByteArray(4096) { (it and 0xFF).toByte() }
                val inserts = List(120) { i ->
                    SqlStatement.Execute(
                        "INSERT INTO blobs (id, payload) VALUES (?, ?)",
                        listOf(SqlValue.Int64(i.toLong()), SqlValue.Blob(payload)),
                    )
                }
                db.exec(inserts, transactional = true)
                val pagesAfterInsert = db.query("PRAGMA page_count").single().getLong(0)
                assertTrue(pagesAfterInsert > 50L, "Expected page_count > 50 after bulk insert, got $pagesAfterInsert")

                db.execute("DELETE FROM blobs")
                val freelistBefore = db.query("PRAGMA freelist_count").single().getLong(0)
                assertTrue(freelistBefore > 0L, "Expected freelist_count > 0 after delete, got $freelistBefore")

                db.execute("PRAGMA incremental_vacuum")
                val pagesAfterVacuum = db.query("PRAGMA page_count").single().getLong(0)
                val freelistAfter = db.query("PRAGMA freelist_count").single().getLong(0)
                assertTrue(
                    pagesAfterVacuum < pagesAfterInsert,
                    "Expected page_count to shrink: before=$pagesAfterInsert, after=$pagesAfterVacuum",
                )
                assertEquals(0L, freelistAfter)
            }
        }
    }

    test("Memory mode does not persist and closeAsync is idempotent and blocks subsequent exec") {
        val db = openSqliteDatabase(memoryConfig())
        val first = db.exec(
            listOf(
                SqlStatement.Execute("INSERT INTO items (id, t_val) VALUES (?, ?)", listOf(SqlValue.Int64(1), SqlValue.Text("ephemeral"))),
            ),
            transactional = true,
        )
        assertEquals(SqliteDurability.InMemory, first.durability)
        db.closeAsync()
        db.closeAsync() // idempotent

        assertFailsWith<IllegalStateException> {
            db.query("SELECT COUNT(*) FROM items")
        }

        openSqliteDatabase(memoryConfig()).useAsync { fresh ->
            assertEquals(0L, fresh.query("SELECT COUNT(*) FROM items").single().getLong(0))
        }
    }
}
