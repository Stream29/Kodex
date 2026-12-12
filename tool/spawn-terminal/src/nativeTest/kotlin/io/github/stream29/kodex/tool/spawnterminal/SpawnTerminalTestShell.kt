package io.github.stream29.kodex.tool.spawnterminal

import io.github.stream29.kodex.utils.shellclient.Shell

internal expect val spawnTerminalTestShell: Shell

internal expect val interactiveSpawnCommand: String

internal expect val delayedSpawnCommand: String

internal expect val ttyProbeSpawnCommand: String
