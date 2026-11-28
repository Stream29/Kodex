package io.github.stream29.kodex.tool.unifiedexec

import io.github.stream29.kodex.utils.shellclient.ShellClient
import kotlinx.coroutines.CoroutineScope

internal expect fun CoroutineScope.defaultSystemShellClient(): ShellClient
