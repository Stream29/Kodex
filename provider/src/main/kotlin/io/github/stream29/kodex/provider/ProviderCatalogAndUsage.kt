@file:OptIn(kotlin.time.ExperimentalTime::class, kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.provider

import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.app.settings.contract.SettingsAccountUsageState
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.canWriteBy
import io.github.stream29.kodex.identity.isVisibleTo
import io.github.stream29.kodex.provider.catalog.ProviderRejectionReason
import io.github.stream29.kodex.provider.catalog.providerRejection
import io.github.stream29.kodex.openai.ModelCatalogRefreshOutcome
import io.github.stream29.kodex.openai.ModelCatalogRefreshResult
import io.github.stream29.kodex.openai.ModelCatalogSource
import io.github.stream29.kodex.openai.ModelCatalogStatus
import io.github.stream29.kodex.openai.modelcatalog.OpenAiModelCatalogStore
import io.github.stream29.kodex.openai.accountusage.CodexAccountUsageRefreshResult
import io.github.stream29.kodex.openai.accountusage.CodexAccountUsageState
import io.github.stream29.kodex.openai.accountusage.CodexAccountUsageSnapshot
import io.github.stream29.kodex.openai.accountusage.CodexAccountUsageStore
import io.github.stream29.kodex.openai.accountusage.CodexRateLimitResetOutcome
import io.github.stream29.kodex.openai.accountusage.CodexUsageResetNotAvailableException
import io.github.stream29.kodex.openai.accountusage.sameCodexUsageAccount
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.withLock

internal fun ProviderCatalogEntry.forCaller(caller: UserContext): ProviderCatalogEntry? {
    val visible = provider.forCaller(caller) ?: return null
    if (!visible.readOnly) return this
    val status = if (visible.owner == ResourceOwner.Platform) {
        ModelCatalogStatus(catalogStatus.source, catalogStatus.modelCount)
    } else catalogStatus
    return copy(provider = visible, catalogStatus = status)
}

public class ProviderCatalogAndUsage internal constructor(
    private val manager: ProviderManager,
    private val caller: UserContext,
) {
    public val catalogsFlow: Flow<List<ProviderCatalogEntry>> = manager.providerCatalogs
        .map { entries -> entries.mapNotNull { it.forCaller(caller) } }.distinctUntilChanged()

    public suspend fun currentCatalogs(): List<ProviderCatalogEntry> = manager.writes.withLock {
        manager.publishCatalogsLocked()
        manager.providerCatalogs.value.mapNotNull { it.forCaller(caller) }
    }

    public suspend fun refreshModelCatalog(
        providerId: String,
        expectedOwner: ResourceOwner,
    ): ModelCatalogRefreshResult {
        val (record, store) = manager.writes.withLock {
            requireProviderLocked(providerId, expectedOwner) to manager.catalogManager.storeOrNull(providerId)
        }
        record.owner.requireProviderWriter(caller)
        manager.repository.requireWritableProvider(caller, record)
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
            if (result != null) return@withLock result
            val replaced = current != null && expectedStore != null && current !== expectedStore
            ModelCatalogRefreshResult(
                outcome = if (replaced) ModelCatalogRefreshOutcome.Superseded else ModelCatalogRefreshOutcome.Unavailable,
                status = expectedStore?.status?.value
                    ?: ModelCatalogStatus(ModelCatalogSource.BuiltIn, modelCount = 0),
            )
        }
    }

    // --- Per-Provider Account Usage ---

    internal fun requireProviderLocked(providerId: String, expected: ResourceOwner?): StoredProvider =
        manager.loadedRecords[providerId]
            ?.takeIf { it.owner.isVisibleTo(caller) && (expected == null || it.owner == expected) }
            ?: throw providerRejection(ProviderRejectionReason.CREDENTIAL_NOT_FOUND, "Provider '$providerId' does not exist.")

    /** @param read Projects one snapshot; usage is `null` for non-OAuth providers or when unavailable. */
    private suspend fun <T> readUsageBinding(
        providerId: String,
        expectedOwner: ResourceOwner?,
        read: (StoredProvider, ProviderManager.ManagedUsage?) -> T,
    ): T = manager.writes.withLock {
        val record = requireProviderLocked(providerId, expectedOwner)
        val usage = if (record.protocol == ProviderProtocol.ChatGptOAuth && record.owner.canReadUsage(caller)) {
            manager.usageStores[providerId]
        } else null
        read(record, usage)
    }

    /** Platform providers have no public usage binding. */
    public suspend fun getProviderAccountUsage(providerId: String): SettingsAccountUsageState =
        readUsageBinding(providerId, expectedOwner = null) { record, usage ->
            usage?.store?.state?.value?.toSettingsUsageState(record.owner.canWriteBy(caller))
                ?: SettingsAccountUsageState.Unavailable
        }

    public suspend fun refreshAccountUsage(
        providerId: String,
        expectedOwner: ResourceOwner,
    ): SettingsAccountUsageState {
        expectedOwner.requireProviderWriter(caller)
        // Null on first lookup; follow at most one replacement after a concurrent re-login.
        var previousStore: CodexAccountUsageStore? = null
        repeat(2) {
            val (store, writable) = readUsageBinding(providerId, expectedOwner) { record, usage ->
                usage?.store to record.owner.canWriteBy(caller)
            }
            if (store == null) return SettingsAccountUsageState.Unavailable
            if (store === previousStore) return SettingsAccountUsageState.Unavailable
            if (!manager.repository.isWritableChatGptOAuthProvider(caller, expectedOwner, providerId)) {
                throw providerRejection(ProviderRejectionReason.CREDENTIAL_NOT_FOUND, "Provider '$providerId' does not exist.")
            }
            when (val result = store.refresh()) {
                is CodexAccountUsageState.Available -> return result.toSettingsUsageState(writable)
                is CodexAccountUsageState.Failed -> return result.toSettingsUsageState(writable)
                CodexAccountUsageRefreshResult.Closed -> previousStore = store
            }
        }
        return SettingsAccountUsageState.Unavailable
    }

    private suspend fun <T> readResetBinding(
        providerId: String,
        expectedOwner: ResourceOwner,
        read: (StoredProvider, ProviderManager.ManagedUsage) -> T,
    ): T = readUsageBinding(providerId, expectedOwner) { record, usage ->
        record.owner.requireProviderWriter(caller)
        if (record.protocol != ProviderProtocol.ChatGptOAuth) {
            throw providerRejection(
                ProviderRejectionReason.USAGE_RESET_NOT_AVAILABLE,
                "Usage reset is only supported for ChatGPT OAuth providers.",
            )
        }
        if (usage == null) {
            throw providerRejection(
                ProviderRejectionReason.USAGE_RESET_NOT_AVAILABLE,
                "Account usage store unavailable for '$providerId'.",
            )
        }
        read(record, usage)
    }

    public suspend fun consumeUsageReset(
        providerId: String,
        expectedOwner: ResourceOwner,
        creditId: String,
    ): CodexRateLimitResetOutcome {
        if (creditId.isBlank()) {
            throw providerRejection(ProviderRejectionReason.INVALID_REQUEST, "A specific reset credit is required.")
        }
        val (admitted, target) = readResetBinding(providerId, expectedOwner) { _, usage -> usage to usage.targetFlow.value }
        return manager.usageResetMutex.withLock {
            val (record, store) = readResetBinding(providerId, expectedOwner) { record, current ->
                if (current !== admitted || !current.targetFlow.value.sameCodexUsageAccount(target)) {
                    throw providerRejection(
                        ProviderRejectionReason.USAGE_RESET_NOT_AVAILABLE,
                        "Account usage changed for '$providerId' while waiting for a reset.",
                    )
                }
                record to current.store
            }
            manager.repository.requireWritableProvider(caller, record)
            try {
                store.consumeReset(creditId)
            } catch (failure: CodexUsageResetNotAvailableException) {
                // The store may have closed while waiting for a refresh. Classify deletion, never retry.
                manager.writes.withLock { requireProviderLocked(providerId, expected = null) }
                throw providerRejection(
                    ProviderRejectionReason.USAGE_RESET_NOT_AVAILABLE,
                    failure.message ?: "Refresh Codex account usage before using a reset.",
                    cause = failure,
                )
            }
        }
    }
}

internal fun CodexAccountUsageState.toSettingsUsageState(writable: Boolean): SettingsAccountUsageState {
    fun CodexAccountUsageSnapshot.project() = if (writable) this else copy(
        resetCredits = resetCredits.copy(credits = null), sectionFailures = emptyMap(),
    )
    return when (this) {
        is CodexAccountUsageState.Loading -> SettingsAccountUsageState.Loading(previous?.project())
        is CodexAccountUsageState.Available -> SettingsAccountUsageState.Available(snapshot.project())
        is CodexAccountUsageState.Failed -> SettingsAccountUsageState.Failed(
            if (writable) message else "Account usage unavailable.", previous?.project(),
        )
        is CodexAccountUsageState.Redeeming -> SettingsAccountUsageState.Redeeming(snapshot.project())
    }
}
