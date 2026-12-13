@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.stream29.kodex.utils.zlib

import kotlinx.cinterop.CPointer
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import platform.posix.memset
import platform.zlib.Z_BUF_ERROR
import platform.zlib.Z_DATA_ERROR
import platform.zlib.Z_DEFAULT_STRATEGY
import platform.zlib.Z_DEFLATED
import platform.zlib.Z_FINISH
import platform.zlib.Z_MEM_ERROR
import platform.zlib.Z_NEED_DICT
import platform.zlib.Z_NO_FLUSH
import platform.zlib.Z_OK
import platform.zlib.Z_STREAM_END
import platform.zlib.deflate
import platform.zlib.deflateEnd
import platform.zlib.deflateInit2
import platform.zlib.inflate
import platform.zlib.inflateEnd
import platform.zlib.inflateInit2
import platform.zlib.z_stream_s

private const val ZlibWindowBits: Int = 15
private const val GzipWindowBits: Int = 31
private const val DefaultMemLevel: Int = 8

internal actual fun platformCompressBlock(
    input: ByteArray,
    format: ZlibFormat,
    level: Int,
    checkCancellation: () -> Unit,
): ByteArray {
    val windowBits = format.nativeWindowBits()
    return memScoped {
        val strm = alloc<z_stream_s>()
        memset(strm.ptr, 0, sizeOf<z_stream_s>().convert())
        val initRc = deflateInit2(
            strm.ptr,
            level,
            Z_DEFLATED,
            windowBits,
            DefaultMemLevel,
            Z_DEFAULT_STRATEGY,
        )
        if (initRc != Z_OK) {
            throw BlockCodecException(
                BlockCodecErrorKind.CompressorFailure,
                "deflateInit2 failed with code $initRc",
            )
        }
        try {
            val outBuf = ByteArray(BlockCodecBufferBytes)
            outBuf.usePinned { outPinned ->
                val outPtr = outPinned.addressOf(0).reinterpret<UByteVar>()
                withOptionalPinnedInput(input) { inPtr, inLen ->
                    strm.next_in = inPtr
                    strm.avail_in = inLen
                    val chunks = ArrayList<ByteArray>()
                    var totalOut = 0
                    var finishing = strm.avail_in == 0u
                    while (true) {
                        checkCancellation()
                        strm.next_out = outPtr
                        strm.avail_out = outBuf.size.toUInt()
                        val flush = if (finishing) Z_FINISH else Z_NO_FLUSH
                        val availInBefore = strm.avail_in
                        val rc = deflate(strm.ptr, flush)
                        val produced = outBuf.size - strm.avail_out.toInt()
                        if (produced > 0) {
                            chunks.add(outBuf.copyOf(produced))
                            totalOut += produced
                        }
                        when (rc) {
                            Z_STREAM_END -> {
                                if (!finishing || strm.avail_in != 0u) {
                                    throw BlockCodecException(
                                        BlockCodecErrorKind.CompressorFailure,
                                        "deflate reached Z_STREAM_END unexpectedly (finishing=$finishing, remaining=${strm.avail_in})",
                                    )
                                }
                                break
                            }
                            Z_OK -> {
                                if (!finishing && strm.avail_in == 0u) {
                                    finishing = true
                                } else if (produced == 0 && strm.avail_in == availInBefore) {
                                    throw BlockCodecException(
                                        BlockCodecErrorKind.CompressorFailure,
                                        "deflate made no progress (flush=$flush)",
                                    )
                                }
                            }
                            Z_BUF_ERROR -> {
                                if (!finishing && strm.avail_in == 0u) {
                                    finishing = true
                                } else if (produced == 0 && strm.avail_in == availInBefore) {
                                    throw BlockCodecException(
                                        BlockCodecErrorKind.CompressorFailure,
                                        "deflate stalled with Z_BUF_ERROR (flush=$flush)",
                                    )
                                }
                            }
                            else -> throw BlockCodecException(
                                BlockCodecErrorKind.CompressorFailure,
                                "deflate failed with code $rc",
                            )
                        }
                    }
                    combineBlockChunks(chunks, totalOut)
                }
            }
        } finally {
            deflateEnd(strm.ptr)
        }
    }
}

