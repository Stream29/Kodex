@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.clientagent.regular.agent_launch_image
import kotlinx.cinterop.LongVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import kotlinx.io.files.Path

/** @return The resolved regular file identity, or null if the file does not exist. */
internal actual fun daemonLaunchImage(path: Path, executable: Boolean): DaemonImageId? = memScoped {
    require('\u0000' !in path.toString()) { "Invalid daemon executable path." }
    val volume = alloc<LongVar>()
    val file = alloc<LongVar>()
    when (agent_launch_image(path.toString(), if (executable) 1 else 0, volume.ptr, file.ptr)) {
        0 -> null
        1 -> DaemonImageId(volume.value, file.value)
        else -> error("Could not verify the daemon executable.")
    }
}
