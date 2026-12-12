package io.github.stream29.kodex.tool.spawnterminal

import io.github.stream29.kodex.utils.shellclient.ShellClient
import kotlinx.coroutines.CoroutineScope

internal expect fun CoroutineScope.defaultSystemShellClient(): ShellClient
