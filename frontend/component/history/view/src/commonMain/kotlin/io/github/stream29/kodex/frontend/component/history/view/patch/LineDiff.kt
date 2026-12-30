package io.github.stream29.kodex.frontend.component.history.view.patch

private const val MaximumDynamicDiffCells: Long = 1_000_000

internal fun MutableList<PatchPresentationLine>.appendPatchLineDiff(
    oldLines: List<String>,
    newLines: List<String>,
) {
    val pending = ArrayDeque<DiffStep>()
    pending.addLast(DiffStep.Gap(DiffRange(0, oldLines.size, 0, newLines.size)))
    while (pending.isNotEmpty()) {
        when (val step = pending.removeLast()) {
            is DiffStep.Context -> {
                for (index in step.start until step.end) addContext(oldLines[index])
            }
            is DiffStep.Gap -> appendLineDiff(oldLines, newLines, step, pending)
        }
    }
}

private class DiffRange(
    val oldStart: Int,
    val oldEnd: Int,
    val newStart: Int,
    val newEnd: Int,
) {
    val oldSize: Int get() = oldEnd - oldStart
    val newSize: Int get() = newEnd - newStart
    val weight: Long get() = oldSize.toLong() + newSize
}

private sealed interface DiffStep {
    /** @property inherited Parent counts for the heavy gap, or `null` to count after trimming. */
    class Gap(val range: DiffRange, val inherited: SharedLines? = null) : DiffStep
    class Context(val start: Int, val end: Int) : DiffStep
}

private fun MutableList<PatchPresentationLine>.appendLineDiff(
    oldLines: List<String>,
    newLines: List<String>,
    gap: DiffStep.Gap,
    pending: ArrayDeque<DiffStep>,
) {
    val range = gap.range
    var oldPrefixEnd = range.oldStart
    var newPrefixEnd = range.newStart
    while (
        oldPrefixEnd < range.oldEnd &&
        newPrefixEnd < range.newEnd &&
        oldLines[oldPrefixEnd] == newLines[newPrefixEnd]
    ) {
        addContext(oldLines[oldPrefixEnd])
        oldPrefixEnd++
        newPrefixEnd++
    }

    var oldSuffixStart = range.oldEnd
    var newSuffixStart = range.newEnd
    while (
        oldSuffixStart > oldPrefixEnd &&
        newSuffixStart > newPrefixEnd &&
        oldLines[oldSuffixStart - 1] == newLines[newSuffixStart - 1]
    ) {
        oldSuffixStart--
        newSuffixStart--
    }

    when {
        oldPrefixEnd == oldSuffixStart -> {
            for (index in newPrefixEnd until newSuffixStart) {
                addAddition(newLines[index])
            }
        }

        newPrefixEnd == newSuffixStart -> {
            for (index in oldPrefixEnd until oldSuffixStart) {
                addRemoval(oldLines[index])
            }
        }

        else -> {
            val middle = DiffRange(oldPrefixEnd, oldSuffixStart, newPrefixEnd, newSuffixStart)
            val shared = gap.inherited ?: SharedLines()
            val anchors = shared.patienceAnchors(oldLines, newLines, middle)
            if (!anchors.isNullOrEmpty()) {
                if (oldSuffixStart < range.oldEnd) {
                    pending.addLast(DiffStep.Context(oldSuffixStart, range.oldEnd))
                }
                pending.pushSplit(middle, anchors, shared)
                return
            }
            if (anchors != null && middle.oldSize.toLong() * middle.newSize <= MaximumDynamicDiffCells) {
                appendDynamicDiff(
                    oldLines = oldLines,
                    oldStart = oldPrefixEnd,
                    oldEnd = oldSuffixStart,
                    newLines = newLines,
                    newStart = newPrefixEnd,
                    newEnd = newSuffixStart,
                )
            } else {
                for (index in oldPrefixEnd until oldSuffixStart) {
                    addRemoval(oldLines[index])
                }
                for (index in newPrefixEnd until newSuffixStart) {
                    addAddition(newLines[index])
                }
            }
        }
    }

    for (index in oldSuffixStart until range.oldEnd) {
        addContext(oldLines[index])
    }
}

