package io.github.stream29.kodex.agentstate.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwaitRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier

internal actual suspend fun clearPendingUsingLegacy(
    storage: KodexAgentStorage,
    frontier: MainTrackFrontier,
    includeAwaits: Boolean,
    shouldClear: (PendingRecord) -> Boolean,
    clearAllEligible: suspend () -> Int,
): Int {
    val pending = (storage.getLastCommitsIn(
        0..frontier.mainTrackIndex, AgentCommitType.UnstableTypes, limit = 1,
        expectedRevertClock = frontier.revertClock,
    ).lastOrNull()?.commit as? UnstableSnapshot)?.events.orEmpty()
    val eligible = pending.filter { includeAwaits || it !is PendingAwaitRecord }
    val matching = eligible.count(shouldClear)
    if (matching == 0) return frontier.mainTrackIndex
    check(matching == eligible.size) { "Partial pending cleanup requires a filtering provider." }
    return clearAllEligible()
}
