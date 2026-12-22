package io.github.stream29.kodex.agentruntime.impl

import io.github.stream29.kodex.agentstate.contract.ResponsesExplicitFields
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRejection
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRequest
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent.RunnerPatch
import io.github.stream29.kodex.agentturn.contract.ExecutionRunnerTarget
import io.github.stream29.kodex.agentturn.contract.runnerChangeOrNull
import io.github.stream29.kodex.agentturn.contract.workspaceOrNull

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
    val change = intent.runnerChangeOrNull()
    val next = when (change) {
        is ExecutionRunnerTarget -> change.bind(providerId, acp)
        is RunnerPatch.ResponsesPatch -> {
            val base = responses ?: responsesEntry?.let { AgentRunnerSettings.Responses(it) } ?: return null
            change.applyTo(base)
        }
        is RunnerPatch.GeminiPatch -> (runner as? AgentRunnerSettings.Gemini)?.let {
            change.applyTo(it)
        }
        is RunnerPatch.AcpOptions -> {
            if (change.overrides.keys.any(String::isBlank)) {
                throw RejectedControl("INVALID_PAYLOAD", "Configuration option ID is blank.")
            }
            acp?.let(change::applyTo)
        }
        null -> runner
    } ?: return null
    val targetCwd = intent.workspaceOrNull()?.let { workspace ->
        val environmentId = workspace.environmentId ?: cwd.environmentId
        if (environmentId == cwd.environmentId) {
            cwd.withResolvedPath(workspace.path)
        } else {
            if (next is AgentRunnerSettings.Acp && change !is ExecutionRunnerTarget.Acp) throw RejectedControl(
                SwitchLlmRejection.AcpEnvironmentMismatch.name,
                "Changing an ACP workspace's environment requires a matching ACP runner target.",
            )
            if (!workspace.path.isAbsoluteOrHome()) throw RejectedControl(
                SwitchLlmRejection.InvalidWorkspace.name,
                "A cross-environment workspace requires an absolute or home-relative path.",
            )
            AgentCwd(environmentId, workspace.path)
        }
    } ?: cwd
    val limitIntent = intent as? ExecutionConfigurationIntent.AutoCompactionTokenLimit
    if (limitIntent != null && acp != null) return null
    return SwitchLlmRequest(
        targetCwd, next.providerConfig, epoch,
        next as? AgentRunnerSettings.Responses,
        resume = false,
        explicit = when (change) {
            is ExecutionRunnerTarget -> ResponsesExplicitFields()
            is RunnerPatch.ResponsesPatch -> ResponsesExplicitFields(
                providerId = change.providerId != null,
                model = change.model != null,
                reasoningEffort = change.reasoningEffort != null,
                serviceTier = change.serviceTier != null,
            )
            else -> ResponsesExplicitFields(providerId = false, model = false, reasoningEffort = false, serviceTier = false)
        },
        autoCompactionTokenLimit = limitIntent?.limit,
        updateAutoCompactionTokenLimit = limitIntent != null,
        acpOptions = next as? AgentRunnerSettings.Acp,
    )
}

internal fun SwitchLlmRequest.isUnchangedGemini(previous: KodexAgentSettings): Boolean =
    !resume && previous.runner is AgentRunnerSettings.Gemini && cwd == previous.cwd &&
        providerConfig == previous.runner.providerConfig &&
        (!updateAutoCompactionTokenLimit || autoCompactionTokenLimit == previous.autoCompactionTokenLimit)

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

private fun ExecutionRunnerTarget.bind(
    providerIdFallback: String?,
    currentAcp: AgentRunnerSettings.Acp? = null,
): AgentRunnerSettings? = when (this) {
    is ExecutionRunnerTarget.Responses -> (providerId ?: providerIdFallback)?.takeIf(String::isNotBlank)?.let {
        AgentRunnerSettings.Responses(
            AgentProviderConfig.Responses(it, model, reasoning.effort, serviceTier),
            reasoningSummary = reasoning.summary, reasoningContext = reasoning.context,
            toolChoice = toolChoice, parallelToolCalls = parallelToolCalls, include = include,
            text = text, promptCacheKey = promptCacheKey,
        )
    }
    is ExecutionRunnerTarget.Acp -> clientConfigId.takeIf(String::isNotBlank)?.let { id ->
        val sameClient = currentAcp?.takeIf { it.providerConfig.clientConfigId == id }
        AgentRunnerSettings.Acp(
            providerConfig = AgentProviderConfig.Acp(id, configOverrides),
            frozenDefaultModel = if ("model" in configOverrides) null else sameClient?.frozenDefaultModel,
        )
    }
    is ExecutionRunnerTarget.Gemini -> providerId.takeIf(String::isNotBlank)?.let {
        AgentRunnerSettings.Gemini(AgentProviderConfig.Gemini(it, model, reasoningEffort))
    }
}

internal class RejectedControl(
    val code: String,
    message: String,
    cause: Throwable? = null,
    val geminiUnavailable: Boolean = false,
) :
    IllegalArgumentException(message, cause)
