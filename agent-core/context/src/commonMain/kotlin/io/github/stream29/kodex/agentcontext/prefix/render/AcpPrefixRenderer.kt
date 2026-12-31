package io.github.stream29.kodex.agentcontext.prefix.render

import io.github.stream29.kodex.agentcontext.prefix.contract.AcpInstructions
import io.github.stream29.kodex.agentcontext.prefix.contract.AgentContextPrefix
import io.github.stream29.kodex.agentcontext.prefix.contract.KodexCliInstructions

// The host loads AGENTS.md and Skills. Keep the append stable across new, resume and load.
public actual fun AgentContextPrefix.renderAcp(): String = listOf(
    KodexCliInstructions,
    AcpInstructions,
    sessionMeta.renderIdentity(),
).joinToString("\n\n")
