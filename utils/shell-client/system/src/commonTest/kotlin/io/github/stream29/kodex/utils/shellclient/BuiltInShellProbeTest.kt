package io.github.stream29.kodex.utils.shellclient

import de.infix.testBalloon.framework.core.testSuite
import kotlinx.io.files.Path
import kotlin.test.assertEquals
import kotlin.test.fail

val builtInShellProbeTest by testSuite {
    test("resolveDefaultCommandShell performs zero subprocesses and ignores non-POSIX SHELL values") {
        for (ignoredShell in listOf("/opt/homebrew/bin/fish", "/usr/local/bin/nu", "/usr/bin/python3", "/usr/bin/node")) {
            val macProbe = BuiltInShellProbe(
                platform = ShellHostPlatform.Macos,
                environment = mapOf("SHELL" to ignoredShell)::get,
                realPath = { it.takeIf { p -> p == ignoredShell || p == "/bin/zsh" || p == "/bin/bash" || p == "/bin/sh" } },
            ) { argv -> fail("resolveDefaultCommandShell must not spawn subprocesses: $argv") }
            assertEquals(
                ResolvedShellSpec("zsh", ShellKind.Zsh, "/bin/zsh"),
                macProbe.resolveDefaultCommandShell(),
            )

            val linuxProbe = BuiltInShellProbe(
                platform = ShellHostPlatform.Linux,
                environment = mapOf("SHELL" to ignoredShell)::get,
                realPath = { it.takeIf { p -> p == ignoredShell || p == "/bin/zsh" || p == "/bin/bash" || p == "/bin/sh" } },
            ) { argv -> fail("resolveDefaultCommandShell must not spawn subprocesses: $argv") }
            assertEquals(
                ResolvedShellSpec("bash", ShellKind.Bash, "/bin/bash"),
                linuxProbe.resolveDefaultCommandShell(),
            )
        }
    }

    test("resolveDefaultCommandShell preserves valid POSIX SHELL invocation path and skips non-executable candidates") {
        val symlinkShell = "/opt/homebrew/bin/bash"
        val macWithSymlinkProbe = BuiltInShellProbe(
            platform = ShellHostPlatform.Macos,
            environment = mapOf("SHELL" to symlinkShell)::get,
            realPath = { path ->
                when (path) {
                    symlinkShell -> "/opt/homebrew/Cellar/bash/5.2/bin/bash"
                    "/bin/zsh" -> "/bin/zsh"
                    else -> null
                }
            },
        ) { argv -> fail("Must not spawn subprocesses: $argv") }
        assertEquals(
            ResolvedShellSpec("bash", ShellKind.Bash, symlinkShell),
            macWithSymlinkProbe.resolveDefaultCommandShell(),
        )

        val nonExecutableOnPath = Path("/broken", "zsh").toString()
        val macSkipsBroken = BuiltInShellProbe(
            platform = ShellHostPlatform.Macos,
            environment = mapOf("SHELL" to "/missing/zsh", "PATH" to "/broken")::get,
            realPath = { path ->
                when (path) {
                    "/missing/zsh", nonExecutableOnPath -> null
                    "/usr/bin/bash" -> "/usr/bin/bash"
                    else -> null
                }
            },
        ) { argv -> fail("Must not spawn subprocesses: $argv") }
        assertEquals(
            ResolvedShellSpec("bash", ShellKind.Bash, "/usr/bin/bash"),
            macSkipsBroken.resolveDefaultCommandShell(),
        )
    }

    test("resolveDefaultCommandShell handles Windows PowerShell priority, WINDIR, COMSPEC fallback, and stub filtering") {
        val pwsh7 = Path("C:\\Program Files", "PowerShell", "7", "pwsh.exe").toString()
        val legacyPs = Path("D:\\Win", "System32", "WindowsPowerShell", "v1.0", "powershell.exe").toString()
        val comspecCmd = "C:\\Custom\\cmd.exe"
        val stubPwsh = Path("C:\\Stubs", "pwsh.exe").toString()

        // PowerShell 7 beats legacy PowerShell and COMSPEC cmd.exe; stub pwsh on PATH is skipped.
        val winPsPriority = BuiltInShellProbe(
            platform = ShellHostPlatform.Windows,
            environment = mapOf(
                "COMSPEC" to comspecCmd,
                "PATH" to "C:\\Stubs",
                "WINDIR" to "D:\\Win",
                "ProgramFiles" to "C:\\Program Files",
            )::get,
            realPath = { path ->
                when (path) {
                    stubPwsh -> "C:\\Windows\\System32\\bash.exe"
                    pwsh7 -> pwsh7
                    legacyPs -> legacyPs
                    comspecCmd -> comspecCmd
                    else -> null
                }
            },
        ) { argv -> fail("Must not spawn subprocesses: $argv") }
        assertEquals(
            ResolvedShellSpec("powershell", ShellKind.PowerShell, pwsh7),
            winPsPriority.resolveDefaultCommandShell(),
        )

        // When pwsh.exe is absent, WINDIR WindowsPowerShell v1.0 beats cmd.exe.
        val winLegacyPs = BuiltInShellProbe(
            platform = ShellHostPlatform.Windows,
            environment = mapOf("COMSPEC" to comspecCmd, "WINDIR" to "D:\\Win")::get,
            realPath = { path ->
                when (path) {
                    legacyPs -> legacyPs
                    comspecCmd -> comspecCmd
                    else -> null
                }
            },
        ) { argv -> fail("Must not spawn subprocesses: $argv") }
        assertEquals(
            ResolvedShellSpec("powershell", ShellKind.PowerShell, legacyPs),
            winLegacyPs.resolveDefaultCommandShell(),
        )

        // When no PowerShell exists, valid COMSPEC cmd.exe beats System32 cmd.exe.
        val systemCmd = Path("C:\\Windows", "System32", "cmd.exe").toString()
        val winComspecFallback = BuiltInShellProbe(
            platform = ShellHostPlatform.Windows,
            environment = mapOf("COMSPEC" to comspecCmd, "SystemRoot" to "C:\\Windows")::get,
            realPath = { path ->
                when (path) {
                    comspecCmd -> comspecCmd
                    systemCmd -> systemCmd
                    else -> null
                }
            },
        ) { argv -> fail("Must not spawn subprocesses: $argv") }
        assertEquals(
            ResolvedShellSpec("cmd", ShellKind.Cmd, comspecCmd),
            winComspecFallback.resolveDefaultCommandShell(),
        )

        // When COMSPEC points to a stub target, fallback reaches real System32 cmd.exe.
        val winStubComspec = BuiltInShellProbe(
            platform = ShellHostPlatform.Windows,
            environment = mapOf("COMSPEC" to comspecCmd, "SystemRoot" to "C:\\Windows")::get,
            realPath = { path ->
                when (path) {
                    comspecCmd -> "C:\\Windows\\Sysnative\\bash.exe"
                    systemCmd -> systemCmd
                    else -> null
                }
            },
        ) { argv -> fail("Must not spawn subprocesses: $argv") }
        assertEquals(
            ResolvedShellSpec("cmd", ShellKind.Cmd, systemCmd),
            winStubComspec.resolveDefaultCommandShell(),
        )
    }

    test("resolveDefaultCommandShell falls back to /bin/sh on POSIX and cmd.exe on Windows when empty") {
        for (platform in listOf(ShellHostPlatform.Macos, ShellHostPlatform.Linux)) {
            val probe = BuiltInShellProbe(
                platform = platform,
                environment = { null },
                realPath = { null },
            ) { argv -> fail("Must not spawn subprocesses: $argv") }
            assertEquals(ResolvedShellSpec("sh", ShellKind.Sh, "/bin/sh"), probe.resolveDefaultCommandShell())
        }
        val winProbe = BuiltInShellProbe(
            platform = ShellHostPlatform.Windows,
            environment = { null },
            realPath = { null },
        ) { argv -> fail("Must not spawn subprocesses: $argv") }
        assertEquals(ResolvedShellSpec("cmd", ShellKind.Cmd, "cmd.exe"), winProbe.resolveDefaultCommandShell())
    }

    test("PATH zsh and pwsh take priority over fallback shells without running probes") {
        val customZsh = Path("/custom/bin", "zsh").toString()
        val posixEnv = mapOf("PATH" to "/custom/bin")
        val posixRealPath: (String) -> String? = { path ->
            when (path) {
                customZsh -> "/real/zsh"
                "/bin/bash" -> "/bin/bash"
                else -> null
            }
        }
        val posixProbe = BuiltInShellProbe(
            platform = ShellHostPlatform.Macos,
            environment = posixEnv::get,
            realPath = posixRealPath,
        ) { argv -> fail("Must not spawn subprocesses: $argv") }
        assertEquals(ResolvedShellSpec("zsh", ShellKind.Zsh, customZsh), posixProbe.resolveDefaultCommandShell())

        val winPwsh = Path("C:\\Tools", "pwsh.exe").toString()
        val winCmd = Path("C:\\Windows", "System32", "cmd.exe").toString()
        val winEnv = mapOf("PATH" to "C:\\Tools", "COMSPEC" to winCmd, "SystemRoot" to "C:\\Windows")
        val winRealPath: (String) -> String? = { path ->
            when (path) {
                winPwsh -> winPwsh
                winCmd -> winCmd
                else -> null
            }
        }
        val winProbe = BuiltInShellProbe(
            platform = ShellHostPlatform.Windows,
            environment = winEnv::get,
            realPath = winRealPath,
        ) { argv -> fail("Must not spawn subprocesses: $argv") }
        assertEquals(winPwsh, winProbe.resolveDefaultCommandShell().executable)
    }
}
