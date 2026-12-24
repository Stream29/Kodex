package io.github.stream29.kodex.tool.spawnterminal

/** Default approximate output-token budget for each returned chunk. */
public const val SpawnTerminalDefaultMaxOutputTokens: Long = 10_000L

/** Maximum retained process-output byte budget; a truncation marker may add bytes. */
public const val SpawnTerminalMaximumOutputByteCount: Int = 1_024 * 1_024

/** Duration (10 minutes) a completed session remains in `activeSessions` for cursor reads before eviction. */
public const val SpawnTerminalCompletedSessionRetentionMillis: Long = 600_000L

/** UTF-8 token-budget truncation result preserving the original approximate token count. */
public data class TruncatedSpawnTerminalOutput(
    public val text: String,
    public val originalTokenCount: Long,
)

/**
 * Truncates this UTF-8 string to [maxOutputTokens] (4 bytes/token, capped at
 * [SpawnTerminalMaximumOutputByteCount]) while preserving UTF-8 codepoint boundaries
 * and reporting the original approximate token count.
 */
public fun String.truncateSpawnTerminalOutputToTokenBudget(maxOutputTokens: Long): TruncatedSpawnTerminalOutput {
    val split = splitSpawnTerminalOutput(maxOutputTokens)
    val text = if (split.omittedTokens == null) {
        split.prefix
    } else {
        "${split.prefix}...${split.omittedTokens} tokens truncated...${split.suffix}"
    }
    return TruncatedSpawnTerminalOutput(text, split.originalTokenCount)
}

internal class SpawnTerminalOutputSplit(
    val prefix: String,
    val suffix: String,
    val originalTokenCount: Long,
    val omittedTokens: Long?,
)

internal fun String.splitSpawnTerminalOutput(maxOutputTokens: Long): SpawnTerminalOutputSplit {
    val bytes = encodeToByteArray()
    val originalByteCount = bytes.size
    val originalTokenCount = (originalByteCount.toLong() + 3L) / 4L
    val byteBudget = minOf(
        maxOutputTokens.coerceAtMost(SpawnTerminalMaximumOutputByteCount.toLong() / 4L) * 4L,
        SpawnTerminalMaximumOutputByteCount.toLong(),
    ).toInt()
    if (originalByteCount <= byteBudget) {
        return SpawnTerminalOutputSplit(this, "", originalTokenCount, null)
    }
    if (byteBudget <= 0) {
        return SpawnTerminalOutputSplit("", "", originalTokenCount, originalTokenCount)
    }
    val headBudget = byteBudget / 2
    val tailBudget = byteBudget - headBudget
    var headEnd = minOf(bytes.size, headBudget)
    while (headEnd in 1 until bytes.size && (bytes[headEnd].toInt() and 0b1100_0000) == 0b1000_0000) {
        headEnd -= 1
    }
    var tailStart = (bytes.size - tailBudget).coerceAtLeast(0)
    while (tailStart < bytes.size && (bytes[tailStart].toInt() and 0b1100_0000) == 0b1000_0000) {
        tailStart += 1
    }
    // Count budget overflow, not extra bytes discarded to keep code points intact.
    val omittedTokens = ((originalByteCount - byteBudget).toLong() + 3L) / 4L
    val prefix = bytes.decodeToString(endIndex = headEnd)
    val suffix = bytes.decodeToString(startIndex = tailStart)
    return SpawnTerminalOutputSplit(prefix, suffix, originalTokenCount, omittedTokens)
}
