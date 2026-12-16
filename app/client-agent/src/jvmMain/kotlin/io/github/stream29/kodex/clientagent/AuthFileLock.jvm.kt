package io.github.stream29.kodex.clientagent

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Paths
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE

internal actual suspend fun <T> withAuthFileLock(path: Path, block: suspend () -> T): T =
    withContext(Dispatchers.IO) {
        FileChannel.open(Paths.get(path.toString()), CREATE, WRITE).use { channel ->
            while (true) {
                currentCoroutineContext().ensureActive()
                val lock = try {
                    channel.tryLock(0, 1, false)
                } catch (_: OverlappingFileLockException) {
                    null
                }
                if (lock != null) return@withContext lock.use { block() }
                delay(25)
            }
            @Suppress("UNREACHABLE_CODE")
            error("Unreachable")
        }
    }
