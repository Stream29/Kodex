package io.github.stream29.kodex.cli.history

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryQuery
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryResult
import io.github.stream29.kodex.agentstorage.contract.PageContinuation
import io.github.stream29.kodex.agentstorage.contract.Row
import io.github.stream29.kodex.agentstorage.contract.UnitRow
import io.github.stream29.kodex.agentstorage.contract.requireHistoryBoundary
import io.github.stream29.kodex.app.history.contract.HistoryRowKey
import io.github.stream29.kodex.app.history.contract.HistoryRowKind

internal suspend fun HistoryProjectionPort.readAt(query: AgentHistoryQuery): AgentHistoryResult {
    val head = checkNotNull(query.atHead)
    currentHead().requireHistoryBoundary(head)
    val result = read(query)
    check(result.head == head) { "Expected history at $head, received ${result.head}." }
    currentHead().requireHistoryBoundary(head)
    return result
}

internal val PageContinuation.cursorOrNull: Long?
    get() = when (this) {
        PageContinuation.Exhausted -> null
        is PageContinuation.MoreVisible -> cursor
        is PageContinuation.ScanBudgetReached -> cursor
    }

internal fun Row.toHistoryRowKey(): HistoryRowKey = HistoryRowKey(commitIndex, partIndex)

internal fun HistoryRowKey.toPositionOrNull(): HistoryPosition? =
    if (kind == HistoryRowKind.Committed && commitIndex > 0L && partIndex >= 0) {
        HistoryPosition(commitIndex, partIndex)
    } else null

internal fun Row.isBefore(other: Row): Boolean = position < other.position

internal fun HistoryRowKey.isAfter(other: HistoryRowKey): Boolean =
    commitIndex > other.commitIndex || (commitIndex == other.commitIndex && partIndex > other.partIndex)

internal val UnitRow.rowKey: HistoryRowKey
    get() = when (this) {
        is UnitRow.Stable -> HistoryRowKey(row.commitIndex, row.partIndex)
        is UnitRow.ProgressNote -> HistoryRowKey(row.commitIndex, row.partIndex)
        is UnitRow.WorkGroup -> HistoryRowKey.sealedWorkGroup(anchorPosition)
    }

internal val UnitRow.position: HistoryPosition
    get() = when (this) {
        is UnitRow.Stable -> row.position
        is UnitRow.ProgressNote -> row.position
        is UnitRow.WorkGroup -> anchorPosition
    }

internal fun UnitRow.isInOpenSpan(sealedThrough: HistoryPosition?): Boolean = when (this) {
    is UnitRow.WorkGroup -> false
    is UnitRow.Stable -> sealedThrough == null || row.position > sealedThrough
    is UnitRow.ProgressNote -> sealedThrough == null || row.position > sealedThrough
}

internal val UnitRow.isWork: Boolean
    get() = this is UnitRow.Stable && row.commit.commitType in CommitType.WorkCommitTypes

internal val UnitRow.isProgressNote: Boolean
    get() = this is UnitRow.ProgressNote || (this is UnitRow.Stable && row.commit is IndexEvent.NoSteer.ProgressNote)

internal val UnitRow.isOpenSpanMember: Boolean
    get() = isWork || isProgressNote

internal fun UnitRow.Stable.descriptor(): HistoryItemDescriptor = row.commit.toHistoryItemDescriptor(
    row.commitIndex,
    if (isWork) HistoryItemSource.Work else HistoryItemSource.Index,
    elapsed,
    row.createdAt,
    turnDuration,
    row.partIndex,
)
