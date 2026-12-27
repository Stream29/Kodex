package io.github.stream29.kodex.acp.contract

import kotlinx.serialization.Serializable

/**
 * Pre-commit facts for one attached prompt. The attachment supplies client, cwd and E.
 * The target is a dispatch cursor (empty wait set), never a handover or legacy cursor.
 */
@Serializable
public data class AcpPromptCommitIntent(
    public val revertClock: Long,
    public val turnClock: Long,
    public val mainTrackIndex: Long,
    public val lastDispatchedCommitIndex: Long,
    public val rollbackTargetWatermark: Long,
) {
    init {
        require(revertClock >= 0 && turnClock >= 0 && mainTrackIndex >= 0)
        require(lastDispatchedCommitIndex in 0..mainTrackIndex)
        require(rollbackTargetWatermark in 0..lastDispatchedCommitIndex)
    }
}

/** Actual C, supplied by the writer after commit or an unambiguous readback, not predicted from the frontier. */
@Serializable
public data class AcpPromptCommit(
    public val intent: AcpPromptCommitIntent,
    public val commitIndex: Long,
    public val partIndex: Int,
) {
    init {
        require(commitIndex > intent.mainTrackIndex && partIndex == 0)
    }
}
