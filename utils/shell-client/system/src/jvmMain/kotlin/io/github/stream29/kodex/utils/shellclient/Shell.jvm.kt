package io.github.stream29.kodex.utils.shellclient

import java.io.File

internal actual val shellHostPlatform: ShellHostPlatform
    get() {
        if (File.separatorChar == '\\') return ShellHostPlatform.Windows
        val osName = System.getProperty("os.name").orEmpty().lowercase()
        return when {
            "mac" in osName || "darwin" in osName -> ShellHostPlatform.Macos
            else -> ShellHostPlatform.Linux
        }
    }

internal actual fun encodeShellOperand(
    value: String,
    isScript: Boolean,
    isWindowsCmdTail: Boolean,
): String {
    if (!isWindowsCmdTail) return value
    val allowAmbiguous = System.getProperty("jdk.lang.Process.allowAmbiguousCommands")
    return if (allowAmbiguous.equals("false", ignoreCase = true)) value
    else formatWindowsCmdTail(value, isScript)
}
