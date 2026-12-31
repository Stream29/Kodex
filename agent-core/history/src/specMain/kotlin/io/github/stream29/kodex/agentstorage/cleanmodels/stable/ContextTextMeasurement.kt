package io.github.stream29.kodex.agentstorage.cleanmodels.stable

/** Stable production meter identifier for lightweight Estimated tokens on sanitized logical items. */
public const val ContextEstimatedTokensMeterId: String = "utf8-ceil3over10/clean-item-v2"

/** Nominal UTF-16 length of block 0 (`b(1) = min(total, 4095)`). */
public const val ContextTextFirstBlockNominalLength: Int = 4_095

/** Nominal UTF-16 step for continuation blocks `k >= 1` (`b(k) = min(total, 4095 + (k - 1) * 32767)`). */
public const val ContextTextContinuationBlockNominalLength: Int = 32_767

/**
 * Pure UTF-16 block range `[start, endExclusive)` inside a caller-sanitized text body.
 *
 * Not a wire protocol DTO; shared by A68 context hover and A73 context source reads.
 */
public data class ContextTextBlockRange(
    public val block: Int,
    public val start: Int,
    public val endExclusive: Int,
    public val total: Int,
    public val lastBlock: Int,
) {
    init {
        require(total >= 0) { "Total UTF-16 length must be nonnegative: $total" }
        require(lastBlock >= 0) { "Last block index must be nonnegative: $lastBlock" }
        require(block in 0..lastBlock) { "Block index $block must be in 0..$lastBlock." }
        require(start in 0..total) { "Block start $start must be in 0..$total." }
        require(endExclusive in start..total) {
            "Block endExclusive $endExclusive must be in $start..$total."
        }
    }

    /** Length of this block in UTF-16 code units. */
    public val length: Int
        get() = endExclusive - start
}

/**
 * Counts UTF-8 byte length of [text] without allocating an encoded byte array or modifying [text].
 *
 * Valid UTF-16 surrogate pairs count as 4 bytes. Unpaired surrogates count as 3 bytes, matching
 * UTF-8 encoding and prior `U+FFFD` replacement; callers must sanitize text before measuring.
 */
public expect fun utf8ByteLength(text: CharSequence): Long

/**
 * Computes `ceil(3 * utf8Bytes / 10)` for a nonnegative [utf8Bytes] count without `3 * utf8Bytes`
 * overflow. Zero bytes yields `0L`.
 */
public expect fun estimateUtf8BytesTokens(utf8Bytes: Long): Long

/**
 * Unified `Estimated tokens` entrypoint for a single already-sanitized logical item under
 * [ContextEstimatedTokensMeterId].
 *
 * Does not sanitize [sanitizedText], does not allocate an encoded byte array, adds no structure
 * overhead, and returns `0L` for an empty string.
 */
public expect fun estimateSanitizedTextTokens(sanitizedText: CharSequence): Long

/**
 * Returns the 0-based last block index for a UTF-16 text body of length [totalUtf16Length]:
 * `0` when `totalUtf16Length <= 4095`, otherwise `1 + (totalUtf16Length - 4096) / 32767`.
 */
public expect fun contextTextLastBlockIndex(totalUtf16Length: Int): Int

/**
 * Computes the nominal UTF-16 boundary `b(blockIndex)` using checked `Long` arithmetic:
 * `b(0) = 0`, and for `k >= 1`, `b(k) = min(totalUtf16Length, 4095 + (k - 1) * 32767)`.
 */
public expect fun contextTextNominalBoundary(totalUtf16Length: Int, blockIndex: Long): Int

/**
 * Steps [index] left by one UTF-16 code unit when it lands in the middle of a valid surrogate pair
 * (`text[index - 1]` is high surrogate and `text[index]` is low surrogate).
 */
public expect fun adjustUtf16BoundaryForSurrogatePair(text: CharSequence, index: Int): Int

/**
 * Resolves the UTF-16 `[start, endExclusive)` range for [block] on [text] without re-sanitizing.
 *
 * Explicit `block == null` resolves to the last block (`0` for empty text). Returns `null` when
 * [block] is negative or exceeds [contextTextLastBlockIndex].
 */
public expect fun resolveContextTextBlockOrNull(text: CharSequence, block: Int?): ContextTextBlockRange?

/**
 * Resolves the UTF-16 `[start, endExclusive)` range for [block] on [text], throwing
 * [IllegalArgumentException] when [block] is negative or exceeds [contextTextLastBlockIndex].
 */
public expect fun resolveContextTextBlock(text: CharSequence, block: Int?): ContextTextBlockRange
