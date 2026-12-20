package io.github.stream29.kodex.agentruntime.impl

import io.github.stream29.kodex.agentstate.contract.hasPendingAcpNativeAsk
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.ext.activeAcpContinuationWithIndex

/** Called after controls and tool dispatch. The caller still uses the queue's atomic idle check. */
internal suspend fun KodexAgentStorage.shouldParkForAcpNativeAsk(
    frontier: MainTrackFrontier,
    settings: KodexAgentSettings,
    beforeInputsIndex: Long?,
    explicitResume: Boolean,
): Boolean {
    if (explicitResume || beforeInputsIndex != null || settings.runner !is AgentRunnerSettings.Acp) return false
    val cursor = activeAcpContinuationWithIndex(settings, frontier)?.cursor ?: return false
    val watermark = cursor.lastDispatchedCommitIndex ?: return false
    val through = frontier.mainTrackIndex
    if (watermark !in 0L..through) return false
    if (watermark < through && countCommitsIn(
            (watermark + 1)..through, setOf(CommitType.IndexEventSteer, CommitType.WorkEvent), frontier.revertClock,
        ) != 0
    ) return false
    return hasPendingAcpNativeAsk(frontier.revertClock, cursor.externalSessionId)
}
