package io.github.stream29.kodex.agentsession

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.chooseResponses
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.rpc.models.BoundSetting
import io.github.stream29.kodex.rpc.models.SettingChoice
import io.github.stream29.kodex.rpc.models.SharedRunnerDefault

/** One creation-time read. Shared Responses options stay optional until the model is known. */
public class CreationDefaults(
    public val defaultEnvironmentId: String?,
    public val runner: CreationRunner,
) {
    public constructor(settings: KodexNewSessionSettings) : this(
        settings.defaultEnvironmentId, CreationRunner.Selected(settings.providerConfig),
    )

    public fun legacySettings(): KodexNewSessionSettings =
        KodexNewSessionSettings(defaultEnvironmentId, runner.legacySelection())
}

public sealed class CreationRunner {
    public abstract val providerId: String?

    public class Selected(public val selection: AgentProviderSelection) : CreationRunner() {
        override val providerId: String? get() = when (selection) {
            is AgentProviderConfig.Acp -> null
            is AgentProviderConfig.Gemini -> selection.providerId
            is AgentProviderSelection.Responses -> selection.providerId
        }
    }

    public class SharedResponses private constructor(private val runner: SharedRunnerDefault.Responses) : CreationRunner() {
        override val providerId: String get() = runner.providerId

        public companion object {
            public fun fromBound(binding: BoundSetting<SharedRunnerDefault>): SharedResponses? {
                val value = (binding as? BoundSetting.Resolved)?.value as? SharedRunnerDefault.Responses ?: return null
                if (value.providerId.isBlank() || value.reasoningEffort == SettingChoice.Unset ||
                    value.serviceTier == SettingChoice.Unset
                ) return null
                return SharedResponses(value)
            }
        }

        public fun choose(
            entry: ProviderCatalogEntry,
            model: OpenAiModelId? = null,
            reasoningEffort: ReasoningEffort? = null,
            serviceTier: ServiceTier? = null,
        ): AgentProviderSelection.Responses? {
            val inherited = runner.takeIf { entry.provider.id == providerId && (model == null || model == it.model) }
            val target = model ?: inherited?.model
            if (target?.value?.isBlank() == true) return null
            return entry.chooseResponses(
                model = target,
                reasoningEffort = reasoningEffort ?: inherited?.reasoningEffort?.explicitValue(),
                serviceTier = serviceTier ?: inherited?.serviceTier?.explicitValue(),
            )
        }

        internal fun legacyResponses(): AgentProviderSelection.Responses = AgentProviderSelection.Responses(
            providerId, runner.model, runner.reasoningEffort.explicitValue() ?: ReasoningEffort.Medium,
            runner.serviceTier.explicitValue() ?: ServiceTier.Default,
        )

        private fun <T> SettingChoice<T>.explicitValue(): T? = (this as? SettingChoice.Set)?.value
    }

    internal fun legacySelection(): AgentProviderSelection = when (this) {
        is Selected -> selection
        is SharedResponses -> legacyResponses()
    }
}
