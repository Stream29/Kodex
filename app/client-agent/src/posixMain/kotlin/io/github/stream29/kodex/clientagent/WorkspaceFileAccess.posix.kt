package io.github.stream29.kodex.clientagent

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import platform.posix.R_OK
import platform.posix.S_IFLNK
import platform.posix.S_IFMT
import platform.posix.X_OK
import platform.posix.access
import platform.posix.lstat
import platform.posix.stat

@OptIn(ExperimentalForeignApi::class)
internal actual suspend fun isWorkspaceSymlink(path: Path): Boolean = withContext(Dispatchers.IO) {
    memScoped {
        val attributes = alloc<stat>()
        lstat(path.toString(), attributes.ptr) == 0 &&
            (attributes.st_mode.toInt() and S_IFMT) == S_IFLNK
    }
}

@OptIn(ExperimentalForeignApi::class)
internal actual suspend fun isWorkspaceReadable(path: Path, directory: Boolean): Boolean = withContext(Dispatchers.IO) {
    access(path.toString(), if (directory) R_OK or X_OK else R_OK) == 0
}
