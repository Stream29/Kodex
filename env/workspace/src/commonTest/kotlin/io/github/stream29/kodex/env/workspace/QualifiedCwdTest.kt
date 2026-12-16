package io.github.stream29.kodex.env.workspace

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertNull

val qualifiedCwdTest by testSuite {
    test("first colon delimits the name and preserves the remote path") {
        assertEquals(QualifiedCwd("win11", "C:\\repo with space\\a"), parseQualifiedCwd("win11:C:\\repo with space\\a"))
        assertEquals(QualifiedCwd("Host A", "/repo:a "), parseQualifiedCwd("Host A:/repo:a "))
        assertEquals(QualifiedCwd("a", " rel"), parseQualifiedCwd("a: rel"))
        assertEquals(QualifiedCwd("a", "~"), parseQualifiedCwd("a:~"))
    }
    test("rejects absent and blank fields and never formats a bare path") {
        for (bad in listOf("", "/repo", ":/repo", " :/repo", "a:", "a: ")) assertNull(parseQualifiedCwd(bad))
        assertNull(qualifiedCwdOrNull(null, "/repo"))
        assertNull(qualifiedCwdOrNull("legacy:name", "/repo"))
    }
    test("exact, unique match on the whole catalog, not on IDs or only online entries") {
        data class Row(val id: String, val display: String, val online: Boolean)
        val first = Row("internal-a", "Host", true)
        val down = Row("internal-b", "Host", false)
        assertEquals(CwdEnvironmentMatch.Unique(first), listOf(first).matchCwdEnvironment("Host", Row::display))
        for (name in listOf("host", "Host ", "internal-a")) {
            assertEquals(CwdEnvironmentMatch.Unknown, listOf(first).matchCwdEnvironment(name, Row::display))
        }
        assertEquals(CwdEnvironmentMatch.Ambiguous, listOf(first, down).matchCwdEnvironment("Host", Row::display))
    }
    test("exact ID wins even after ambiguous aliases, without changing qualified cwd matching") {
        data class Row(val id: String, val display: String)
        val target = Row("dev", "other")
        val aliases = listOf(Row("a", "Dev"), Row("b", "DEV"))
        val catalog = aliases + target
        assertEquals(CwdEnvironmentMatch.Ambiguous, aliases.matchEnvironment("dev", Row::id, true, Row::display))
        assertEquals(CwdEnvironmentMatch.Unique(target), catalog.matchEnvironment("dev", Row::id, true, Row::display))
        assertEquals(CwdEnvironmentMatch.Unknown, catalog.matchCwdEnvironment("dev", Row::display))
    }
}
