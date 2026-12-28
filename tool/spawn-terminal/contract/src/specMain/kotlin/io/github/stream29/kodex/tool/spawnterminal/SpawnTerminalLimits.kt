package io.github.stream29.kodex.tool.spawnterminal

import io.github.stream29.kodex.utils.shellclient.StdoutSlice
import io.github.stream29.kodex.utils.shellclient.formatStdoutOmissionMarker
import io.github.stream29.kodex.utils.shellclient.renderedText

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

/** Non-serialized token-budget projection of one [StdoutSlice] preserving gap and display-omission facts. */
public data class SpawnTerminalSliceProjection(
    public val text: String,
    public val originalTokenCount: Long,
    public val truncated: Boolean,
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

/**
 * Projects this [StdoutSlice] to [maxOutputTokens] (4 bytes/token, capped at
 * [SpawnTerminalMaximumOutputByteCount]) while preserving a complete retention-gap marker
 * whenever [StdoutSlice.omittedByteCount] is positive.
 */
public fun StdoutSlice.projectSpawnTerminalOutputToTokenBudget(maxOutputTokens: Long): SpawnTerminalSliceProjection {
    require(maxOutputTokens >= 0L) { "maxOutputTokens must be nonnegative." }
    val marker = formatStdoutOmissionMarker(omittedByteCount)
    val headText: String
    val rendered: String
    if (marker == null) {
        headText = ""
        rendered = renderedText()
    } else {
        headText = head.decodeToString()
        rendered = headText + marker + tail.decodeToString()
    }
    val split = rendered.splitSpawnTerminalOutput(maxOutputTokens)
    val text = if (split.omittedTokens == null) {
        rendered
    } else {
        val disjointNotice = "...${split.omittedTokens} tokens truncated..."
        if (marker == null) {
            "${split.prefix}$disjointNotice${split.suffix}"
        } else {
            assembleSpawnTerminalOutputWithMarker(
                split = split,
                renderedLength = rendered.length,
                markerStart = headText.length,
                marker = marker,
                disjointNotice = disjointNotice,
                bodyOmittedNotice = "...some retained output omitted; display budget exceeded by ~${split.omittedTokens} tokens...",
                markerOnlyNotice = "...display budget exceeded by ~${split.omittedTokens} tokens including marker; no additional output omitted...",
            )
        }
    }
    val originalTokenCount = maxOf(split.originalTokenCount, ceilDiv4(totalByteCount).toLong())
    val truncated = marker != null || text != rendered
    return SpawnTerminalSliceProjection(
        text = text,
        originalTokenCount = originalTokenCount,
        truncated = truncated,
    )
}

internal class SpawnTerminalOutputSplit(
    val prefix: String,
    val suffix: String,
    val originalTokenCount: Long,
    val omittedTokens: Long?,
)

internal fun assembleSpawnTerminalOutputWithMarker(
    split: SpawnTerminalOutputSplit,
    renderedLength: Int,
    markerStart: Int,
    marker: String,
    disjointNotice: String,
    bodyOmittedNotice: String,
    markerOnlyNotice: String,
): String {
    require(marker.isNotEmpty()) { "marker must not be empty." }
    require(markerStart >= 0 && marker.length <= renderedLength - markerStart) {
        "marker range [$markerStart, +${marker.length}) exceeds rendered length $renderedLength."
    }
    val cutStart = split.prefix.length
    val cutEnd = renderedLength - split.suffix.length
    require(cutStart in 0..cutEnd && cutEnd <= renderedLength) {
        "split cut range [$cutStart, $cutEnd) exceeds rendered length $renderedLength."
    }
    if (split.omittedTokens == null) return split.prefix
    val markerEnd = markerStart + marker.length
    if (cutEnd <= markerStart || cutStart >= markerEnd) {
        return "${split.prefix}$disjointNotice${split.suffix}"
    }
    val headTruncated = cutStart < markerStart
    val tailTruncated = cutEnd > markerEnd
    val retainedHead = split.prefix.take(markerStart)
    val retainedTail = split.suffix.takeLast(renderedLength - markerEnd)
    val notice = if (headTruncated || tailTruncated) bodyOmittedNotice else markerOnlyNotice
    return if (headTruncated && !tailTruncated) {
        "$retainedHead$notice$marker$retainedTail"
    } else {
        "$retainedHead$marker$notice$retainedTail"
    }
}

private fun ceilDiv4(value: ULong): ULong = value / 4uL + if (value % 4uL == 0uL) 0uL else 1uL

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
