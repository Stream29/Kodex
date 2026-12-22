package io.github.stream29.kodex.utils.shellclient

import io.github.stream29.kodex.utils.osenvironment.WindowsProcessEncodingApi
import io.github.stream29.kodex.utils.osenvironment.windowsCommandLineArgument
import io.github.stream29.kodex.utils.osenvironment.windowsProcessPath
import kotlinx.io.files.Path

internal actual val shellHostPlatform: ShellHostPlatform = ShellHostPlatform.Windows

@OptIn(WindowsProcessEncodingApi::class)
internal actual fun encodeShellOperand(
    value: String,
    isScript: Boolean,
    isWindowsCmdTail: Boolean,
): String = if (isWindowsCmdTail) formatWindowsCmdTail(value, isScript) else windowsCommandLineArgument(value)

@OptIn(WindowsProcessEncodingApi::class)
internal fun Path.windowsPath(): String = toString().windowsProcessPath()
