@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.cli.app.cinterop.kodex_desktop_cache_lock
import io.github.stream29.kodex.cli.app.cinterop.kodex_desktop_cache_unlock
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.io.Buffer
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray
import platform.zlib.Z_NO_FLUSH
import platform.zlib.Z_OK
import platform.zlib.Z_STREAM_END
import platform.zlib.inflate
import platform.zlib.inflateEnd
import platform.zlib.inflateInit2
import platform.zlib.z_stream

internal actual suspend fun <T> withDesktopCacheLock(root: Path, block: () -> T): T = withContext(Dispatchers.IO) {
    SystemFileSystem.createDirectories(root)
    val handle = kodex_desktop_cache_lock(Path(root, ".lock").toString())
    check(handle != -1L) { "Could not lock the desktop web cache." }
    try {
        ensureActive()
        block()
    } finally {
        kodex_desktop_cache_unlock(handle)
    }
}

/** zlib checks the gzip trailer (CRC and size); reject truncated or trailing bytes. */
internal actual fun inflateDesktopGzip(input: ByteArray, limit: Int): ByteArray = memScoped {
    check(input.isNotEmpty()) { "Empty gzip representation." }
    val stream = alloc<z_stream> { zalloc = null; zfree = null; opaque = null }
    check(inflateInit2(stream.ptr, 31) == Z_OK) { "Could not initialize gzip decoder." }
    try {
        val output = Buffer()
        val chunk = ByteArray(8192)
        input.usePinned { source ->
            stream.next_in = source.addressOf(0).reinterpret()
            stream.avail_in = input.size.toUInt()
            chunk.usePinned { destination ->
                do {
                    stream.next_out = destination.addressOf(0).reinterpret()
                    stream.avail_out = chunk.size.toUInt()
                    val result = inflate(stream.ptr, Z_NO_FLUSH)
                    val count = chunk.size - stream.avail_out.toInt()
                    check((result == Z_OK || result == Z_STREAM_END) && output.size + count <= limit) {
                        "Invalid or oversized gzip representation."
                    }
                    output.write(chunk, 0, count)
                } while (result != Z_STREAM_END)
            }
        }
        check(stream.avail_in == 0u) { "Trailing bytes after gzip representation." }
        output.readByteArray()
    } finally {
        inflateEnd(stream.ptr)
    }
}
