@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.stream29.kodex.clientagent

import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.sizeOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.io.IOException
import kotlinx.io.files.Path
import platform.posix.memset
import platform.windows.*

internal actual suspend fun <T> withAuthFileLock(path: Path, block: suspend () -> T): T =
    withContext(Dispatchers.IO) {
        val handle = CreateFileW(
            path.toString(), GENERIC_WRITE.toUInt(), (FILE_SHARE_READ or FILE_SHARE_WRITE).toUInt(),
            null, OPEN_ALWAYS.toUInt(), FILE_ATTRIBUTE_NORMAL.toUInt(), null,
        )
        if (handle == null || handle == INVALID_HANDLE_VALUE) {
            throw IOException("Could not open authentication lock $path (Windows error ${GetLastError()}).")
        }
        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                val status = memScoped {
                    val record = alloc<OVERLAPPED>()
                    memset(record.ptr, 0, sizeOf<OVERLAPPED>().convert())
                    if (LockFileEx(
                            handle, (LOCKFILE_EXCLUSIVE_LOCK or LOCKFILE_FAIL_IMMEDIATELY).toUInt(),
                            0u, 1u, 0u, record.ptr,
                        ) != 0
                    ) 0u else GetLastError()
                }
                if (status == 0u) break
                if (status != ERROR_LOCK_VIOLATION.toUInt()) {
                    throw IOException("Could not lock authentication file $path (Windows error $status).")
                }
                delay(25)
            }
            block()
        } finally {
            CloseHandle(handle)
        }
    }
