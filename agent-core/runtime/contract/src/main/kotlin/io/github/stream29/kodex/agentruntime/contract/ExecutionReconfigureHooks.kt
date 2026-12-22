package io.github.stream29.kodex.agentruntime.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstate.contract.ResponsesExplicitFields
import io.github.stream29.kodex.agentstate.contract.ProviderUnavailableException
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRejection
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Continuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent

/** Host-side validation and resource lifecycle for a reconfiguration at an owned Turn safe point. */
public interface ExecutionReconfigureHooks {
    /** Resolve a sparse entry from ACP when there is no Responses binding to inherit. */
    public suspend fun resolveResponsesEntry(
        patch: ExecutionConfigurationIntent.RunnerPatch.ResponsesPatch,
    ): AgentProviderConfig.Responses? = null

    /**
     * Validates and normalizes the resolved target without writing Agent history or mutating live
     * ACP sessions. [previous] and [continuation] come from the same durable frontier. For a
     * changed workspace, validate the directory on the target daemon and fence its connection
     * generation under the admission lock through the commit. For ACP, verify the client binding
     * belongs to the target environment.
     *
     * Live bridge option reconciliation belongs to [reconcileBeforeCommit], which runs only after
     * target normalization, pending settlement preparation, and replay validation succeed.
     */
    public suspend fun validateAndNormalize(
        agentId: AgentId,
        previous: KodexAgentSettings,
        targetCwd: AgentCwd,
        targetConfig: AgentProviderConfig,
        continuation: Continuation?,
        explicit: ResponsesExplicitFields,
        responsesOptions: AgentRunnerSettings.Responses?,
        acpOptions: AgentRunnerSettings.Acp? = null,
    ): Validation

    /**
     * Reconciles live execution bindings (such as active ACP session config options) after target
     * normalization and replay validation have passed, immediately before the single fenced
     * storage commit. Returns [ReconcileResult.Ready] with an optional compensation action run in
     * `NonCancellable` if the storage commit fails, is cancelled, or has an unknown outcome.
     */
    public suspend fun reconcileBeforeCommit(
        agentId: AgentId,
        previous: KodexAgentSettings,
        target: KodexAgentSettings,
        continuation: Continuation?,
        continuationReused: Boolean,
    ): ReconcileResult = ReconcileResult.Ready()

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

    /**
     * Called after a revert commits in `NonCancellable` when the Agent's workspace environment
     * changed. Revokes terminal credentials at or below the durable floor without killing remote
     * terminal processes.
     */
    public suspend fun onEnvironmentReverted(agentId: AgentId) {}

    public sealed interface Validation {
        public data class Accepted(
            public val normalizedCwd: AgentCwd,
            public val normalizedConfig: AgentProviderConfig,
            public val normalizedResponsesOptions: AgentRunnerSettings.Responses? = null,
            public val normalizedAcpOptions: AgentRunnerSettings.Acp? = null,
            /**
             * Releases the host admission guard. If non-null, the caller must invoke this exactly
             * once in `finally` after the commit attempt or on any earlier exit. Must not throw.
             */
            public val releaseGuard: (() -> Unit)? = null,
        ) : Validation

        public data class Rejected(
            public val reason: SwitchLlmRejection,
            public val detail: String,
            public val providerUnavailable: ProviderUnavailableException? = null,
        ) : Validation
    }

    public sealed interface ReconcileResult {
        public data class Ready(
            public val onCommitFailed: (suspend (commitOutcomeUnknown: Boolean) -> Unit)? = null,
        ) : ReconcileResult

        public data class Rejected(
            public val reason: SwitchLlmRejection,
            public val detail: String,
        ) : ReconcileResult
    }

    /** Pass-through for runtimes and tests without live host resources. */
    public data object NoOp : ExecutionReconfigureHooks {
        override suspend fun validateAndNormalize(
            agentId: AgentId,
            previous: KodexAgentSettings,
            targetCwd: AgentCwd,
            targetConfig: AgentProviderConfig,
            continuation: Continuation?,
            explicit: ResponsesExplicitFields,
            responsesOptions: AgentRunnerSettings.Responses?,
            acpOptions: AgentRunnerSettings.Acp?,
        ): Validation = Validation.Accepted(targetCwd, targetConfig, responsesOptions, acpOptions)
    }
}
