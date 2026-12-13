package io.github.stream29.kodex.utils.zlib

/** Minimum uncompressed payload size in bytes before block compression is attempted. */
public const val DefaultBlockCompressionMinBytes: Int = 512

/** Default zlib/gzip deflate compression level (balanced speed and ratio). */
public const val DefaultBlockCompressionLevel: Int = 3

/**
 * Container framing supported by the shared bounded block codec.
 */
public enum class ZlibFormat {
    /** RFC 1950 zlib stream (2-byte header, DEFLATE payload, 4-byte Adler-32 trailer). */
    Zlib,

    /** RFC 1952 single-member gzip stream (header, DEFLATE payload, CRC32 + ISIZE trailer). */
    Gzip,
}

/**
 * Structured error category emitted by [BlockCodecException].
 */
public enum class BlockCodecErrorKind {
    InvalidInput,
    OutputLimitExceeded,
    UnsupportedDictionary,
    TrailingData,
    TruncatedStream,
    ChecksumMismatch,
    LengthMismatch,
    InvalidHeader,
    CorruptStream,
    CompressorFailure,
}

/**
 * Explicit failure raised when compressing or decompressing a bounded zlib/gzip block fails.
 */
public class BlockCodecException(
    public val kind: BlockCodecErrorKind,
    message: String,
    cause: Throwable? = null,
) : IllegalArgumentException(message, cause)

/**
 * Result of [compressBlockIfBeneficial] or [compressBlockIfBeneficialSuspending].
 *
 * When [compressed] is `true`, [bytes] holds the complete compressed stream (strictly shorter
 * than the uncompressed input). When [compressed] is `false`, [bytes] holds the original input.
 */
public class CompressedBlock(
    public val bytes: ByteArray,
    public val compressed: Boolean,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CompressedBlock) return false
        return compressed == other.compressed && bytes.contentEquals(other.bytes)
    }

    override fun hashCode(): Int = 31 * bytes.contentHashCode() + compressed.hashCode()

    override fun toString(): String = "CompressedBlock(compressed=$compressed, byteCount=${bytes.size})"
}

/**
 * Compresses [input] as an independent single block using [format] and [level].
 *
 * Calls [checkCancellation] on each chunk iteration and deterministically releases native/JVM
 * compressor resources in all exit paths (success, failure, cancellation).
 *
 * @throws BlockCodecException if [level] is invalid or the underlying compressor fails.
 */
public expect fun compressBlock(
    input: ByteArray,
    format: ZlibFormat,
    level: Int = DefaultBlockCompressionLevel,
    checkCancellation: () -> Unit = {},
): ByteArray

/**
 * Independently compresses [input] only when its size is at least [minBytes] and the complete
 * encoded [format] stream is strictly smaller than [input]; otherwise returns [input] unchanged
 * with `compressed = false`.
 *
 * Compressor failures and cancellation are never masked as an uncompressed fallback.
 */
public expect fun compressBlockIfBeneficial(
    input: ByteArray,
    format: ZlibFormat,
    minBytes: Int = DefaultBlockCompressionMinBytes,
    level: Int = DefaultBlockCompressionLevel,
    checkCancellation: () -> Unit = {},
): CompressedBlock

/**
 * Decompresses one complete [format] block from [input], enforcing a hard upper bound of
 * [maxOutputBytes] uncompressed bytes before delivering the verified result.
 *
 * Rejects preset dictionaries, mixed container formats, concatenated members, trailing bytes,
 * truncated streams, and checksum/length mismatches. Never pre-allocates from declared sizes.
 */
public expect fun decompressBlock(
    input: ByteArray,
    format: ZlibFormat,
    maxOutputBytes: Int,
    checkCancellation: () -> Unit = {},
): ByteArray

/**
 * Coroutine-cancellable variant of [compressBlock].
 */
public expect suspend fun compressBlockSuspending(
    input: ByteArray,
    format: ZlibFormat,
    level: Int = DefaultBlockCompressionLevel,
): ByteArray

/**
 * Coroutine-cancellable variant of [compressBlockIfBeneficial].
 */
public expect suspend fun compressBlockIfBeneficialSuspending(
    input: ByteArray,
    format: ZlibFormat,
    minBytes: Int = DefaultBlockCompressionMinBytes,
    level: Int = DefaultBlockCompressionLevel,
): CompressedBlock

/**
 * Coroutine-cancellable variant of [decompressBlock].
 */
public expect suspend fun decompressBlockSuspending(
    input: ByteArray,
    format: ZlibFormat,
    maxOutputBytes: Int,
): ByteArray
