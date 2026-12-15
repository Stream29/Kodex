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
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent.Patch
import io.github.stream29.kodex.agentturn.contract.ExecutionRunnerTarget
import io.github.stream29.kodex.app.agent.contract.AgentTimelineControlRejected
import io.github.stream29.kodex.app.runtimeconfiguration.configurationRejectionMessage
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRequest
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRejection
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionResult
import io.github.stream29.kodex.rpc.models.TurnControlRequests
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
            val preferences = (current.runner as? AgentRunnerSettings.Responses)?.takeIf {
                it.providerConfig.providerId == provider.providerId && it.providerConfig.model == provider.model
            } ?: AgentRunnerSettings.Responses(provider)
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
    validateDirectory: suspend (DirectoryQuery) -> DirectoryValidationResult,
): ReconfigureAgentExecutionResult {
    val commandId = Uuid.random().toString()
    val optionsBefore = acpConfigOptions.value
    // A live value can confirm a single set, but not the removal of a persisted override.
    val liveOption = (intent as? Patch.AcpOption)?.takeIf { it.value != null }
    var applied: ReconfigureAgentExecutionResult.Updated? = null
    return try {
        observeCommand(commandId, { before ->
            if (before.revertClock != expectedEpoch) throw RevertClockMismatchException(expectedEpoch, before.revertClock)
            runtime.switchLlm(agentId, TurnControlRequests.SwitchLlm(commandId, expectedEpoch, intent))
        }, extraObservation = acpConfigOptions.takeIf { liveOption != null }) { before, now, _ ->
            if (now.headIndex > before.headIndex) {
                val range = (before.headIndex + 1)..now.headIndex
                val row = storage.getLastCommitsIn(range, AgentCommitType.SettingsTypes, 1, now.revertClock).lastOrNull()
                val observed = row?.commit as? KodexAgentSettings
                val matches = observed?.matchesExecution(intent, validateDirectory) {
                    (storage.getLastCommitsIn(
                        0 until row.index, AgentCommitType.SettingsTypes, 1, now.revertClock,
                    ).lastOrNull()?.commit as? KodexAgentSettings)?.cwd
                }
                if (observed != null && matches == true) {
                    applied = ReconfigureAgentExecutionResult.Updated(
                        row.index, observed.cwd, observed.runner,
                        storage.countCommitsIn(range, AgentCommitType.CompactionCheckpointTypes, now.revertClock) > 0,
                    )
                    return@observeCommand true
                }
            }
            if (liveOption != null && acpConfigOptions.value != optionsBefore &&
                acpConfigOptions.value.any { it.id == liveOption.id && it.currentValue == liveOption.value }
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
            "${rejection.error.configurationRejectionMessage()} (Command ${rejection.error.commandId})",
        )
    }
}

internal fun ExecutionConfigurationIntent.acpOverrideChanges(): Map<String, String?>? = when (this) {
    is Patch.AcpOption -> mapOf(id to value)
    is Patch.AcpOptions -> overrides
    else -> null
}

private suspend fun KodexAgentSettings.matchesExecution(
    intent: ExecutionConfigurationIntent,
    validateDirectory: suspend (DirectoryQuery) -> DirectoryValidationResult,
    previousCwd: suspend () -> AgentCwd?,
): Boolean {
    val responses = runner as? AgentRunnerSettings.Responses
    val acp = runner as? AgentRunnerSettings.Acp
    fun matchesRunner(target: ExecutionRunnerTarget): Boolean = when (target) {
        is ExecutionRunnerTarget.Acp -> acp?.providerConfig == AgentProviderConfig.Acp(target.clientConfigId, target.configOverrides)
        is ExecutionRunnerTarget.Responses -> responses != null &&
            responses.providerConfig.model == target.model &&
            (target.providerId == null || responses.providerConfig.providerId == target.providerId) &&
            responses.reasoning == target.reasoning && responses.providerConfig.serviceTier == target.serviceTier &&
            responses.toolChoice == target.toolChoice && responses.parallelToolCalls == target.parallelToolCalls &&
            responses.include == target.include && responses.text == target.text &&
            responses.promptCacheKey == target.promptCacheKey
    }
    suspend fun matchesDirectory(target: AgentCwd, base: AgentCwd): Boolean {
        if (cwd.environmentId != target.environmentId) return false
        if (cwd.path == target.path) return true
        // The daemon, not the frontend OS, resolves relative paths, ~, and symlinks.
        val query = DirectoryQuery(
            target.path, base.path.takeIf { base.environmentId == target.environmentId }.orEmpty(), target.environmentId,
        )
        val result = try {
            validateDirectory(query)
        } catch (_: BusinessCallException) {
            return false
        }
        return (result as? DirectoryValidationResult.Directory)?.path == cwd.path
    }
    return when (intent) {
        is ExecutionConfigurationIntent.Target -> matchesRunner(intent.runner) &&
            (cwd == intent.cwd || previousCwd()?.let { matchesDirectory(intent.cwd, it) } == true)
        is Patch.WorkingDirectory -> {
            val base = previousCwd() ?: return false
            matchesDirectory(base.copy(path = intent.value), base)
        }
        is Patch.Workspace -> {
            val base = previousCwd() ?: return false
            (acp == null || base.environmentId == intent.cwd.environmentId) && matchesDirectory(intent.cwd, base)
        }
        is Patch.Runner -> matchesRunner(intent.value)
        is Patch.Responses -> {
            val selected = responses?.providerConfig ?: return false
            val requestedCwd = intent.cwd
            (intent.providerId == null || selected.providerId == intent.providerId) &&
                (intent.model == null || selected.model == intent.model) &&
                (intent.reasoningEffort == null || selected.reasoningEffort == intent.reasoningEffort) &&
                (intent.serviceTier == null || selected.serviceTier == intent.serviceTier) &&
                (requestedCwd == null || cwd == requestedCwd || previousCwd()?.let { matchesDirectory(requestedCwd, it) } == true)
        }
        is Patch.Model -> responses?.providerConfig?.model == intent.value
        is Patch.Provider -> responses != null && (intent.value == null || responses.providerConfig.providerId == intent.value)
        is Patch.ReasoningOptions -> responses?.reasoning == intent.value
        is Patch.Tier -> responses?.providerConfig?.serviceTier == intent.value
        is Patch.Tools -> responses?.toolChoice == intent.value
        is Patch.ParallelToolCalls -> responses?.parallelToolCalls == intent.value
        is Patch.Includes -> responses?.include == intent.value
        is Patch.Text -> responses?.text == intent.value
        is Patch.PromptCacheKey -> responses != null && responses.promptCacheKey == intent.value
        is Patch.AcpOption, is Patch.AcpOptions -> acp != null && intent.acpOverrideChanges().orEmpty().all { (id, value) ->
            acp.providerConfig.configOverrides[id] == value
        }
    }
}
