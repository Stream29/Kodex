package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent.RunnerPatch
import io.github.stream29.kodex.agentturn.contract.ExecutionRunnerTarget
import io.github.stream29.kodex.agentturn.contract.ExecutionWorkspace
import io.github.stream29.kodex.agentturn.contract.runnerChangeOrNull
import io.github.stream29.kodex.agentturn.contract.workspaceOrNull
import io.github.stream29.kodex.frontend.component.agent.contract.AgentCommandSettlement
import io.github.stream29.kodex.frontend.component.agent.contract.AgentTimelineControlRejected
import io.github.stream29.kodex.app.runtimeconfiguration.configurationRejectionMessage
import io.github.stream29.kodex.app.settings.contract.supportsSessionLimit
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRequest
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRejection
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionResult
import io.github.stream29.kodex.rpc.models.TurnControlRequests

internal fun KodexAgentSettings.singleResponsesPatch(
    targetCwd: AgentCwd,
    target: AgentProviderConfig,
    allowModelPatch: Boolean,
): RunnerPatch.ResponsesPatch? {
    val responses = runner as? AgentRunnerSettings.Responses ?: return null
    val current = responses.providerConfig
    if (target !is AgentProviderConfig.Responses || targetCwd != cwd || target.providerId != current.providerId) return null
    return when {
        target == current -> null
        allowModelPatch && target == current.copy(model = target.model) ->
            RunnerPatch.ResponsesPatch(model = target.model)
        target == current.copy(reasoningEffort = target.reasoningEffort) ->
            RunnerPatch.ResponsesPatch(reasoningEffort = target.reasoningEffort)
        target == current.copy(serviceTier = target.serviceTier) ->
            RunnerPatch.ResponsesPatch(serviceTier = target.serviceTier)
        else -> null
    }
}

internal fun ReconfigureAgentExecutionRequest.executionIntent(current: KodexAgentSettings): ExecutionConfigurationIntent.Target =
    current.executionTarget(targetCwd, targetProviderConfig)

