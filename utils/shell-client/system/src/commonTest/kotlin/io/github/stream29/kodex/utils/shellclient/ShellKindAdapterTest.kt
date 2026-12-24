package io.github.stream29.kodex.utils.shellclient

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ShellKindAdapterTest {
    @Test
    fun inlineArgumentsFollowShellAndLoginMode() {
        for (kind in listOf(ShellKind.Sh, ShellKind.Bash, ShellKind.Zsh, ShellKind.Fish, ShellKind.Nushell)) {
            val adapter = ShellKindAdapter(kind)
            val loginFlag = if (kind == ShellKind.Nushell) "--login" else "-l"
            assertEquals(ShellCommandParts(listOf("-c"), "echo ok"), adapter.inlineParts("echo ok", login = false))
            assertEquals(ShellCommandParts(listOf(loginFlag, "-c"), "echo ok"), adapter.inlineParts("echo ok", login = true))
            assertEquals(ShellExecutionPlan.Inline(ShellCommandParts(listOf("-c"), "echo ok")), adapter.executionPlan("echo ok", false, false))
            assertEquals(ShellExecutionPlan.Inline(ShellCommandParts(listOf(loginFlag, "-c"), "echo ok")), adapter.executionPlan("echo ok", true, false))
        }

        val ps = ShellKindAdapter(ShellKind.PowerShell)
        assertEquals(ShellCommandParts(listOf("-NoLogo", "-NoProfile", "-Command"), "Write-Output ok"), ps.inlineParts("Write-Output ok", login = false))
        assertEquals(ShellCommandParts(listOf("-Command"), "Write-Output ok"), ps.inlineParts("Write-Output ok", login = true))

        val cmd = ShellKindAdapter(ShellKind.Cmd)
        for (login in listOf(false, true)) {
            assertEquals(ShellCommandParts(listOf("/d", "/s", "/c"), "echo ok"), cmd.inlineParts("echo ok", login = login))
        }

        val python = ShellKindAdapter(ShellKind.Python)
        val posixPy = python.inlineParts("print('ok')", login = false, windows = false)
        assertEquals(listOf("-u", "-c"), posixPy.flags.take(2))
        assertEquals("print('ok')", posixPy.operand)
        assertFalse(posixPy.usesWindowsCmdTail)
        val windowsPy = python.inlineParts("print('你好')\n", login = true, windows = true)
        assertEquals(listOf("-u", "-c"), windowsPy.flags)
        assertTrue(windowsPy.operand.all { it.code < 128 && it != '\n' })
        assertFalse(windowsPy.usesWindowsCmdTail)

        val node = ShellKindAdapter(ShellKind.Node)
        for (login in listOf(false, true)) {
            assertEquals(ShellCommandParts(listOf("-e"), "console.log(1)"), node.inlineParts("console.log(1)", login = login))
        }
    }

    @Test
    fun windowsScriptFallbackPreservesPs1Utf8BomAndCmdCrlfNormalization() {
        val ps = ShellKindAdapter(ShellKind.PowerShell)
        val psScriptNonLogin = assertIs<ShellExecutionPlan.Script>(ps.executionPlan("Write-Output '你好'\nexit 7", login = false, windows = true))
        assertEquals(".ps1", psScriptNonLogin.extension)
        assertEquals("\uFEFFWrite-Output '你好'\nexit 7", psScriptNonLogin.contents)
        assertEquals(listOf("-NoLogo", "-NoProfile", "-File"), psScriptNonLogin.flags)
        assertFalse(psScriptNonLogin.usesWindowsCmdTail)

        val psScriptLogin = assertIs<ShellExecutionPlan.Script>(ps.executionPlan("one\ntwo", login = true, windows = true))
        assertEquals("\uFEFFone\ntwo", psScriptLogin.contents)
        assertEquals(listOf("-File"), psScriptLogin.flags)
        assertFalse(psScriptLogin.usesWindowsCmdTail)

        val cmd = ShellKindAdapter(ShellKind.Cmd)
        val cmdScript = assertIs<ShellExecutionPlan.Script>(
            cmd.executionPlan("echo a\necho b\r\necho c\recho d", login = false, windows = true, usesWindowsCmdTail = true),
        )
        assertEquals(".cmd", cmdScript.extension)
        assertEquals("echo a\r\necho b\r\necho c\r\necho d", cmdScript.contents)
        assertEquals(listOf("/d", "/s", "/c"), cmdScript.flags)
        assertTrue(cmdScript.usesWindowsCmdTail)
        assertEquals("\"\"C:\\tmp\\command.cmd\"\"", formatWindowsCmdTail("C:\\tmp\\command.cmd", isScript = true))

        val loneCrScript = assertIs<ShellExecutionPlan.Script>(
            cmd.executionPlan("echo first\recho second", login = true, windows = true, usesWindowsCmdTail = true),
        )
        assertEquals("echo first\r\necho second", loneCrScript.contents)
        assertTrue(loneCrScript.usesWindowsCmdTail)
    }

    @Test
    fun rejectsNulAcrossInlineAndScriptPathsForEveryShellKind() {
        for (kind in ShellKind.entries) {
            val adapter = ShellKindAdapter(kind)
            for (login in listOf(false, true)) {
                assertFailsWith<IllegalArgumentException> {
                    adapter.inlineParts("echo\u0000bad", login = login, windows = false)
                }
                assertFailsWith<IllegalArgumentException> {
                    adapter.inlineParts("echo\u0000bad", login = login, windows = true)
                }
                assertFailsWith<IllegalArgumentException> {
                    adapter.executionPlan("line1\nline2\u0000bad", login = login, windows = true)
                }
            }
        }
    }

    @Test
    fun directPlanUsesPrivateScriptOnlyBeyondPlatformLimits() {
        val python = ShellKindAdapter(ShellKind.Python)
        assertIs<ShellExecutionPlan.Inline>(python.executionPlan("x".repeat(65_536), false, false))
        val fallback = assertIs<ShellExecutionPlan.Script>(python.executionPlan("x".repeat(65_537), false, false))
        assertEquals(".py", fallback.extension)
        assertEquals(listOf("-u", "-c"), fallback.flags.take(2))
        assertFalse(fallback.usesWindowsCmdTail)
        val windows = assertIs<ShellExecutionPlan.Inline>(python.executionPlan("print('你好')\n", false, true))
        assertEquals(listOf("-u", "-c"), windows.parts.flags)
        assertTrue(windows.parts.operand.all { it.code < 128 && it != '\n' })
        assertIs<ShellExecutionPlan.Script>(python.executionPlan("x".repeat(8_193), false, true))
        for (kind in listOf(ShellKind.PowerShell, ShellKind.Cmd)) {
            assertIs<ShellExecutionPlan.Inline>(ShellKindAdapter(kind).executionPlan("x".repeat(8_192), false, true, usesWindowsCmdTail = kind == ShellKind.Cmd))
            assertIs<ShellExecutionPlan.Script>(ShellKindAdapter(kind).executionPlan("x".repeat(8_193), false, true, usesWindowsCmdTail = kind == ShellKind.Cmd))
            assertIs<ShellExecutionPlan.Script>(ShellKindAdapter(kind).executionPlan("one\ntwo", false, true, usesWindowsCmdTail = kind == ShellKind.Cmd))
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
                assertEquals(ShellExecutionPlan.Inline(ShellCommandParts(listOf("-e"), source)), node.executionPlan(source, true, windows))
            }
            val large = boundary + "x"
            val script = assertIs<ShellExecutionPlan.Script>(node.executionPlan(large, false, windows))
            assertEquals(".js", script.extension)
            assertEquals(large, script.contents)
            assertEquals(emptyList(), script.flags)
            assertFalse(script.usesWindowsCmdTail)
        }
        for (source in listOf("$short\n$short", "$short\r$short")) {
            assertEquals(ShellExecutionPlan.Inline(ShellCommandParts(listOf("-e"), source)), node.executionPlan(source, false, false))
            val script = assertIs<ShellExecutionPlan.Script>(node.executionPlan(source, false, true))
            assertEquals(".js", script.extension)
            assertEquals(source, script.contents)
            assertEquals(emptyList(), script.flags)
            assertFalse(script.usesWindowsCmdTail)
        }
    }
}
