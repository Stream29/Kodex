package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ControlRejection
import io.github.stream29.kodex.agentturn.contract.ControlResult
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRejection
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionResult
import kotlinx.coroutines.delay

internal fun KodexAgentSettings.singleResponsesPatch(
    targetCwd: AgentCwd,
    target: AgentProviderConfig,
    allowModelPatch: Boolean,
): ExecutionConfigurationIntent.Patch? {
    val responses = runner as? AgentRunnerSettings.Responses ?: return null
    val current = responses.providerConfig
    if (target !is AgentProviderConfig.Responses || targetCwd != cwd || target.providerId != current.providerId) return null
    return when {
        target == current -> null
        allowModelPatch && target == current.copy(model = target.model) ->
            ExecutionConfigurationIntent.Patch.Model(target.model)
        target == current.copy(reasoningEffort = target.reasoningEffort) ->
            ExecutionConfigurationIntent.Patch.ReasoningOptions(responses.reasoning.copy(effort = target.reasoningEffort))
        target == current.copy(serviceTier = target.serviceTier) ->
            ExecutionConfigurationIntent.Patch.Tier(target.serviceTier)
        else -> null
    }
}

internal suspend fun awaitExecutionControl(
    command: TurnControl.ReconfigureExecution,
    submit: suspend (TurnControl.ReconfigureExecution) -> ControlAdmission,
    read: suspend (String) -> ControlResult?,
): ControlResult {
    val admission = try {
        submit(command)
    } catch (failure: BusinessCallException) {
        if (failure.failure !is BusinessCallFailure.Unconfirmed) throw failure
        // Never resubmit after losing the admission receipt. Check that exact command first.
        return read(command.commandId) ?: throw failure
    }
    when (admission) {
        is ControlAdmission.AlreadySettled -> return admission.result
        ControlAdmission.PayloadConflict -> error("Execution control command identity conflict.")
        ControlAdmission.Accepted -> Unit
    }
    // Live ACP application does not have to enter the control queue; read the durable result.
    while (true) {
        read(command.commandId)?.let { return it }
        delay(250)
    }
}

internal suspend fun ControlResult.toExecutionResult(
    settingsAt: suspend (Int) -> KodexAgentSettings,
): ReconfigureAgentExecutionResult = when (this) {
    is ControlResult.Applied -> {
        val settings = settingsAt(commitIndex)
        ReconfigureAgentExecutionResult.Updated(commitIndex, settings.cwd, settings.runner, executionCompacted == true)
    }
    is ControlResult.Rejected -> {
        val legacyReason = detail?.substringBefore(':')?.let { name ->
            ReconfigureAgentExecutionRejection.entries.firstOrNull { it.name == name }
        }
        ReconfigureAgentExecutionResult.Rejected(
            legacyReason ?: when (reason) {
                ControlRejection.StaleEpoch -> ReconfigureAgentExecutionRejection.BaselineMismatch
                ControlRejection.InvalidPayload -> ReconfigureAgentExecutionRejection.InvalidPath
                ControlRejection.Unsupported, ControlRejection.ExecutionFailed -> ReconfigureAgentExecutionRejection.Unsupported
                ControlRejection.PreconditionFailed -> ReconfigureAgentExecutionRejection.AgentBusy
            },
            if (legacyReason == null) detail else detail?.substringAfter(':', "")?.takeIf(String::isNotBlank),
        )
    }
    ControlResult.Cancelled -> ReconfigureAgentExecutionResult.Rejected(
        ReconfigureAgentExecutionRejection.AgentBusy, "Execution reconfiguration was cancelled.",
    )
    is ControlResult.OutcomeUnknown -> error(detail ?: "Execution reconfiguration outcome is unknown.")
}
