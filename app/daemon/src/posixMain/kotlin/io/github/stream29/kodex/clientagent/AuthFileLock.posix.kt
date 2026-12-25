@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.stream29.kodex.clientagent

import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.io.IOException
import kotlinx.io.files.Path
import platform.posix.*

internal actual suspend fun <T> withAuthFileLock(path: Path, block: suspend () -> T): T =
    withContext(Dispatchers.IO) {
        val fd = open(path.toString(), O_CREAT or O_RDWR or O_CLOEXEC, 384) // 0600
        if (fd < 0) throw IOException("Could not open authentication lock $path (errno $errno).")
        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                val status = memScoped {
                    val record = alloc<flock>()
                    record.l_type = F_WRLCK.toShort()
                    record.l_whence = SEEK_SET.toShort()
                    record.l_start = 0
                    record.l_len = 1
                    if (fcntl(fd, F_SETLK, record.ptr) == 0) 0 else errno
                }
                if (status == 0) break
                if (status != EACCES && status != EAGAIN && status != EINTR) {
                    throw IOException("Could not lock authentication file $path (errno $status).")
                }
                delay(25)
            }
            block()
        } finally {
            close(fd)
        }
    }
