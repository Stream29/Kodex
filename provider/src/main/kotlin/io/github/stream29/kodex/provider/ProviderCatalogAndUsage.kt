@file:OptIn(kotlin.time.ExperimentalTime::class, kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.provider

import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.app.settings.contract.SettingsAccountUsageState
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.globalRejection
import io.github.stream29.kodex.openai.ModelCatalogRefreshOutcome
import io.github.stream29.kodex.openai.ModelCatalogRefreshResult
import io.github.stream29.kodex.openai.ModelCatalogSource
import io.github.stream29.kodex.openai.ModelCatalogStatus
import io.github.stream29.kodex.openai.modelcatalog.OpenAiModelCatalogStore
import io.github.stream29.kodex.openai.accountusage.CodexAccountUsageRefreshResult
import io.github.stream29.kodex.openai.accountusage.CodexAccountUsageState
import io.github.stream29.kodex.openai.accountusage.CodexAccountUsageStore
import io.github.stream29.kodex.openai.accountusage.CodexRateLimitResetOutcome
import io.github.stream29.kodex.openai.accountusage.CodexUsageResetNotAvailableException
import io.github.stream29.kodex.openai.accountusage.sameCodexUsageAccount
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.withLock

public class ProviderCatalogAndUsage internal constructor(private val manager: ProviderManager) {
    public val catalogsFlow: StateFlow<List<ProviderCatalogEntry>> = manager.providerCatalogs

    public suspend fun currentCatalogs(): List<ProviderCatalogEntry> = manager.writes.withLock {
        manager.publishCatalogsLocked()
        catalogsFlow.value
    }

    public suspend fun refreshModelCatalog(providerId: String): ModelCatalogRefreshResult {
        val store = manager.writes.withLock {
            requireProviderLocked(providerId)
            manager.catalogManager.storeOrNull(providerId)
        }
        return refreshModelCatalog(providerId, store)
    }

    internal suspend fun refreshModelCatalog(
        providerId: String,
        expectedStore: OpenAiModelCatalogStore?,
    ): ModelCatalogRefreshResult {
        val result = expectedStore?.let { manager.catalogManager.refresh(providerId, it) }
        return manager.writes.withLock {
            manager.publishCatalogsLocked()
            val current = manager.catalogManager.storeOrNull(providerId)
            // Publish the latest snapshot, but never graft another attempt's status onto this receipt.
            if (result != null && current === expectedStore) return@withLock result
            val replaced = current != null && expectedStore != null && current !== expectedStore
            ModelCatalogRefreshResult(
                outcome = if (replaced) ModelCatalogRefreshOutcome.Superseded else ModelCatalogRefreshOutcome.Unavailable,
                status = catalogsFlow.value.firstOrNull { it.provider.id == providerId }?.catalogStatus
                    ?: ModelCatalogStatus(ModelCatalogSource.BuiltIn, modelCount = 0),
            )
        }
    }

    // --- Per-Provider Account Usage ---

    internal fun requireProviderLocked(providerId: String): StoredProvider =
        manager.loadedRecords[providerId]
            ?: throw globalRejection(BusinessErrorCode.CREDENTIAL_NOT_FOUND, "Provider '$providerId' does not exist.")

    /** @param read Projects one snapshot; usage is `null` for non-OAuth providers or when unavailable. */
    private suspend fun <T> readUsageBinding(
        providerId: String,
        read: (StoredProvider, ProviderManager.ManagedUsage?) -> T,
    ): T = manager.writes.withLock {
        val record = requireProviderLocked(providerId)
        val usage = if (record.protocol == ProviderProtocol.ChatGptOAuth) manager.usageStores[providerId] else null
        read(record, usage)
    }

    /** @return `null` when the provider has no usable OAuth binding. */
    private suspend fun readUsageStore(providerId: String): CodexAccountUsageStore? =
        readUsageBinding(providerId) { _, usage -> usage?.store }

    public suspend fun getProviderAccountUsage(providerId: String): SettingsAccountUsageState =
        readUsageStore(providerId)?.state?.value?.toSettingsUsageState()
            ?: SettingsAccountUsageState.Unavailable

    public suspend fun refreshAccountUsage(providerId: String): SettingsAccountUsageState {
        // Null on first lookup; follow at most one replacement after a concurrent re-login.
        var previousStore: CodexAccountUsageStore? = null
        repeat(2) {
            val store = readUsageStore(providerId) ?: return SettingsAccountUsageState.Unavailable
            if (store === previousStore) return SettingsAccountUsageState.Unavailable
            when (val result = store.refresh()) {
                is CodexAccountUsageState.Available -> return result.toSettingsUsageState()
                is CodexAccountUsageState.Failed -> return result.toSettingsUsageState()
                CodexAccountUsageRefreshResult.Closed -> previousStore = store
            }
        }
        return SettingsAccountUsageState.Unavailable
    }

    private suspend fun <T> readResetBinding(
        providerId: String,
        read: (ProviderManager.ManagedUsage) -> T,
    ): T = readUsageBinding(providerId) { record, usage ->
        if (record.protocol != ProviderProtocol.ChatGptOAuth) {
            throw globalRejection(
                BusinessErrorCode.USAGE_RESET_NOT_AVAILABLE,
                "Usage reset is only supported for ChatGPT OAuth providers.",
            )
        }
        if (usage == null) {
            throw globalRejection(
                BusinessErrorCode.USAGE_RESET_NOT_AVAILABLE,
                "Account usage store unavailable for '$providerId'.",
            )
        }
        read(usage)
    }

    public suspend fun consumeUsageReset(providerId: String, creditId: String): CodexRateLimitResetOutcome {
        if (creditId.isBlank()) {
            throw globalRejection(BusinessErrorCode.INVALID_REQUEST, "A specific reset credit is required.")
        }
        val (admitted, target) = readResetBinding(providerId) { it to it.targetFlow.value }
        return manager.usageResetMutex.withLock {
            val store = readResetBinding(providerId) { current ->
                if (current !== admitted || !current.targetFlow.value.sameCodexUsageAccount(target)) {
                    throw globalRejection(
                        BusinessErrorCode.USAGE_RESET_NOT_AVAILABLE,
                        "Account usage changed for '$providerId' while waiting for a reset.",
                    )
                }
                current.store
            }
            try {
                store.consumeReset(creditId)
            } catch (failure: CodexUsageResetNotAvailableException) {
                // The store may have closed while waiting for a refresh. Classify deletion, never retry.
                manager.writes.withLock { requireProviderLocked(providerId) }
                throw globalRejection(
                    BusinessErrorCode.USAGE_RESET_NOT_AVAILABLE,
                    failure.message ?: "Refresh Codex account usage before using a reset.",
                    cause = failure,
                )
            }
        }
    }
}

private fun CodexAccountUsageState.toSettingsUsageState(): SettingsAccountUsageState = when (this) {
    is CodexAccountUsageState.Loading -> SettingsAccountUsageState.Loading(previous)
    is CodexAccountUsageState.Available -> SettingsAccountUsageState.Available(snapshot)
    is CodexAccountUsageState.Failed -> SettingsAccountUsageState.Failed(message, previous)
    is CodexAccountUsageState.Redeeming -> SettingsAccountUsageState.Redeeming(snapshot)
}
