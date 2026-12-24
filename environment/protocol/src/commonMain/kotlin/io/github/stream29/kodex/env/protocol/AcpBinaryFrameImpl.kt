package io.github.stream29.kodex.env.protocol

private const val MagicByte0: Byte = 0x4B // 'K'
private const val MagicByte1: Byte = 0x41 // 'A'
private const val MagicByte2: Byte = 0x43 // 'C'
private const val MagicByte3: Byte = 0x50 // 'P'

public actual fun encodeAcpBinaryFrame(frame: AcpBinaryFrame): ByteArray =
    encodeAcpBinaryFrame(
        generation = frame.generation,
        bridgeId = frame.bridgeId,
        encoding = frame.encoding,
        payload = frame.payload,
    )

public actual fun encodeAcpBinaryFrame(
    generation: ConnectionGeneration,
    bridgeId: String,
    encoding: AcpBinaryEncoding,
    payload: ByteArray,
): ByteArray {
    val bridgeIdBytes = bridgeId.encodeToByteArray()
    require(bridgeIdBytes.size in 1..AcpBinaryFrameMaxBridgeIdBytes) {
        "ACP binary bridgeId UTF-8 byte length must be in 1..$AcpBinaryFrameMaxBridgeIdBytes, got ${bridgeIdBytes.size}"
    }
    require(payload.size in 1..AcpStreamMaxChunkBytes) {
        "ACP binary payload length must be in 1..$AcpStreamMaxChunkBytes, got ${payload.size}"
    }
    val headerLen = AcpBinaryFrameFixedHeaderBytes + bridgeIdBytes.size
    val out = ByteArray(headerLen + payload.size)
    out[0] = MagicByte0
    out[1] = MagicByte1
    out[2] = MagicByte2
    out[3] = MagicByte3
    out[4] = AcpBinaryFrameVersion
    out[5] = encoding.wireCode
    out[6] = 0
    out[7] = 0
    val genValue = generation.value
    for (i in 0 until 8) {
        out[8 + i] = ((genValue ushr (56 - i * 8)) and 0xFFL).toByte()
    }
    val n = bridgeIdBytes.size
    out[16] = ((n ushr 8) and 0xFF).toByte()
    out[17] = (n and 0xFF).toByte()
    bridgeIdBytes.copyInto(out, destinationOffset = AcpBinaryFrameFixedHeaderBytes)
    payload.copyInto(out, destinationOffset = headerLen)
    return out
}