internal fun KodexAgentSettings.executionTarget(cwd: AgentCwd?, provider: AgentProviderConfig): ExecutionConfigurationIntent.Target {
    val target = when (provider) {
        is AgentProviderConfig.Acp -> ExecutionRunnerTarget.Acp(provider.clientConfigId, provider.configOverrides)
        is AgentProviderConfig.Gemini -> ExecutionRunnerTarget.Gemini(provider.providerId, provider.model, provider.reasoningEffort)
        is AgentProviderConfig.Responses -> {
            val preferences = (runner as? AgentRunnerSettings.Responses)?.takeIf {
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
    return ExecutionConfigurationIntent.Target(cwd?.let(::ExecutionWorkspace), target)
}

internal suspend fun BuiltInSessionCore.switchExecution(
    agentId: AgentId,
    intent: ExecutionConfigurationIntent,
    expectedEpoch: RevertClock,
    resume: Boolean,
    validateEnvironmentDirectory: suspend (String, DirectoryQuery) -> DirectoryValidationResult,
): ReconfigureAgentExecutionResult {
    var optionsBefore = acpConfigOptions.value
    // A live value can confirm a single set, but not the removal of a persisted override.
    val liveOption = (intent as? RunnerPatch.AcpOptions)?.overrides?.entries?.singleOrNull()?.takeIf { it.value != null }
    return try {
        observeCommand<ReconfigureAgentExecutionResult.Updated>({ commandId, before ->
            if (before.revertClock != expectedEpoch) throw RevertClockMismatchException(expectedEpoch, before.revertClock)
            optionsBefore = acpConfigOptions.value
            runtime.switchLlm(agentId, TurnControlRequests.SwitchLlm(commandId, expectedEpoch, intent, resume))
        }) { obs ->
            if (obs.head.revertClock != obs.before.revertClock) {
                return@observeCommand AgentCommandSettlement.Unknown
            }
            val view = obs.publishedCore?.takeIf { it.head.revertClock == obs.before.revertClock }?.core
                ?: return@observeCommand AgentCommandSettlement.Pending
            val observed = view.settings
            if (view.settingsCommitIndex > obs.before.headIndex &&
                observed.matchesExecution(intent, validateEnvironmentDirectory, view.previousSettingsCwd)
            ) {
                return@observeCommand AgentCommandSettlement.Settled(
                    ReconfigureAgentExecutionResult.Updated(
                        view.settingsCommitIndex, observed.cwd, observed.runner,
                        view.lastCompactionIndex?.let { it > obs.before.headIndex } == true,
                    ),
                )
            }
            if (liveOption != null && view.acpConfigOptions != optionsBefore &&
                view.acpConfigOptions.any { it.id == liveOption.key && it.currentValue == liveOption.value }
            ) {
                AgentCommandSettlement.Settled(
                    ReconfigureAgentExecutionResult.Updated(obs.head.headIndex, observed.cwd, observed.runner),
                )
            } else {
                AgentCommandSettlement.Pending
            }
        }
    } catch (mismatch: RevertClockMismatchException) {
        ReconfigureAgentExecutionResult.Rejected(
            ReconfigureAgentExecutionRejection.BaselineMismatch,
            mismatch.message,
        )
    } catch (rejection: AgentTimelineControlRejected) {
        val detail = "${rejection.error.configurationRejectionMessage()} (Command ${rejection.error.commandId})"
        val reason = when (rejection.error.code) {
            "StaleEpoch", "FrontierChanged" -> ReconfigureAgentExecutionRejection.BaselineMismatch
            "TargetUnavailable" -> throw IllegalStateException(detail, rejection)
            else -> ReconfigureAgentExecutionRejection.entries.firstOrNull {
                it.name.equals(rejection.error.code, ignoreCase = true)
            } ?: throw IllegalStateException(detail, rejection)
        }
        ReconfigureAgentExecutionResult.Rejected(reason, detail)
    }
}

private suspend fun KodexAgentSettings.matchesExecution(
    intent: ExecutionConfigurationIntent,
    validateEnvironmentDirectory: suspend (String, DirectoryQuery) -> DirectoryValidationResult,
    previousCwd: AgentCwd?,
): Boolean {
    if (intent is ExecutionConfigurationIntent.AutoCompactionTokenLimit) {
        return runner.supportsSessionLimit() && autoCompactionTokenLimit == intent.limit
    }
    val responses = runner as? AgentRunnerSettings.Responses
    val acp = runner as? AgentRunnerSettings.Acp
    val gemini = runner as? AgentRunnerSettings.Gemini
    fun matchesRunner(target: ExecutionRunnerTarget): Boolean = when (target) {
        is ExecutionRunnerTarget.Acp -> acp?.providerConfig == AgentProviderConfig.Acp(target.clientConfigId, target.configOverrides)
        is ExecutionRunnerTarget.Gemini -> gemini?.providerConfig == AgentProviderConfig.Gemini(target.providerId, target.model, target.reasoningEffort)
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
            target.path, base.path.takeIf { base.environmentId == target.environmentId }.orEmpty(),
        )
        val result = try {
            validateEnvironmentDirectory(target.environmentId, query)
        } catch (_: BusinessCallException) {
            return false
        }
        return (result as? DirectoryValidationResult.Directory)?.path == cwd.path
    }
    val change = intent.runnerChangeOrNull()
    val runnerMatches = when (change) {
        null -> true
        is ExecutionRunnerTarget -> matchesRunner(change)
        is RunnerPatch.ResponsesPatch -> responses != null && change.applyTo(responses) == responses
        is RunnerPatch.GeminiPatch -> gemini != null && change.applyTo(gemini) == gemini
        is RunnerPatch.AcpOptions -> acp != null &&
            change.overrides.all { (id, value) -> acp.providerConfig.configOverrides[id] == value } &&
            ("model" !in change.overrides || acp.frozenDefaultModel == null)
    }
    if (!runnerMatches) return false
    val workspace = intent.workspaceOrNull() ?: return true
    val environmentId = workspace.environmentId ?: previousCwd?.environmentId ?: return false
    if (acp != null && change !is ExecutionRunnerTarget.Acp && previousCwd?.environmentId != environmentId) return false
    if (workspace.path.isBlank()) return false
    val target = AgentCwd(environmentId, workspace.path)
    return cwd == target || previousCwd?.let { matchesDirectory(target, it) } == true
}
