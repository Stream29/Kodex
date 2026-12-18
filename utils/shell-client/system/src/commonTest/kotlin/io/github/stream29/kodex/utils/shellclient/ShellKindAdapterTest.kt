package io.github.stream29.kodex.utils.shellclient

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ShellKindAdapterTest {
    @Test
    fun directShellsPreserveLoginFlagsWithoutStartingInteractiveSessions() {
        for (kind in listOf(ShellKind.Sh, ShellKind.Bash, ShellKind.Zsh, ShellKind.Fish, ShellKind.Nushell)) {
            val adapter = ShellKindAdapter(kind)
            val flag = if (kind == ShellKind.Nushell) "--login" else "-l"
            assertEquals(DirectExecPlan.Arguments(listOf("-c", "echo ok")), adapter.directExecPlan("echo ok", false, false))
            assertEquals(DirectExecPlan.Arguments(listOf(flag, "-c", "echo ok")), adapter.directExecPlan("echo ok", true, false))
        }
    }

    @Test
    fun directPlanUsesPrivateScriptOnlyBeyondPlatformLimits() {
        val python = ShellKindAdapter(ShellKind.Python)
        assertIs<DirectExecPlan.Arguments>(python.directExecPlan("x".repeat(65_536), false, false))
        val fallback = assertIs<DirectExecPlan.Script>(python.directExecPlan("x".repeat(65_537), false, false))
        assertEquals(".py", fallback.extension)
        assertEquals("a b.py", fallback.arguments("a b.py").last())
        val windows = assertIs<DirectExecPlan.Arguments>(python.directExecPlan("print('你好')\n", false, true))
        assertTrue(windows.argv.all { arg -> arg.all { it.code < 128 && it != '\n' } })
        assertIs<DirectExecPlan.Script>(python.directExecPlan("x".repeat(8_193), false, true))
        for (kind in listOf(ShellKind.PowerShell, ShellKind.Cmd)) {
            assertIs<DirectExecPlan.Script>(ShellKindAdapter(kind).directExecPlan("one\ntwo", false, true))
        }
    }

    @Test
    fun nodeUsesEvalUntilThePlatformRequiresAJsFile() {
        val node = ShellKindAdapter(ShellKind.Node)
        val short = "console.log('你好')"
        for (windows in listOf(false, true)) {
            val limit = if (windows) 8_192 else 65_536
            val boundary = "é".repeat(limit / 2)
            for (source in listOf(short, boundary)) {
                assertEquals(DirectExecPlan.Arguments(listOf("-e", source)), node.directExecPlan(source, true, windows))
            }
            val large = boundary + "x"
            val script = assertIs<DirectExecPlan.Script>(node.directExecPlan(large, false, windows))
            assertEquals(".js", script.extension)
            assertEquals(large, script.contents)
            assertEquals(listOf("a b.js"), script.arguments("a b.js"))
        }
        for (source in listOf("$short\n$short", "$short\r$short")) {
            assertEquals(DirectExecPlan.Arguments(listOf("-e", source)), node.directExecPlan(source, false, false))
            val script = assertIs<DirectExecPlan.Script>(node.directExecPlan(source, false, true))
            assertEquals(".js", script.extension)
            assertEquals(source, script.contents)
        }
    }
}
