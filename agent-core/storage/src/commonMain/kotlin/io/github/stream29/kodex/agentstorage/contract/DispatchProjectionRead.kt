package io.github.stream29.kodex.agentstorage.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition

public actual suspend fun KodexAgentStorage.captureDispatchReadFence(
    expectedFrontier: MainTrackFrontier,
): DispatchReadFence {
    val actualHead = currentHead()
    if (actualHead.revertClock != expectedFrontier.revertClock) {
        throw RevertClockMismatchException(expectedFrontier.revertClock, actualHead.revertClock)
    }
    val actualFrontier = currentMainTrackFrontier()
    if (actualFrontier.revertClock != expectedFrontier.revertClock) {
        throw RevertClockMismatchException(expectedFrontier.revertClock, actualFrontier.revertClock)
    }
    if (actualFrontier != expectedFrontier) {
        throw MainTrackFrontierMismatchException(
            expectedTurnClock = expectedFrontier.turnClock,
            expectedMainTrackIndex = expectedFrontier.mainTrackIndex,
            actual = actualFrontier,
        )
    }
    if (actualHead.headIndex < expectedFrontier.mainTrackIndex) {
        throw MainTrackFrontierMismatchException(
            expectedTurnClock = expectedFrontier.turnClock,
            expectedMainTrackIndex = expectedFrontier.mainTrackIndex,
            actual = actualFrontier,
            expectedReplayThrough = expectedFrontier.mainTrackIndex,
            actualHeadIndex = actualHead.headIndex,
        )
    }
    return DispatchReadFence(frontier = expectedFrontier, head = actualHead)
}

public actual suspend fun KodexAgentStorage.verifyDispatchReadFence(
    fence: DispatchReadFence,
    requireExactHead: Boolean,
) {
    val actualFrontier = currentMainTrackFrontier()
    if (actualFrontier.revertClock != fence.frontier.revertClock) {
        throw RevertClockMismatchException(fence.frontier.revertClock, actualFrontier.revertClock)
    }
    if (actualFrontier != fence.frontier) {
        throw MainTrackFrontierMismatchException(
            expectedTurnClock = fence.frontier.turnClock,
            expectedMainTrackIndex = fence.frontier.mainTrackIndex,
            actual = actualFrontier,
        )
    }
    val actualHead = currentHead()
    if (actualHead.revertClock != fence.head.revertClock) {
        throw RevertClockMismatchException(fence.head.revertClock, actualHead.revertClock)
    }
    val headMatches = if (requireExactHead) {
        actualHead.headIndex == fence.head.headIndex
    } else {
        actualHead.headIndex >= fence.head.headIndex
    }
    if (!headMatches) {
        throw MainTrackFrontierMismatchException(
            expectedTurnClock = fence.frontier.turnClock,
            expectedMainTrackIndex = fence.frontier.mainTrackIndex,
            actual = actualFrontier,
            expectedReplayThrough = fence.head.headIndex,
            actualHeadIndex = actualHead.headIndex,
        )
    }
}

public actual suspend fun KodexAgentStorage.readBaselineSettingsFactAt(
    through: TimelineHead,
    throughPartIndex: Int,
): DispatchFactRow? = readDispatchFactPage(
    through = through,
    kinds = setOf(DispatchFactKind.Settings),
    afterExclusive = null,
    throughPartIndex = throughPartIndex,
    limit = 1,
    direction = CommitGroupPageDirection.Last,
).items.singleOrNull()

public actual suspend fun KodexAgentStorage.forEachDispatchFactPageForward(
    through: TimelineHead,
    kinds: Set<DispatchFactKind>,
    afterExclusive: HistoryPosition?,
    throughPartIndex: Int,
    pageSize: Int,
    fence: DispatchReadFence?,
    requireExactHead: Boolean,
    onPage: suspend (DispatchFactPage) -> Boolean,
) {
    require(throughPartIndex >= 0) { "throughPartIndex must be non-negative: $throughPartIndex." }
    require(pageSize in 1..DispatchReadPaging.MaxPageSize) {
        "pageSize $pageSize must be in 1..${DispatchReadPaging.MaxPageSize}."
    }
    if (fence != null) {
        require(fence.head.revertClock == through.revertClock) {
            "Forward read revertClock ${through.revertClock.value} does not match fence ${fence.head.revertClock.value}."
        }
        require(through.headIndex <= fence.head.headIndex) {
            "Forward read headIndex ${through.headIndex} exceeds fence headIndex ${fence.head.headIndex}."
        }
    }
    var cursor = afterExclusive
    while (true) {
        val page = readDispatchFactPage(
            through = through,
            kinds = kinds,
            afterExclusive = cursor,
            throughPartIndex = throughPartIndex,
            limit = pageSize,
            direction = CommitGroupPageDirection.First,
        )
        if (page.items.isNotEmpty() && !onPage(page)) break
        if (!page.hasMore || page.items.isEmpty()) break
        val last = page.items.last().position
        check(cursor == null || last > cursor) {
            "Forward dispatch fact page did not advance past $cursor (got $last)."
        }
        cursor = last
    }
    fence?.let { verifyDispatchReadFence(it, requireExactHead = requireExactHead) }
}

public actual suspend fun KodexAgentStorage.forEachDispatchFactPageBackward(
    through: TimelineHead,
    kinds: Set<DispatchFactKind>,
    afterExclusive: HistoryPosition?,
    throughPartIndex: Int,
    pageSize: Int,
    fence: DispatchReadFence?,
    requireExactHead: Boolean,
    onPage: suspend (DispatchFactPage) -> Boolean,
) {
    require(throughPartIndex >= 0) { "throughPartIndex must be non-negative: $throughPartIndex." }
    require(pageSize in 1..DispatchReadPaging.MaxPageSize) {
        "pageSize $pageSize must be in 1..${DispatchReadPaging.MaxPageSize}."
    }
    if (fence != null) {
        require(fence.head.revertClock == through.revertClock) {
            "Backward read revertClock ${through.revertClock.value} does not match fence ${fence.head.revertClock.value}."
        }
        require(through.headIndex <= fence.head.headIndex) {
            "Backward read headIndex ${through.headIndex} exceeds fence headIndex ${fence.head.headIndex}."
        }
    }
    var currentThrough = through
    var currentPart = throughPartIndex
    while (true) {
        val page = readDispatchFactPage(
            through = currentThrough,
            kinds = kinds,
            afterExclusive = afterExclusive,
            throughPartIndex = currentPart,
            limit = pageSize,
            direction = CommitGroupPageDirection.Last,
        )
        if (page.items.isNotEmpty() && !onPage(page)) break
        if (!page.hasMore || page.items.isEmpty()) break
        val oldest = page.items.first().position
        val previous = oldest.previousPositionOrNull() ?: break
        if (afterExclusive != null && previous <= afterExclusive) break
        val currentUpper = HistoryPosition(currentThrough.headIndex, currentPart)
        check(previous < currentUpper) {
            "Backward dispatch fact page did not move before $currentUpper (got $oldest)."
        }
        currentThrough = TimelineHead(through.revertClock, previous.commitIndex)
        currentPart = previous.partIndex
    }
    fence?.let { verifyDispatchReadFence(it, requireExactHead = requireExactHead) }
}
