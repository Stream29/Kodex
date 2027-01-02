package io.github.stream29.kodex.app.sessioncatalog.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId

public actual fun isValidWorkspaceStreamId(streamId: String): Boolean =
    isPrintableNonWhitespaceAscii(streamId, WorkspaceWireLimits.MAX_STREAM_ID_LENGTH)

public actual fun isValidWorkspaceSnapshotId(snapshotId: String): Boolean =
    isPrintableNonWhitespaceAscii(snapshotId, WorkspaceWireLimits.MAX_SNAPSHOT_ID_LENGTH)

public actual fun isValidWorkspaceCursor(cursor: ObservationCursor): Boolean =
    isValidWorkspaceStreamId(cursor.streamId) && cursor.offset >= 0L

public actual fun validateWorkspaceSubscribeRequestOrNull(
    cursor: ObservationCursor?,
): WorkspaceSubscribeRequest? {
    if (cursor != null && !isValidWorkspaceCursor(cursor)) {
        return null
    }
    return WorkspaceSubscribeRequest(cursor = cursor)
}

public actual fun advanceWorkspaceHandshake(
    state: WorkspaceFrameHandshakeState,
    frame: WorkspaceFrame,
): WorkspaceFrameHandshakeStepResult {
    if (frame.owner != state.owner) {
        return WorkspaceFrameHandshakeStepResult.Rejected(
            WorkspaceFrameHandshakeViolation.OwnerMismatch(
                expectedOwner = state.owner,
                actualOwner = frame.owner,
            ),
        )
    }
    return when (frame) {
        is WorkspaceFrame.Resync -> advanceOnResync(state)
        is WorkspaceFrame.SnapshotBegin -> advanceOnSnapshotBegin(state, frame)
        is WorkspaceFrame.SnapshotChunk -> advanceOnSnapshotChunk(state, frame)
        is WorkspaceFrame.SnapshotEnd -> advanceOnSnapshotEnd(state, frame)
        is WorkspaceFrame.Ready -> advanceOnReady(state, frame)
        is WorkspaceFrame.Delta -> advanceOnDelta(state, frame)
    }
}

public actual fun verifyWorkspaceStreamEnd(
    state: WorkspaceFrameHandshakeState,
): WorkspaceFrameHandshakeEndResult = when {
    !state.hasCommittedFirstBusinessFrame ->
        WorkspaceFrameHandshakeEndResult.Rejected(WorkspaceFrameHandshakeViolation.ZeroFrameEof)
    state.phase != WorkspaceFrameHandshakePhase.Streaming ->
        WorkspaceFrameHandshakeEndResult.Rejected(
            WorkspaceFrameHandshakeViolation.IncompleteHandshakeEof(state.phase),
        )
    else -> WorkspaceFrameHandshakeEndResult.Valid
}

private fun isPrintableNonWhitespaceAscii(
    value: String,
    maxLength: Int,
): Boolean = value.length in 1..maxLength && value.all { ch -> ch in '\u0021'..'\u007E' }

private fun advanceOnResync(
    state: WorkspaceFrameHandshakeState,
): WorkspaceFrameHandshakeStepResult = when (state.phase) {
    WorkspaceFrameHandshakePhase.AwaitingResync,
    WorkspaceFrameHandshakePhase.AwaitingInitialSnapshotOrResync,
    WorkspaceFrameHandshakePhase.AwaitingResumeReadyOrResync,
    WorkspaceFrameHandshakePhase.Streaming,
    -> WorkspaceFrameHandshakeStepResult.Accepted(
        state.copy(
            phase = WorkspaceFrameHandshakePhase.AwaitingSnapshotBegin,
            hasCommittedFirstBusinessFrame = true,
            expectedResumeCursor = null,
            confirmedCursor = null,
            confirmedWatermark = null,
            lastLiveBaselineMode = null,
            inFlightSnapshot = null,
        ),
    )
    WorkspaceFrameHandshakePhase.AwaitingSnapshotBegin,
    WorkspaceFrameHandshakePhase.ReceivingSnapshotChunks,
    WorkspaceFrameHandshakePhase.AwaitingReadyAfterSnapshot,
    WorkspaceFrameHandshakePhase.AwaitingResumeReady,
    -> WorkspaceFrameHandshakeStepResult.Rejected(
        WorkspaceFrameHandshakeViolation.UnexpectedFrameOrder(
            phase = state.phase,
            receivedFrameType = "resync",
        ),
    )
}

