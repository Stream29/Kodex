package io.github.stream29.kodex.frontend.rpc.cache

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.contract.PositionSpan
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.utils.sqlite.SqlRow
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

internal const val HistoryWorkGroupProjectionKind: String = "history.work_group_summary"
internal const val HistoryWorkGroupFormatVersion: Int = 1
private const val HistoryPayloadVersionTag: String = "v1"
private const val NanosPerSecond: Int = 1_000_000_000

internal sealed interface HistoryRowDecodeResult {
    data class Valid(val summary: CachedHistoryWorkGroupSummary) : HistoryRowDecodeResult
    data class Corrupted(val recordKey: String?) : HistoryRowDecodeResult
}

internal object HistorySummaryCacheCodec : ClientCacheEntryCodec<HistoryPosition, CachedHistoryWorkGroupSummary> {
    override val projectionKind: String = HistoryWorkGroupProjectionKind
    override val formatVersion: Int = HistoryWorkGroupFormatVersion

    override fun recordKeyFor(key: HistoryPosition): String =
        "${key.commitIndex}:${key.partIndex}"

    override fun encode(
        scopeKey: String,
        businessProtocol: String,
        agentId: AgentId,
        revertClock: RevertClock,
        value: CachedHistoryWorkGroupSummary,
        maxEntryBytes: Long,
    ): EncodedCacheEntry? {
        if (value.totalCount < ClientCacheBudget.MinHistoryWorkGroupTotalCount.toLong()) return null
        if (value.positionRange.lastInclusive >= value.anchorPosition) return null
        if (!value.groupElapsed.isFinite() || value.groupElapsed.isNegative()) return null
        if (!value.anchorElapsed.isFinite() || value.anchorElapsed.isNegative()) return null

        val recordKey = recordKeyFor(value.anchorPosition)
        val groupElapsedText = encodeDuration(value.groupElapsed) ?: return null
        val anchorElapsedText = encodeDuration(value.anchorElapsed) ?: return null
        val payload = buildString {
            append(HistoryPayloadVersionTag)
            append('|')
            append(value.positionRange.firstInclusive.commitIndex)
            append(':')
            append(value.positionRange.firstInclusive.partIndex)
            append('|')
            append(value.positionRange.lastInclusive.commitIndex)
            append(':')
            append(value.positionRange.lastInclusive.partIndex)
            append('|')
            append(value.itemCount)
            append('|')
            append(value.progressNoteCount)
            append('|')
            append(groupElapsedText)
            append('|')
            append(anchorElapsedText)
        }
        val payloadBytes = payload.encodeToByteArray(throwOnInvalidSequence = true).size.toLong()
        if (payloadBytes <= 0L || payloadBytes > maxEntryBytes) return null

        val checksum = computeCacheEntryChecksum(
            scopeKey = scopeKey,
            businessProtocol = businessProtocol,
            projectionKind = projectionKind,
            formatVersion = formatVersion,
            agentId = agentId,
            revertClock = revertClock,
            recordKey = recordKey,
            anchorCommitIndex = value.anchorPosition.commitIndex,
            anchorPartIndex = value.anchorPosition.partIndex,
            valuePayload = payload,
        )
        return EncodedCacheEntry(
            projectionKind = projectionKind,
            formatVersion = formatVersion,
            recordKey = recordKey,
            anchorCommitIndex = value.anchorPosition.commitIndex,
            anchorPartIndex = value.anchorPosition.partIndex,
            logicalBytes = payloadBytes,
            valuePayload = payload,
            checksum = checksum,
        )
    }

