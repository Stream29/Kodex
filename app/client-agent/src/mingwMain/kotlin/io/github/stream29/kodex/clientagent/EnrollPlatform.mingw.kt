@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.OsPlatform
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.toKStringFromUtf16
import kotlinx.io.files.Path
import platform.windows.GetFullPathNameW
import platform.windows.WCHARVar

internal actual fun resolveEnrollExecutablePath(path: Path, osPlatform: OsPlatform): Path {
    val raw = path.toString()
    if (osPlatform != OsPlatform.Windows) return path
    val hasDriveRoot = raw.length >= 3 &&
        (raw[0] in 'a'..'z' || raw[0] in 'A'..'Z') &&
        raw[1] == ':' &&
        (raw[2] == '\\' || raw[2] == '/')
    if (hasDriveRoot || raw.startsWith("\\\\")) return path
    val full = windowsFullPath(raw) ?: error("Could not resolve Windows executable path.")
    return Path(full)
}

internal actual fun encodeWindowsSchtasksTrArgument(action: String): String? = action

private fun windowsFullPath(raw: String): String? {
    var capacity = 260
    while (capacity <= 32_768) {
        val result = memScoped {
            val buffer = allocArray<WCHARVar>(capacity)
            val length = GetFullPathNameW(raw, capacity.toUInt(), buffer, null).toInt()
            when {
                length <= 0 -> return null
                length < capacity -> buffer.toKStringFromUtf16()
                else -> {
                    capacity = maxOf(capacity * 2, length + 1)
                    null
                }
            }
        }
        if (result != null) return result
    }
    return null
}
