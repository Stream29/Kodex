package io.github.stream29.kodex.utils.processclient

private val isWindowsHost: Boolean
    get() = System.getProperty("os.name").orEmpty().lowercase().contains("win")

internal actual val interactiveProcessCommand: ProcessCommand
    get() = if (isWindowsHost) {
        ProcessCommand(
            executable = "powershell.exe",
            arguments = listOf(
                "-NoProfile",
                "-Command",
                "\$line = [Console]::In.ReadLine(); " +
                    "[Console]::Out.WriteLine('out=' + \$line); " +
                    "[Console]::Error.WriteLine('err=' + \$line)",
            ),
        )
    } else {
        ProcessCommand(
            executable = "/bin/sh",
            arguments = listOf(
                "-c",
                "IFS= read -r line; printf 'out=%s\\n' \"\$line\"; printf 'err=%s\\n' \"\$line\" >&2",
            ),
        )
    }

internal actual val delayedProcessCommand: ProcessCommand
    get() = if (isWindowsHost) {
        ProcessCommand(
            executable = "powershell.exe",
            arguments = listOf("-NoProfile", "-Command", "Start-Sleep -Seconds 30"),
        )
    } else {
        ProcessCommand(
            executable = "/bin/sh",
            arguments = listOf("-c", "sleep 30"),
        )
    }

internal actual val environmentProcessCommand: ProcessCommand
    get() = if (isWindowsHost) {
        ProcessCommand(
            executable = "powershell.exe",
            arguments = listOf(
                "-NoProfile",
                "-Command",
                "[Console]::Out.Write(\$env:$TestEnvironmentName)",
            ),
            environment = mapOf(TestEnvironmentName to TestEnvironmentValue),
        )
    } else {
        ProcessCommand(
            executable = "/bin/sh",
            arguments = listOf("-c", "printf %s \"\$$TestEnvironmentName\""),
            environment = mapOf(TestEnvironmentName to TestEnvironmentValue),
        )
    }
