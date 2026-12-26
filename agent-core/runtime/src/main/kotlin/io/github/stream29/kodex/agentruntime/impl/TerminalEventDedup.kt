package io.github.stream29.kodex.agentruntime.impl

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef

internal fun Iterable<AgentCommit>.terminalExitCandidateRefs(): Set<EnvironmentTerminalRef> =
    mapNotNullTo(HashSet()) { (it as? StableTerminalExitedEvent)?.terminalId }
