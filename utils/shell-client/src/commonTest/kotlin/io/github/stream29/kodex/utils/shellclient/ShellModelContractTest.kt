package io.github.stream29.kodex.utils.shellclient

import de.infix.testBalloon.framework.core.testSuite
import kotlinx.io.files.Path
import kotlinx.serialization.json.Json
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

val shellModelContractTest by testSuite {
    test("raw process command preserves portable defaults and validates executable, argv, and environment") {
        val command = RawProcessCommand("/sentinel/sh")
        assertEquals("/sentinel/sh", command.executable)
        assertEquals(emptyList(), command.argv)
        assertEquals(Path("."), command.workingDirectory)
        assertEquals(emptyMap(), command.environment)
        assertFalse(command.tty)
        assertFalse(command.requireOutputAck)
        assertTrue(command.copy(requireOutputAck = true).requireOutputAck)

        for (executable in listOf("", "   ", "/sentinel/sh\u0000")) {
            assertFailsWith<IllegalArgumentException> {
                RawProcessCommand(executable)
            }
        }
        assertFailsWith<IllegalArgumentException> {
            RawProcessCommand("/sentinel/sh", argv = listOf("-c", "echo\u0000bad"))
        }
        assertFailsWith<IllegalArgumentException> {
            RawProcessCommand("/sentinel/sh", environment = mapOf("bad-name" to "value"))
        }
        assertFailsWith<IllegalArgumentException> {
            RawProcessCommand("/sentinel/sh", environment = mapOf("VALID" to "NUL\u0000"))
        }
    }

    test("output slice retains cursor accounting and omission rendering") {
        val slice = StdoutSlice(
            head = "head".encodeToByteArray(),
            tail = "tail".encodeToByteArray(),
            omittedByteCount = 9uL,
            offset = 0uL,
            nextOffset = 17uL,
            totalByteCount = 20uL,
        )
        assertEquals(8uL, slice.retainedByteCount)
        assertEquals(17uL, slice.nextOffset - slice.offset)
        assertEquals("head\n... 9 bytes omitted ...\ntail", slice.renderedBytes().decodeToString())
        assertEquals(1_024 * 1_024, StdoutBufferDefaultQuotaByteCount)
        assertEquals(10, StdoutBufferHeadTailRetentionPercent)
    }

    test("multi-shell wire names and directory names are stable") {
        assertEquals(
            listOf("\"sh\"", "\"bash\"", "\"zsh\"", "\"fish\"", "\"nu\"", "\"powershell\"", "\"cmd\"", "\"python\"", "\"node\""),
            ShellKind.entries.map { Json.encodeToString(it) },
        )
        assertEquals(ShellName("Linux.Python-3_12"), Json.decodeFromString<ShellName>("\"Linux.Python-3_12\""))
        for (name in listOf("", "_bash", "../bash", "sh with space", "a".repeat(65))) {
            assertFailsWith<IllegalArgumentException> { ShellName(name) }
        }
    }

    test("resolved shells carry only the selected executable and its literal arguments") {
        val spec = ResolvedShellSpec("node", ShellKind.Node, "/bin/nodejs", listOf("--no-warnings"))
        val wire = """{"name":"node","kind":"node","executable":"/bin/nodejs","args":["--no-warnings"]}"""
        assertEquals(wire, Json.encodeToString(spec))
        assertEquals(spec, Json.decodeFromString<ResolvedShellSpec>(wire))
        assertEquals(emptyList(), ResolvedShellSpec("bash", ShellKind.Bash, "/bin/bash").args)
        assertFailsWith<IllegalArgumentException> { spec.copy(name = "../node") }
        for (executable in listOf("", "  ", "node\u0000js")) {
            assertFailsWith<IllegalArgumentException> { spec.copy(executable = executable) }
        }
        assertFailsWith<IllegalArgumentException> { spec.copy(args = listOf("--flag", "x\u0000y")) }
    }
}
