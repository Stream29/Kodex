@file:OptIn(kotlin.time.ExperimentalTime::class, kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.provider

import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.app.settings.contract.SettingsAccountUsageState
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.globalRejection
import io.github.stream29.kodex.openai.ModelCatalogRefreshOutcome
import io.github.stream29.kodex.openai.ModelCatalogRefreshResult
import io.github.stream29.kodex.openai.ModelCatalogStatus
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.accountusage.CodexAccountUsageState
import io.github.stream29.kodex.openai.accountusage.CodexRateLimitResetOutcome
import io.github.stream29.kodex.openai.modelcatalog.OpenAiModelCatalogStore
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.withLock

public class ProviderCatalogAndUsage internal constructor(private val manager: ProviderManager) {
    public val catalogsFlow: StateFlow<List<ProviderCatalogEntry>> = manager.providerCatalogs

    public fun asDefaultModelCatalogStore(): OpenAiModelCatalogStore = object : OpenAiModelCatalogStore {
        override val models: StateFlow<List<ModelInfo>> = manager.mutableDefaultModels.asStateFlow()
        override val status: StateFlow<ModelCatalogStatus> = manager.mutableDefaultCatalogStatus.asStateFlow()
        override suspend fun refresh(): ModelCatalogRefreshResult {
            val id = manager.defaultLlmProviderId()
                ?: return ModelCatalogRefreshResult(
                    outcome = ModelCatalogRefreshOutcome.Unavailable,
                    status = manager.mutableDefaultCatalogStatus.value,
                )
            val result = manager.catalogManager.refresh(id) ?: return ModelCatalogRefreshResult(
                outcome = ModelCatalogRefreshOutcome.Unavailable,
                status = manager.mutableDefaultCatalogStatus.value,
            )
            manager.writes.withLock { manager.publishCatalogsLocked() }
            return result
        }
        override fun resolve(model: OpenAiModelId): ModelInfo = manager.execution.resolveModel(null, model)
        override fun close() = Unit
    }

    public suspend fun refreshModelCatalog(providerId: String): ModelCatalogRefreshResult {
        manager.childScope.ensureActive()
        val result = manager.catalogManager.refresh(providerId)
        if (result != null) {
            manager.writes.withLock { manager.publishCatalogsLocked() }
            return result
        }
        return manager.writes.withLock {
            val entry = catalogsFlow.value.firstOrNull { it.provider.id == providerId }
                ?: throw globalRejection(BusinessErrorCode.CREDENTIAL_NOT_FOUND, "Provider '$providerId' does not exist.")
            ModelCatalogRefreshResult(outcome = ModelCatalogRefreshOutcome.Unavailable, status = entry.catalogStatus)
        }
    }

    // --- Per-Provider Account Usage ---

    public suspend fun getProviderAccountUsage(providerId: String): SettingsAccountUsageState {
        val record = manager.writes.withLock { manager.loadedRecords[providerId] }
            ?: throw globalRejection(BusinessErrorCode.CREDENTIAL_NOT_FOUND, "Provider '$providerId' does not exist.")
        if (record.protocol != ProviderProtocol.ChatGptOAuth) return SettingsAccountUsageState.Unavailable
        return manager.usageStores[providerId]?.store?.state?.value?.toSettingsUsageState()
            ?: SettingsAccountUsageState.Unavailable
    }

    public suspend fun refreshAccountUsage(providerId: String): SettingsAccountUsageState {
        val record = manager.writes.withLock { manager.loadedRecords[providerId] }
            ?: throw globalRejection(BusinessErrorCode.CREDENTIAL_NOT_FOUND, "Provider '$providerId' does not exist.")
        if (record.protocol != ProviderProtocol.ChatGptOAuth) return SettingsAccountUsageState.Unavailable
        manager.usageStores[providerId]?.store?.refresh()
        return getProviderAccountUsage(providerId)
    }

    public suspend fun consumeUsageReset(providerId: String, creditId: String): CodexRateLimitResetOutcome {
        val record = manager.writes.withLock { manager.loadedRecords[providerId] }
            ?: throw globalRejection(BusinessErrorCode.CREDENTIAL_NOT_FOUND, "Provider '$providerId' does not exist.")
        if (record.protocol != ProviderProtocol.ChatGptOAuth) {
            throw globalRejection(BusinessErrorCode.INVALID_REQUEST, "Usage reset is only supported for ChatGPT OAuth providers.")
        }
        val store = manager.usageStores[providerId]?.store
            ?: throw globalRejection(BusinessErrorCode.UNAVAILABLE, "Account usage store unavailable for '$providerId'.")
        if (creditId.isBlank()) {
            throw globalRejection(BusinessErrorCode.INVALID_REQUEST, "A specific reset credit is required.")
        }
        return manager.usageResetMutex.withLock {
            store.consumeResetAttempt(store.createResetAttempt(creditId))
        }
    }
}

private fun CodexAccountUsageState.toSettingsUsageState(): SettingsAccountUsageState = when (this) {
    is CodexAccountUsageState.Loading -> SettingsAccountUsageState.Loading(previous)
    is CodexAccountUsageState.Available -> SettingsAccountUsageState.Available(snapshot)
    is CodexAccountUsageState.Failed -> SettingsAccountUsageState.Failed(message, previous)
    is CodexAccountUsageState.Redeeming -> SettingsAccountUsageState.Redeeming(snapshot)
}
