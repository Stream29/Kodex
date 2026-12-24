package io.github.stream29.kodex.provider.llm

import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier

internal suspend fun KodexAgentStorage.assessSamplingRecovery(
    frontier: MainTrackFrontier,
    mutability: RemoteEffectMutability,
    maxRetries: Int,
): SamplingRecoveryDecision = samplingEvidenceAt(frontier, contentHeadAt(frontier)).decide(mutability, maxRetries)