internal actual fun platformDecompressBlock(
    input: ByteArray,
    format: ZlibFormat,
    maxOutputBytes: Int,
    checkCancellation: () -> Unit,
): ByteArray {
    val windowBits = format.nativeWindowBits()
    val formatName = format.name.lowercase()
    return memScoped {
        val strm = alloc<z_stream_s>()
        memset(strm.ptr, 0, sizeOf<z_stream_s>().convert())
        val initRc = inflateInit2(strm.ptr, windowBits)
        if (initRc != Z_OK) {
            throw BlockCodecException(
                BlockCodecErrorKind.CompressorFailure,
                "inflateInit2 failed with code $initRc",
            )
        }
        try {
            val outBuf = ByteArray(BlockCodecBufferBytes)
            outBuf.usePinned { outPinned ->
                val outPtr = outPinned.addressOf(0).reinterpret<UByteVar>()
                input.usePinned { inPinned ->
                    strm.next_in = inPinned.addressOf(0).reinterpret<UByteVar>()
                    strm.avail_in = input.size.toUInt()
                    val chunks = ArrayList<ByteArray>()
                    var totalOut = 0
                    while (true) {
                        checkCancellation()
                        val remaining = maxOutputBytes.toLong() - totalOut.toLong()
                        val provided = minOf(outBuf.size.toLong(), remaining + 1L).toInt()
                        strm.next_out = outPtr
                        strm.avail_out = provided.toUInt()
                        val availInBefore = strm.avail_in
                        val rc = inflate(strm.ptr, Z_NO_FLUSH)
                        val produced = provided - strm.avail_out.toInt()
                        if (produced.toLong() > remaining) {
                            throw BlockCodecException(
                                BlockCodecErrorKind.OutputLimitExceeded,
                                "Decompressed $formatName output exceeds maximum of $maxOutputBytes bytes",
                            )
                        }
                        if (produced > 0) {
                            chunks.add(outBuf.copyOf(produced))
                            totalOut += produced
                        }
                        when (rc) {
                            Z_STREAM_END -> {
                                if (strm.avail_in != 0u) {
                                    throw BlockCodecException(
                                        BlockCodecErrorKind.TrailingData,
                                        "Trailing bytes (${strm.avail_in}) after $formatName stream",
                                    )
                                }
                                break
                            }
                            Z_OK -> {
                                if (produced == 0 && strm.avail_in == availInBefore) {
                                    throw BlockCodecException(
                                        BlockCodecErrorKind.TruncatedStream,
                                        "Truncated or stalled $formatName stream",
                                    )
                                }
                            }
                            Z_NEED_DICT -> throw BlockCodecException(
                                BlockCodecErrorKind.UnsupportedDictionary,
                                "Preset dictionary is not supported for $formatName stream",
                            )
                            Z_BUF_ERROR -> {
                                if (produced == 0 && strm.avail_in == availInBefore) {
                                    val kind = if (strm.avail_in == 0u) {
                                        BlockCodecErrorKind.TruncatedStream
                                    } else {
                                        BlockCodecErrorKind.CorruptStream
                                    }
                                    throw BlockCodecException(
                                        kind,
                                        "Incomplete $formatName stream (Z_BUF_ERROR, remaining=${strm.avail_in})",
                                    )
                                }
                            }
                            Z_DATA_ERROR -> {
                                val msg = strm.msg?.toKString().orEmpty()
                                val lower = msg.lowercase()
                                val kind = when {
                                    "data check" in lower || "header crc" in lower ->
                                        BlockCodecErrorKind.ChecksumMismatch
                                    "length check" in lower ->
                                        BlockCodecErrorKind.LengthMismatch
                                    "header" in lower || "compression method" in lower || "flag" in lower || "window size" in lower ->
                                        BlockCodecErrorKind.InvalidHeader
                                    else -> BlockCodecErrorKind.CorruptStream
                                }
                                throw BlockCodecException(
                                    kind,
                                    "Invalid $formatName stream" + if (msg.isNotBlank()) ": $msg" else "",
                                )
                            }
                            Z_MEM_ERROR -> throw BlockCodecException(
                                BlockCodecErrorKind.CompressorFailure,
                                "zlib memory allocation failed during inflate",
                            )
                            else -> throw BlockCodecException(
                                BlockCodecErrorKind.CorruptStream,
                                "inflate failed with code $rc",
                            )
                        }
                    }
                    combineBlockChunks(chunks, totalOut)
                }
            }
        } finally {
            inflateEnd(strm.ptr)
        }
    }
}

private fun ZlibFormat.nativeWindowBits(): Int = when (this) {
    ZlibFormat.Zlib -> ZlibWindowBits
    ZlibFormat.Gzip -> GzipWindowBits
}

private inline fun <T> withOptionalPinnedInput(
    input: ByteArray,
    block: (CPointer<UByteVar>?, UInt) -> T,
): T = if (input.isEmpty()) {
    block(null, 0u)
} else {
    input.usePinned { pinned ->
        block(pinned.addressOf(0).reinterpret<UByteVar>(), input.size.toUInt())
    }
}
