@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.provider.llm

import io.github.stream29.kodex.agentstate.contract.ProviderUnavailableException
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRejection
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.FixedLegacyResponses
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Recorded
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.workspaceOrNull
import io.github.stream29.kodex.openai.ReasoningEffort
import kotlinx.coroutines.CancellationException

public actual class ExecutionAdmission actual constructor(
    private val resolveResponses: suspend (Recorded<LlmConfig.Responses, FixedLegacyResponses>) -> LlmConfig.Responses?,
    private val resolveGemini: suspend (LlmConfig.Gemini) -> LlmConfig.Gemini?,
    private val acpDefaultModel: suspend (clientId: String, environmentId: String) -> String?,
    private val guardDirectory: suspend (previous: AgentCwd, target: AgentCwd) -> Pair<AgentCwd, () -> Unit>,
    private val captureCatalogBasis: (suspend (KodexAgentSettings) -> (suspend () -> Unit)?)?,
    private val captureCatalogPair: (suspend (previous: KodexAgentSettings, target: KodexAgentSettings) -> CatalogPairBasis?)?,
) {
    /** Pure eligibility only. The owner must bind its frontier before calling resolve. */
    public actual fun canDrain(previous: KodexAgentSettings, intent: ExecutionConfigurationIntent): Boolean {
        val eligible = when (intent) {
            is ExecutionConfigurationIntent.Target -> when (val config = intent.config) {
                is LlmConfig.Gemini,
                is LlmConfig.Responses,
                -> true
                is LlmConfig.Acp ->
                    previous.runner is AgentRunnerSettings.Acp &&
                        config.overrides.keys.none(String::isBlank)
            }
            is ExecutionConfigurationIntent.ResponsesPreferences ->
                previous.runner is AgentRunnerSettings.Responses
            is ExecutionConfigurationIntent.Workspace ->
                previous.runner is AgentRunnerSettings.Gemini ||
                    previous.runner is AgentRunnerSettings.Responses ||
                    previous.runner is AgentRunnerSettings.Acp
        }
        if (!eligible) return false
        return try {
            previous.targetCwd(intent)
            true
        } catch (_: RejectedControl) {
            false
        }
    }

    /** Used by sampling only when local state alone proves equality without catalog or daemon normalization. */
    public actual fun isUnchangedForSampling(previous: KodexAgentSettings, intent: ExecutionConfigurationIntent): Boolean {
        val cwdUnchanged = try {
            previous.targetCwd(intent) == previous.cwd
        } catch (_: RejectedControl) {
            false
        }
        if (!cwdUnchanged) return false
        val current = previous.runner
        return when (intent) {
            is ExecutionConfigurationIntent.Target -> when (current) {
                is AgentRunnerSettings.Responses ->
                    current.currentResponsesConfigOrNull() == intent.config
                is AgentRunnerSettings.Gemini ->
                    current.providerConfig.value == intent.config
                is AgentRunnerSettings.Acp -> {
                    val config = intent.config
                    config is LlmConfig.Acp &&
                        config.overrides.keys.none(String::isBlank) &&
                        current.providerConfig.value == config &&
                        ("model" !in config.overrides || current.frozenDefaultModel == null)
                }
            }
            is ExecutionConfigurationIntent.ResponsesPreferences ->
                current is AgentRunnerSettings.Responses &&
                    current.providerConfig is Recorded.Current &&
                    intent.applyTo(current) == current
            is ExecutionConfigurationIntent.Workspace -> when (current) {
                is AgentRunnerSettings.Responses -> current.providerConfig is Recorded.Current
                is AgentRunnerSettings.Gemini -> true
                is AgentRunnerSettings.Acp ->
                    current.providerConfig.value.overrides.keys.none(String::isBlank) &&
                        ("model" !in current.providerConfig.value.overrides || current.frozenDefaultModel == null)
            }
        }
    }

    public actual suspend fun resolve(previous: KodexAgentSettings, intent: ExecutionConfigurationIntent): AdmittedTarget {
        val current = previous.runner
        val cwd = previous.targetCwd(intent)
        val responses = current as? AgentRunnerSettings.Responses
        val acp = current as? AgentRunnerSettings.Acp
        var responsesRevalidationInput: Recorded<LlmConfig.Responses, FixedLegacyResponses>? = null
        var resolvedResponsesConfig: LlmConfig.Responses? = null
        val next: AgentRunnerSettings = when (intent) {
            is ExecutionConfigurationIntent.Target -> when (val config = intent.config) {
                is LlmConfig.Responses -> {
                    responsesRevalidationInput = Recorded.Current(config)
                    val resolved = resolveCurrentResponses(config, enteringFromOtherRunner = responses == null)
                    resolvedResponsesConfig = resolved
                    val old = responses?.currentResponsesConfigOrNull()
                    if (old != null && old.sameFamily(resolved) &&
                        old.providerId == resolved.providerId && old.model == resolved.model
                    ) {
                        responses.copy(providerConfig = Recorded.Current(resolved))
                    } else {
                        AgentRunnerSettings.Responses(Recorded.Current(resolved))
                    }
                }
                is LlmConfig.Gemini -> AgentRunnerSettings.Gemini(Recorded.Current(config))
                is LlmConfig.Acp -> {
                    if (config.overrides.keys.any(String::isBlank)) {
                        throw RejectedControl("INVALID_PAYLOAD", "Configuration option ID is blank.")
                    }
                    AgentRunnerSettings.Acp(Recorded.Current(config))
                }
            }
            is ExecutionConfigurationIntent.ResponsesPreferences -> {
                val currentResponses = responses ?: invalid()
                responsesRevalidationInput = currentResponses.providerConfig
                val resolved = resolveStoredResponses(currentResponses.providerConfig)
                resolvedResponsesConfig = resolved
                intent.applyTo(currentResponses).copy(providerConfig = Recorded.Current(resolved))
            }
            is ExecutionConfigurationIntent.Workspace -> when (current) {
                is AgentRunnerSettings.Responses -> {
                    responsesRevalidationInput = current.providerConfig
                    val resolved = resolveStoredResponses(current.providerConfig)
                    resolvedResponsesConfig = resolved
                    current.copy(providerConfig = Recorded.Current(resolved))
                }
                is AgentRunnerSettings.Gemini,
                is AgentRunnerSettings.Acp,
                -> current
            }
        }
        val preliminary = previous.copy(cwd = cwd, runner = next)
        var pairBasis: CatalogPairBasis? = null
        val catalogRevalidate: (suspend () -> Unit)? = when (next) {
            is AgentRunnerSettings.Responses -> {
                val code = if (responses == null) SwitchLlmRejection.TargetUnavailable.name else SwitchLlmRejection.Unsupported.name
                val config = checkNotNull(resolvedResponsesConfig)
                try {
                    if (captureCatalogPair != null) {
                        captureCatalogPair.invoke(previous, preliminary)?.also { pairBasis = it }?.revalidate
                    } else {
                        captureCatalogBasis?.invoke(preliminary)
                    }
                } catch (failure: ProviderUnavailableException) {
                    val detail = failure.message?.takeIf(String::isNotBlank)
                        ?: "Provider '${config.providerId}' is unavailable."
                    throw RejectedControl(code, detail, failure, unavailable = true)
                }
            }
            is AgentRunnerSettings.Gemini -> {
                val config = next.providerConfig.value
                if (captureCatalogPair != null || captureCatalogBasis != null) {
                    try {
                        if (captureCatalogPair != null) {
                            captureCatalogPair.invoke(previous, preliminary)?.revalidate
                        } else {
                            captureCatalogBasis?.invoke(preliminary)
                        }
                    } catch (failure: ProviderUnavailableException) {
                        val detail = failure.message?.takeIf(String::isNotBlank)
                            ?: "Gemini provider '${config.providerId}' is unavailable."
                        throw RejectedControl(SwitchLlmRejection.Unsupported.name, detail, failure, unavailable = true)
                    }
                } else {
                    if (resolveGemini(config) != config) {
                        rejectGeminiUnavailable(config)
                    }
                    null
                }
            }
            is AgentRunnerSettings.Acp -> null
        }
        val oldResolvedResponses: LlmConfig.Responses? = when (val recorded = responses?.providerConfig) {
            null -> null
            is Recorded.Current -> recorded.value
            is Recorded.Legacy -> {
                if (captureCatalogPair != null) {
                    pairBasis?.resolvedPrevious
                } else {
                    try {
                        resolveLegacyForEquivalence(recorded)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // An unresolvable legacy source must never block an independently valid target.
                        null
                    }
                }
            }
        }
        val clientDefault = if (next is AgentRunnerSettings.Acp) {
            acpDefaultModel(next.providerConfig.value.clientConfigId, cwd.environmentId)
        } else null
        val guard = if (cwd != previous.cwd) guardDirectory(previous.cwd, cwd) else null
        try {
            val target = guard?.first ?: cwd
            val runner = when (next) {
                is AgentRunnerSettings.Responses -> {
                    val expected = checkNotNull(resolvedResponsesConfig)
                    if (guard != null) {
                        if (catalogRevalidate != null) {
                            try {
                                catalogRevalidate()
                            } catch (failure: ProviderUnavailableException) {
                                val code = if (responses == null) {
                                    SwitchLlmRejection.TargetUnavailable.name
                                } else {
                                    SwitchLlmRejection.Unsupported.name
                                }
                                val detail = failure.message?.takeIf(String::isNotBlank)
                                    ?: "Provider '${expected.providerId}' is unavailable."
                                throw RejectedControl(code, detail, failure, unavailable = true)
                            }
                        } else {
                            val rechecked = resolveResponses(checkNotNull(responsesRevalidationInput))
                            if (rechecked != expected) {
                                val detail = "Provider '${expected.providerId}' catalog changed during workspace validation."
                                throw RejectedControl(
                                    SwitchLlmRejection.Unsupported.name,
                                    detail,
                                    ProviderUnavailableException(expected.providerId, detail),
                                    unavailable = true,
                                )
                            }
                        }
                    }
                    val preservedBase = if (
                        responses != null &&
                        intent is ExecutionConfigurationIntent.Target &&
                        oldResolvedResponses != null &&
                        oldResolvedResponses.sameFamily(expected) &&
                        oldResolvedResponses.providerId == expected.providerId &&
                        oldResolvedResponses.model == expected.model
                    ) {
                        responses.copy(providerConfig = Recorded.Current(expected))
                    } else {
                        next
                    }
                    val same = responses?.takeIf {
                        target == previous.cwd && oldResolvedResponses != null &&
                            oldResolvedResponses.sameFamily(expected) &&
                            oldResolvedResponses.providerId == expected.providerId
                    }
                    preservedBase.copy(installationId = same?.installationId, sessionId = same?.sessionId)
                }
                is AgentRunnerSettings.Acp -> {
                    val config = next.providerConfig.value
                    val same = acp?.takeIf { it.providerConfig.value.clientConfigId == config.clientConfigId }
                    next.copy(
                        lastKnownConfigOptions = same?.takeIf { target == previous.cwd }?.lastKnownConfigOptions.orEmpty(),
                        frozenDefaultModel = when {
                            "model" in config.overrides -> null
                            same != null && "model" !in same.providerConfig.value.overrides -> same.frozenDefaultModel
                            else -> clientDefault
                        },
                    )
                }
                is AgentRunnerSettings.Gemini -> {
                    // The catalog may have changed while directory validation was suspended.
                    if (guard != null) {
                        val config = next.providerConfig.value
                        if (catalogRevalidate != null) {
                            try {
                                catalogRevalidate()
                            } catch (failure: ProviderUnavailableException) {
                                val detail = failure.message?.takeIf(String::isNotBlank)
                                    ?: "Gemini provider '${config.providerId}' is unavailable."
                                throw RejectedControl(SwitchLlmRejection.Unsupported.name, detail, failure, unavailable = true)
                            }
                        } else if (resolveGemini(config) != config) {
                            rejectGeminiUnavailable(config)
                        }
                    }
                    next
                }
            }
            val settings = previous.copy(cwd = target, runner = runner)
            val unchanged = if (
                responses != null &&
                runner is AgentRunnerSettings.Responses &&
                target == previous.cwd
            ) {
                val expected = checkNotNull(resolvedResponsesConfig)
                oldResolvedResponses != null &&
                    oldResolvedResponses == expected &&
                    runner.copy(providerConfig = Recorded.Current(expected)) ==
                    responses.copy(providerConfig = Recorded.Current(oldResolvedResponses))
            } else {
                settings.copy(pausedThrough = null, privateInvalidThrough = null) ==
                    previous.copy(pausedThrough = null, privateInvalidThrough = null)
            }
            return AdmittedTarget(
                settings = settings,
                unchanged = unchanged,
                releaseGuard = guard?.second,
                revalidateCatalog = catalogRevalidate,
            )
        } catch (failure: Throwable) {
            guard?.second?.invoke()
            throw failure
        }
    }

    private fun rejectGeminiUnavailable(config: LlmConfig.Gemini): Nothing {
        val detail = "Gemini provider '${config.providerId}' is unavailable or does not support " +
            "model '${config.model.value}' with reasoning effort '${config.thinkingLevel?.wireName ?: "default"}'. " +
            "Refresh the catalog or choose another configuration."
        throw RejectedControl(
            SwitchLlmRejection.Unsupported.name,
            detail,
            ProviderUnavailableException(config.providerId, detail),
            unavailable = true,
        )
    }

    private suspend fun resolveCurrentResponses(
        config: LlmConfig.Responses,
        enteringFromOtherRunner: Boolean,
    ): LlmConfig.Responses {
        val code = if (enteringFromOtherRunner) SwitchLlmRejection.TargetUnavailable.name else SwitchLlmRejection.Unsupported.name
        val resolved = resolveResponses(Recorded.Current(config))
        if (resolved == config) return resolved
        val detail = if (resolved == null) {
            val tierSuffix = if (config is LlmConfig.Codex) " or service tier '${config.tier?.requestValue ?: "standard"}'" else ""
            "Provider '${config.providerId}' is unavailable or does not support model '${config.model.value}', " +
                "reasoning effort '${config.effort.wireName}'$tierSuffix."
        } else {
            "Provider '${config.providerId}' returned a mismatched Responses configuration."
        }
        throw RejectedControl(
            code,
            detail,
            ProviderUnavailableException(config.providerId, detail),
            unavailable = true,
        )
    }

    private suspend fun resolveStoredResponses(
        recorded: Recorded<LlmConfig.Responses, FixedLegacyResponses>,
    ): LlmConfig.Responses = when (recorded) {
        is Recorded.Current -> resolveCurrentResponses(recorded.value, enteringFromOtherRunner = false)
        is Recorded.Legacy -> {
            val legacy = recorded.value
            val resolved = resolveResponses(recorded)
            if (resolved == null ||
                resolved.providerId != legacy.providerId ||
                resolved.model != legacy.model ||
                (legacy.effort is ReasoningEffort.Known && resolved.effort != legacy.effort) ||
                legacy.tier != (resolved as? LlmConfig.Codex)?.tier
            ) {
                val detail = "Legacy Responses provider '${legacy.providerId}' is unavailable or incompatible."
                throw RejectedControl(
                    SwitchLlmRejection.Unsupported.name,
                    detail,
                    ProviderUnavailableException(legacy.providerId, detail),
                    unavailable = true,
                )
            }
            resolved
        }
    }

    private suspend fun resolveLegacyForEquivalence(
        recorded: Recorded.Legacy<FixedLegacyResponses>,
    ): LlmConfig.Responses? {
        val legacy = recorded.value
        val resolved = resolveResponses(recorded) ?: return null
        return resolved.takeIf {
            it.providerId == legacy.providerId &&
                it.model == legacy.model &&
                (legacy.effort !is ReasoningEffort.Known || it.effort == legacy.effort) &&
                legacy.tier == (it as? LlmConfig.Codex)?.tier
        }
    }
}