private fun ArrayDeque<DiffStep>.pushSplit(middle: DiffRange, anchors: List<LineAnchor>, shared: SharedLines) {
    var oldEnd = middle.oldEnd
    var newEnd = middle.newEnd
    fun pushGap(oldStart: Int, newStart: Int) {
        if (oldStart == oldEnd && newStart == newEnd) return
        val range = DiffRange(oldStart, oldEnd, newStart, newEnd)
        // At most one gap can own the mutable counts, even before it is trimmed.
        val heavy = range.oldSize > 0 && range.newSize > 0 && range.weight > middle.weight / 2
        addLast(DiffStep.Gap(range, if (heavy) shared else null))
    }
    for (index in anchors.indices.reversed()) {
        val anchor = anchors[index]
        pushGap(anchor.oldIndex + 1, anchor.newIndex + 1)
        addLast(DiffStep.Context(anchor.oldIndex, anchor.oldIndex + 1))
        oldEnd = anchor.oldIndex
        newEnd = anchor.newIndex
    }
    pushGap(middle.oldStart, middle.newStart)
}

private fun MutableList<PatchPresentationLine>.appendDynamicDiff(
    oldLines: List<String>,
    oldStart: Int,
    oldEnd: Int,
    newLines: List<String>,
    newStart: Int,
    newEnd: Int,
) {
    val oldSize = oldEnd - oldStart
    val newSize = newEnd - newStart
    val longestCommonSubsequence = Array(oldSize + 1) {
        IntArray(newSize + 1)
    }

    for (oldOffset in oldSize - 1 downTo 0) {
        for (newOffset in newSize - 1 downTo 0) {
            longestCommonSubsequence[oldOffset][newOffset] =
                if (oldLines[oldStart + oldOffset] == newLines[newStart + newOffset]) {
                    longestCommonSubsequence[oldOffset + 1][newOffset + 1] + 1
                } else {
                    maxOf(
                        longestCommonSubsequence[oldOffset + 1][newOffset],
                        longestCommonSubsequence[oldOffset][newOffset + 1],
                    )
                }
        }
    }

    var oldOffset = 0
    var newOffset = 0
    while (oldOffset < oldSize && newOffset < newSize) {
        val oldLine = oldLines[oldStart + oldOffset]
        val newLine = newLines[newStart + newOffset]
        when {
            oldLine == newLine -> {
                addContext(oldLine)
                oldOffset++
                newOffset++
            }

            longestCommonSubsequence[oldOffset + 1][newOffset] >=
                longestCommonSubsequence[oldOffset][newOffset + 1] -> {
                addRemoval(oldLine)
                oldOffset++
            }

            else -> {
                addAddition(newLine)
                newOffset++
            }
        }
    }
    while (oldOffset < oldSize) {
        addRemoval(oldLines[oldStart + oldOffset])
        oldOffset++
    }
    while (newOffset < newSize) {
        addAddition(newLines[newStart + newOffset])
        newOffset++
    }
}

private data class LineAnchor(
    val oldIndex: Int,
    val newIndex: Int,
)

private class LineCounts {
    var oldCount = 0
    var newCount = 0
    // XOR cancels removed positions, leaving the exact index when the count reaches one.
    var oldXor = 0
    var newXor = 0
    val unique: Boolean get() = oldCount == 1 && newCount == 1
}

private class SharedLines {
    private val counts = mutableMapOf<String, LineCounts>()

    /** @property bounds Middle covered by [counts], or `null` before the first scan. */
    private var bounds: DiffRange? = null

    /**
     * @return `null` if the ranges share no lines, an empty list if they share lines
     * but have no unique anchors, or the ordered anchors for splitting the diff.
     */
    fun patienceAnchors(oldLines: List<String>, newLines: List<String>, middle: DiffRange): List<LineAnchor>? {
        val parent = bounds
        val candidates = if (parent == null) {
            scan(oldLines, newLines, middle)
        } else {
            shrink(oldLines, newLines, parent, middle)
        }
        bounds = middle
        if (counts.isEmpty()) return null
        return increasingAnchors(candidates)
    }