private fun advanceOnSnapshotBegin(
    state: WorkspaceFrameHandshakeState,
    frame: WorkspaceFrame.SnapshotBegin,
): WorkspaceFrameHandshakeStepResult = when (state.phase) {
    WorkspaceFrameHandshakePhase.AwaitingInitialSnapshotOrResync,
    WorkspaceFrameHandshakePhase.AwaitingSnapshotBegin,
    -> WorkspaceFrameHandshakeStepResult.Accepted(
        state.copy(
            phase = WorkspaceFrameHandshakePhase.ReceivingSnapshotChunks,
            hasCommittedFirstBusinessFrame = true,
            expectedResumeCursor = null,
            confirmedCursor = null,
            inFlightSnapshot = WorkspaceInFlightSnapshot(
                snapshotId = frame.snapshotId,
                baseCursor = frame.baseCursor,
                watermark = frame.watermark,
                liveBaselineMode = frame.liveBaselineMode,
                recoveryMarkers = frame.recoveryMarkers,
            ),
        ),
    )
    WorkspaceFrameHandshakePhase.AwaitingResync,
    WorkspaceFrameHandshakePhase.ReceivingSnapshotChunks,
    WorkspaceFrameHandshakePhase.AwaitingReadyAfterSnapshot,
    WorkspaceFrameHandshakePhase.AwaitingResumeReady,
    WorkspaceFrameHandshakePhase.AwaitingResumeReadyOrResync,
    WorkspaceFrameHandshakePhase.Streaming,
    -> WorkspaceFrameHandshakeStepResult.Rejected(
        WorkspaceFrameHandshakeViolation.UnexpectedFrameOrder(
            phase = state.phase,
            receivedFrameType = "snapshot_begin",
        ),
    )
}

private fun advanceOnSnapshotChunk(
    state: WorkspaceFrameHandshakeState,
    frame: WorkspaceFrame.SnapshotChunk,
): WorkspaceFrameHandshakeStepResult {
    if (state.phase != WorkspaceFrameHandshakePhase.ReceivingSnapshotChunks) {
        return WorkspaceFrameHandshakeStepResult.Rejected(
            WorkspaceFrameHandshakeViolation.UnexpectedFrameOrder(
                phase = state.phase,
                receivedFrameType = "snapshot_chunk",
            ),
        )
    }
    val active = checkNotNull(state.inFlightSnapshot)
    if (frame.snapshotId != active.snapshotId) {
        return WorkspaceFrameHandshakeStepResult.Rejected(
            WorkspaceFrameHandshakeViolation.SnapshotIdMismatch(
                expectedSnapshotId = active.snapshotId,
                actualSnapshotId = frame.snapshotId,
            ),
        )
    }
    if (frame.index != active.nextChunkIndex) {
        return WorkspaceFrameHandshakeStepResult.Rejected(
            WorkspaceFrameHandshakeViolation.ChunkIndexConflictOrGap(
                expectedIndex = active.nextChunkIndex,
                actualIndex = frame.index,
            ),
        )
    }
    val projectedCount = active.seenActiveIds.size + frame.activeEntries.size
    val maxAllowed = state.maxActiveEntries
    if (maxAllowed != null && projectedCount > maxAllowed) {
        return WorkspaceFrameHandshakeStepResult.Rejected(
            WorkspaceFrameHandshakeViolation.ActiveSetExceedsLimit(
                count = projectedCount,
                limit = maxAllowed,
            ),
        )
    }
    for (entry in frame.activeEntries) {
        if (entry.agentId in active.seenActiveIds) {
            return WorkspaceFrameHandshakeStepResult.Rejected(
                WorkspaceFrameHandshakeViolation.DuplicateActiveEntryInSnapshot(entry.agentId),
            )
        }
    }
    val updatedSeenIds = LinkedHashSet<AgentId>(projectedCount).apply {
        addAll(active.seenActiveIds)
        for (entry in frame.activeEntries) {
            add(entry.agentId)
        }
    }
    return WorkspaceFrameHandshakeStepResult.Accepted(
        state.copy(
            inFlightSnapshot = active.copy(
                nextChunkIndex = active.nextChunkIndex + 1,
                seenActiveIds = updatedSeenIds,
            ),
        ),
    )
}

