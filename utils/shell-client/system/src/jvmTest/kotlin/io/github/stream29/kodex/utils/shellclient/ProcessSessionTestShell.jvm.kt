package io.github.stream29.kodex.utils.shellclient

internal actual val shellPtySupportedForTest: Boolean = false

private val testShell: Shell
    get() = if (shellHostPlatform == ShellHostPlatform.Windows) {
        requireNotNull(Shell.resolve(ShellType.PowerShell))
    } else {
        requireNotNull(Shell.resolve(ShellType.Sh))
    }

internal actual val oneShotProcessCommand: TestShellCommand
    get() = if (shellHostPlatform == ShellHostPlatform.Windows) {
        TestShellCommand(command = "Write-Output one-shot", shell = testShell)
    } else {
        TestShellCommand(command = "printf 'one-shot\\n'", shell = testShell)
    }

internal actual val interactiveProcessCommand: TestShellCommand
    get() = if (shellHostPlatform == ShellHostPlatform.Windows) {
        TestShellCommand(
            command = "Write-Output ready; \$line = [Console]::In.ReadLine(); Write-Output \"received:\$line\"",
            shell = testShell,
        )
    } else {
        TestShellCommand(
            command = "printf 'ready\\n'; IFS= read -r line; printf 'received:%s\\n' \"\$line\"",
            shell = testShell,
        )
    }

internal actual val delayedProcessCommand: TestShellCommand
    get() = if (shellHostPlatform == ShellHostPlatform.Windows) {
        TestShellCommand(command = "Start-Sleep -Seconds 5", shell = testShell)
    } else {
        TestShellCommand(command = "sleep 5", shell = testShell)
    }

internal actual val ttyProbeProcessCommand: TestShellCommand
    get() = if (shellHostPlatform == ShellHostPlatform.Windows) {
        TestShellCommand(
            command = "if (-not [Console]::IsInputRedirected -and -not [Console]::IsOutputRedirected) { Write-Output tty=yes } else { Write-Output tty=no }",
            shell = testShell,
        )
    } else {
        TestShellCommand(
            command = "[ -t 0 ] && [ -t 1 ] && printf 'tty=yes\\n' || printf 'tty=no\\n'",
            shell = testShell,
        )
    }

internal actual val separatedOutputProcessCommand: TestShellCommand
    get() = if (shellHostPlatform == ShellHostPlatform.Windows) {
        TestShellCommand(
            command = "Write-Output stdout-only; [Console]::Error.WriteLine('stderr-only')",
            shell = testShell,
        )
    } else {
        TestShellCommand(
            command = "printf 'stdout-only\\n'; printf 'stderr-only\\n' >&2",
            shell = testShell,
        )
    }

internal actual val environmentProbeProcessCommands: List<TestShellCommand>
    get() = if (shellHostPlatform == ShellHostPlatform.Windows) {
        listOf(
            TestShellCommand(command = "Write-Output \$env:KODEX_SHELL_TEST", shell = testShell),
            TestShellCommand(
                command = "set KODEX_SHELL_TEST",
                shell = requireNotNull(Shell.resolve(ShellType.Cmd)),
            ),
        )
    } else {
        listOf(
            TestShellCommand(command = "printf '%s' \"\$KODEX_SHELL_TEST\"", shell = testShell),
        )
    }

internal actual fun unicodeProbeProcessCommand(
    markerFileName: String,
    content: String,
): TestShellCommand =
    if (shellHostPlatform == ShellHostPlatform.Windows) {
        TestShellCommand(
            command = "if (-not [System.Console]::IsOutputRedirected) { " +
                "[System.Console]::OutputEncoding = [System.Text.UTF8Encoding]::new(\$false) }; " +
                "\$bytes = [System.Text.Encoding]::UTF8.GetBytes('$content'); " +
                "[System.IO.File]::WriteAllBytes('$markerFileName', \$bytes); " +
                "\$stdout = [System.Console]::OpenStandardOutput(); " +
                "\$stdout.Write(\$bytes, 0, \$bytes.Length)",
            shell = testShell,
        )
    } else {
        TestShellCommand(
            command = "printf '%s' '$content' > '$markerFileName'; printf '%s' '$content'",
            shell = testShell,
        )
    }
