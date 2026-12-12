package io.github.stream29.kodex.agentstate.test

import io.github.stream29.kodex.agentcontext.contract.AgentContextSettings
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.io.files.Path

/** Fixed application context for tests that do not exercise context discovery. */
public val TestAgentContextSettings: StateFlow<AgentContextSettings> =
    MutableStateFlow(
        object : AgentContextSettings {
            override val agentsHome: Path = Path(".")
            override val kodexHome: Path = Path(".")
            override val codexHome: Path = Path(".")
            override val sources: AgentContextSourceSettings = AgentContextSourceSettings()
        },
    )
