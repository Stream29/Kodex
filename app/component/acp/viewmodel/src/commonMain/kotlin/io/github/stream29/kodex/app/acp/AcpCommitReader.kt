package io.github.stream29.kodex.app.acp

import io.github.stream29.kodex.acp.contract.AcpAskUserEntry
import io.github.stream29.kodex.acp.contract.AcpCommitDirection
import io.github.stream29.kodex.acp.contract.AcpCommitDirection.Asc
import io.github.stream29.kodex.acp.contract.AcpCommitDirection.Desc
import io.github.stream29.kodex.acp.contract.AcpCommitRecord
import io.github.stream29.kodex.acp.contract.AcpCommitType
import io.github.stream29.kodex.acp.contract.AcpCommitType.Companion.IndexTypes
import io.github.stream29.kodex.acp.contract.AcpCommitType.Companion.WorkTypes
import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.rpc.contract.http.AcpBusiness
import kotlinx.coroutines.CoroutineScope
import kotlin.time.Duration

internal const val AcpPageSize = 64
internal const val AcpInitialLoadSize = 192
internal const val AcpPrefetchDistance = 64
internal const val AcpMaxSize = 256

private val allTypes = IndexTypes + WorkTypes
private val turnTypes = setOf(AcpCommitType.UserMessage, AcpCommitType.TurnFinished, AcpCommitType.Stopped)
private val turnRowTypes = turnTypes + AcpCommitType.AssistantMessage
private val askType = setOf(AcpCommitType.AskUserSnapshot)
internal val acpIndexSidebarTypes = IndexTypes - AcpCommitType.TurnFinished

internal val AcpHistoryItem.lastIndex: Int
    get() = if (this is AcpWorkGroupItem) lastCommitIndex else commitIndex

internal class AcpCommitReader(private val business: AcpBusiness, private val sessionId: AcpSessionId) {
    suspend fun query(
        from: Int,
        to: Int,
        types: Set<AcpCommitType>,
        direction: AcpCommitDirection,
        limit: Int,
    ): List<AcpCommitRecord> = if (from > to || from < 0 || limit <= 0) emptyList()
    else business.queryCommits(sessionId, from, to, types, direction, limit).records

    suspend fun last(to: Int, types: Set<AcpCommitType> = allTypes, from: Int = 0): AcpCommitRecord? =
        query(from, to, types, Desc, 1).lastOrNull()

    suspend fun first(from: Int, to: Int, types: Set<AcpCommitType> = allTypes): AcpCommitRecord? =
        query(from, to, types, Asc, 1).firstOrNull()

    suspend fun workCount(from: Int, to: Int): Int =
        business.countCommitsIn(sessionId, from, to, WorkTypes)

    /** The snapshot fence disambiguates an open work tail from a gap closed by an index commit. */
    fun projection(scope: CoroutineScope, latest: Int): AcpHistoryProjection = AcpHistoryProjection(this, scope, latest)
}

/**
 * One bounded projection operation. A page walks batches of index anchors and counts closed work
 * intervals; only the open tail reads work payloads. The returned order matches the scan direction.
 */
