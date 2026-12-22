package io.github.stream29.kodex.clientagent

import kotlinx.io.files.Path
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Paths
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE

// Closing an unrelated descriptor can release this JVM's process-scoped record lock.
internal actual fun probeDaemonInstance(path: Path): DaemonProcessStatus = try {
    val file = Paths.get(path.toString())
    when {
        Files.notExists(file, NOFOLLOW_LINKS) -> DaemonProcessStatus.NotRunning
        Files.exists(file, NOFOLLOW_LINKS) -> DaemonProcessStatus.unknown("probe_unsupported")
        else -> DaemonProcessStatus.unknown("io_error")
    }
} catch (_: SecurityException) {
    DaemonProcessStatus.unknown("access_denied")
}

internal actual fun tryLockDaemonInstance(path: Path): DaemonInstanceLockResult {
    val file = Paths.get(path.toString())
    if (!Files.notExists(file, NOFOLLOW_LINKS) && !Files.isRegularFile(file, NOFOLLOW_LINKS)) {
        return DaemonInstanceLockResult.Failed(path, "Expected a regular file, not a link or special file")
    }
    val channel = FileChannel.open(file, CREATE, WRITE, NOFOLLOW_LINKS)
    var acquired = false
    try {
        acquired = try {
            channel.tryLock(0, 1, false) != null
        } catch (_: OverlappingFileLockException) {
            false
        }
        if (!acquired) return DaemonInstanceLockResult.AlreadyHeld(path)
        return DaemonInstanceLockResult.Acquired(DaemonInstanceLockHandle(channel::close))
    } finally {
        if (!acquired) channel.close()
    }
}
