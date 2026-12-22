package io.github.stream29.kodex.clientagent

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import platform.windows.CloseHandle
import platform.windows.CreateFileW
import platform.windows.FILE_ATTRIBUTE_REPARSE_POINT
import platform.windows.FILE_FLAG_BACKUP_SEMANTICS
import platform.windows.FILE_LIST_DIRECTORY
import platform.windows.FILE_SHARE_DELETE
import platform.windows.FILE_SHARE_READ
import platform.windows.FILE_SHARE_WRITE
import platform.windows.FILE_TRAVERSE
import platform.windows.GENERIC_READ
import platform.windows.GetFileAttributesW
import platform.windows.INVALID_FILE_ATTRIBUTES
import platform.windows.INVALID_HANDLE_VALUE
import platform.windows.OPEN_EXISTING

@OptIn(ExperimentalForeignApi::class)
internal actual suspend fun isWorkspaceSymlink(path: Path): Boolean = withContext(Dispatchers.IO) {
    val attributes = GetFileAttributesW(path.toString())
    // Junctions and other reparse points must also be treated as links for workspace navigation.
    attributes != INVALID_FILE_ATTRIBUTES && attributes and FILE_ATTRIBUTE_REPARSE_POINT.toUInt() != 0u
}

@OptIn(ExperimentalForeignApi::class)
internal actual suspend fun isWorkspaceReadable(path: Path, directory: Boolean): Boolean = withContext(Dispatchers.IO) {
    val handle = CreateFileW(
        path.toString(),
        if (directory) (FILE_LIST_DIRECTORY or FILE_TRAVERSE).toUInt() else GENERIC_READ,
        (FILE_SHARE_READ or FILE_SHARE_WRITE or FILE_SHARE_DELETE).toUInt(),
        null,
        OPEN_EXISTING.toUInt(),
        FILE_FLAG_BACKUP_SEMANTICS.toUInt(),
        null,
    )
    if (handle == null || handle == INVALID_HANDLE_VALUE) false
    else {
        CloseHandle(handle)
        true
    }
}

internal actual suspend fun copyWorkspaceFileMode(source: Path, destination: Path) {
    // Windows relies on inherited ACLs rather than POSIX executable mode bits.
}
