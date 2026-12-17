package io.github.stream29.kodex.app.providerssettings

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.*

val acpClientArgsCodecTest by testSuite {
    test("ACP argument encoding round-trips complex arguments and rejects malformed input") {
        // Direct codec coverage: empty, plain tokens, spaces, empty string, duplicates, leading '[', invalid JSON, NUL.
        assertEquals("", formatAcpClientArgs(emptyList()))
        assertEquals(AcpClientArgsParseResult.Valid(emptyList()), parseAcpClientArgs("   "))
        assertEquals("acp --fast", formatAcpClientArgs(listOf("acp", "--fast")))
        assertEquals(AcpClientArgsParseResult.Valid(listOf("acp", "--fast")), parseAcpClientArgs("  acp\t--fast  "))
        assertEquals("-v -v", formatAcpClientArgs(listOf("-v", "-v")))
        assertEquals(AcpClientArgsParseResult.Valid(listOf("-v", "-v")), parseAcpClientArgs("-v -v"))
        for (complex in listOf(
            listOf("--dir", "/my path/with spaces"),
            listOf(""),
            listOf(" "),
            listOf("[literal-bracket]"),
            listOf("plain", "--flag=a b", ""),
        )) {
            val formatted = formatAcpClientArgs(complex)
            assertTrue(formatted.startsWith("["), "Expected JSON array encoding for $complex, got $formatted")
            assertEquals(AcpClientArgsParseResult.Valid(complex), parseAcpClientArgs(formatted))
        }
        assertIs<AcpClientArgsParseResult.Invalid>(parseAcpClientArgs("[unclosed"))
        assertIs<AcpClientArgsParseResult.Invalid>(parseAcpClientArgs("[1, 2]"))
        assertIs<AcpClientArgsParseResult.Invalid>(parseAcpClientArgs("""["ok", null]"""))
        assertIs<AcpClientArgsParseResult.Invalid>(parseAcpClientArgs("a\u0000b"))
        assertIs<AcpClientArgsParseResult.Invalid>(parseAcpClientArgs("""["a\u0000b"]"""))
    }
}