public actual fun decodeAcpBinaryFrame(
    bytes: ByteArray,
    actualWireBytes: Long,
): AcpBinaryFrameDecodeResult {
    val wireBytes = maxOf(actualWireBytes, bytes.size.toLong())
    // Stage 1: Validate routing prefix before inspecting flags, encoding, or payload.
    if (bytes.size < AcpBinaryFrameFixedHeaderBytes) {
        return AcpBinaryFrameDecodeResult.Unroutable(
            kind = AcpBinaryFrameErrorKind.TruncatedHeader,
            reason = "Truncated ACP binary header (${bytes.size} bytes)",
            wireBytes = wireBytes,
        )
    }
    if (bytes[0] != MagicByte0 || bytes[1] != MagicByte1 || bytes[2] != MagicByte2 || bytes[3] != MagicByte3) {
        return AcpBinaryFrameDecodeResult.Unroutable(
            kind = AcpBinaryFrameErrorKind.InvalidMagic,
            reason = "Invalid ACP binary magic bytes",
            wireBytes = wireBytes,
        )
    }
    if (bytes[4] != AcpBinaryFrameVersion) {
        return AcpBinaryFrameDecodeResult.Unroutable(
            kind = AcpBinaryFrameErrorKind.UnsupportedVersion,
            reason = "Unsupported ACP binary version ${bytes[4].toInt() and 0xFF}",
            wireBytes = wireBytes,
        )
    }
    var generationValue = 0L
    for (i in 0 until 8) {
        generationValue = (generationValue shl 8) or (bytes[8 + i].toLong() and 0xFFL)
    }
    if (generationValue < 1L) {
        return AcpBinaryFrameDecodeResult.Unroutable(
            kind = AcpBinaryFrameErrorKind.InvalidGeneration,
            reason = "Invalid ACP binary generation $generationValue",
            wireBytes = wireBytes,
        )
    }
    val bridgeIdLength = ((bytes[16].toInt() and 0xFF) shl 8) or (bytes[17].toInt() and 0xFF)
    if (bridgeIdLength !in 1..AcpBinaryFrameMaxBridgeIdBytes) {
        return AcpBinaryFrameDecodeResult.Unroutable(
            kind = AcpBinaryFrameErrorKind.InvalidBridgeIdLength,
            reason = "Invalid ACP binary bridgeId length $bridgeIdLength",
            wireBytes = wireBytes,
        )
    }
    val headerLen = AcpBinaryFrameFixedHeaderBytes + bridgeIdLength
    if (bytes.size < headerLen) {
        return AcpBinaryFrameDecodeResult.Unroutable(
            kind = AcpBinaryFrameErrorKind.TruncatedBridgeId,
            reason = "Truncated ACP binary bridgeId (need $headerLen bytes, got ${bytes.size})",
            wireBytes = wireBytes,
        )
    }
    if (!isStrictUtf8(bytes, AcpBinaryFrameFixedHeaderBytes, headerLen)) {
        return AcpBinaryFrameDecodeResult.Unroutable(
            kind = AcpBinaryFrameErrorKind.InvalidBridgeIdUtf8,
            reason = "Invalid UTF-8 in ACP binary bridgeId",
            wireBytes = wireBytes,
        )
    }
    val bridgeId = try {
        bytes.decodeToString(
            startIndex = AcpBinaryFrameFixedHeaderBytes,
            endIndex = headerLen,
            throwOnInvalidSequence = true,
        )
    } catch (_: CharacterCodingException) {
        return AcpBinaryFrameDecodeResult.Unroutable(
            kind = AcpBinaryFrameErrorKind.InvalidBridgeIdUtf8,
            reason = "Invalid UTF-8 in ACP binary bridgeId",
            wireBytes = wireBytes,
        )
    }
    val route = AcpBinaryRoute(
        generation = ConnectionGeneration(generationValue),
        bridgeId = bridgeId,
    )

    // Stage 2: Route is established; inspect flags, encoding, and payload length before copying.
    val flags = ((bytes[6].toInt() and 0xFF) shl 8) or (bytes[7].toInt() and 0xFF)
    if (flags != 0) {
        return AcpBinaryFrameDecodeResult.RoutedError(
            route = route,
            kind = AcpBinaryFrameErrorKind.NonZeroFlags,
            reason = "ACP binary frame has non-zero reserved flags ($flags)",
            wireBytes = wireBytes,
        )
    }
    val encoding = when (bytes[5]) {
        AcpBinaryEncoding.Identity.wireCode -> AcpBinaryEncoding.Identity
        AcpBinaryEncoding.Zlib.wireCode -> AcpBinaryEncoding.Zlib
        else -> return AcpBinaryFrameDecodeResult.RoutedError(
            route = route,
            kind = AcpBinaryFrameErrorKind.UnknownEncoding,
            reason = "Unsupported ACP binary encoding (${bytes[5].toInt() and 0xFF})",
            wireBytes = wireBytes,
        )
    }
    val payloadLen = wireBytes - headerLen.toLong()
    if (payloadLen <= 0L) {
        return AcpBinaryFrameDecodeResult.RoutedError(
            route = route,
            kind = AcpBinaryFrameErrorKind.EmptyPayload,
            reason = "ACP binary frame has empty payload",
            wireBytes = wireBytes,
        )
    }
    if (payloadLen > AcpStreamMaxChunkBytes.toLong()) {
        return AcpBinaryFrameDecodeResult.RoutedError(
            route = route,
            kind = AcpBinaryFrameErrorKind.PayloadTooLarge,
            reason = "ACP binary frame payload exceeds $AcpStreamMaxChunkBytes bytes ($payloadLen)",
            wireBytes = wireBytes,
        )
    }
    val expectedTotal = headerLen + payloadLen.toInt()
    if (bytes.size < expectedTotal) {
        return AcpBinaryFrameDecodeResult.RoutedError(
            route = route,
            kind = AcpBinaryFrameErrorKind.PayloadTooLarge,
            reason = "ACP binary frame buffer shorter than declared message size",
            wireBytes = wireBytes,
        )
    }
    val payload = bytes.copyOfRange(headerLen, expectedTotal)
    return AcpBinaryFrameDecodeResult.Valid(
        frame = AcpBinaryFrame(
            generation = route.generation,
            bridgeId = route.bridgeId,
            encoding = encoding,
            payload = payload,
        ),
        wireBytes = wireBytes,
    )
}

