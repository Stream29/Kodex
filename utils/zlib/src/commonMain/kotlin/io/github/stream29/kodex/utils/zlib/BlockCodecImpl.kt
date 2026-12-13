package io.github.stream29.kodex.utils.zlib

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal const val BlockCodecBufferBytes: Int = 8 * 1024

internal expect fun platformCompressBlock(
    input: ByteArray,
    format: ZlibFormat,
    level: Int,
    checkCancellation: () -> Unit,
): ByteArray

internal expect fun platformDecompressBlock(
    input: ByteArray,
    format: ZlibFormat,
    maxOutputBytes: Int,
    checkCancellation: () -> Unit,
): ByteArray

public actual fun compressBlock(
    input: ByteArray,
    format: ZlibFormat,
    level: Int,
    checkCancellation: () -> Unit,
): ByteArray {
    if (level !in 0..9) {
        throw BlockCodecException(
            BlockCodecErrorKind.InvalidInput,
            "Compression level must be in 0..9, got $level",
        )
    }
    checkCancellation()
    return platformCompressBlock(input, format, level, checkCancellation)
}

public actual fun compressBlockIfBeneficial(
    input: ByteArray,
    format: ZlibFormat,
    minBytes: Int,
    level: Int,
    checkCancellation: () -> Unit,
): CompressedBlock {
    if (minBytes < 0) {
        throw BlockCodecException(
            BlockCodecErrorKind.InvalidInput,
            "minBytes must be non-negative, got $minBytes",
        )
    }
    if (level !in 0..9) {
        throw BlockCodecException(
            BlockCodecErrorKind.InvalidInput,
            "Compression level must be in 0..9, got $level",
        )
    }
    checkCancellation()
    if (input.size < minBytes) {
        return CompressedBlock(bytes = input, compressed = false)
    }
    val compressed = platformCompressBlock(input, format, level, checkCancellation)
    return if (compressed.size < input.size) {
        CompressedBlock(bytes = compressed, compressed = true)
    } else {
        CompressedBlock(bytes = input, compressed = false)
    }
}

public actual fun decompressBlock(
    input: ByteArray,
    format: ZlibFormat,
    maxOutputBytes: Int,
    checkCancellation: () -> Unit,
): ByteArray {
    if (maxOutputBytes < 0) {
        throw BlockCodecException(
            BlockCodecErrorKind.InvalidInput,
            "maxOutputBytes must be non-negative, got $maxOutputBytes",
        )
    }
    checkCancellation()
    if (input.isEmpty()) {
        throw BlockCodecException(
            BlockCodecErrorKind.TruncatedStream,
            "Empty ${format.name.lowercase()} stream",
        )
    }
    return platformDecompressBlock(input, format, maxOutputBytes, checkCancellation)
}

public actual suspend fun compressBlockSuspending(
    input: ByteArray,
    format: ZlibFormat,
    level: Int,
): ByteArray {
    val context = currentCoroutineContext()
    return compressBlock(input, format, level) { context.ensureActive() }
}

public actual suspend fun compressBlockIfBeneficialSuspending(
    input: ByteArray,
    format: ZlibFormat,
    minBytes: Int,
    level: Int,
): CompressedBlock {
    val context = currentCoroutineContext()
    return compressBlockIfBeneficial(input, format, minBytes, level) { context.ensureActive() }
}

public actual suspend fun decompressBlockSuspending(
    input: ByteArray,
    format: ZlibFormat,
    maxOutputBytes: Int,
): ByteArray {
    val context = currentCoroutineContext()
    return decompressBlock(input, format, maxOutputBytes) { context.ensureActive() }
}

internal fun combineBlockChunks(chunks: List<ByteArray>, totalLength: Int): ByteArray {
    if (totalLength == 0 || chunks.isEmpty()) return ByteArray(0)
    if (chunks.size == 1 && chunks[0].size == totalLength) return chunks[0]
    val result = ByteArray(totalLength)
    var offset = 0
    for (chunk in chunks) {
        chunk.copyInto(result, destinationOffset = offset)
        offset += chunk.size
    }
    return result
}