    fun decodeRow(
        row: SqlRow,
        scopeKey: String,
        businessProtocol: String,
        agentId: AgentId,
        revertClock: RevertClock,
        beforeInclusive: Long,
        maxEntryBytes: Long,
    ): HistoryRowDecodeResult {
        if (row.columnCount != 6) return HistoryRowDecodeResult.Corrupted(null)
        val recordKey = try {
            row.getTextOrNull(0)
        } catch (_: Throwable) {
            return HistoryRowDecodeResult.Corrupted(null)
        } ?: return HistoryRowDecodeResult.Corrupted(null)

        val anchorCommit = try {
            row.getLongOrNull(1)
        } catch (_: Throwable) {
            return HistoryRowDecodeResult.Corrupted(recordKey)
        } ?: return HistoryRowDecodeResult.Corrupted(recordKey)

        val anchorPartLong = try {
            row.getLongOrNull(2)
        } catch (_: Throwable) {
            return HistoryRowDecodeResult.Corrupted(recordKey)
        } ?: return HistoryRowDecodeResult.Corrupted(recordKey)

        val logicalBytes = try {
            row.getLongOrNull(3)
        } catch (_: Throwable) {
            return HistoryRowDecodeResult.Corrupted(recordKey)
        } ?: return HistoryRowDecodeResult.Corrupted(recordKey)

        val payload = try {
            row.getTextOrNull(4)
        } catch (_: Throwable) {
            return HistoryRowDecodeResult.Corrupted(recordKey)
        } ?: return HistoryRowDecodeResult.Corrupted(recordKey)

        val storedChecksum = try {
            row.getTextOrNull(5)
        } catch (_: Throwable) {
            return HistoryRowDecodeResult.Corrupted(recordKey)
        } ?: return HistoryRowDecodeResult.Corrupted(recordKey)

        if (anchorCommit <= 0L || anchorCommit > beforeInclusive) {
            return HistoryRowDecodeResult.Corrupted(recordKey)
        }
        if (anchorPartLong < 0L || anchorPartLong > Int.MAX_VALUE.toLong()) {
            return HistoryRowDecodeResult.Corrupted(recordKey)
        }
        val anchorPosition = HistoryPosition(anchorCommit, anchorPartLong.toInt())
        if (recordKey != recordKeyFor(anchorPosition)) {
            return HistoryRowDecodeResult.Corrupted(recordKey)
        }
        val actualBytes = try {
            payload.encodeToByteArray(throwOnInvalidSequence = true).size.toLong()
        } catch (_: CharacterCodingException) {
            return HistoryRowDecodeResult.Corrupted(recordKey)
        }
        if (logicalBytes != actualBytes || actualBytes <= 0L || actualBytes > maxEntryBytes) {
            return HistoryRowDecodeResult.Corrupted(recordKey)
        }
        val expectedChecksum = computeCacheEntryChecksum(
            scopeKey = scopeKey,
            businessProtocol = businessProtocol,
            projectionKind = projectionKind,
            formatVersion = formatVersion,
            agentId = agentId,
            revertClock = revertClock,
            recordKey = recordKey,
            anchorCommitIndex = anchorPosition.commitIndex,
            anchorPartIndex = anchorPosition.partIndex,
            valuePayload = payload,
        )
        if (storedChecksum != expectedChecksum) {
            return HistoryRowDecodeResult.Corrupted(recordKey)
        }
        val summary = decodePayload(anchorPosition, payload)
            ?: return HistoryRowDecodeResult.Corrupted(recordKey)
        return HistoryRowDecodeResult.Valid(summary)
    }

    private fun decodePayload(
        anchorPosition: HistoryPosition,
        payload: String,
    ): CachedHistoryWorkGroupSummary? {
        val parts = payload.split('|')
        if (parts.size != 7 || parts[0] != HistoryPayloadVersionTag) return null
        val firstPos = parseHistoryPosition(parts[1]) ?: return null
        val lastPos = parseHistoryPosition(parts[2]) ?: return null
        if (firstPos > lastPos || lastPos >= anchorPosition) return null
        val itemCount = parseCanonicalNonNegativeInt(parts[3]) ?: return null
        val progressNoteCount = parseCanonicalNonNegativeInt(parts[4]) ?: return null
        if (itemCount.toLong() + progressNoteCount.toLong() < ClientCacheBudget.MinHistoryWorkGroupTotalCount.toLong()) {
            return null
        }
        val groupElapsed = decodeDuration(parts[5]) ?: return null
        val anchorElapsed = decodeDuration(parts[6]) ?: return null
        return CachedHistoryWorkGroupSummary(
            anchorPosition = anchorPosition,
            positionRange = PositionSpan(firstPos, lastPos),
            itemCount = itemCount,
            progressNoteCount = progressNoteCount,
            groupElapsed = groupElapsed,
            anchorElapsed = anchorElapsed,
        )
    }
}

private fun encodeDuration(duration: Duration): String? {
    if (!duration.isFinite() || duration.isNegative()) return null
    return duration.toComponents { seconds, nanoseconds ->
        if (seconds < 0L || nanoseconds !in 0 until NanosPerSecond) null
        else "$seconds:$nanoseconds"
    }
}

private fun decodeDuration(text: String): Duration? {
    val colon = text.indexOf(':')
    if (colon <= 0 || colon == text.lastIndex || text.indexOf(':', colon + 1) >= 0) return null
    val seconds = parseCanonicalNonNegativeLong(text.substring(0, colon)) ?: return null
    val nanoseconds = parseCanonicalNonNegativeInt(text.substring(colon + 1)) ?: return null
    if (nanoseconds !in 0 until NanosPerSecond) return null
    val duration = seconds.seconds + nanoseconds.nanoseconds
    if (!duration.isFinite() || duration.isNegative()) return null
    val exact = duration.toComponents { s, n -> s == seconds && n == nanoseconds }
    return if (exact) duration else null
}

private fun parseHistoryPosition(text: String): HistoryPosition? {
    val colon = text.indexOf(':')
    if (colon <= 0 || colon == text.lastIndex || text.indexOf(':', colon + 1) >= 0) return null
    val commitIndex = parseCanonicalNonNegativeLong(text.substring(0, colon)) ?: return null
    val partIndex = parseCanonicalNonNegativeInt(text.substring(colon + 1)) ?: return null
    if (commitIndex <= 0L) return null
    return HistoryPosition(commitIndex, partIndex)
}

private fun parseCanonicalNonNegativeLong(text: String): Long? {
    if (text.isEmpty() || (text.length > 1 && text[0] == '0')) return null
    for (ch in text) {
        if (ch !in '0'..'9') return null
    }
    return text.toLongOrNull()?.takeIf { it >= 0L }
}

private fun parseCanonicalNonNegativeInt(text: String): Int? {
    if (text.isEmpty() || (text.length > 1 && text[0] == '0')) return null
    for (ch in text) {
        if (ch !in '0'..'9') return null
    }
    return text.toIntOrNull()?.takeIf { it >= 0 }
}
