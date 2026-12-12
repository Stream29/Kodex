package io.github.stream29.kodex.tool.spawnterminal

/** Default approximate output-token budget for each returned chunk. */
public const val SpawnTerminalDefaultMaxOutputTokens: Long = 10_000L

/** Minimum command yield in milliseconds on non-Windows hosts. */
public const val SpawnTerminalMinimumYieldTimeMillis: Long = 250L

/** Minimum command yield in milliseconds on Windows hosts. */
public const val SpawnTerminalWindowsMinimumYieldTimeMillis: Long = 10_000L

/** Maximum command yield in milliseconds (10 minutes). */
public const val SpawnTerminalMaximumYieldTimeMillis: Long = 600_000L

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
    val bytes = encodeToByteArray()
    val originalByteCount = bytes.size
    val originalTokenCount = (originalByteCount.toLong() + 3L) / 4L
    val byteBudget = minOf(
        maxOutputTokens.coerceAtMost(SpawnTerminalMaximumOutputByteCount.toLong() / 4L) * 4L,
        SpawnTerminalMaximumOutputByteCount.toLong(),
    ).toInt()
    if (originalByteCount <= byteBudget) {
        return TruncatedSpawnTerminalOutput(this, originalTokenCount)
    }
    if (byteBudget <= 0) {
        return TruncatedSpawnTerminalOutput("...${originalTokenCount} tokens truncated...", originalTokenCount)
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
    val omittedTokens = ((originalByteCount - byteBudget).toLong() + 3L) / 4L
    val prefix = bytes.decodeToString(endIndex = headEnd)
    val suffix = bytes.decodeToString(startIndex = tailStart)
    return TruncatedSpawnTerminalOutput(
        text = "$prefix...$omittedTokens tokens truncated...$suffix",
        originalTokenCount = originalTokenCount,
    )
}
