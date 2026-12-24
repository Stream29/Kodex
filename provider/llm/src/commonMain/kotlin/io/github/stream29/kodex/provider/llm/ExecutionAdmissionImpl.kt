@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.provider.llm

import io.github.stream29.kodex.agentstate.contract.ProviderUnavailableException
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRejection
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent.RunnerPatch
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent.RunnerPatch.ResponsesPatch
import io.github.stream29.kodex.agentturn.contract.ExecutionRunnerChange
import io.github.stream29.kodex.agentturn.contract.ExecutionRunnerTarget
import io.github.stream29.kodex.agentturn.contract.GeminiReasoningEffortChange
import io.github.stream29.kodex.agentturn.contract.runnerChangeOrNull
import io.github.stream29.kodex.agentturn.contract.workspaceOrNull
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ServiceTier

public actual class ExecutionAdmission actual constructor(
    private val resolveResponses: suspend (AgentProviderConfig.Responses?, ResponsesPatch) -> AgentProviderConfig.Responses?,
    private val resolveGemini: suspend (AgentProviderConfig.Gemini) -> AgentProviderConfig.Gemini?,
    private val acpDefaultModel: suspend (clientId: String, environmentId: String) -> String?,
    private val guardDirectory: suspend (previous: AgentCwd, target: AgentCwd) -> Pair<AgentCwd, () -> Unit>,
) {
    /** Pure eligibility only. The owner must bind its frontier before calling resolve. */
    public actual fun canDrain(previous: KodexAgentSettings, intent: ExecutionConfigurationIntent): Boolean {
        val change = intent.runnerChangeOrNull()
        if (change !is ExecutionRunnerTarget.Gemini && change !is RunnerPatch.GeminiPatch && change != null) return false
        return try {
            previous.targetCwd(intent)
            gemini(previous.runner, change) != null
        } catch (_: RejectedControl) {
            false
        }
    }

    /** Used by sampling only when no daemon normalization is needed. */
    public actual fun isUnchangedForSampling(previous: KodexAgentSettings, intent: ExecutionConfigurationIntent): Boolean =
        intent.workspaceOrNull() == null && previous.runner is AgentRunnerSettings.Gemini &&
            gemini(previous.runner, intent.runnerChangeOrNull()) == previous.runner &&
            previous.limit(intent) == previous.autoCompactionTokenLimit

    private fun gemini(current: AgentRunnerSettings, change: ExecutionRunnerChange?): AgentRunnerSettings.Gemini? =
        when (change) {
            is ExecutionRunnerTarget.Gemini -> change.providerId.takeIf(String::isNotBlank)?.let {
                AgentRunnerSettings.Gemini(AgentProviderConfig.Gemini(it, change.model, change.reasoningEffort))
            }
            is RunnerPatch.GeminiPatch -> (current as? AgentRunnerSettings.Gemini)?.let(change::applyTo)
            null -> current as? AgentRunnerSettings.Gemini
            else -> null
        }

    public actual suspend fun resolve(previous: KodexAgentSettings, intent: ExecutionConfigurationIntent): AdmittedTarget {
        val current = previous.runner
        val change = intent.runnerChangeOrNull()
        val cwd = previous.targetCwd(intent)
        val responses = current as? AgentRunnerSettings.Responses
        val acp = current as? AgentRunnerSettings.Acp
        val next = when (change) {
            is ExecutionRunnerTarget.Responses -> with(change) {
                val patch = ResponsesPatch(providerId ?: responses?.providerConfig?.providerId, model,
                    reasoning.effort, reasoning.summary, reasoning.context, serviceTier, toolChoice,
                    parallelToolCalls, include, text)
                AgentRunnerSettings.Responses(
                    select(responses, patch), reasoning.summary, reasoning.context, toolChoice,
                    parallelToolCalls, include, text, promptCacheKey,
                )
            }
            is ResponsesPatch -> {
                val selected = select(responses, change)
                change.applyTo(responses ?: AgentRunnerSettings.Responses(selected)).copy(providerConfig = selected)
            }
            is ExecutionRunnerTarget.Acp -> {
                if (change.clientConfigId.isBlank()) invalid()
                AgentRunnerSettings.Acp(
                    AgentProviderConfig.Acp(change.clientConfigId, change.configOverrides),
                    frozenDefaultModel = acp?.takeIf { it.providerConfig.clientConfigId == change.clientConfigId }?.frozenDefaultModel,
                )
            }
            is RunnerPatch.AcpOptions -> {
                if (change.overrides.keys.any(String::isBlank)) {
                    throw RejectedControl("INVALID_PAYLOAD", "Configuration option ID is blank.")
                }
                change.applyTo(acp ?: invalid())
            }
            is ExecutionRunnerTarget.Gemini, is RunnerPatch.GeminiPatch -> gemini(current, change) ?: invalid()
            null -> when (current) {
                is AgentRunnerSettings.Responses -> current.copy(providerConfig = select(current, ResponsesPatch()))
                is AgentRunnerSettings.Gemini -> current
                is AgentRunnerSettings.Acp -> if (intent is ExecutionConfigurationIntent.AutoCompactionTokenLimit) invalid() else current
            }
        }
        val clientDefault = if (next is AgentRunnerSettings.Acp) {
            acpDefaultModel(next.providerConfig.clientConfigId, cwd.environmentId)
        } else null
        val guard = if (cwd != previous.cwd) guardDirectory(previous.cwd, cwd) else null
        try {
            val target = guard?.first ?: cwd
            val runner = when (next) {
                is AgentRunnerSettings.Responses -> {
                    val same = responses?.takeIf {
                        target == previous.cwd && it.providerConfig.providerId == next.providerConfig.providerId
                    }
                    next.copy(installationId = same?.installationId, sessionId = same?.sessionId)
                }
                is AgentRunnerSettings.Acp -> {
                    val same = acp?.takeIf { it.providerConfig.clientConfigId == next.providerConfig.clientConfigId }
                    next.copy(
                        lastKnownConfigOptions = same?.takeIf { target == previous.cwd }?.lastKnownConfigOptions.orEmpty(),
                        frozenDefaultModel = when {
                            "model" in next.providerConfig.configOverrides -> null
                            same != null -> next.frozenDefaultModel
                            else -> clientDefault
                        },
                    )
                }
                is AgentRunnerSettings.Gemini -> {
                    // The catalog may have changed while directory validation was suspended.
                    val config = next.providerConfig
                    if (resolveGemini(config) != config) {
                        val detail = "Gemini provider '${config.providerId}' is unavailable or does not support " +
                            "model '${config.model.value}' with reasoning effort '${config.reasoningEffort?.wireName ?: "default"}'. " +
                            "Refresh the catalog or choose another configuration."
                        throw RejectedControl(SwitchLlmRejection.Unsupported.name, detail,
                            ProviderUnavailableException(config.providerId, detail), unavailable = true)
                    }
                    next
                }
            }
            val settings = previous.copy(cwd = target, runner = runner, autoCompactionTokenLimit = previous.limit(intent))
            return AdmittedTarget(settings, runner is AgentRunnerSettings.Gemini && settings == previous, guard?.second)
        } catch (failure: Throwable) {
            guard?.second?.invoke()
            throw failure
        }
    }

    private suspend fun select(old: AgentRunnerSettings.Responses?, patch: ResponsesPatch): AgentProviderConfig.Responses =
        resolveResponses(old?.providerConfig, patch) ?: if (old == null) {
            throw RejectedControl(SwitchLlmRejection.TargetUnavailable.name,
                patch.providerId?.let { "Responses provider '$it' is unavailable or incompatible." }
                    ?: "No compatible Responses target.")
        } else {
            throw RejectedControl(SwitchLlmRejection.Unsupported.name,
                "Provider '${patch.providerId ?: old.providerConfig.providerId}' is unavailable or does not support the requested model, " +
                    "reasoning effort '${patch.reasoningEffort?.wireName ?: "default"}' or service tier.")
        }

    /** Convert untyped provider flags to the existing queue protocol, not to resolved settings. */
    public actual fun providerChange(
        current: AgentRunnerSettings,
        providerId: String?,
        model: OpenAiModelId?,
        effort: GeminiReasoningEffortChange?,
        tier: ServiceTier?,
        geminiDefault: OpenAiModelId?,
    ): ExecutionRunnerChange {
        val old = (current as? AgentRunnerSettings.Gemini)?.providerConfig
        val value = (effort as? GeminiReasoningEffortChange.Set)?.value
        if (geminiDefault != null || (providerId == null && old != null)) {
            if (tier != null) throw RejectedControl("Unsupported", "Gemini Interactions does not support --service-tier.")
            if (providerId == null) return RunnerPatch.GeminiPatch(model, effort)
            val selected = model ?: old?.takeIf { it.providerId == providerId }?.model ?: requireNotNull(geminiDefault)
            return ExecutionRunnerTarget.Gemini(providerId, selected, value)
        }
        if (effort == GeminiReasoningEffortChange.Clear) {
            throw RejectedControl("Unsupported", "--reasoning-effort default is only supported by Gemini Interactions.")
        }
        return ResponsesPatch(providerId, model, value, serviceTier = tier)
    }
}

