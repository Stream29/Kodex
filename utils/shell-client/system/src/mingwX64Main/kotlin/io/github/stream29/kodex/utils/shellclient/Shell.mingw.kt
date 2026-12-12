package io.github.stream29.kodex.utils.shellclient

import kotlinx.io.files.Path

internal actual val shellHostPlatform: ShellHostPlatform = ShellHostPlatform.Windows

internal fun Path.windowsPath(): String =
    toString().replace('/', '\\')
