package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.OsPlatform
import kotlinx.io.files.Path
import java.nio.file.Path as NioPath

internal actual fun resolveEnrollExecutablePath(path: Path, osPlatform: OsPlatform): Path {
    val raw = path.toString()
    if (isLogicalAbsolute(raw, osPlatform)) return path
    if (currentOsPlatform() != osPlatform) return path
    return Path(NioPath.of(raw).toAbsolutePath().normalize().toString())
}

internal actual fun encodeWindowsSchtasksTrArgument(action: String): String? {
    // Match OpenJDK 25 ProcessImpl on Windows without mutating global system properties.
    val setting = System.getProperty("jdk.lang.Process.allowAmbiguousCommands")
    return when {
        setting == null || setting.equals("true", ignoreCase = true) -> escapeWindowsInnerQuotes(action)
        setting.equals("false", ignoreCase = true) -> action
        else -> null
    }
}

private fun escapeWindowsInnerQuotes(value: String): String = buildString(value.length + 8) {
    var backslashes = 0
    for (ch in value) {
        when (ch) {
            '\\' -> backslashes++
            '"' -> {
                repeat(backslashes * 2 + 1) { append('\\') }
                append('"')
                backslashes = 0
            }
            else -> {
                repeat(backslashes) { append('\\') }
                backslashes = 0
                append(ch)
            }
        }
    }
    repeat(backslashes) { append('\\') }
}