internal class AcpHistoryProjection(
    private val reader: AcpCommitReader,
    private val scope: CoroutineScope,
    private val latest: Int,
) {
    private var knownAnchors: List<AcpCommitRecord> = emptyList()
    private var knownFrom = 1
    private var knownTo = 0

    suspend fun page(from: Int, to: Int, direction: AcpCommitDirection, limit: Int): List<AcpHistoryItem> {
        if (from > to || limit <= 0) return emptyList()
        val rows = mutableListOf<AcpHistoryItem>()
        val rightAnchor = if (to < latest) reader.first(to + 1, latest, IndexTypes) else null
        var edge = if (direction == Asc) from else to
        var hasRightAnchor = rightAnchor != null
        while (edge in from..to && rows.size < limit) {
            val low = if (direction == Asc) edge else from
            val high = if (direction == Asc) to else edge
            val anchors = reader.query(low, high, IndexTypes, direction, AcpPageSize)
            rememberAnchors(anchors, low, high, direction)
            for (anchor in if (direction == Asc) anchors else anchors.asReversed()) {
                val index = anchor.commitIndex
                if (direction == Asc) {
                    group(edge, index - 1)?.let(rows::add)
                } else if (index < edge) {
                    addWork(rows, index + 1, edge, hasRightAnchor, Desc, limit)
                }
                if (rows.size == limit) return rows
                projectAnchor(anchor)?.let(rows::add)
                if (rows.size == limit) return rows
                if (direction == Asc && index == to || direction == Desc && index == from) return rows
                edge = if (direction == Asc) index + 1 else index - 1
                hasRightAnchor = true
            }
            if (anchors.size < AcpPageSize) {
                if (direction == Asc) addWork(rows, edge, to, rightAnchor != null, Asc, limit)
                else addWork(rows, from, edge, hasRightAnchor, Desc, limit)
                break
            }
        }
        return rows
    }

    /**
     * If a target is inside a closed run, seek to the END of that run so the backward scan does
     * not slice a Work Group in two. The exact target still identifies the resulting parent row.
     */
    suspend fun targetEnd(commitIndex: Int): Int? {
        val record = reader.first(commitIndex, commitIndex) ?: return null
        if (record.type in IndexTypes) return commitIndex
        return (if (commitIndex < latest) reader.first(commitIndex + 1, latest, IndexTypes) else null)
            ?.let { it.commitIndex - 1 } ?: commitIndex
    }

    suspend fun precedingAnswer(record: AcpCommitRecord): AcpAskUserEntry? {
        val answered = record.askEntries().filter { it.answer != null }
        if (answered.isEmpty()) return null
        val previous = neighbor(0, record.commitIndex - 1, askType, Desc)
            ?.askEntries()?.filter { it.answer != null }?.map { it.askId }?.toSet().orEmpty()
        return answered.firstOrNull { it.askId !in previous }
    }

    suspend fun assistantDuration(commitIndex: Int): Duration? {
        if (commitIndex >= latest) return null
        val end = neighbor(commitIndex + 1, latest, turnRowTypes, Asc)
            ?.takeIf { it.type == AcpCommitType.TurnFinished } ?: return null
        if (end.isInterrupted() && reader.first(commitIndex + 1, end.commitIndex - 1) != null) return null
        return durationAt(end)
    }

    private suspend fun projectAnchor(anchor: AcpCommitRecord): AcpHistoryItem? = when (anchor.type) {
        AcpCommitType.AskUserSnapshot -> precedingAnswer(anchor)?.let {
            AcpHistoryItem.AskUser(anchor.commitIndex, anchor.createdAt, it)
        }
        AcpCommitType.TurnFinished -> {
            if (anchor.isInterrupted() && reader.last(anchor.commitIndex - 1)?.type != AcpCommitType.AssistantMessage) {
                AcpHistoryItem.TurnDivider(anchor.commitIndex, anchor.createdAt, anchor.stopReason(), durationAt(anchor))
            } else null
        }
        AcpCommitType.AssistantMessage -> anchor.projectIndexItem(assistantDuration(anchor.commitIndex))
        else -> anchor.projectIndexItem()
    }

    private suspend fun durationAt(end: AcpCommitRecord): Duration? =
        neighbor(0, end.commitIndex - 1, turnTypes, Desc)
            ?.takeIf { it.type == AcpCommitType.UserMessage }
            ?.let { (end.createdAt - it.createdAt).coerceAtLeast(Duration.ZERO) }

    private fun AcpCommitRecord.isInterrupted() = stopReason() in setOf("cancelled", "interrupted")

    private suspend fun addWork(
        rows: MutableList<AcpHistoryItem>,
        from: Int,
        to: Int,
        closed: Boolean,
        direction: AcpCommitDirection,
        limit: Int,
    ) {
        if (from > to) return
        if (closed) {
            group(from, to)?.let(rows::add)
        } else {
            var lower = from
            var upper = to
            while (lower <= upper && rows.size < limit) {
                val chunkSize = minOf(AcpPageSize, limit - rows.size)
                val records = reader.query(lower, upper, WorkTypes, direction, chunkSize)
                rows += (if (direction == Asc) records else records.asReversed()).map(AcpCommitRecord::projectWork)
                if (records.size < chunkSize) break
                if (direction == Asc) {
                    val last = records.last().commitIndex
                    if (last >= upper) break
                    lower = last + 1
                } else {
                    upper = records.first().commitIndex - 1
                }
            }
        }
    }

    private suspend fun group(from: Int, to: Int): AcpWorkGroupItem? {
        if (from > to) return null
        val count = reader.workCount(from, to)
        if (count == 0) return null
        val first = checkNotNull(reader.first(from, to, WorkTypes))
        val last = if (count == 1) first else checkNotNull(reader.last(to, WorkTypes, from))
        return AcpWorkGroupItemImpl(scope, reader, first, last, count)
    }

    private fun rememberAnchors(records: List<AcpCommitRecord>, from: Int, to: Int, direction: AcpCommitDirection) {
        // Full coverage of this batch's interval, including known holes in the sparse sequence.
        knownAnchors = records
        knownFrom = if (direction == Desc && records.size == AcpPageSize) records.first().commitIndex else from
        knownTo = if (direction == Asc && records.size == AcpPageSize) records.last().commitIndex else to
    }

    private suspend fun neighbor(
        from: Int,
        to: Int,
        types: Set<AcpCommitType>,
        direction: AcpCommitDirection,
    ): AcpCommitRecord? {
        if (from > to) return null
        fun AcpCommitRecord.matches() = commitIndex in from..to && type in types
        if (direction == Asc) {
            if (from < knownFrom) reader.first(from, minOf(to, knownFrom - 1), types)?.let { return it }
            knownAnchors.firstOrNull { it.matches() }?.let { return it }
            return if (to > knownTo) reader.first(maxOf(from, knownTo + 1), to, types) else null
        }
        if (to > knownTo) reader.last(to, types, maxOf(from, knownTo + 1))?.let { return it }
        knownAnchors.lastOrNull { it.matches() }?.let { return it }
        return if (from < knownFrom) reader.last(minOf(to, knownFrom - 1), types, from) else null
    }
}
