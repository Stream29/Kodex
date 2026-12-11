package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.ExecutionRunnerTarget
import io.github.stream29.kodex.app.agent.contract.AgentTimelineControlRejected
import io.github.stream29.kodex.app.runtimeconfiguration.configurationRejectionMessage
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRequest
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRejection
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionResult
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import kotlinx.coroutines.flow.StateFlow
import kotlin.uuid.Uuid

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

internal fun ReconfigureAgentExecutionRequest.executionIntent(current: KodexAgentSettings): ExecutionConfigurationIntent.Target {
    val target = when (val provider = targetProviderConfig) {
        is AgentProviderConfig.Acp -> ExecutionRunnerTarget.Acp(provider.clientConfigId, provider.configOverrides)
        is AgentProviderConfig.Responses -> {
            val preferences = current.runner as? AgentRunnerSettings.Responses
                ?: AgentRunnerSettings.Responses(provider)
            ExecutionRunnerTarget.Responses(
                model = provider.model, providerId = provider.providerId,
                reasoning = preferences.reasoning.copy(effort = provider.reasoningEffort),
                serviceTier = provider.serviceTier, toolChoice = preferences.toolChoice,
                parallelToolCalls = preferences.parallelToolCalls, include = preferences.include, text = preferences.text,
                promptCacheKey = preferences.promptCacheKey,
            )
        }
    }
    return ExecutionConfigurationIntent.Target(targetCwd, target)
}

internal suspend fun BuiltInSessionCore.switchExecution(
    agentId: AgentId,
    intent: ExecutionConfigurationIntent,
    expectedEpoch: RevertClock,
    acpOptions: StateFlow<List<AcpConfigOption>>,
): ReconfigureAgentExecutionResult {
    val commandId = Uuid.random().toString()
    val optionsBefore = acpOptions.value
    var applied: ReconfigureAgentExecutionResult.Updated? = null
    return try {
        observeCommand(commandId, { before ->
            if (before.revertClock != expectedEpoch) throw RevertClockMismatchException(expectedEpoch, before.revertClock)
            runtime.switchLlm(agentId, TurnControlRequests.SwitchLlm(commandId, expectedEpoch, intent))
        }, extraObservation = if (intent is ExecutionConfigurationIntent.Patch.AcpOption) acpOptions else null) { before, now, _ ->
            if (now.headIndex > before.headIndex) {
                val range = (before.headIndex + 1)..now.headIndex
                val row = storage.getLastCommitsIn(range, AgentCommitType.SettingsTypes, 1, now.revertClock).lastOrNull()
                val observed = row?.commit as? KodexAgentSettings
                if (observed != null && observed.matchesExecution(intent)) {
                    applied = ReconfigureAgentExecutionResult.Updated(
                        row.index, observed.cwd, observed.runner,
                        storage.countCommitsIn(range, AgentCommitType.CompactionCheckpointTypes, now.revertClock) > 0,
                    )
                    return@observeCommand true
                }
            }
            if (intent is ExecutionConfigurationIntent.Patch.AcpOption &&
                acpOptions.value != optionsBefore &&
                acpOptions.value.any { it.id == intent.id && it.currentValue == intent.value }
            ) {
                val observed = settings.value
                applied = ReconfigureAgentExecutionResult.Updated(now.headIndex, observed.cwd, observed.runner)
                true
            } else false
        }
        checkNotNull(applied)
    } catch (mismatch: RevertClockMismatchException) {
        ReconfigureAgentExecutionResult.Rejected(
            ReconfigureAgentExecutionRejection.BaselineMismatch,
            mismatch.message,
        )
    } catch (rejection: AgentTimelineControlRejected) {
        val reason = when (rejection.error.code) {
            "StaleEpoch", "FrontierChanged" -> ReconfigureAgentExecutionRejection.BaselineMismatch
            else -> ReconfigureAgentExecutionRejection.entries.firstOrNull {
                it.name.equals(rejection.error.code, ignoreCase = true)
            } ?: throw IllegalStateException(rejection.error.configurationRejectionMessage(), rejection)
        }
        ReconfigureAgentExecutionResult.Rejected(
            reason,
            rejection.error.message.takeIf(String::isNotBlank),
        )
    }
}

private fun KodexAgentSettings.matchesExecution(intent: ExecutionConfigurationIntent): Boolean {
    val responses = runner as? AgentRunnerSettings.Responses
    val acp = runner as? AgentRunnerSettings.Acp
    return when (intent) {
        is ExecutionConfigurationIntent.Target -> cwd == intent.cwd && when (val target = intent.runner) {
            is ExecutionRunnerTarget.Acp -> acp?.providerConfig == AgentProviderConfig.Acp(target.clientConfigId, target.configOverrides)
            is ExecutionRunnerTarget.Responses -> responses != null &&
                responses.providerConfig.model == target.model &&
                (target.providerId == null || responses.providerConfig.providerId == target.providerId) &&
                responses.reasoning == target.reasoning && responses.providerConfig.serviceTier == target.serviceTier &&
                responses.toolChoice == target.toolChoice && responses.parallelToolCalls == target.parallelToolCalls &&
                responses.include == target.include && responses.text == target.text &&
                responses.promptCacheKey == target.promptCacheKey
        }
        is ExecutionConfigurationIntent.Patch.Model -> responses?.providerConfig?.model == intent.value
        is ExecutionConfigurationIntent.Patch.ReasoningOptions -> responses?.reasoning == intent.value
        is ExecutionConfigurationIntent.Patch.Tier -> responses?.providerConfig?.serviceTier == intent.value
        is ExecutionConfigurationIntent.Patch.AcpOption -> acp != null && acp.providerConfig.configOverrides[intent.id] == intent.value
        else -> error("Unsupported Agent/Session execution patch: $intent")
    }
}
