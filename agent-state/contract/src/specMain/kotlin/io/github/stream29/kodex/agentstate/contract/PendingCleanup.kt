package io.github.stream29.kodex.agentstate.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier

internal expect suspend fun clearPendingUsingLegacy(
    storage: KodexAgentStorage,
    frontier: MainTrackFrontier,
    includeAwaits: Boolean,
    shouldClear: (PendingRecord) -> Boolean,
    clearAllEligible: suspend () -> Int,
): Int