private fun advanceOnSnapshotEnd(
    state: WorkspaceFrameHandshakeState,
    frame: WorkspaceFrame.SnapshotEnd,
): WorkspaceFrameHandshakeStepResult {
    if (state.phase != WorkspaceFrameHandshakePhase.ReceivingSnapshotChunks) {
        return WorkspaceFrameHandshakeStepResult.Rejected(
            WorkspaceFrameHandshakeViolation.UnexpectedFrameOrder(
                phase = state.phase,
                receivedFrameType = "snapshot_end",
            ),
        )
    }
    val active = checkNotNull(state.inFlightSnapshot)
    if (frame.snapshotId != active.snapshotId) {
        return WorkspaceFrameHandshakeStepResult.Rejected(
            WorkspaceFrameHandshakeViolation.SnapshotIdMismatch(
                expectedSnapshotId = active.snapshotId,
                actualSnapshotId = frame.snapshotId,
            ),
        )
    }
    if (frame.baseCursor != active.baseCursor) {
        return WorkspaceFrameHandshakeStepResult.Rejected(
            WorkspaceFrameHandshakeViolation.SnapshotCursorMismatch(
                expectedBaseCursor = active.baseCursor,
                actualBaseCursor = frame.baseCursor,
            ),
        )
    }
    if (frame.watermark != active.watermark) {
        return WorkspaceFrameHandshakeStepResult.Rejected(
            WorkspaceFrameHandshakeViolation.SnapshotWatermarkMismatch(
                expectedWatermark = active.watermark,
                actualWatermark = frame.watermark,
            ),
        )
    }
    if (frame.chunkCount != active.nextChunkIndex) {
        return WorkspaceFrameHandshakeStepResult.Rejected(
            WorkspaceFrameHandshakeViolation.ChunkCountMismatch(
                expectedChunkCount = active.nextChunkIndex,
                actualChunkCount = frame.chunkCount,
            ),
        )
    }
    if (frame.activeEntryCount != active.seenActiveIds.size) {
        return WorkspaceFrameHandshakeStepResult.Rejected(
            WorkspaceFrameHandshakeViolation.ActiveEntryCountMismatch(
                expectedActiveEntryCount = active.seenActiveIds.size,
                actualActiveEntryCount = frame.activeEntryCount,
            ),
        )
    }
    return WorkspaceFrameHandshakeStepResult.Accepted(
        state.copy(phase = WorkspaceFrameHandshakePhase.AwaitingReadyAfterSnapshot),
    )
}

