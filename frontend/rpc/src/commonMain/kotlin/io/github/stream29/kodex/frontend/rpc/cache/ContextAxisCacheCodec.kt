package io.github.stream29.kodex.frontend.rpc.cache

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.contract.ContextAxisItem
import io.github.stream29.kodex.agentstorage.contract.ContextAxisSection
import io.github.stream29.kodex.agentstorage.contract.ContextCompactionCut
import io.github.stream29.kodex.agentstorage.contract.ContextCompactionCutKind
import io.github.stream29.kodex.agentstorage.contract.ContextInspectionContract
import io.github.stream29.kodex.agentstorage.contract.ContextItemKind
import io.github.stream29.kodex.agentstorage.contract.ContextItemMeasure
import io.github.stream29.kodex.agentstorage.contract.ContextMediaCategory
import io.github.stream29.kodex.agentstorage.contract.ContextRestrictedReason
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.utils.sqlite.SqlRow

internal const val ContextAxisManifestProjectionKind: String = "context_inspection.axis_manifest"
internal const val ContextAxisManifestFormatVersion: Int = 1
private const val ContextAxisPayloadVersionTag: String = "v1"

internal sealed interface ContextAxisRowDecodeResult {
    data class Valid(val manifest: CachedContextAxisManifest) : ContextAxisRowDecodeResult
    data class Corrupted(
        val revertClock: RevertClock?,
        val headIndex: Long?,
    ) : ContextAxisRowDecodeResult
}

internal object ContextAxisCacheCodec : ClientCacheEntryCodec<String, CachedContextAxisManifest> {
    override val projectionKind: String = ContextAxisManifestProjectionKind
    override val formatVersion: Int = ContextAxisManifestFormatVersion

    override fun recordKeyFor(key: String): String = key

    override fun encode(
        scopeKey: String,
        businessProtocol: String,
        agentId: AgentId,
        revertClock: RevertClock,
        value: CachedContextAxisManifest,
        maxEntryBytes: Long,
    ): EncodedCacheEntry? {
        if (value.head.revertClock != revertClock) return null
        if (value.head.headIndex <= 0L || !CachedContextAxisManifest.isValidMeterId(value.meterId)) return null

        val recordKey = recordKeyFor(value.meterId)
        val payload = encodePayload(value)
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
            anchorCommitIndex = value.head.headIndex,
            anchorPartIndex = 0,
            valuePayload = payload,
        )
        return EncodedCacheEntry(
            projectionKind = projectionKind,
            formatVersion = formatVersion,
            recordKey = recordKey,
            anchorCommitIndex = value.head.headIndex,
            anchorPartIndex = 0,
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
        expectedMeterId: String,
        maxEntryBytes: Long,
    ): ContextAxisRowDecodeResult {
        if (row.columnCount != 7) return ContextAxisRowDecodeResult.Corrupted(null, null)

        val revertClockLong = try {
            row.getLongOrNull(0)
        } catch (_: Throwable) {
            return ContextAxisRowDecodeResult.Corrupted(null, null)
        } ?: return ContextAxisRowDecodeResult.Corrupted(null, null)

        val revertClock = if (revertClockLong >= 0L) {
            RevertClock(revertClockLong)
        } else {
            return ContextAxisRowDecodeResult.Corrupted(null, null)
        }

        val recordKey = try {
            row.getTextOrNull(1)
        } catch (_: Throwable) {
            return ContextAxisRowDecodeResult.Corrupted(revertClock, null)
        } ?: return ContextAxisRowDecodeResult.Corrupted(revertClock, null)

        val headIndex = try {
            row.getLongOrNull(2)
        } catch (_: Throwable) {
            return ContextAxisRowDecodeResult.Corrupted(revertClock, null)
        } ?: return ContextAxisRowDecodeResult.Corrupted(revertClock, null)

        val validHeadIndex = headIndex.takeIf { it > 0L }
            ?: return ContextAxisRowDecodeResult.Corrupted(revertClock, null)

        val anchorPartLong = try {
            row.getLongOrNull(3)
        } catch (_: Throwable) {
            return ContextAxisRowDecodeResult.Corrupted(revertClock, validHeadIndex)
        } ?: return ContextAxisRowDecodeResult.Corrupted(revertClock, validHeadIndex)

        val logicalBytes = try {
            row.getLongOrNull(4)
        } catch (_: Throwable) {
            return ContextAxisRowDecodeResult.Corrupted(revertClock, validHeadIndex)
        } ?: return ContextAxisRowDecodeResult.Corrupted(revertClock, validHeadIndex)

        val payload = try {
            row.getTextOrNull(5)
        } catch (_: Throwable) {
            return ContextAxisRowDecodeResult.Corrupted(revertClock, validHeadIndex)
        } ?: return ContextAxisRowDecodeResult.Corrupted(revertClock, validHeadIndex)

        val storedChecksum = try {
            row.getTextOrNull(6)
        } catch (_: Throwable) {
            return ContextAxisRowDecodeResult.Corrupted(revertClock, validHeadIndex)
        } ?: return ContextAxisRowDecodeResult.Corrupted(revertClock, validHeadIndex)

        if (recordKey != expectedMeterId || anchorPartLong != 0L) {
            return ContextAxisRowDecodeResult.Corrupted(revertClock, validHeadIndex)
        }

        val actualBytes = try {
            payload.encodeToByteArray(throwOnInvalidSequence = true).size.toLong()
        } catch (_: CharacterCodingException) {
            return ContextAxisRowDecodeResult.Corrupted(revertClock, validHeadIndex)
        }
        if (logicalBytes != actualBytes || actualBytes <= 0L || actualBytes > maxEntryBytes) {
            return ContextAxisRowDecodeResult.Corrupted(revertClock, validHeadIndex)
        }

        val expectedChecksum = computeCacheEntryChecksum(
            scopeKey = scopeKey,
            businessProtocol = businessProtocol,
            projectionKind = projectionKind,
            formatVersion = formatVersion,
            agentId = agentId,
            revertClock = revertClock,
            recordKey = recordKey,
            anchorCommitIndex = validHeadIndex,
            anchorPartIndex = 0,
            valuePayload = payload,
        )
        if (storedChecksum != expectedChecksum) {
            return ContextAxisRowDecodeResult.Corrupted(revertClock, validHeadIndex)
        }

        val manifest = decodePayload(
            expectedHead = TimelineHead(revertClock = revertClock, headIndex = validHeadIndex),
            expectedMeterId = expectedMeterId,
            payload = payload,
        ) ?: return ContextAxisRowDecodeResult.Corrupted(revertClock, validHeadIndex)

        return ContextAxisRowDecodeResult.Valid(manifest)
    }

