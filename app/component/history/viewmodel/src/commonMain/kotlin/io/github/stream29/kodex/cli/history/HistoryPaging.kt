package io.github.stream29.kodex.cli.history

import io.github.stream29.kodex.app.history.contract.HistoryRowKey

/**
 * Page limits count distinct logical indexes; viewport budgets count rendered rows.
 * The retention budget includes both prefetch directions and at least one loading page.
 */
internal object HistoryPaging {
    const val PageSize = 64
    const val InitialLoadSize = 3 * PageSize
    const val PrefetchDistance = PageSize
    const val MaxSize = 4 * PageSize

    init {
        require(MaxSize >= PageSize + 2 * PrefetchDistance)
    }
}

internal val HistoryProjectionItem.oldestStorageIndex: Int
    get() = when (this) {
        is HistoryProjectionItem.Stable -> descriptor.index
        is HistoryProjectionItem.WorkGroup -> indexRange.first
        is HistoryProjectionItem.MessageCommitGroup -> key.commitIndex
    }

internal val HistoryProjectionItem.newestStorageIndex: Int
    get() = when (this) {
        is HistoryProjectionItem.Stable -> descriptor.index
        is HistoryProjectionItem.WorkGroup -> indexRange.last
        is HistoryProjectionItem.MessageCommitGroup -> workIndexRange.last.takeUnless { workIndexRange.isEmpty() } ?: key.commitIndex
    }

internal val HistoryProjectionItem.rowKey: HistoryRowKey
    get() = when (this) {
        is HistoryProjectionItem.Stable -> descriptor.key
        is HistoryProjectionItem.WorkGroup -> HistoryRowKey(anchorIndex, -1)
        is HistoryProjectionItem.MessageCommitGroup -> key
    }

internal val HistoryProjectionItem.isOpenWorkSpanRow: Boolean
    get() = when (this) {
        is HistoryProjectionItem.Stable -> descriptor.source == HistoryItemSource.Work || descriptor.kind == HistoryItemKind.MessageCommit
        is HistoryProjectionItem.MessageCommitGroup -> true
        is HistoryProjectionItem.WorkGroup -> false
    }
