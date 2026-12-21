@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.stream29.kodex.utils.shellclient

import kotlinx.cinterop.UShortVar
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.toKStringFromUtf16
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.io.files.Path
import platform.windows.CloseHandle
import platform.windows.CreateDirectoryW
import platform.windows.CreateFileW
import platform.windows.FILE_SHARE_DELETE
import platform.windows.FILE_SHARE_READ
import platform.windows.FILE_SHARE_WRITE
import platform.windows.GetFinalPathNameByHandleW
import platform.windows.GetTempPathW
import platform.windows.INVALID_HANDLE_VALUE
import platform.windows.OPEN_EXISTING
import kotlin.uuid.Uuid

internal actual val shellIoDispatcher: CoroutineDispatcher
    get() = Dispatchers.IO

internal actual fun executableRealPath(path: String): String? = memScoped {
    val candidate = Path(path)
    if (!candidate.isRegularFileForShellResolution()) return null
    val handle = CreateFileW(candidate.windowsPath(), 0u, (FILE_SHARE_READ or FILE_SHARE_WRITE or FILE_SHARE_DELETE).toUInt(),
        null, OPEN_EXISTING.toUInt(), 0u, null)
    if (handle == null || handle == INVALID_HANDLE_VALUE) return null
    try {
        val buffer = allocArray<UShortVar>(32_768)
        val length = GetFinalPathNameByHandleW(handle, buffer, 32_768u, 0u)
        if (length in 1u..32_767u) buffer.toKStringFromUtf16() else null
    } finally {
        CloseHandle(handle)
    }
}

internal actual fun createPrivateShellDirectory(): Path = memScoped {
    val buffer = allocArray<UShortVar>(32_768)
    if (GetTempPathW(32_768u, buffer) !in 1u..32_767u) throw ProcessException("Cannot find the user temporary directory.")
    val path = Path(buffer.toKStringFromUtf16(), "kodex-shell-${Uuid.random().toHexString()}")
    if (CreateDirectoryW(path.windowsPath(), null) == 0) throw ProcessException("Cannot create private shell script directory.")
    path
}
