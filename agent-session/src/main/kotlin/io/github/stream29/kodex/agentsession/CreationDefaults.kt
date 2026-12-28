package io.github.stream29.kodex.agentsession

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.rpc.models.SessionSpawnRejection

/** Evaluated effective default workspace used only when neither an explicit cwd nor a source exists. */
public sealed interface CreationDefaultWorkspace {
    public data object Unset : CreationDefaultWorkspace
    public data object Unavailable : CreationDefaultWorkspace
    public data class Available(public val cwd: AgentCwd) : CreationDefaultWorkspace
}

/** Evaluated effective default runner used only when neither an explicit config nor a source exists. */
public sealed interface CreationDefaultRunner {
    public data object Unset : CreationDefaultRunner
    public data class Available(public val config: LlmConfig) : CreationDefaultRunner
    public data class Unavailable(public val reason: SessionSpawnRejection) : CreationDefaultRunner
}

/** One creation-time read of the effective default workspace and runner. */
public data class CreationDefaults(
    public val defaultWorkspace: CreationDefaultWorkspace,
    public val defaultRunner: CreationDefaultRunner,
)
