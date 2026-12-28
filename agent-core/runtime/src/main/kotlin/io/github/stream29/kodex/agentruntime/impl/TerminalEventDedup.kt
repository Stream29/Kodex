package io.github.stream29.kodex.agentruntime.impl

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScriptRunExitedEvent
import io.github.stream29.kodex.tool.spawnterminal.ScriptRunRef

internal fun Iterable<AgentCommit>.terminalExitCandidateRefs(): Set<ScriptRunRef> =
    mapNotNullTo(HashSet()) { (it as? StableScriptRunExitedEvent)?.terminalId }
