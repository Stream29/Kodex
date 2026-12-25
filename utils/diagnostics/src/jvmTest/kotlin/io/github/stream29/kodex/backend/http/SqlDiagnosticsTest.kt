package io.github.stream29.kodex.backend.http

import de.infix.testBalloon.framework.core.testSuite
import java.sql.SQLException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private class EqualFailure(state: String) : SQLException("private detail", state) {
    override fun equals(other: Any?): Boolean = other is EqualFailure
    override fun hashCode(): Int = 0
}

private fun SQLException.report(): String = credentialFailure("query", this).message.orEmpty()

val sqlDiagnosticsTest by testSuite {
    test("SQLSTATE follows nextException once per identity, not equality") {
        val root = EqualFailure("42P01")
        val next = EqualFailure("23505")
        root.setNextException(next)
        root.addSuppressed(next)
        next.addSuppressed(root)
        assertEquals("query: EqualFailure SQLSTATE 42P01; next SQL exception EqualFailure SQLSTATE 23505", root.report())
        for (state in listOf("1234", "123456", "42p01", "12-34")) {
            assertEquals("query: SQLException", SQLException("private detail", state).report())
        }
    }

    test("depth 12 is truncated") {
        val root = SQLException()
        repeat(12) { root.setNextException(SQLException("", (10000 + it).toString())) }
        val text = root.report()
        assertTrue("10010" in text)
        assertFalse("10011" in text)
        assertTrue(text.endsWith("[exception chain truncated]"))
    }

    test("node 32 is truncated and further siblings are skipped") {
        val root = SQLException()
        repeat(32) { root.addSuppressed(SQLException("", (20000 + it).toString())) }
        val text = root.report()
        assertTrue("20029" in text)
        assertFalse("20030" in text)
        assertTrue(text.endsWith("[exception chain truncated]; [suppressed exceptions truncated]"))
    }

    test("diagnostic is bounded to 4096 characters including marker") {
        val text = credentialFailure("x".repeat(4096), SQLException()).message.orEmpty()
        assertEquals(4096, text.length)
        assertTrue(text.endsWith(" [truncated]"))
    }
}
