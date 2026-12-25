@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.normalizePathForPlatform
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.toKString
import kotlinx.io.files.Path
import platform.posix.ERANGE
import platform.posix.errno
import platform.posix.getcwd

internal actual fun resolveEnrollExecutablePath(path: Path, osPlatform: OsPlatform): Path {
    val raw = path.toString()
    if (isLogicalAbsolute(raw, osPlatform) || osPlatform == OsPlatform.Windows) return path
    val cwd = currentPosixWorkingDirectory() ?: error("Current working directory was not available.")
    return Path(normalizePathForPlatform("$cwd/$raw", osPlatform))
}

internal actual fun encodeWindowsSchtasksTrArgument(action: String): String? = action

private fun currentPosixWorkingDirectory(): String? {
    var capacity = 1_024
    while (capacity <= 65_536) {
        val resolved = memScoped {
            val buffer = allocArray<ByteVar>(capacity)
            if (getcwd(buffer, capacity.convert()) != null) {
                buffer.toKString()
            } else if (errno == ERANGE) {
                null
            } else {
                return null
            }
        }
        if (resolved != null) return resolved
        capacity *= 2
    }
    return null
}