public actual fun AcpBinaryFragmentAssembler(): AcpBinaryFragmentAssembler =
    AcpBinaryFragmentAssemblerImpl()

private class AcpBinaryFragmentAssemblerImpl : AcpBinaryFragmentAssembler {
    private var inProgress: Boolean = false
    private var totalBytes: Long = 0L
    private var overflowed: Boolean = false
    private val chunks = ArrayList<ByteArray>()
    private var retainedPrefix: ByteArray? = null
    private var retainedPrefixSize: Int = 0

    override val hasPendingFragments: Boolean
        get() = inProgress

    override fun accept(fragment: ByteArray, fin: Boolean): AcpBinaryFrameDecodeResult? {
        if (!inProgress && fin) {
            return decodeAcpBinaryFrame(fragment, actualWireBytes = fragment.size.toLong())
        }
        inProgress = true
        totalBytes += fragment.size.toLong()
        if (!overflowed) {
            if (totalBytes > AcpBinaryFrameMaxMessageBytes.toLong()) {
                overflowed = true
                val prefixCapacity = minOf(AcpBinaryFrameMaxHeaderBytes.toLong(), totalBytes).toInt()
                val prefix = ByteArray(AcpBinaryFrameMaxHeaderBytes)
                var pos = 0
                for (chunk in chunks) {
                    val take = minOf(chunk.size, AcpBinaryFrameMaxHeaderBytes - pos)
                    if (take > 0) {
                        chunk.copyInto(prefix, destinationOffset = pos, startIndex = 0, endIndex = take)
                        pos += take
                    }
                    if (pos >= AcpBinaryFrameMaxHeaderBytes) break
                }
                chunks.clear()
                if (pos < AcpBinaryFrameMaxHeaderBytes && fragment.isNotEmpty()) {
                    val take = minOf(fragment.size, AcpBinaryFrameMaxHeaderBytes - pos)
                    fragment.copyInto(prefix, destinationOffset = pos, startIndex = 0, endIndex = take)
                    pos += take
                }
                retainedPrefix = prefix
                retainedPrefixSize = minOf(pos, prefixCapacity)
            } else if (fragment.isNotEmpty()) {
                // Take stable ownership of each fragment in case the engine reuses buffers.
                chunks.add(fragment.copyOf())
            }
        } else if (retainedPrefixSize < AcpBinaryFrameMaxHeaderBytes && fragment.isNotEmpty()) {
            val prefix = retainedPrefix ?: ByteArray(AcpBinaryFrameMaxHeaderBytes).also { retainedPrefix = it }
            val take = minOf(fragment.size, AcpBinaryFrameMaxHeaderBytes - retainedPrefixSize)
            fragment.copyInto(prefix, destinationOffset = retainedPrefixSize, startIndex = 0, endIndex = take)
            retainedPrefixSize += take
        }
        if (!fin) return null
        val finalWireBytes = totalBytes
        val payloadBytes = if (overflowed) {
            retainedPrefix?.copyOf(retainedPrefixSize) ?: ByteArray(0)
        } else {
            combineFragments(chunks, finalWireBytes.toInt())
        }
        reset()
        return decodeAcpBinaryFrame(payloadBytes, actualWireBytes = finalWireBytes)
    }