private fun invalid(): Nothing =
    throw RejectedControl("INVALID_PAYLOAD", "Execution intent is not applicable to the current runner.")

private fun KodexAgentSettings.limit(intent: ExecutionConfigurationIntent): Long? =
    if (intent is ExecutionConfigurationIntent.AutoCompactionTokenLimit) intent.limit else autoCompactionTokenLimit

private fun KodexAgentSettings.targetCwd(intent: ExecutionConfigurationIntent): AgentCwd {
    val workspace = intent.workspaceOrNull() ?: return cwd
    val id = workspace.environmentId ?: cwd.environmentId
    val path = workspace.path
    if (id != cwd.environmentId) {
        val change = intent.runnerChangeOrNull()
        if (runner is AgentRunnerSettings.Acp && (change == null || change is RunnerPatch.AcpOptions)) {
            throw RejectedControl(SwitchLlmRejection.AcpEnvironmentMismatch.name,
                "Changing an ACP workspace's environment requires a matching ACP runner target.")
        }
        if (!path.isAbsoluteOrHome()) throw RejectedControl(SwitchLlmRejection.InvalidWorkspace.name,
            "A cross-environment workspace requires an absolute or home-relative path.")
        return AgentCwd(id, path)
    }
    if (path.isBlank()) throw RejectedControl(SwitchLlmRejection.InvalidWorkspace.name, "Working directory is blank.")
    if (path.isAbsoluteOrHome()) return cwd.copy(path = path)
    // Resolve against the remote daemon's path conventions, not the server's filesystem.
    val windows = cwd.path.hasDriveRoot() || cwd.path.startsWith("\\\\")
    val separator = if (windows) '\\' else '/'
    val base = if (windows) cwd.path.trimEnd('/', '\\') else cwd.path.trimEnd('/')
    return cwd.copy(path = "$base$separator$path")
}

private fun String.isAbsoluteOrHome(): Boolean =
    startsWith('/') || startsWith("\\\\") || hasDriveRoot() || this == "~" || startsWith("~/") || startsWith("~\\")

private fun String.hasDriveRoot(): Boolean =
    length >= 3 && this[0].isLetter() && this[1] == ':' && this[2] in "/\\"
