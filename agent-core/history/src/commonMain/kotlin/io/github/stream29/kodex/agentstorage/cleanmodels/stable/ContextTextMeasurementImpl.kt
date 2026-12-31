package io.github.stream29.kodex.agentstorage.cleanmodels.stable

public actual fun utf8ByteLength(text: CharSequence): Long {
    var bytes = 0L
    var index = 0
    val length = text.length
    while (index < length) {
        val ch = text[index]
        val code = ch.code
        when {
            code <= 0x7F -> {
                bytes += 1L
                index += 1
            }
            code <= 0x7FF -> {
                bytes += 2L
                index += 1
            }
            ch.isHighSurrogate() && index + 1 < length && text[index + 1].isLowSurrogate() -> {
                bytes += 4L
                index += 2
            }
            else -> {
                // Includes BMP U+0800..U+FFFF and unpaired surrogates (3-byte U+FFFD).
                bytes += 3L
                index += 1
            }
        }
    }
    return bytes
}

public actual fun estimateUtf8BytesTokens(utf8Bytes: Long): Long {
    require(utf8Bytes >= 0L) { "UTF-8 byte count must be nonnegative: $utf8Bytes" }
    // ceil(3 * utf8Bytes / 10), using quotient and remainder so 3 * utf8Bytes cannot overflow first.
    val quotient = utf8Bytes / 10L
    val remainder = utf8Bytes % 10L
    return 3L * quotient + (3L * remainder + 9L) / 10L
}

public actual fun estimateSanitizedTextTokens(sanitizedText: CharSequence): Long =
    estimateUtf8BytesTokens(utf8ByteLength(sanitizedText))

public actual fun contextTextLastBlockIndex(totalUtf16Length: Int): Int {
    require(totalUtf16Length >= 0) { "Total UTF-16 length must be nonnegative: $totalUtf16Length" }
    val total = totalUtf16Length.toLong()
    val firstLimit = ContextTextFirstBlockNominalLength.toLong()
    if (total <= firstLimit) return 0
    val continuationStep = ContextTextContinuationBlockNominalLength.toLong()
    return (1L + (total - (firstLimit + 1L)) / continuationStep).toInt()
}

public actual fun contextTextNominalBoundary(totalUtf16Length: Int, blockIndex: Long): Int {
    require(totalUtf16Length >= 0) { "Total UTF-16 length must be nonnegative: $totalUtf16Length" }
    require(blockIndex >= 0L) { "Block index must be nonnegative: $blockIndex" }
    if (blockIndex == 0L) return 0
    val total = totalUtf16Length.toLong()
    val firstLimit = ContextTextFirstBlockNominalLength.toLong()
    val continuationStep = ContextTextContinuationBlockNominalLength.toLong()
    val maxSafeStepIndex = (Long.MAX_VALUE - firstLimit) / continuationStep
    val stepIndex = blockIndex - 1L
    if (stepIndex > maxSafeStepIndex) return totalUtf16Length
    val nominal = firstLimit + stepIndex * continuationStep
    return minOf(total, nominal).toInt()
}

public actual fun adjustUtf16BoundaryForSurrogatePair(text: CharSequence, index: Int): Int {
    require(index in 0..text.length) { "UTF-16 boundary $index must be in 0..${text.length}." }
    return if (
        index > 0 &&
        index < text.length &&
        text[index - 1].isHighSurrogate() &&
        text[index].isLowSurrogate()
    ) {
        index - 1
    } else {
        index
    }
}

public actual fun resolveContextTextBlockOrNull(text: CharSequence, block: Int?): ContextTextBlockRange? {
    val total = text.length
    val lastBlock = contextTextLastBlockIndex(total)
    val resolvedBlock = block ?: lastBlock
    if (resolvedBlock < 0 || resolvedBlock > lastBlock) return null
    val startNominal = contextTextNominalBoundary(total, resolvedBlock.toLong())
    val endNominal = contextTextNominalBoundary(total, resolvedBlock.toLong() + 1L)
    val start = adjustUtf16BoundaryForSurrogatePair(text, startNominal)
    val endExclusive = adjustUtf16BoundaryForSurrogatePair(text, endNominal)
    return ContextTextBlockRange(
        block = resolvedBlock,
        start = start,
        endExclusive = endExclusive,
        total = total,
        lastBlock = lastBlock,
    )
}

public actual fun resolveContextTextBlock(text: CharSequence, block: Int?): ContextTextBlockRange {
    val resolved = resolveContextTextBlockOrNull(text, block)
    if (resolved != null) return resolved
    val lastBlock = contextTextLastBlockIndex(text.length)
    throw IllegalArgumentException(
        "Context text block $block is out of bounds for UTF-16 length ${text.length} (valid: 0..$lastBlock or null).",
    )
}
