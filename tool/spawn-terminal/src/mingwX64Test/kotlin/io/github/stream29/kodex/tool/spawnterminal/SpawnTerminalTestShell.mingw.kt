package io.github.stream29.kodex.tool.spawnterminal

import io.github.stream29.kodex.utils.shellclient.Shell
import io.github.stream29.kodex.utils.shellclient.ShellType
import io.github.stream29.kodex.utils.shellclient.resolve

internal actual val spawnTerminalTestShell: Shell
    get() = requireNotNull(Shell.resolve(ShellType.PowerShell))

internal actual val interactiveSpawnCommand: String =
    "Write-Output ready; \$line = [Console]::In.ReadLine(); Write-Output \"received:\$line\""

internal actual val delayedSpawnCommand: String = "Start-Sleep -Seconds 5"

internal actual val ttyProbeSpawnCommand: String =
    "if (-not [Console]::IsInputRedirected -and -not [Console]::IsOutputRedirected) { Write-Output tty=yes } else { Write-Output tty=no }"
