@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.clientagent.regular.agent_close
import io.github.stream29.kodex.clientagent.regular.agent_open
import io.github.stream29.kodex.clientagent.regular.agent_process_path
import io.github.stream29.kodex.clientagent.regular.agent_read
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.io.IOException
import kotlinx.io.files.Path

internal actual fun hostProcessPath(path: Path): Boolean = agent_process_path(path.toString()) == -2

internal actual fun openHostRegular(path: Path, beforeRead: Boolean): RegularSource? {
    require('\u0000' !in path.toString())
    val fd = agent_open(path.toString(), if (beforeRead) 1 else 0)
    when (fd) {
        -1 -> return null
        -2 -> descriptorRejected()
        -3 -> specialFileRejected()
        -6 -> specialFileRejected(beforeRead)
    }
    if (fd < 0) throw IOException("Could not open $path")
    return object : RegularSource() {
        override fun read(bytes: ByteArray, count: Int): Int = bytes.usePinned { agent_read(fd, it.addressOf(0), count) }
        override suspend fun close() { agent_close(fd) }
    }
}
