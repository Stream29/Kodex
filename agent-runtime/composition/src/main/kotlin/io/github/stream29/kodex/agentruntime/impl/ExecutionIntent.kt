package io.github.stream29.kodex.agentruntime.impl

import io.github.stream29.kodex.agentstate.contract.ResponsesExecutionOptions
import io.github.stream29.kodex.agentstate.contract.ResponsesExplicitFields
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRejection
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRequest
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent.Patch
import io.github.stream29.kodex.agentturn.contract.ExecutionRunnerTarget

/** Resolve patches against the settings at dequeue, not the producer's cached settings. */
internal fun KodexAgentSettings.resolveIntent(
    intent: ExecutionConfigurationIntent,
    epoch: RevertClock,
    defaultProviderId: String?,
    responsesEntry: AgentProviderConfig.Responses? = null,
): SwitchLlmRequest? {
    val responses = runner as? AgentRunnerSettings.Responses
    val acp = runner as? AgentRunnerSettings.Acp
    val providerId = responses?.providerConfig?.providerId ?: defaultProviderId
    val next = when (intent) {
        is ExecutionConfigurationIntent.Target -> intent.runner.bind(providerId)
        is Patch.Runner -> intent.value.bind(providerId)
        is Patch.Responses -> {
            val base = responses ?: responsesEntry?.let { AgentRunnerSettings.Responses(it) } ?: return null
            val config = base.providerConfig
            base.copy(providerConfig = config.copy(
                providerId = intent.providerId ?: config.providerId,
                model = intent.model ?: config.model,
                reasoningEffort = intent.reasoningEffort ?: config.reasoningEffort,
                serviceTier = intent.serviceTier ?: config.serviceTier,
            ))
        }
        is Patch.Model -> responses?.copy(providerConfig = responses.providerConfig.copy(model = intent.value))
        is Patch.Provider -> responses?.let {
            intent.value?.takeIf(String::isNotBlank)?.let { id -> it.copy(providerConfig = it.providerConfig.copy(providerId = id)) }
                ?: it.takeIf { intent.value == null }
        }
        is Patch.ReasoningOptions -> responses?.copy(
            providerConfig = responses.providerConfig.copy(reasoningEffort = intent.value.effort),
            reasoningSummary = intent.value.summary,
            reasoningContext = intent.value.context,
        )
        is Patch.Tier -> responses?.copy(providerConfig = responses.providerConfig.copy(serviceTier = intent.value))
        is Patch.Tools -> responses?.copy(toolChoice = intent.value)
        is Patch.ParallelToolCalls -> responses?.copy(parallelToolCalls = intent.value)
        is Patch.Includes -> responses?.copy(include = intent.value)
        is Patch.Text -> responses?.copy(text = intent.value)
        is Patch.PromptCacheKey -> responses?.copy(promptCacheKey = intent.value)
        is Patch.AcpOption -> acp?.applyOverrides(mapOf(intent.id to intent.value))
        is Patch.AcpOptions -> acp?.applyOverrides(intent.overrides)
        is Patch.Workspace, is Patch.WorkingDirectory -> runner
    } ?: return null
    val targetCwd = when (intent) {
        is ExecutionConfigurationIntent.Target -> intent.cwd
        is Patch.Workspace, is Patch.Responses -> {
            val workspace = if (intent is Patch.Workspace) intent.cwd else (intent as Patch.Responses).cwd ?: cwd
            if (workspace.environmentId == cwd.environmentId) {
                cwd.withResolvedPath(workspace.path)
            } else {
                if (next is AgentRunnerSettings.Acp) throw RejectedControl(
                    SwitchLlmRejection.AcpEnvironmentMismatch.name,
                    "Changing an ACP workspace's environment requires a matching ACP runner target.",
                )
                if (!workspace.path.isAbsoluteOrHome()) throw RejectedControl(
                    SwitchLlmRejection.InvalidWorkspace.name,
                    "A cross-environment workspace requires an absolute or home-relative path.",
                )
                workspace
            }
        }
        is Patch.WorkingDirectory -> cwd.withResolvedPath(intent.value)
        else -> cwd
    }
    return SwitchLlmRequest(
        targetCwd, next.providerConfig, epoch,
        (next as? AgentRunnerSettings.Responses)?.let {
            ResponsesExecutionOptions(
                it.reasoningSummary, it.reasoningContext, it.toolChoice, it.parallelToolCalls,
                it.include, it.text, it.promptCacheKey,
            )
        },
        explicit = when (intent) {
            is ExecutionConfigurationIntent.Target, is Patch.Runner -> ResponsesExplicitFields()
            is Patch.Responses -> ResponsesExplicitFields(
                providerId = intent.providerId != null,
                model = intent.model != null,
                reasoningEffort = intent.reasoningEffort != null,
                serviceTier = intent.serviceTier != null,
            )
            else -> ResponsesExplicitFields(
                providerId = intent is Patch.Provider && intent.value != null,
                model = intent is Patch.Model,
                reasoningEffort = intent is Patch.ReasoningOptions,
                serviceTier = intent is Patch.Tier,
            )
        },
    )
}

private fun AgentRunnerSettings.Acp.applyOverrides(overrides: Map<String, String?>): AgentRunnerSettings.Acp {
    if (overrides.keys.any(String::isBlank)) throw RejectedControl("INVALID_PAYLOAD", "Configuration option ID is blank.")
    val updated = providerConfig.configOverrides.toMutableMap()
    for ((key, value) in overrides) {
        if (value == null) updated.remove(key) else updated[key] = value
    }
    return copy(providerConfig = providerConfig.copy(configOverrides = updated))
}

private fun AgentCwd.withResolvedPath(target: String): AgentCwd {
    if (target.isBlank()) throw RejectedControl(SwitchLlmRejection.InvalidWorkspace.name, "Working directory is blank.")
    // The cwd belongs to a remote daemon. Don't use the backend's local filesystem or resolve symlinks here.
    if (target.isAbsoluteOrHome()) return copy(path = target)
    val windows = path.hasDriveRoot() || path.startsWith("\\\\")
    val separator = if (windows) '\\' else '/'
    val base = if (windows) path.trimEnd('/', '\\') else path.trimEnd('/')
    return copy(path = "$base$separator$target")
}

private fun String.isAbsoluteOrHome(): Boolean =
    startsWith('/') || startsWith("\\\\") || hasDriveRoot() || this == "~" || startsWith("~/") || startsWith("~\\")

private fun String.hasDriveRoot(): Boolean =
    length >= 3 && this[0].isLetter() && this[1] == ':' && this[2] in "/\\"

private fun ExecutionRunnerTarget.bind(providerIdFallback: String?): AgentRunnerSettings? = when (this) {
    is ExecutionRunnerTarget.Responses -> (providerId ?: providerIdFallback)?.takeIf(String::isNotBlank)?.let {
        AgentRunnerSettings.Responses(
            AgentProviderConfig.Responses(it, model, reasoning.effort, serviceTier),
            reasoningSummary = reasoning.summary, reasoningContext = reasoning.context,
            toolChoice = toolChoice, parallelToolCalls = parallelToolCalls, include = include,
            text = text, promptCacheKey = promptCacheKey,
        )
    }
    is ExecutionRunnerTarget.Acp -> clientConfigId.takeIf(String::isNotBlank)?.let {
        AgentRunnerSettings.Acp(AgentProviderConfig.Acp(it, configOverrides))
    }
}

internal class RejectedControl(val code: String, message: String, cause: Throwable? = null) :
    IllegalArgumentException(message, cause)
