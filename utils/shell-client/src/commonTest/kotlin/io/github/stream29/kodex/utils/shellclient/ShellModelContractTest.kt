package io.github.stream29.kodex.utils.shellclient

import de.infix.testBalloon.framework.core.testSuite
import kotlinx.io.files.Path
import kotlinx.serialization.json.Json
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

val shellModelContractTest by testSuite {
    test("raw process command preserves portable defaults and validates executable, argv, and environment") {
        val command = RawProcessCommand("/sentinel/sh")
        assertEquals(emptyList(), command.argv)
        assertEquals(Path("."), command.workingDirectory)
        assertEquals(emptyMap(), command.environment)
        assertFalse(command.tty)
        assertFalse(command.requireOutputAck)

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

    test("slice values compare by content and count only retained bytes") {
        val parts = listOf(byteArrayOf(), byteArrayOf(0, -1), "head".encodeToByteArray())
        for (head in parts) for (tail in parts) for (omitted in listOf(0uL, 9uL, 838_862uL)) {
            val retained = (head.size + tail.size).toULong()
            val span = retained + omitted
            val slice = StdoutSlice(head, tail, omitted, 0uL, span, span)
            assertEquals(retained, slice.retainedByteCount)
            assertEquals(head.isEmpty() && tail.isEmpty() && omitted == 0uL, slice.isEmpty)
            if (omitted == 0uL) assertContentEquals(head + tail, slice.renderedBytes())
            val clone = slice.copy(head = head.copyOf(), tail = tail.copyOf())
            assertEquals(slice, clone)
            assertEquals(slice.hashCode(), clone.hashCode())
        }
    }

    test("multi-shell wire names and directory names are stable") {
        for ((kind, name) in mapOf(
            ShellKind.Sh to "sh", ShellKind.Bash to "bash", ShellKind.Zsh to "zsh",
            ShellKind.Fish to "fish", ShellKind.Nushell to "nu", ShellKind.PowerShell to "powershell",
            ShellKind.Cmd to "cmd", ShellKind.Python to "python", ShellKind.Node to "node",
        )) {
            assertEquals("\"$name\"", Json.encodeToString(kind))
        }
        assertEquals(ShellName("Linux.Python-3_12"), Json.decodeFromString<ShellName>("\"Linux.Python-3_12\""))
        for (name in listOf("", "_bash", "../bash", "sh with space", "a".repeat(65))) {
            assertFailsWith<IllegalArgumentException> { ShellName(name) }
        }
    }

    test("resolved shells carry only the selected executable and its literal arguments") {
        val spec = ResolvedShellSpec("node", ShellKind.Node, "/bin/nodejs", listOf("--no-warnings"))
        val wire = """{"name":"node","kind":"node","executable":"/bin/nodejs","args":["--no-warnings"]}"""
        assertEquals(Json.parseToJsonElement(wire), Json.parseToJsonElement(Json.encodeToString(spec)))
        assertEquals(spec, Json.decodeFromString<ResolvedShellSpec>(wire))
        assertEquals(emptyList(), ResolvedShellSpec("bash", ShellKind.Bash, "/bin/bash").args)
        assertFailsWith<IllegalArgumentException> { spec.copy(name = "../node") }
        for (executable in listOf("", "  ", "node\u0000js")) {
            assertFailsWith<IllegalArgumentException> { spec.copy(executable = executable) }
        }
        assertFailsWith<IllegalArgumentException> { spec.copy(args = listOf("--flag", "x\u0000y")) }
    }
}
