@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.cli.app.cinterop.kodex_desktop_cache_lock
import io.github.stream29.kodex.cli.app.cinterop.kodex_desktop_cache_unlock
import io.github.stream29.kodex.cli.app.cinterop.kodex_desktop_asset_close
import io.github.stream29.kodex.cli.app.cinterop.kodex_desktop_asset_open
import io.github.stream29.kodex.cli.app.cinterop.kodex_desktop_asset_read
import io.github.stream29.kodex.cli.app.cinterop.kodex_desktop_try_lock
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.nativeHeap
import kotlinx.cinterop.free
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import platform.zlib.Z_BUF_ERROR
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

internal actual class DesktopFileLease private constructor(private val handle: Long) : AutoCloseable {
    actual override fun close() = kodex_desktop_cache_unlock(handle)

    actual companion object {
        actual fun tryAcquire(path: Path): DesktopFileLease? = when (val handle = kodex_desktop_try_lock(path.toString())) {
            -2L -> null
            -1L -> error("Could not open desktop file lock.")
            else -> DesktopFileLease(handle)
        }
    }
}

internal actual class DesktopAssetReader actual constructor(path: Path) : AutoCloseable {
    private val file = kodex_desktop_asset_open(path.toString())

    init {
        check(file != -1L) { "Could not open web asset." }
    }

    actual fun read(offset: Int, bytes: ByteArray, count: Int) {
        val read = bytes.usePinned { kodex_desktop_asset_read(file, offset, it.addressOf(0), count) }
        check(read == count) { "Could not read the staged web asset." }
    }

    actual override fun close() = kodex_desktop_asset_close(file)
}

/** zlib validates the gzip CRC and length before yielding Z_STREAM_END. */
internal actual class DesktopGzipInflater actual constructor(private val limit: Int) : AutoCloseable {
    private val stream = nativeHeap.alloc<z_stream> { zalloc = null; zfree = null; opaque = null }
    private val chunk = ByteArray(DesktopAssetChunkBytes)
    private var wireBytes = 0
    private var decodedBytes = 0
    private var complete = false

    init {
        if (inflateInit2(stream.ptr, 31) != Z_OK) {
            nativeHeap.free(stream.ptr)
            error("Could not initialize gzip decoder.")
        }
    }

    actual fun push(input: ByteArray, count: Int, emit: (ByteArray, Int) -> Unit) {
        check(!complete) { "Trailing bytes after gzip representation." }
        wireBytes += count
        check(wireBytes <= DesktopAssetMaxWireBytes) { "Oversized gzip representation." }
        input.usePinned { source ->
            stream.next_in = source.addressOf(0).reinterpret()
            stream.avail_in = count.toUInt()
            chunk.usePinned { destination ->
                do {
                    val available = stream.avail_in
                    stream.next_out = destination.addressOf(0).reinterpret()
                    stream.avail_out = chunk.size.toUInt()
                    val result = inflate(stream.ptr, Z_NO_FLUSH)
                    val produced = chunk.size - stream.avail_out.toInt()
                    decodedBytes += produced
                    check(decodedBytes <= limit &&
                        (result == Z_OK || result == Z_STREAM_END || (result == Z_BUF_ERROR && available == 0u))
                    ) {
                        "Invalid or oversized gzip representation."
                    }
                    if (result == Z_STREAM_END) {
                        check(stream.avail_in == 0u) { "Trailing bytes after gzip representation." }
                        complete = true
                    } else {
                        check(produced > 0 || stream.avail_in == 0u || stream.avail_in < available) {
                            "Gzip decoder stopped making progress."
                        }
                    }
                    if (produced > 0) emit(chunk, produced)
                } while (!complete && (stream.avail_in > 0u || stream.avail_out == 0u))
            }
        }
    }

    actual fun finish() {
        check(complete && stream.avail_in == 0u) { "Incomplete gzip representation." }
    }

    actual override fun close() {
        inflateEnd(stream.ptr)
        nativeHeap.free(stream.ptr)
    }
}
