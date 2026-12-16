package io.github.stream29.kodex.cli.history

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableMessageCommit
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryQuery
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryResult
import io.github.stream29.kodex.agentstorage.contract.Continuation
import io.github.stream29.kodex.agentstorage.contract.Row
import io.github.stream29.kodex.agentstorage.contract.UnitRow
import io.github.stream29.kodex.agentstorage.contract.requireHistoryBoundary
import io.github.stream29.kodex.app.history.contract.HistoryRowKey

internal suspend fun HistoryProjectionPort.readAt(query: AgentHistoryQuery): AgentHistoryResult {
    val head = checkNotNull(query.atHead)
    currentHead().requireHistoryBoundary(head)
    val result = read(query)
    check(result.head == head) { "Expected history at $head, received ${result.head}." }
    currentHead().requireHistoryBoundary(head)
    return result
}

internal val Continuation.cursorOrNull: Int?
    get() = when (this) {
        Continuation.Exhausted -> null
        is Continuation.MoreVisible -> cursor
        is Continuation.ScanBudgetReached -> cursor
    }

internal fun Row.toHistoryRowKey(): HistoryRowKey = HistoryRowKey(commitIndex, ordinal)

internal val UnitRow.rowKey: HistoryRowKey
    get() = when (this) {
        is UnitRow.Stable -> HistoryRowKey(row.index, row.ordinal)
        is UnitRow.WorkGroup -> HistoryRowKey(anchorIndex, -1)
        is UnitRow.MessageGroup -> key.toHistoryRowKey()
    }

internal val UnitRow.isWork: Boolean
    get() = this is UnitRow.Stable && row.commit.commitType in AgentCommitType.WorkTypes

internal val UnitRow.isOpenWorkSpanRow: Boolean
    get() = isWork || this is UnitRow.MessageGroup || this is UnitRow.Stable && row.commit is StableMessageCommit

internal fun UnitRow.Stable.descriptor(): HistoryItemDescriptor = row.commit.toHistoryItemDescriptor(
    row.index, if (isWork) HistoryItemSource.Work else HistoryItemSource.Index,
    elapsed, row.createdAt, turnDuration, row.ordinal,
)