    private fun scan(oldLines: List<String>, newLines: List<String>, middle: DiffRange): List<LineAnchor> {
        val oldCounts = mutableMapOf<String, LineCounts>()
        for (index in middle.oldStart until middle.oldEnd) {
            val entry = oldCounts.getOrPut(oldLines[index]) { LineCounts() }
            entry.oldCount++
            entry.oldXor = entry.oldXor xor index
        }
        for (index in middle.newStart until middle.newEnd) {
            val line = newLines[index]
            val entry = oldCounts[line] ?: continue
            if (entry.newCount == 0) counts[line] = entry
            entry.newCount++
            entry.newXor = entry.newXor xor index
        }
        if (counts.isEmpty()) return emptyList()
        return buildList {
            for (index in middle.oldStart until middle.oldEnd) {
                val entry = counts[oldLines[index]] ?: continue
                if (entry.unique) add(LineAnchor(index, entry.newXor))
            }
        }
    }

    private fun shrink(
        oldLines: List<String>,
        newLines: List<String>,
        parent: DiffRange,
        middle: DiffRange,
    ): List<LineAnchor> {
        // No parent candidate survives on both sides of one gap: it would extend the LIS.
        val candidates = mutableListOf<LineAnchor>()
        fun remove(line: String, index: Int, oldSide: Boolean) {
            val entry = counts[line] ?: return
            if (oldSide) {
                entry.oldCount--
                entry.oldXor = entry.oldXor xor index
            } else {
                entry.newCount--
                entry.newXor = entry.newXor xor index
            }
            if (entry.oldCount == 0 || entry.newCount == 0) {
                counts.remove(line)
            } else if (
                entry.unique &&
                entry.oldXor in middle.oldStart until middle.oldEnd &&
                entry.newXor in middle.newStart until middle.newEnd
            ) {
                candidates.add(LineAnchor(entry.oldXor, entry.newXor))
            }
        }
        for (i in parent.oldStart until middle.oldStart) remove(oldLines[i], i, oldSide = true)
        for (i in middle.oldEnd until parent.oldEnd) remove(oldLines[i], i, oldSide = true)
        for (i in parent.newStart until middle.newStart) remove(newLines[i], i, oldSide = false)
        for (i in middle.newEnd until parent.newEnd) remove(newLines[i], i, oldSide = false)
        candidates.sortBy { it.oldIndex }
        return candidates
    }
}

private fun increasingAnchors(candidates: List<LineAnchor>): List<LineAnchor> {
    if (candidates.isEmpty()) return emptyList()

    val previous = IntArray(candidates.size) { -1 }
    val tails = IntArray(candidates.size)
    var subsequenceSize = 0
    candidates.indices.forEach { candidateIndex ->
        var low = 0
        var high = subsequenceSize
        while (low < high) {
            val middle = (low + high) / 2
            if (candidates[tails[middle]].newIndex < candidates[candidateIndex].newIndex) {
                low = middle + 1
            } else {
                high = middle
            }
        }

        if (low > 0) {
            previous[candidateIndex] = tails[low - 1]
        }
        tails[low] = candidateIndex
        if (low == subsequenceSize) {
            subsequenceSize++
        }
    }

    val anchors = ArrayList<LineAnchor>(subsequenceSize)
    var candidateIndex = tails[subsequenceSize - 1]
    repeat(subsequenceSize) {
        anchors += candidates[candidateIndex]
        candidateIndex = previous[candidateIndex]
    }
    anchors.reverse()
    return anchors
}

private fun MutableList<PatchPresentationLine>.addContext(text: String) {
    add(PatchPresentationLine("  $text", PatchPresentationLineKind.Context))
}

private fun MutableList<PatchPresentationLine>.addAddition(text: String) {
    add(PatchPresentationLine("+ $text", PatchPresentationLineKind.Addition))
}

private fun MutableList<PatchPresentationLine>.addRemoval(text: String) {
    add(PatchPresentationLine("- $text", PatchPresentationLineKind.Removal))
}
