package io.github.stream29.kodex.provider

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Recorded
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.app.settings.contract.maxCapabilities
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.isDownwardClosedReference
import io.github.stream29.kodex.rpc.models.BoundSetting
import io.github.stream29.kodex.rpc.models.EffectiveSharedSettings
import io.github.stream29.kodex.rpc.models.LegacyRunnerRef
import io.github.stream29.kodex.rpc.models.RecordedRunnerSetting
import io.github.stream29.kodex.rpc.models.RecordedTitleSetting
import io.github.stream29.kodex.rpc.models.SettingChoice
import io.github.stream29.kodex.rpc.models.SharedSettingsPatch
import io.github.stream29.kodex.rpc.models.bindSettingChoice
import io.github.stream29.kodex.rpc.models.requireSettingsDirectory

/** A projection of the five evaluated references, not a second inheritance chain. */
public data class BoundSharedResources(
    public val defaultWorkspace: BoundSetting<AgentCwd>,
    public val defaultRunner: BoundSetting<RecordedRunnerSetting>,
    public val sessionTitle: BoundSetting<RecordedTitleSetting>,
    public val webSearchProvider: BoundSetting<String>,
    public val imageProvider: BoundSetting<String>,
) {
    public fun requireValidReferences() {
        val choices = listOf(defaultWorkspace, defaultRunner, sessionTitle, webSearchProvider, imageProvider)
        require(choices.none { it is BoundSetting.MissingOrIncompatible }) {
            "A shared setting references an unavailable or incompatible resource."
        }
    }
}

/** Only the capabilities and protocol available for settings routing, never credentials or configuration. */
public data class SharedProviderResource(
    public val owner: ResourceOwner,
    public val capabilities: Set<ProviderCapability>,
    public val protocol: ProviderProtocol,
)

public data class SharedAcpResource(public val owner: ResourceOwner, public val environmentId: String)

internal fun ProviderProtocol.matchesStructured(config: LlmConfig.Structured): Boolean = when (config) {
    is LlmConfig.Codex -> this == ProviderProtocol.ChatGptOAuth || this == ProviderProtocol.CodexApi
    is LlmConfig.DeepSeek -> this == ProviderProtocol.DeepSeekResponses
    is LlmConfig.Gemini -> this == ProviderProtocol.GeminiInteractions
}

internal val LegacyRunnerRef.hasUnsetNestedChoice: Boolean
    get() = reasoningEffort == SettingChoice.Unset || serviceTier == SettingChoice.Unset

/** Missing, revoked and disabled resources are absent from the corresponding index. */
public class SharedSettingsResources(
    private val providers: Map<String, SharedProviderResource>,
    private val environments: Map<String, ResourceOwner>,
    private val clients: Map<String, SharedAcpResource>,
) {
    public fun bind(owner: ResourceOwner, settings: EffectiveSharedSettings): BoundSharedResources {
        fun provider(
            id: String,
            capability: ProviderCapability,
            acceptsProtocol: (ProviderProtocol) -> Boolean = { true },
        ): Boolean {
            val resource = providers[id] ?: return false
            return owner.isDownwardClosedReference(resource.owner) &&
                capability in resource.capabilities &&
                capability in resource.protocol.maxCapabilities() &&
                acceptsProtocol(resource.protocol)
        }
        fun structuredProvider(config: LlmConfig.Structured): Boolean =
            provider(config.providerId, ProviderCapability.Llm) { it.matchesStructured(config) }
        fun environment(holder: ResourceOwner, id: String): Boolean {
            val target = environments[id] ?: return false
            return target != ResourceOwner.Platform && holder.isDownwardClosedReference(target)
        }
        return BoundSharedResources(
            defaultWorkspace = bindSettingChoice(settings.defaultWorkspace) {
                environment(owner, requireSettingsDirectory(it).environmentId)
            },
            defaultRunner = bindSettingChoice(settings.defaultRunner) { runner ->
                when (runner) {
                    is Recorded.Current -> when (val config = runner.value) {
                        is LlmConfig.Structured -> structuredProvider(config)
                        is LlmConfig.Acp -> clients[config.clientConfigId]?.let { client ->
                            owner.isDownwardClosedReference(client.owner) && environment(client.owner, client.environmentId)
                        } == true
                    }
                    is Recorded.Legacy -> !runner.value.hasUnsetNestedChoice &&
                        provider(runner.value.providerId, ProviderCapability.Llm) { it.responsesProtocol != null }
                }
            },
            sessionTitle = bindSettingChoice(settings.sessionTitle) { title ->
                when (title) {
                    is Recorded.Current -> structuredProvider(title.value)
                    is Recorded.Legacy -> title.value.reasoningEffort != SettingChoice.Unset &&
                        provider(title.value.providerId, ProviderCapability.Llm) { it.responsesProtocol != null }
                }
            },
            webSearchProvider = bindSettingChoice(settings.webSearchProvider) { provider(it, ProviderCapability.WebSearch) },
            imageProvider = bindSettingChoice(settings.imageProvider) { provider(it, ProviderCapability.Image) },
        )
    }
}

public val <T> SettingChoice<T>.selectedValue: T? get() = (this as? SettingChoice.Set)?.value

private fun RecordedRunnerSetting.runnerReferencesProvider(id: String): Boolean = when (this) {
    is Recorded.Current -> (value as? LlmConfig.Structured)?.providerId == id
    is Recorded.Legacy -> value.providerId == id
}

private fun RecordedTitleSetting.titleReferencesProvider(id: String): Boolean = when (this) {
    is Recorded.Current -> value.providerId == id
    is Recorded.Legacy -> value.providerId == id
}

/** Removing a shared provider must not re-enable inheritance or alter unrelated choices. */
public fun SharedSettingsPatch.withoutProvider(id: String): SharedSettingsPatch = copy(
    defaultRunner = if (defaultRunner.selectedValue?.runnerReferencesProvider(id) == true) {
        SettingChoice.Unset
    } else defaultRunner,
    sessionTitle = if (sessionTitle.selectedValue?.titleReferencesProvider(id) == true) {
        SettingChoice.Unset
    } else sessionTitle,
    webSearchProvider = if (webSearchProvider.selectedValue == id) SettingChoice.Unset else webSearchProvider,
    imageProvider = if (imageProvider.selectedValue == id) SettingChoice.Unset else imageProvider,
)
