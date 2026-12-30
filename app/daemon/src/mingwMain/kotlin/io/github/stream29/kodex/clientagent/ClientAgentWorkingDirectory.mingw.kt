@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.stream29.kodex.clientagent

import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.io.IOException
import kotlinx.io.files.FileMetadata
import kotlinx.io.files.Path
import platform.windows.BY_HANDLE_FILE_INFORMATION
import platform.windows.GetFileType
import platform.windows.FILE_TYPE_CHAR
import platform.windows.FILE_TYPE_DISK
import platform.windows.FILE_TYPE_PIPE
import platform.windows.CloseHandle
import platform.windows.CreateFileW
import platform.windows.ERROR_DIRECTORY
import platform.windows.ERROR_FILE_NOT_FOUND
import platform.windows.ERROR_PATH_NOT_FOUND
import platform.windows.FILE_ATTRIBUTE_DIRECTORY
import platform.windows.FILE_FLAG_BACKUP_SEMANTICS
import platform.windows.FILE_SHARE_DELETE
import platform.windows.FILE_SHARE_READ
import platform.windows.FILE_SHARE_WRITE
import platform.windows.GetFileInformationByHandle
import platform.windows.GetLastError
import platform.windows.INVALID_HANDLE_VALUE
import platform.windows.OPEN_EXISTING

internal actual fun hostContextMetadataOrNull(path: Path, beforeRead: Boolean): FileMetadata? = memScoped {
    // Open the target, not the reparse point, so a dangling directory link is also missing.
    val handle = CreateFileW(
        path.toString(),
        0u,
        (FILE_SHARE_READ or FILE_SHARE_WRITE or FILE_SHARE_DELETE).toUInt(),
        null,
        OPEN_EXISTING.toUInt(),
        FILE_FLAG_BACKUP_SEMANTICS.toUInt(),
        null,
    )
    if (handle == null || handle == INVALID_HANDLE_VALUE) {
        val code = GetLastError().toInt()
        if (code == ERROR_FILE_NOT_FOUND || code == ERROR_PATH_NOT_FOUND || code == ERROR_DIRECTORY) return@memScoped null
        throw IOException("Could not inspect '$path' (Windows error $code)")
    }
    try {
        val fileType = GetFileType(handle)
        if (fileType != FILE_TYPE_DISK.toUInt()) {
            if (beforeRead && fileType != FILE_TYPE_PIPE.toUInt() && fileType != FILE_TYPE_CHAR.toUInt()) {
                specialFileRejected()
            }
            return@memScoped FileMetadata(false, false, 0L)
        }
        val info = alloc<BY_HANDLE_FILE_INFORMATION>()
        if (GetFileInformationByHandle(handle, info.ptr) == 0) {
            throw IOException("Could not inspect '$path' (Windows error ${GetLastError()})")
        }
        val directory = info.dwFileAttributes and FILE_ATTRIBUTE_DIRECTORY.toUInt() != 0u
        val size = (info.nFileSizeHigh.toLong() shl 32) or info.nFileSizeLow.toLong()
        FileMetadata(isDirectory = directory, isRegularFile = !directory, size = size)
    } finally {
        CloseHandle(handle)
    }
}
