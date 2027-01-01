@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.clientagent.regular.agent_daemon_lock
import io.github.stream29.kodex.clientagent.regular.agent_daemon_probe
import io.github.stream29.kodex.clientagent.regular.agent_daemon_unlock
import kotlinx.cinterop.LongVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import kotlinx.io.files.Path

// Read-only flock observation; -3 reports incomplete visibility (including Linux overlayfs and network filesystems).
internal actual fun probeDaemonInstance(path: Path): DaemonProcessStatus =
    when (agent_daemon_probe(path.toString())) {
        0 -> DaemonProcessStatus.NotRunning
        1 -> DaemonProcessStatus.Running
        -1 -> DaemonProcessStatus.unknown("access_denied")
        -2 -> DaemonProcessStatus.unknown("unsafe_path")
        -3 -> DaemonProcessStatus.unknown("incomplete_visibility")
        -4 -> DaemonProcessStatus.unknown("probe_unsupported")
        else -> DaemonProcessStatus.unknown("io_error")
    }

internal actual fun tryLockDaemonInstance(path: Path): DaemonInstanceLockResult = memScoped {
    val result = alloc<LongVar>()
    when (val status = agent_daemon_lock(path.toString(), result.ptr)) {
        0 -> {
            val handle = result.value
            DaemonInstanceLockResult.Acquired(
                DaemonInstanceLockHandle {
                    val unlockStatus = agent_daemon_unlock(handle)
                    if (unlockStatus != 0) {
                        throw IllegalStateException("Could not unlock daemon instance file (OS error $unlockStatus)")
                    }
                },
            )
        }
        -1 -> DaemonInstanceLockResult.AlreadyHeld(path)
        -2 -> DaemonInstanceLockResult.Failed(path, "Expected a regular file, not a link or special file")
        else -> DaemonInstanceLockResult.Failed(path, "Could not open or lock file (OS error $status)")
    }
}
