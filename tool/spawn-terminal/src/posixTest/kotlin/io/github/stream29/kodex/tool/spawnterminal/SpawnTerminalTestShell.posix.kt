package io.github.stream29.kodex.tool.spawnterminal

import io.github.stream29.kodex.utils.shellclient.Shell
import io.github.stream29.kodex.utils.shellclient.ShellType
import io.github.stream29.kodex.utils.shellclient.resolve

internal actual val spawnTerminalTestShell: Shell
    get() = requireNotNull(Shell.resolve(ShellType.Sh))

internal actual val interactiveSpawnCommand: String =
    "printf 'ready\\n'; IFS= read -r line; printf 'received:%s\\n' \"\$line\""

internal actual val delayedSpawnCommand: String = "sleep 5"

internal actual val ttyProbeSpawnCommand: String =
    "[ -t 0 ] && [ -t 1 ] && printf 'tty=yes\\n' || printf 'tty=no\\n'"