private fun advanceOnReady(
    state: WorkspaceFrameHandshakeState,
    frame: WorkspaceFrame.Ready,
): WorkspaceFrameHandshakeStepResult = when (state.phase) {
    WorkspaceFrameHandshakePhase.AwaitingReadyAfterSnapshot -> {
        val active = checkNotNull(state.inFlightSnapshot)
        if (frame.resumed) {
            WorkspaceFrameHandshakeStepResult.Rejected(
                WorkspaceFrameHandshakeViolation.UnexpectedReadyMode(
                    expectedResumed = false,
                    actualResumed = true,
                ),
            )
        } else if (frame.cursor != active.baseCursor) {
            WorkspaceFrameHandshakeStepResult.Rejected(
                WorkspaceFrameHandshakeViolation.ReadyCursorMismatch(
                    expectedCursor = active.baseCursor,
                    actualCursor = frame.cursor,
                ),
            )
        } else {
            WorkspaceFrameHandshakeStepResult.Accepted(
                state.copy(
                    phase = WorkspaceFrameHandshakePhase.Streaming,
                    hasCommittedFirstBusinessFrame = true,
                    expectedResumeCursor = null,
                    confirmedCursor = frame.cursor,
                    confirmedWatermark = active.watermark,
                    lastLiveBaselineMode = active.liveBaselineMode,
                    inFlightSnapshot = null,
                ),
            )
        }
    }
    WorkspaceFrameHandshakePhase.AwaitingResumeReady,
    WorkspaceFrameHandshakePhase.AwaitingResumeReadyOrResync,
    -> {
        val expected = checkNotNull(state.expectedResumeCursor)
        if (!frame.resumed) {
            WorkspaceFrameHandshakeStepResult.Rejected(
                WorkspaceFrameHandshakeViolation.UnexpectedReadyMode(
                    expectedResumed = true,
                    actualResumed = false,
                ),
            )
        } else if (frame.cursor != expected) {
            WorkspaceFrameHandshakeStepResult.Rejected(
                WorkspaceFrameHandshakeViolation.ReadyCursorMismatch(
                    expectedCursor = expected,
                    actualCursor = frame.cursor,
                ),
            )
        } else {
            WorkspaceFrameHandshakeStepResult.Accepted(
                state.copy(
                    phase = WorkspaceFrameHandshakePhase.Streaming,
                    hasCommittedFirstBusinessFrame = true,
                    expectedResumeCursor = null,
                    confirmedCursor = frame.cursor,
                    inFlightSnapshot = null,
                ),
            )
        }
    }
    WorkspaceFrameHandshakePhase.AwaitingResync,
    WorkspaceFrameHandshakePhase.AwaitingInitialSnapshotOrResync,
    WorkspaceFrameHandshakePhase.AwaitingSnapshotBegin,
    WorkspaceFrameHandshakePhase.ReceivingSnapshotChunks,
    WorkspaceFrameHandshakePhase.Streaming,
    -> WorkspaceFrameHandshakeStepResult.Rejected(
        WorkspaceFrameHandshakeViolation.UnexpectedFrameOrder(
            phase = state.phase,
            receivedFrameType = "ready",
        ),
    )
}

private fun advanceOnDelta(
    state: WorkspaceFrameHandshakeState,
    frame: WorkspaceFrame.Delta,
): WorkspaceFrameHandshakeStepResult {
    if (state.phase != WorkspaceFrameHandshakePhase.Streaming) {
        return WorkspaceFrameHandshakeStepResult.Rejected(
            WorkspaceFrameHandshakeViolation.UnexpectedFrameOrder(
                phase = state.phase,
                receivedFrameType = "delta",
            ),
        )
    }
    val expectedPrevious = checkNotNull(state.confirmedCursor)
    val continuous = frame.previousCursor == expectedPrevious &&
        frame.cursor.isImmediateSuccessorOf(expectedPrevious)
    if (!continuous) {
        return WorkspaceFrameHandshakeStepResult.Rejected(
            WorkspaceFrameHandshakeViolation.DiscontinuousDeltaCursor(
                expectedPreviousCursor = expectedPrevious,
                actualPreviousCursor = frame.previousCursor,
                actualCursor = frame.cursor,
            ),
        )
    }
    val expectedOldH = state.confirmedWatermark
    if (expectedOldH != null && frame.oldH != expectedOldH) {
        return WorkspaceFrameHandshakeStepResult.Rejected(
            WorkspaceFrameHandshakeViolation.WatermarkDiscontinuity(
                expectedOldH = expectedOldH,
                actualOldH = frame.oldH,
            ),
        )
    }
    return WorkspaceFrameHandshakeStepResult.Accepted(
        state.copy(
            confirmedCursor = frame.cursor,
            confirmedWatermark = frame.newH,
            lastLiveBaselineMode = frame.liveBaselineMode,
        ),
    )
}
