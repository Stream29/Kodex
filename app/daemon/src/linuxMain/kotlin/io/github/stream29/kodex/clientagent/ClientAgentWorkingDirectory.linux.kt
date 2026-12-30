@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.stream29.kodex.clientagent

import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import kotlinx.io.IOException
import kotlinx.io.files.FileMetadata
import kotlinx.io.files.Path
import platform.posix.ENOENT
import platform.posix.ENOTDIR
import platform.posix.S_IFDIR
import platform.posix.S_IFMT
import platform.posix.S_IFREG
import platform.posix.errno
import platform.posix.stat
import platform.posix.strerror

internal actual fun hostContextMetadataOrNull(path: Path, beforeRead: Boolean): FileMetadata? = memScoped {
    val info = alloc<stat>()
    if (stat(path.toString(), info.ptr) == 0) {
        val type = info.st_mode.toLong() and S_IFMT.toLong()
        return@memScoped FileMetadata(
            isDirectory = type == S_IFDIR.toLong(), isRegularFile = type == S_IFREG.toLong(), size = info.st_size,
        )
    }
    val code = errno
    if (code == ENOENT || code == ENOTDIR) return@memScoped null
    throw IOException("Could not inspect '$path' (errno $code: ${strerror(code)?.toKString()})")
}