    private fun encodePayload(manifest: CachedContextAxisManifest): String = buildString {
        append(ContextAxisPayloadVersionTag)
        append('|')
        append(manifest.head.revertClock.value)
        append('|')
        append(manifest.head.headIndex)
        append('|')
        val cut = manifest.cut
        if (cut == null) {
            append('-')
        } else {
            append(cut.position.commitIndex)
            append(':')
            append(cut.position.partIndex)
            append(':')
            append(encodeCutKind(cut.kind))
            append(':')
            append(if (cut.ambiguous) '1' else '0')
        }
        append('|')
        append(manifest.items.size)
        for (item in manifest.items) {
            append('\n')
            append(item.commitIndex)
            append('|')
            append(item.partIndex)
            append('|')
            append(encodeSection(item.section))
            append('|')
            append(item.slot)
            append('|')
            append(item.part)
            append('|')
            append(encodeItemKind(item.kind))
            append('|')
            appendMeasure(item.measure)
        }
    }

    private fun decodePayload(
        expectedHead: TimelineHead,
        expectedMeterId: String,
        payload: String,
    ): CachedContextAxisManifest? {
        val lines = payload.split('\n')
        if (lines.isEmpty()) return null
        val header = lines[0].split('|')
        if (header.size != 5 || header[0] != ContextAxisPayloadVersionTag) return null

        val headerClock = parseCanonicalNonNegativeLong(header[1]) ?: return null
        val headerHeadIndex = parseCanonicalNonNegativeLong(header[2]) ?: return null
        if (headerClock != expectedHead.revertClock.value || headerHeadIndex != expectedHead.headIndex) {
            return null
        }

        val cut = decodeCut(header[3]) ?: return null
        val itemCount = parseCanonicalNonNegativeInt(header[4]) ?: return null
        if (itemCount > ContextInspectionContract.MaxHistoryItems || lines.size != itemCount + 1) {
            return null
        }

        val items = ArrayList<ContextAxisItem>(itemCount)
        for (index in 1..itemCount) {
            val item = decodeItemLine(lines[index]) ?: return null
            items.add(item)
        }

        return try {
            CachedContextAxisManifest(
                head = expectedHead,
                meterId = expectedMeterId,
                cut = cut.value,
                items = items,
            )
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}

private class DecodedCut(val value: ContextCompactionCut?)

private val DecodedNullCut: DecodedCut = DecodedCut(null)

private fun decodeCut(spec: String): DecodedCut? {
    if (spec == "-") return DecodedNullCut
    val parts = spec.split(':')
    if (parts.size != 4) return null
    val commitIndex = parseCanonicalNonNegativeLong(parts[0]) ?: return null
    if (commitIndex <= 0L) return null
    val partIndex = parseCanonicalNonNegativeInt(parts[1]) ?: return null
    val kind = decodeCutKind(parts[2]) ?: return null
    val ambiguous = when (parts[3]) {
        "0" -> false
        "1" -> true
        else -> return null
    }
    return DecodedCut(
        ContextCompactionCut(
            position = HistoryPosition(commitIndex, partIndex),
            kind = kind,
            ambiguous = ambiguous,
        ),
    )
}

private fun decodeItemLine(line: String): ContextAxisItem? {
    val fields = line.split('|')
    if (fields.size != 7) return null
    val commitIndex = parseCanonicalNonNegativeLong(fields[0]) ?: return null
    if (commitIndex <= 0L) return null
    val partIndex = parseCanonicalNonNegativeInt(fields[1]) ?: return null
    val section = decodeSection(fields[2]) ?: return null
    val slot = parseCanonicalNonNegativeInt(fields[3]) ?: return null
    val part = parseCanonicalNonNegativeInt(fields[4]) ?: return null
    val kind = decodeItemKind(fields[5]) ?: return null
    val measure = decodeMeasure(fields[6]) ?: return null
    return try {
        ContextAxisItem(
            commitIndex = commitIndex,
            partIndex = partIndex,
            section = section,
            slot = slot,
            part = part,
            kind = kind,
            measure = measure,
        )
    } catch (_: IllegalArgumentException) {
        null
    }
}

private fun encodeCutKind(kind: ContextCompactionCutKind): String = when (kind) {
    ContextCompactionCutKind.Native -> "n"
    ContextCompactionCutKind.Summary -> "s"
    ContextCompactionCutKind.Pruned -> "p"
    ContextCompactionCutKind.Repaired -> "r"
    ContextCompactionCutKind.Handoff -> "h"
}

private fun decodeCutKind(code: String): ContextCompactionCutKind? = when (code) {
    "n" -> ContextCompactionCutKind.Native
    "s" -> ContextCompactionCutKind.Summary
    "p" -> ContextCompactionCutKind.Pruned
    "r" -> ContextCompactionCutKind.Repaired
    "h" -> ContextCompactionCutKind.Handoff
    else -> null
}

private fun encodeSection(section: ContextAxisSection): String = when (section) {
    ContextAxisSection.Retained -> "r"
    ContextAxisSection.Artifact -> "f"
    ContextAxisSection.Active -> "a"
    ContextAxisSection.Direct -> "d"
}

private fun decodeSection(code: String): ContextAxisSection? = when (code) {
    "r" -> ContextAxisSection.Retained
    "f" -> ContextAxisSection.Artifact
    "a" -> ContextAxisSection.Active
    "d" -> ContextAxisSection.Direct
    else -> null
}

private fun encodeItemKind(kind: ContextItemKind): String = when (kind) {
    ContextItemKind.UserMessage -> "um"
    ContextItemKind.AssistantMessage -> "am"
    ContextItemKind.AgentMessage -> "gm"
    ContextItemKind.ProgressNote -> "pn"
    ContextItemKind.AskUserEvent -> "au"
    ContextItemKind.ScheduleEvent -> "sc"
    ContextItemKind.SubagentEvent -> "sa"
    ContextItemKind.SystemEvent -> "sy"
    ContextItemKind.LegacyDeveloperMessage -> "ld"
    ContextItemKind.Reasoning -> "rs"
    ContextItemKind.ToolCall -> "tc"
    ContextItemKind.ToolResult -> "tr"
    ContextItemKind.ToolIntent -> "ti"
    ContextItemKind.HostedTool -> "ht"
    ContextItemKind.ExternalTool -> "et"
    ContextItemKind.FallbackTool -> "ft"
    ContextItemKind.InvalidToolCall -> "it"
    ContextItemKind.CompactionHandoff -> "ch"
    ContextItemKind.CompactionSummary -> "cs"
    ContextItemKind.CompactionNative -> "cn"
    ContextItemKind.Unknown -> "uk"
}

private fun decodeItemKind(code: String): ContextItemKind? = when (code) {
    "um" -> ContextItemKind.UserMessage
    "am" -> ContextItemKind.AssistantMessage
    "gm" -> ContextItemKind.AgentMessage
    "pn" -> ContextItemKind.ProgressNote
    "au" -> ContextItemKind.AskUserEvent
    "sc" -> ContextItemKind.ScheduleEvent
    "sa" -> ContextItemKind.SubagentEvent
    "sy" -> ContextItemKind.SystemEvent
    "ld" -> ContextItemKind.LegacyDeveloperMessage
    "rs" -> ContextItemKind.Reasoning
    "tc" -> ContextItemKind.ToolCall
    "tr" -> ContextItemKind.ToolResult
    "ti" -> ContextItemKind.ToolIntent
    "ht" -> ContextItemKind.HostedTool
    "et" -> ContextItemKind.ExternalTool
    "ft" -> ContextItemKind.FallbackTool
    "it" -> ContextItemKind.InvalidToolCall
    "ch" -> ContextItemKind.CompactionHandoff
    "cs" -> ContextItemKind.CompactionSummary
    "cn" -> ContextItemKind.CompactionNative
    "uk" -> ContextItemKind.Unknown
    else -> null
}

private fun StringBuilder.appendMeasure(measure: ContextItemMeasure) {
    when (measure) {
        is ContextItemMeasure.Measured -> {
            append("t:")
            append(measure.estimatedTokens)
        }
        is ContextItemMeasure.Restricted -> {
            append("r:")
            append(encodeRestrictedReason(measure.reason))
        }
        is ContextItemMeasure.Media -> {
            append("m:")
            append(encodeMediaCategory(measure.category))
        }
        ContextItemMeasure.Unknown -> append('u')
    }
}

private fun decodeMeasure(spec: String): ContextItemMeasure? {
    if (spec == "u") return ContextItemMeasure.Unknown
    if (spec.length < 3 || spec[1] != ':') return null
    val value = spec.substring(2)
    return when (spec[0]) {
        't' -> parseCanonicalNonNegativeLong(value)?.let { ContextItemMeasure.Measured(it) }
        'r' -> decodeRestrictedReason(value)?.let { ContextItemMeasure.Restricted(it) }
        'm' -> decodeMediaCategory(value)?.let { ContextItemMeasure.Media(it) }
        else -> null
    }
}

private fun encodeRestrictedReason(reason: ContextRestrictedReason): String = when (reason) {
    ContextRestrictedReason.EncryptedContent -> "ec"
    ContextRestrictedReason.LegacyDeveloper -> "ld"
    ContextRestrictedReason.NativeCompaction -> "nc"
    ContextRestrictedReason.Reasoning -> "rs"
    ContextRestrictedReason.SecretOrAmbiguousAsk -> "sa"
    ContextRestrictedReason.InlineMediaRejected -> "im"
    ContextRestrictedReason.VisibilityIneligible -> "vi"
}

private fun decodeRestrictedReason(code: String): ContextRestrictedReason? = when (code) {
    "ec" -> ContextRestrictedReason.EncryptedContent
    "ld" -> ContextRestrictedReason.LegacyDeveloper
    "nc" -> ContextRestrictedReason.NativeCompaction
    "rs" -> ContextRestrictedReason.Reasoning
    "sa" -> ContextRestrictedReason.SecretOrAmbiguousAsk
    "im" -> ContextRestrictedReason.InlineMediaRejected
    "vi" -> ContextRestrictedReason.VisibilityIneligible
    else -> null
}

private fun encodeMediaCategory(category: ContextMediaCategory): String = when (category) {
    ContextMediaCategory.Image -> "i"
    ContextMediaCategory.GeneratedImage -> "g"
    ContextMediaCategory.Audio -> "a"
    ContextMediaCategory.Video -> "v"
    ContextMediaCategory.Other -> "o"
}

private fun decodeMediaCategory(code: String): ContextMediaCategory? = when (code) {
    "i" -> ContextMediaCategory.Image
    "g" -> ContextMediaCategory.GeneratedImage
    "a" -> ContextMediaCategory.Audio
    "v" -> ContextMediaCategory.Video
    "o" -> ContextMediaCategory.Other
    else -> null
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