private fun AgentRunnerSettings.Responses.currentResponsesConfigOrNull(): LlmConfig.Responses? =
    when (val recorded = providerConfig) {
        is Recorded.Current -> recorded.value
        is Recorded.Legacy -> null
    }

private fun LlmConfig.Responses.sameFamily(other: LlmConfig.Responses): Boolean =
    when (this) {
        is LlmConfig.Codex -> other is LlmConfig.Codex
        is LlmConfig.DeepSeek -> other is LlmConfig.DeepSeek
    }

private fun invalid(): Nothing =
    throw RejectedControl("INVALID_PAYLOAD", "Execution intent is not applicable to the current runner.")

private fun KodexAgentSettings.targetCwd(intent: ExecutionConfigurationIntent): AgentCwd {
    val workspace = intent.workspaceOrNull() ?: return cwd
    val id = workspace.environmentId ?: cwd.environmentId
    val path = workspace.path
    if (id != cwd.environmentId) {
        if (runner is AgentRunnerSettings.Acp && intent !is ExecutionConfigurationIntent.Target) {
            throw RejectedControl(
                SwitchLlmRejection.AcpEnvironmentMismatch.name,
                "Changing an ACP workspace's environment requires a matching ACP runner target.",
            )
        }
        if (!path.isAbsoluteOrHome()) {
            throw RejectedControl(
                SwitchLlmRejection.InvalidWorkspace.name,
                "A cross-environment workspace requires an absolute or home-relative path.",
            )
        }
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
