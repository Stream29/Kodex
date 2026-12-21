package io.github.stream29.kodex.utils.shellclient

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ShellKindAdapterTest {
    @Test
    fun inlineArgumentsAndResolvedSpecMatchAcrossAllShellKindsAndLoginModes() {
        for (kind in listOf(ShellKind.Sh, ShellKind.Bash, ShellKind.Zsh, ShellKind.Fish, ShellKind.Nushell)) {
            val adapter = ShellKindAdapter(kind)
            val loginFlag = if (kind == ShellKind.Nushell) "--login" else "-l"
            val spec = ResolvedShellSpec(kind.name.lowercase(), kind, "/bin/${kind.name.lowercase()}", listOf("--extra"))
            assertEquals(listOf("-c", "echo ok"), adapter.inlineArguments("echo ok", login = false))
            assertEquals(listOf(loginFlag, "-c", "echo ok"), adapter.inlineArguments("echo ok", login = true))
            assertEquals(DirectExecPlan.Arguments(listOf("-c", "echo ok")), adapter.directExecPlan("echo ok", false, false))
            assertEquals(DirectExecPlan.Arguments(listOf(loginFlag, "-c", "echo ok")), adapter.directExecPlan("echo ok", true, false))
            assertEquals(listOf("--extra", "-c", "echo ok"), spec.inlineCommandArguments("echo ok", login = false))
            assertEquals(listOf("--extra", loginFlag, "-c", "echo ok"), spec.inlineCommandArguments("echo ok", login = true))
        }

        val ps = ShellKindAdapter(ShellKind.PowerShell)
        val psSpec = ResolvedShellSpec("powershell", ShellKind.PowerShell, "pwsh", listOf("-WorkingDirectory", "/tmp"))
        assertEquals(listOf("-NoLogo", "-NoProfile", "-Command", "Write-Output ok"), ps.inlineArguments("Write-Output ok", login = false))
        assertEquals(listOf("-Command", "Write-Output ok"), ps.inlineArguments("Write-Output ok", login = true))
        assertEquals(
            listOf("-WorkingDirectory", "/tmp", "-NoLogo", "-NoProfile", "-Command", "Write-Output ok"),
            psSpec.inlineCommandArguments("Write-Output ok", login = false),
        )
        assertEquals(
            listOf("-WorkingDirectory", "/tmp", "-Command", "Write-Output ok"),
            psSpec.inlineCommandArguments("Write-Output ok", login = true),
        )

        val cmd = ShellKindAdapter(ShellKind.Cmd)
        val cmdSpec = ResolvedShellSpec("cmd", ShellKind.Cmd, "cmd.exe")
        for (login in listOf(false, true)) {
            assertEquals(listOf("/d", "/s", "/c", "echo ok"), cmd.inlineArguments("echo ok", login = login))
            assertEquals(listOf("/d", "/s", "/c", "echo ok"), cmdSpec.inlineCommandArguments("echo ok", login = login))
        }

        val python = ShellKindAdapter(ShellKind.Python)
        val posixPy = python.inlineArguments("print('ok')", login = false, windows = false)
        assertEquals(listOf("-u", "-c"), posixPy.take(2))
        assertEquals("print('ok')", posixPy.last())
        val windowsPy = python.inlineArguments("print('你好')\n", login = true, windows = true)
        assertEquals(listOf("-u", "-c"), windowsPy.take(2))
        assertTrue(windowsPy.all { arg -> arg.all { it.code < 128 && it != '\n' } })
        val pySpec = ResolvedShellSpec("python", ShellKind.Python, "py.exe", listOf("-3"))
        assertEquals(
            listOf("-3") + python.inlineArguments("print(1)", login = false, windows = shellHostPlatform == ShellHostPlatform.Windows),
            pySpec.inlineCommandArguments("print(1)", login = false),
        )

        val node = ShellKindAdapter(ShellKind.Node)
        val nodeSpec = ResolvedShellSpec("node", ShellKind.Node, "/bin/node", listOf("--no-warnings"))
        for (login in listOf(false, true)) {
            assertEquals(listOf("-e", "console.log(1)"), node.inlineArguments("console.log(1)", login = login))
            assertEquals(listOf("--no-warnings", "-e", "console.log(1)"), nodeSpec.inlineCommandArguments("console.log(1)", login = login))
        }
    }

    @Test
    fun windowsScriptFallbackPreservesPs1Utf8BomAndCmdCrlfNormalization() {
        val ps = ShellKindAdapter(ShellKind.PowerShell)
        val psScriptNonLogin = assertIs<DirectExecPlan.Script>(ps.directExecPlan("Write-Output '你好'\nexit 7", login = false, windows = true))
        assertEquals(".ps1", psScriptNonLogin.extension)
        assertEquals("\uFEFFWrite-Output '你好'\nexit 7", psScriptNonLogin.contents)
        assertEquals(listOf("-NoLogo", "-NoProfile", "-File", "C:\\tmp\\command.ps1"), psScriptNonLogin.arguments("C:\\tmp\\command.ps1"))

        val psScriptLogin = assertIs<DirectExecPlan.Script>(ps.directExecPlan("one\ntwo", login = true, windows = true))
        assertEquals("\uFEFFone\ntwo", psScriptLogin.contents)
        assertEquals(listOf("-File", "C:\\tmp\\command.ps1"), psScriptLogin.arguments("C:\\tmp\\command.ps1"))

        val cmd = ShellKindAdapter(ShellKind.Cmd)
        val cmdScript = assertIs<DirectExecPlan.Script>(cmd.directExecPlan("echo a\necho b\r\necho c\recho d", login = false, windows = true))
        assertEquals(".cmd", cmdScript.extension)
        assertEquals("echo a\r\necho b\r\necho c\r\necho d", cmdScript.contents)
        assertEquals(listOf("/d", "/s", "/c", "C:\\tmp\\command.cmd"), cmdScript.arguments("C:\\tmp\\command.cmd"))

        val loneCrScript = assertIs<DirectExecPlan.Script>(cmd.directExecPlan("echo first\recho second", login = true, windows = true))
        assertEquals("echo first\r\necho second", loneCrScript.contents)
    }

    @Test
    fun rejectsNulAcrossInlineAndScriptPathsForEveryShellKind() {
        for (kind in ShellKind.entries) {
            val adapter = ShellKindAdapter(kind)
            val spec = ResolvedShellSpec(kind.name.lowercase(), kind, "/bin/${kind.name.lowercase()}")
            for (login in listOf(false, true)) {
                assertFailsWith<IllegalArgumentException> {
                    adapter.inlineArguments("echo\u0000bad", login = login, windows = false)
                }
                assertFailsWith<IllegalArgumentException> {
                    adapter.inlineArguments("echo\u0000bad", login = login, windows = true)
                }
                assertFailsWith<IllegalArgumentException> {
                    adapter.directExecPlan("line1\nline2\u0000bad", login = login, windows = true)
                }
                assertFailsWith<IllegalArgumentException> {
                    spec.inlineCommandArguments("echo\u0000bad", login = login)
                }
            }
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
            assertIs<DirectExecPlan.Arguments>(ShellKindAdapter(kind).directExecPlan("x".repeat(8_192), false, true))
            assertIs<DirectExecPlan.Script>(ShellKindAdapter(kind).directExecPlan("x".repeat(8_193), false, true))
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
