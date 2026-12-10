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
    }

internal val HistoryProjectionItem.newestStorageIndex: Int
    get() = when (this) {
        is HistoryProjectionItem.Stable -> descriptor.index
        is HistoryProjectionItem.WorkGroup -> indexRange.last
    }

internal val HistoryProjectionItem.rowKey: HistoryRowKey
    get() = when (this) {
        is HistoryProjectionItem.Stable -> descriptor.key
        is HistoryProjectionItem.WorkGroup -> HistoryRowKey(anchorIndex, -1)
    }
