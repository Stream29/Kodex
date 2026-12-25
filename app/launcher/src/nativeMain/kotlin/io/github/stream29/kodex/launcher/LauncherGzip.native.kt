@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.stream29.kodex.launcher

import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import kotlinx.cinterop.*
import platform.zlib.*

/**
 * Curl and Darwin may already have decoded gzip. WinHTTP can return the wire body instead.
 * The gzip signature distinguishes an encoded body from any supported executable format;
 * the manifest's raw size and digest authenticate the result regardless of transport headers.
 */
internal actual suspend fun streamCoreBytes(
    channel: ByteReadChannel,
    requireGzip: Boolean,
    consume: (ByteArray, Int) -> Unit,
) {
    val input = ByteArray(64 * 1024)
    var first = 0
    while (first < 2) {
        val count = channel.readAvailable(input, first, 2 - first)
        if (count < 0) break
        first += count
    }
    if (first == 2 && input[0] == 0x1f.toByte() && input[1] == 0x8b.toByte()) {
        inflateCore(channel, input, first, consume)
    } else {
        check(!requireGzip) { "Missing gzip header on static core." }
        if (first > 0) consume(input, first)
        while (true) {
            val count = channel.readAvailable(input, 0, input.size)
            if (count < 0) break
            if (count > 0) consume(input, count)
        }
    }
}

private suspend fun inflateCore(
    channel: ByteReadChannel,
    input: ByteArray,
    first: Int,
    consume: (ByteArray, Int) -> Unit,
) = memScoped {
    val stream = alloc<z_stream> { zalloc = null; zfree = null; opaque = null }
    check(inflateInit2(stream.ptr, 31) == Z_OK) { "Could not initialize the core gzip decoder." }
    try {
        val output = ByteArray(input.size)
        var count = first
        var finished = false
        while (count >= 0) {
            if (count > 0) {
                check(!finished) { "Trailing bytes after gzip core." }
                input.usePinned { source ->
                    stream.next_in = source.addressOf(0).reinterpret()
                    stream.avail_in = count.toUInt()
                    output.usePinned { destination ->
                        do {
                            stream.next_out = destination.addressOf(0).reinterpret()
                            stream.avail_out = output.size.toUInt()
                            val result = inflate(stream.ptr, Z_NO_FLUSH)
                            val produced = output.size - stream.avail_out.toInt()
                            if (produced > 0) consume(output, produced)
                            if (result == Z_STREAM_END) {
                                check(stream.avail_in == 0u) { "Trailing bytes after gzip core." }
                                finished = true
                                break
                            }
                            if (result == Z_BUF_ERROR && stream.avail_in == 0u) break
                            check(result == Z_OK) { "Invalid gzip core." }
                        } while (stream.avail_in > 0u || stream.avail_out == 0u)
                    }
                }
            }
            count = channel.readAvailable(input, 0, input.size)
        }
        check(finished) { "Truncated gzip core." }
    } finally {
        inflateEnd(stream.ptr)
    }
}
