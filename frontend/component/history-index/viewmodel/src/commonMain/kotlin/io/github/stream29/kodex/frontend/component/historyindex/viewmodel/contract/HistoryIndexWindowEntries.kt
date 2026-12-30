package io.github.stream29.kodex.frontend.component.historyindex.viewmodel.contract

import kotlinx.collections.immutable.PersistentList
import kotlinx.collections.immutable.persistentListOf

private val EmptyHistoryIndexEntries: GroupedHistoryIndexEntries =
    GroupedHistoryIndexEntries(persistentListOf(), persistentListOf())

internal actual fun historyIndexWindowEntries(entries: List<HistoryIndexEntry>): HistoryIndexWindowEntries =
    asGroupedHistoryIndexEntries(entries)

/**
 * Returns a grouped window entry list with [added] prepended ahead of [existing] in oldest-first order.
 *
 * Groups are added to the front persistent vector from last group to first without reversing rows within
 * a group, sharing the back vector and unchanged nodes.
 */
internal fun prependHistoryIndexEntries(
    existing: List<HistoryIndexEntry>,
    added: List<HistoryIndexEntry>,
): List<HistoryIndexEntry> {
    val base = asGroupedHistoryIndexEntries(existing)
    return if (added.isEmpty()) base else base.prepend(added)
}

/**
 * Returns a grouped window entry list with [added] appended after [existing] in oldest-first order.
 *
 * Groups are added to the back persistent vector in forward order, sharing the front vector and
 * unchanged nodes.
 */
internal fun appendHistoryIndexEntries(
    existing: List<HistoryIndexEntry>,
    added: List<HistoryIndexEntry>,
): List<HistoryIndexEntry> {
    val base = asGroupedHistoryIndexEntries(existing)
    return if (added.isEmpty()) base else base.append(added)
}

private fun asGroupedHistoryIndexEntries(entries: List<HistoryIndexEntry>): GroupedHistoryIndexEntries = when {
    entries is GroupedHistoryIndexEntries -> entries
    entries.isEmpty() -> EmptyHistoryIndexEntries
    else -> EmptyHistoryIndexEntries.append(entries)
}

private class IndexGroup(
    val entries: List<HistoryIndexEntry>,
    val cumulativeSize: Int,
) {
    val index: Long get() = entries[0].index
}

private fun sealGroup(rows: List<HistoryIndexEntry>, start: Int, end: Int): List<HistoryIndexEntry> {
    if (end - start == 1) return listOf(rows[start])
    return buildList(end - start) {
        for (i in start until end) add(rows[i])
    }
}

private fun groupContiguousEntries(rows: List<HistoryIndexEntry>): List<List<HistoryIndexEntry>> {
    if (rows.isEmpty()) return emptyList()
    val groups = ArrayList<List<HistoryIndexEntry>>()
    var start = 0
    while (start < rows.size) {
        val index = rows[start].index
        var end = start + 1
        while (end < rows.size && rows[end].index == index) end++
        groups.add(sealGroup(rows, start, end))
        start = end
    }
    return groups
}

private fun firstGroupAfter(groups: PersistentList<IndexGroup>, target: Int): IndexGroup {
    var low = 0
    var high = groups.lastIndex
    while (low < high) {
        val mid = (low + high) ushr 1
        if (groups[mid].cumulativeSize > target) {
            high = mid
        } else {
            low = mid + 1
        }
    }
    return groups[low]
}

private class GroupedHistoryIndexEntries(
    private val front: PersistentList<IndexGroup>,
    private val back: PersistentList<IndexGroup>,
) : AbstractList<HistoryIndexEntry>(), HistoryIndexWindowEntries, RandomAccess {
    private val frontCount: Int = if (front.isEmpty()) 0 else front[front.lastIndex].cumulativeSize
    private val backCount: Int = if (back.isEmpty()) 0 else back[back.lastIndex].cumulativeSize

    override val size: Int
        get() = frontCount + backCount

    override val indexes: List<Long> = object : AbstractList<Long>(), RandomAccess {
        override val size: Int
            get() = front.size + back.size

        override fun get(index: Int): Long {
            val total = front.size + back.size
            if (index < 0 || index >= total) {
                throw IndexOutOfBoundsException("Index $index out of bounds for length $total")
            }
            return if (index < front.size) {
                front[front.size - 1 - index].index
            } else {
                back[index - front.size].index
            }
        }
    }

    override fun get(index: Int): HistoryIndexEntry {
        val total = size
        if (index < 0 || index >= total) {
            throw IndexOutOfBoundsException("Index $index out of bounds for length $total")
        }
        return if (index < frontCount) {
            val group = firstGroupAfter(front, frontCount - 1 - index)
            val start = frontCount - group.cumulativeSize
            group.entries[index - start]
        } else {
            val group = firstGroupAfter(back, index - frontCount)
            val start = frontCount + (group.cumulativeSize - group.entries.size)
            group.entries[index - start]
        }
    }

    override fun entriesAt(index: Long): List<HistoryIndexEntry> =
        findGroupOrNull(index)?.entries.orEmpty()

    override fun entryAtOrNull(index: Long, partIndex: Int?): HistoryIndexEntry? {
        val entries = findGroupOrNull(index)?.entries ?: return null
        return if (partIndex == null) {
            entries[0]
        } else {
            entries.firstOrNull { it.partIndex == partIndex }
        }
    }

    override fun positionOf(index: Long, partIndex: Int): Int? {
        val groupPosition = indexes.binarySearch(index)
        if (groupPosition < 0) return null
        val group: IndexGroup
        val groupStart: Int
        if (groupPosition < front.size) {
            group = front[front.size - 1 - groupPosition]
            groupStart = frontCount - group.cumulativeSize
        } else {
            group = back[groupPosition - front.size]
            groupStart = frontCount + (group.cumulativeSize - group.entries.size)
        }
        val offset = group.entries.binarySearchBy(partIndex) { it.partIndex }
        return if (offset < 0) null else groupStart + offset
    }

    fun prepend(added: List<HistoryIndexEntry>): GroupedHistoryIndexEntries {
        val groups = groupContiguousEntries(added)
        var cumulative = frontCount
        val builder = front.builder()
        for (i in groups.lastIndex downTo 0) {
            val group = groups[i]
            cumulative += group.size
            builder.add(IndexGroup(group, cumulative))
        }
        return GroupedHistoryIndexEntries(builder.build(), back)
    }

    fun append(added: List<HistoryIndexEntry>): GroupedHistoryIndexEntries {
        val groups = groupContiguousEntries(added)
        var cumulative = backCount
        val builder = back.builder()
        for (group in groups) {
            cumulative += group.size
            builder.add(IndexGroup(group, cumulative))
        }
        return GroupedHistoryIndexEntries(front, builder.build())
    }

    private fun findGroupOrNull(index: Long): IndexGroup? {
        val groupPosition = indexes.binarySearch(index)
        if (groupPosition < 0) return null
        return if (groupPosition < front.size) {
            front[front.size - 1 - groupPosition]
        } else {
            back[groupPosition - front.size]
        }
    }
}
