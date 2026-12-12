package io.github.stream29.kodex.app.settings

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.models
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.openai.OpenAiModelId

internal fun List<ProviderCatalogEntry>.llmCatalogs(): List<ProviderCatalogEntry> =
    filter { ProviderCapability.Llm in it.provider.capabilities }

internal fun ProviderCatalogEntry.compatibleModel(current: OpenAiModelId): OpenAiModelId =
    if (models.isEmpty() || models.any { it.slug == current }) current else models.first().slug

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