    override fun reset() {
        inProgress = false
        totalBytes = 0L
        overflowed = false
        chunks.clear()
        retainedPrefix = null
        retainedPrefixSize = 0
    }
}

private fun combineFragments(chunks: List<ByteArray>, totalLength: Int): ByteArray {
    if (totalLength == 0 || chunks.isEmpty()) return ByteArray(0)
    if (chunks.size == 1 && chunks[0].size == totalLength) return chunks[0]
    val out = ByteArray(totalLength)
    var offset = 0
    for (chunk in chunks) {
        chunk.copyInto(out, destinationOffset = offset)
        offset += chunk.size
    }
    return out
}

public actual fun isStrictUtf8(bytes: ByteArray): Boolean = isStrictUtf8(bytes, 0, bytes.size)

/** Strict RFC 3629 UTF-8 validator (rejects overlongs, surrogates, > U+10FFFF, and truncated sequences). */
private fun isStrictUtf8(bytes: ByteArray, start: Int, end: Int): Boolean {
    var i = start
    while (i < end) {
        val b0 = bytes[i].toInt() and 0xFF
        when {
            b0 <= 0x7F -> i += 1
            b0 in 0xC2..0xDF -> {
                if (end - i < 2) return false
                val b1 = bytes[i + 1].toInt() and 0xFF
                if ((b1 and 0xC0) != 0x80) return false
                i += 2
            }
            b0 == 0xE0 -> {
                if (end - i < 3) return false
                val b1 = bytes[i + 1].toInt() and 0xFF
                val b2 = bytes[i + 2].toInt() and 0xFF
                if (b1 !in 0xA0..0xBF || (b2 and 0xC0) != 0x80) return false
                i += 3
            }
            b0 in 0xE1..0xEC || b0 in 0xEE..0xEF -> {
                if (end - i < 3) return false
                val b1 = bytes[i + 1].toInt() and 0xFF
                val b2 = bytes[i + 2].toInt() and 0xFF
                if ((b1 and 0xC0) != 0x80 || (b2 and 0xC0) != 0x80) return false
                i += 3
            }
            b0 == 0xED -> {
                // Reject UTF-16 surrogates U+D800..U+DFFF (second byte >= 0xA0).
                if (end - i < 3) return false
                val b1 = bytes[i + 1].toInt() and 0xFF
                val b2 = bytes[i + 2].toInt() and 0xFF
                if (b1 !in 0x80..0x9F || (b2 and 0xC0) != 0x80) return false
                i += 3
            }
            b0 == 0xF0 -> {
                if (end - i < 4) return false
                val b1 = bytes[i + 1].toInt() and 0xFF
                val b2 = bytes[i + 2].toInt() and 0xFF
                val b3 = bytes[i + 3].toInt() and 0xFF
                if (b1 !in 0x90..0xBF || (b2 and 0xC0) != 0x80 || (b3 and 0xC0) != 0x80) return false
                i += 4
            }
            b0 in 0xF1..0xF3 -> {
                if (end - i < 4) return false
                val b1 = bytes[i + 1].toInt() and 0xFF
                val b2 = bytes[i + 2].toInt() and 0xFF
                val b3 = bytes[i + 3].toInt() and 0xFF
                if ((b1 and 0xC0) != 0x80 || (b2 and 0xC0) != 0x80 || (b3 and 0xC0) != 0x80) return false
                i += 4
            }
            b0 == 0xF4 -> {
                // Cap at U+10FFFF (second byte <= 0x8F).
                if (end - i < 4) return false
                val b1 = bytes[i + 1].toInt() and 0xFF
                val b2 = bytes[i + 2].toInt() and 0xFF
                val b3 = bytes[i + 3].toInt() and 0xFF
                if (b1 !in 0x80..0x8F || (b2 and 0xC0) != 0x80 || (b3 and 0xC0) != 0x80) return false
                i += 4
            }
            else -> return false
        }
    }
    return true
}
