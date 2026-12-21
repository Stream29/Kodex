package io.github.stream29.kodex.utils.sqlite

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

val sqliteContractTest by testSuite {
    test("SqlValue rejects NaN, preserves Blob value equality, and normalizes double codec edge cases") {
        assertFailsWith<IllegalArgumentException> { SqlValue.Float64(Double.NaN) }
        assertEquals(SqlValue.Blob(byteArrayOf(1, 2, 3)), SqlValue.Blob(byteArrayOf(1, 2, 3)))
        assertEquals(SqlValue.Blob(byteArrayOf(1, 2, 3)).hashCode(), SqlValue.Blob(byteArrayOf(1, 2, 3)).hashCode())
        assertNotEquals(SqlValue.Blob(byteArrayOf(1, 2, 3)), SqlValue.Blob(byteArrayOf(1, 2, 4)))

        assertEquals(0.0.toBits(), normalizeSqliteZero(-0.0).toBits())
        assertEquals(0.0.toBits(), normalizeSqliteZero(0.0).toBits())
        assertEquals(3.5, normalizeSqliteZero(3.5))

        for (raw in listOf("Inf", "+Inf", "Infinity", "+Infinity")) {
            assertEquals(Double.POSITIVE_INFINITY, parseSqliteDoubleString(raw), raw)
        }
        for (raw in listOf("-Inf", "-Infinity")) {
            assertEquals(Double.NEGATIVE_INFINITY, parseSqliteDoubleString(raw), raw)
        }
        assertEquals(0.0.toBits(), parseSqliteDoubleString("-0.0").toBits())
        assertEquals(3.141592653589793, parseSqliteDoubleString("3.141592653589793"))
    }

    test("resolveMigrationPlan computes deterministic forward chains and rejects gaps, downgrades, and invalid versions") {
        val m1To2 = SqliteMigration(1, 2, listOf("ALTER TABLE kv ADD COLUMN a INTEGER"))
        val m2To4 = SqliteMigration(2, 4, listOf("ALTER TABLE kv ADD COLUMN b TEXT"))
        val schemaV4 = SqliteSchema(
            version = 4,
            createStatements = listOf("CREATE TABLE kv (k TEXT PRIMARY KEY) STRICT"),
            migrations = listOf(m2To4, m1To2),
        )
        assertEquals(emptyList(), resolveMigrationPlan(4, schemaV4))
        assertEquals(listOf(m1To2, m2To4), resolveMigrationPlan(1, schemaV4))
        assertEquals(listOf(m2To4), resolveMigrationPlan(2, schemaV4))
        assertNull(resolveMigrationPlan(3, schemaV4))
        assertNull(resolveMigrationPlan(0, schemaV4))
        assertNull(resolveMigrationPlan(-1, schemaV4))
        assertNull(resolveMigrationPlan(5, schemaV4))
    }

    test("schema, migration, and persistent location contracts enforce domain invariants") {
        assertFailsWith<IllegalArgumentException> { SqliteMigration(0, 1, emptyList()) }
        assertFailsWith<IllegalArgumentException> { SqliteMigration(2, 2, emptyList()) }
        assertFailsWith<IllegalArgumentException> { SqliteMigration(3, 2, emptyList()) }
        assertFailsWith<IllegalArgumentException> { SqliteSchema(0, emptyList()) }
        assertFailsWith<IllegalArgumentException> {
            SqliteSchema(2, emptyList(), listOf(SqliteMigration(1, 3, emptyList())))
        }
        assertFailsWith<IllegalArgumentException> {
            SqliteSchema(3, emptyList(), listOf(SqliteMigration(1, 2, emptyList()), SqliteMigration(1, 3, emptyList())))
        }
        assertFailsWith<IllegalArgumentException> { SqliteLocation.Persistent("", "/tmp/a.db") }
        assertFailsWith<IllegalArgumentException> { SqliteLocation.Persistent("a/b", "/tmp/a.db") }
        assertFailsWith<IllegalArgumentException> { SqliteLocation.Persistent("..", "/tmp/a.db") }
        assertFailsWith<IllegalArgumentException> { SqliteLocation.Persistent("ok", "   ") }
        assertFailsWith<IllegalArgumentException> { SqliteLocation.Persistent("ok", "/tmp/a.db", "..") }
        assertFailsWith<IllegalArgumentException> { SqliteLocation.Persistent("ok", "/tmp/a.db", "a/b") }
    }
}
