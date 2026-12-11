package io.github.stream29.kodex.agentruntime.contract

import io.github.stream29.kodex.agentstate.contract.SwitchLlmRejection
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings

/** Host-side validation and resource lifecycle for a reconfiguration at an owned Turn safe point. */
public interface ExecutionReconfigureHooks {
    /**
     * Validates the resolved target without writing Agent history. [previous] and [continuation]
     * come from the same durable frontier. For a changed workspace, validate the directory on the
     * target daemon and fence its connection generation under the admission lock through the
     * commit. For ACP, verify the client binding belongs to the target environment and reconcile
     * changed options on the matching live session only when its continuation can be reused.
     *
     * The caller owns the fenced history commit; this hook is not a side-effect-free CLI preflight.
     */
    public suspend fun validateAndNormalize(
        agentId: AgentId,
        previous: KodexAgentSettings,
        targetCwd: AgentCwd,
        targetConfig: AgentProviderConfig,
        continuation: ContinuationCursor?,
    ): Validation

    /**
     * Called after a successful commit in `NonCancellable`, with any admission guard released.
     * Retire the Agent's terminals in the previous environment if it changed, and retire the
     * previous ACP bridge if [continuationReused] is false.
     */
    public suspend fun onReconfigured(
        agentId: AgentId,
        previous: KodexAgentSettings,
        applied: KodexAgentSettings,
        continuationReused: Boolean,
    ) {}

    public sealed interface Validation {
        public data class Accepted(
            public val normalizedCwd: AgentCwd,
            public val normalizedConfig: AgentProviderConfig,
            /**
             * Releases the host admission guard. If non-null, the caller must invoke this exactly
             * once in `finally` after the commit attempt or on any earlier exit. Must not throw.
             */
            public val releaseGuard: (() -> Unit)? = null,
        ) : Validation

        public data class Rejected(
            public val reason: SwitchLlmRejection,
            public val detail: String,
        ) : Validation
    }

    /** Pass-through for runtimes and tests without live host resources. */
    public data object NoOp : ExecutionReconfigureHooks {
        override suspend fun validateAndNormalize(
            agentId: AgentId,
            previous: KodexAgentSettings,
            targetCwd: AgentCwd,
            targetConfig: AgentProviderConfig,
            continuation: ContinuationCursor?,
        ): Validation = Validation.Accepted(targetCwd, targetConfig)
    }
}
