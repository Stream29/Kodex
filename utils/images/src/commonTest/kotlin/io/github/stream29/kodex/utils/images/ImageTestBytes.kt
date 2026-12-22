package io.github.stream29.kodex.utils.images

internal fun pngBytes(width: Int, height: Int): ByteArray =
    byteArrayOf(
        0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a,
        0x00, 0x00, 0x00, 0x0d,
        0x49, 0x48, 0x44, 0x52,
    ) + width.toBigEndianBytes() + height.toBigEndianBytes()

internal fun gifBytes(width: Int, height: Int): ByteArray =
    "GIF89a".encodeToByteArray() + width.toLittleEndianShortBytes() + height.toLittleEndianShortBytes()

internal fun jpegBytes(width: Int, height: Int): ByteArray =
    byteArrayOf(
        0xff.toByte(), 0xd8.toByte(),
        0xff.toByte(), 0xc0.toByte(),
        0x00, 0x11,
        0x08,
    ) + height.toBigEndianShortBytes() + width.toBigEndianShortBytes() +
        byteArrayOf(
            0x03,
            0x01, 0x11, 0x00,
            0x02, 0x11, 0x00,
            0x03, 0x11, 0x00,
        )

internal fun riffWebpBytes(): ByteArray =
    "RIFF".encodeToByteArray() +
        byteArrayOf(0x00, 0x00, 0x00, 0x00) +
        "WEBP".encodeToByteArray() +
        "VP8X".encodeToByteArray()

internal fun webpVp8xBytes(width: Int, height: Int): ByteArray =
    webpChunkBytes(
        fourCc = "VP8X",
        payload = byteArrayOf(0x00, 0x00, 0x00, 0x00) +
            (width - 1).toLittleEndian24Bytes() +
            (height - 1).toLittleEndian24Bytes(),
    )

internal fun webpVp8lBytes(width: Int, height: Int): ByteArray {
    val bits = ((width - 1) and 0x3fff) or (((height - 1) and 0x3fff) shl 14)
    return webpChunkBytes(
        fourCc = "VP8L",
        payload = byteArrayOf(0x2f) + bits.toLittleEndianIntBytes(),
    )
}

internal fun webpVp8Bytes(
    width: Int,
    height: Int,
    frameTagByte0: Int = 0x00,
    startCode: ByteArray = byteArrayOf(0x9d.toByte(), 0x01, 0x2a),
): ByteArray =
    webpChunkBytes(
        fourCc = "VP8 ",
        payload = byteArrayOf(frameTagByte0.toByte(), 0x00, 0x00) +
            startCode +
            width.toLittleEndianShortBytes() +
            height.toLittleEndianShortBytes(),
    )

internal fun webpChunkBytes(fourCc: String, payload: ByteArray, includePadding: Boolean = true): ByteArray {
    val padding = if (includePadding && (payload.size and 1) == 1) byteArrayOf(0x00) else byteArrayOf()
    val riffSize = 4 + 8 + payload.size + padding.size
    return "RIFF".encodeToByteArray() +
        riffSize.toLittleEndianIntBytes() +
        "WEBP".encodeToByteArray() +
        fourCc.encodeToByteArray() +
        payload.size.toLittleEndianIntBytes() +
        payload +
        padding
}

private fun Int.toBigEndianBytes(): ByteArray =
    byteArrayOf(
        ((this ushr 24) and 0xff).toByte(),
        ((this ushr 16) and 0xff).toByte(),
        ((this ushr 8) and 0xff).toByte(),
        (this and 0xff).toByte(),
    )

private fun Int.toBigEndianShortBytes(): ByteArray =
    byteArrayOf(((this ushr 8) and 0xff).toByte(), (this and 0xff).toByte())

private fun Int.toLittleEndianShortBytes(): ByteArray =
    byteArrayOf((this and 0xff).toByte(), ((this ushr 8) and 0xff).toByte())

private fun Int.toLittleEndian24Bytes(): ByteArray =
    byteArrayOf(
        (this and 0xff).toByte(),
        ((this ushr 8) and 0xff).toByte(),
        ((this ushr 16) and 0xff).toByte(),
    )

private fun Int.toLittleEndianIntBytes(): ByteArray =
    byteArrayOf(
        (this and 0xff).toByte(),
        ((this ushr 8) and 0xff).toByte(),
        ((this ushr 16) and 0xff).toByte(),
        ((this ushr 24) and 0xff).toByte(),
    )
