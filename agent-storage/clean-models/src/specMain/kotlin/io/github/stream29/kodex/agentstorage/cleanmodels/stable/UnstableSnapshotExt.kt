package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait

/**
 * Selects the earliest armed [PendingAwait] with a non-null deadline owned by [ownerAgentId],
 * breaking ties by [PendingAwait.callId]. Forks do not inherit their source Agent's arming.
 */
public fun UnstableSnapshot.earliestArmedAwait(ownerAgentId: AgentId): PendingAwait? =
    events.asSequence()
        .filterIsInstance<PendingAwait>()
        .filter { it.armedForAgentId == ownerAgentId && it.timeoutAt != null }
        .minWithOrNull(compareBy<PendingAwait> { checkNotNull(it.timeoutAt) }.thenBy { it.callId })
