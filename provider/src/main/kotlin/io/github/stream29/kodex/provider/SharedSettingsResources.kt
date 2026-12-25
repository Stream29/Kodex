package io.github.stream29.kodex.provider

import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.isDownwardClosedReference
import io.github.stream29.kodex.rpc.models.BoundSetting
import io.github.stream29.kodex.rpc.models.EffectiveSharedSettings
import io.github.stream29.kodex.rpc.models.SettingChoice
import io.github.stream29.kodex.rpc.models.SharedRunnerDefault
import io.github.stream29.kodex.rpc.models.SharedSessionTitleDefault
import io.github.stream29.kodex.rpc.models.SharedSettingsPatch
import io.github.stream29.kodex.rpc.models.bindSettingChoice

/** A projection of the five evaluated references, not a second inheritance chain. */
public data class BoundSharedResources(
    public val defaultEnvironment: BoundSetting<String>,
    public val defaultRunner: BoundSetting<SharedRunnerDefault>,
    public val sessionTitle: BoundSetting<SharedSessionTitleDefault>,
    public val webSearchProvider: BoundSetting<String>,
    public val imageProvider: BoundSetting<String>,
) {
    public fun requireValidReferences() {
        val choices = listOf(defaultEnvironment, defaultRunner, sessionTitle, webSearchProvider, imageProvider)
        require(choices.none { it is BoundSetting.MissingOrIncompatible }) {
            "A shared setting references an unavailable or incompatible resource."
        }
    }
}

/** Only the capabilities available for settings routing, never credentials or configuration. */
public data class SharedProviderResource(
    public val owner: ResourceOwner,
    public val capabilities: Set<ProviderCapability>,
)

public data class SharedAcpResource(public val owner: ResourceOwner, public val environmentId: String)

/** Missing, revoked and disabled resources are absent from the corresponding index. */
public class SharedSettingsResources(
    private val providers: Map<String, SharedProviderResource>,
    private val environments: Map<String, ResourceOwner>,
    private val clients: Map<String, SharedAcpResource>,
) {
    public fun bind(owner: ResourceOwner, settings: EffectiveSharedSettings): BoundSharedResources {
        fun provider(id: String, capability: ProviderCapability): Boolean {
            val resource = providers[id] ?: return false
            return owner.isDownwardClosedReference(resource.owner) && capability in resource.capabilities
        }
        fun environment(holder: ResourceOwner, id: String): Boolean {
            val target = environments[id] ?: return false
            return target != ResourceOwner.Platform && holder.isDownwardClosedReference(target)
        }
        return BoundSharedResources(
            defaultEnvironment = bindSettingChoice(settings.defaultEnvironment) { environment(owner, it) },
            defaultRunner = bindSettingChoice(settings.defaultRunner) { runner ->
                when (runner) {
                    is SharedRunnerDefault.Responses -> provider(runner.providerId, ProviderCapability.Llm)
                    is SharedRunnerDefault.Acp -> clients[runner.clientConfigId]?.let { client ->
                        owner.isDownwardClosedReference(client.owner) && environment(client.owner, client.environmentId)
                    } == true
                }
            },
            sessionTitle = bindSettingChoice(settings.sessionTitle) { provider(it.providerId, ProviderCapability.Llm) },
            webSearchProvider = bindSettingChoice(settings.webSearchProvider) { provider(it, ProviderCapability.WebSearch) },
            imageProvider = bindSettingChoice(settings.imageProvider) { provider(it, ProviderCapability.Image) },
        )
    }
}

public val <T> SettingChoice<T>.selectedValue: T? get() = (this as? SettingChoice.Set)?.value

/** Removing a shared provider must not re-enable inheritance or alter unrelated choices. */
public fun SharedSettingsPatch.withoutProvider(id: String): SharedSettingsPatch = copy(
    defaultRunner = if ((defaultRunner.selectedValue as? SharedRunnerDefault.Responses)?.providerId == id) {
        SettingChoice.Unset
    } else defaultRunner,
    sessionTitle = if (sessionTitle.selectedValue?.providerId == id) SettingChoice.Unset else sessionTitle,
    webSearchProvider = if (webSearchProvider.selectedValue == id) SettingChoice.Unset else webSearchProvider,
    imageProvider = if (imageProvider.selectedValue == id) SettingChoice.Unset else imageProvider,
)
