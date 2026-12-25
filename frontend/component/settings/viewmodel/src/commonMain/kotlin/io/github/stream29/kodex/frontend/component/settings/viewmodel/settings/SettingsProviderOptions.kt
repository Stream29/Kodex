package io.github.stream29.kodex.frontend.component.settings.viewmodel.settings

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.app.runtimeconfiguration.modelPickerBaseLabels
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderModelPickerRow
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.app.settings.contract.isLlmCatalogConnected
import io.github.stream29.kodex.app.settings.contract.modelPickerRows
import io.github.stream29.kodex.app.settings.contract.remoteModels
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.openai.ModelCatalogRowSource
import io.github.stream29.kodex.openai.ModelCatalogSource
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId

internal fun List<ProviderCatalogEntry>.llmCatalogs(): List<ProviderCatalogEntry> =
    filter { ProviderCapability.Llm in it.provider.capabilities }

internal fun ProviderCatalogEntry.selectableModel(model: OpenAiModelId): ProviderModelPickerRow? =
    modelPickerRows().firstOrNull { it.selectable && it.row.model.slug == model }

internal class SettingsModelOptions(entry: ProviderCatalogEntry?, model: OpenAiModelId?) {
    private val rows = entry?.modelPickerRows().orEmpty().filter { it.selectable }
    val current = rows.firstOrNull { it.row.model.slug == model }
    val configuredModelIds = rows.filter { it.row.source == ModelCatalogRowSource.Configured }
        .mapTo(linkedSetOf()) { it.row.model.slug }

    // Only display metadata is last-wins. Eligibility and capabilities stay on the first exact row.
    private val display = buildMap<OpenAiModelId, ModelInfo> {
        for (candidate in rows) put(candidate.row.model.slug, candidate.row.model)
        for (remote in entry?.remoteModels.orEmpty()) {
            if (remote.slug in this) put(remote.slug, remote)
        }
    }
    val models = display.keys.toList()
    val defaultEffort = model?.let { display[it]?.defaultReasoningLevel }
    val labels = modelPickerBaseLabels(display.values.toList()).mapValues { (slug, label) ->
        if (slug in configuredModelIds) "$label (configured, unverified)" else label
    }
}

internal fun ProviderCatalogEntry.emptyModelOptionsMessage(): String {
    val gemini = provider.protocol == ProviderProtocol.GeminiInteractions
    if (!isLlmCatalogConnected) {
        return "Provider catalog is not connected (missing credentials or no active store)."
    }
    if (catalogStatus.source != ModelCatalogSource.Remote) {
        return when {
            catalogStatus.refreshing ->
                "Loading remote model list… Refresh in Providers or add extra model IDs."
            catalogStatus.lastAttempt?.succeeded == false ->
                "Initial remote catalog refresh failed. Refresh in Providers or add extra model IDs."
            else ->
                "Remote catalog not yet fetched. Refresh in Providers or add extra model IDs."
        }
    }
    if (remoteModels.isEmpty()) {
        return if (gemini) {
            "Remote catalog returned 0 eligible candidates. Refresh in Providers or add extra model IDs."
        } else {
            "Remote catalog returned 0 models. Refresh in Providers or add extra model IDs."
        }
    }
    return if (gemini) {
        "No eligible candidates in this provider's catalog. Refresh in Providers or choose another provider."
    } else {
        "Remote models are listed, but none are eligible for this protocol (check API/text capability and reasoning options)."
    }
}

internal fun ProviderCatalogEntry.unavailableModelMessage(model: OpenAiModelId): String {
    if (
        provider.protocol == ProviderProtocol.GeminiInteractions &&
        isLlmCatalogConnected &&
        model in provider.extraModelIds &&
        remoteModels.none { it.slug == model }
    ) {
        return "Model is suppressed by Google's catalog (listed without eligible candidate support or occupied as a resource name)."
    }
    return "Model unavailable. Refresh in Providers or choose another model."
}

internal fun ProviderProtocol.configuredModelHint(): String = when (this) {
    ProviderProtocol.GeminiInteractions ->
        "User-configured model (unverified): server default or a listed thinking level. Requests may fail or incur charges."
    ProviderProtocol.DeepSeekResponses ->
        "User-configured model (unverified): Default tier only; explicit reasoning effort required; requests may fail or incur charges."
    ProviderProtocol.ChatGptOAuth, ProviderProtocol.CodexApi ->
        "User-configured model (unverified): Medium or a listed effort, Default tier only. Requests may fail or incur charges."
}

internal fun acpProvidersForEnvironment(
    environmentId: String?,
    clients: List<AcpClientConfig>,
    environments: List<EnvironmentDescriptor>,
): List<AcpClientConfig> {
    if (environmentId == null) return emptyList()
    val status = environments.firstOrNull { it.environmentId.value == environmentId }?.status
    val hostOffline = status != null && status != EnvironmentStatus.Online
    return clients.filter { it.environmentId == environmentId }
        .map { if (hostOffline && it.online) it.copy(online = false) else it }
}
