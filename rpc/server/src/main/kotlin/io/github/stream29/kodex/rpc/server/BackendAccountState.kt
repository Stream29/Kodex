@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.app.settings.contract.CloudOpenAiCredentialStatus
import io.github.stream29.kodex.app.settings.contract.CloudOpenAiCredentialSummary
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderHealth
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.app.settings.contract.ProviderSummary
import io.github.stream29.kodex.app.settings.contract.SettingsAccountUsageState
import io.github.stream29.kodex.app.settings.contract.SettingsAuthenticationState
import io.github.stream29.kodex.app.settings.contract.TestProviderConnectionResult
import io.github.stream29.kodex.app.settings.contract.UpdateProviderRequest
import io.github.stream29.kodex.app.settings.contract.UpsertCodexApiProviderRequest
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.cli.auth.BackendProviderStore
import io.github.stream29.kodex.openai.ModelCatalogRefreshResult
import io.github.stream29.kodex.openai.OpenAiAuthState
import io.github.stream29.kodex.openai.accountusage.CodexRateLimitResetOutcome
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

@OptIn(ExperimentalCoroutinesApi::class)
internal class BackendAccountState(
    scope: CoroutineScope,
    internal val providerStore: BackendProviderStore,
) : AutoCloseable {
    private val owner = scope.supervisorChildScope()

    val authentication: StateFlow<SettingsAuthenticationState> =
        providerStore.defaultAuthState.map { it.toSummary() }.stateIn(
            owner,
            SharingStarted.Eagerly,
            providerStore.defaultAuthState.value.toSummary(),
        )

    val providers: StateFlow<List<ProviderSummary>> = providerStore.providers

    val providerCatalogs: StateFlow<List<ProviderCatalogEntry>> = providerStore.providerCatalogs

    val openAiCredentials: StateFlow<List<CloudOpenAiCredentialSummary>> =
        providerStore.providers.map { list ->
            list.filter { it.protocol == ProviderProtocol.ChatGptOAuth }.map { it.toLegacyCredentialSummary() }
        }.stateIn(
            owner,
            SharingStarted.Eagerly,
            providerStore.providers.value
                .filter { it.protocol == ProviderProtocol.ChatGptOAuth }
                .map { it.toLegacyCredentialSummary() },
        )

    val accountUsage: StateFlow<SettingsAccountUsageState> =
        providerStore.providers.flatMapLatest { list ->
            val targetId = providerStore.defaultOAuthProviderIdOrNull()
                ?: list.firstOrNull { it.protocol == ProviderProtocol.ChatGptOAuth }?.id
            if (targetId == null) flowOf(SettingsAccountUsageState.Unavailable)
            else providerStore.getAccountUsageFlow(targetId)
        }.stateIn(owner, SharingStarted.Eagerly, SettingsAccountUsageState.Unavailable)

    suspend fun renameOpenAiCredential(id: String, label: String): CloudOpenAiCredentialSummary {
        val current = providerStore.getProviderRecord(id)
            ?: throw globalRejection(BusinessErrorCode.CREDENTIAL_NOT_FOUND, "Provider '$id' does not exist.")
        return providerStore.updateProvider(
            UpdateProviderRequest(id = id, expectedGeneration = current.generation, label = label),
        ).toLegacyCredentialSummary()
    }

    suspend fun refreshAccountUsage() {
        val targetId = providerStore.defaultOAuthProviderIdOrNull() ?: return
        providerStore.refreshAccountUsage(targetId)
    }

    suspend fun consumeUsageReset(creditId: String): CodexRateLimitResetOutcome {
        val targetId = providerStore.defaultOAuthProviderIdOrNull()
            ?: throw globalRejection(BusinessErrorCode.UNAVAILABLE, "No active ChatGPT OAuth provider is configured.")
        return providerStore.consumeUsageReset(targetId, creditId)
    }

    suspend fun upsertCodexApiProvider(request: UpsertCodexApiProviderRequest): ProviderSummary =
        providerStore.upsertCodexApiProvider(request)

    suspend fun updateProvider(request: UpdateProviderRequest): ProviderSummary =
        providerStore.updateProvider(request)

    suspend fun deleteProvider(providerId: String): Boolean =
        providerStore.deleteProvider(providerId)

    suspend fun testProviderConnection(providerId: String): TestProviderConnectionResult =
        providerStore.testProviderConnection(providerId)

    suspend fun refreshProviderModelCatalog(providerId: String): ModelCatalogRefreshResult =
        providerStore.refreshProviderModelCatalog(providerId)

    suspend fun getProviderAccountUsage(providerId: String): SettingsAccountUsageState =
        providerStore.getAccountUsage(providerId)

    fun getProviderAccountUsageFlow(providerId: String): Flow<SettingsAccountUsageState> =
        providerStore.getAccountUsageFlow(providerId)

    suspend fun refreshProviderAccountUsage(providerId: String) =
        providerStore.refreshAccountUsage(providerId)

    suspend fun consumeProviderUsageReset(providerId: String, creditId: String): CodexRateLimitResetOutcome =
        providerStore.consumeUsageReset(providerId, creditId)

    override fun close() {
        owner.cancel()
    }

    internal suspend fun closeAndJoin() {
        close()
        owner.cancelAndJoin()
    }
}

private fun ProviderSummary.toLegacyCredentialSummary(): CloudOpenAiCredentialSummary =
    CloudOpenAiCredentialSummary(
        id = id,
        label = label,
        authMode = "chatgpt",
        accountId = accountId,
        email = email,
        planType = planType,
        status = when (health) {
            ProviderHealth.Active -> CloudOpenAiCredentialStatus.Active
            else -> CloudOpenAiCredentialStatus.RefreshFailed
        },
        lastError = lastError,
        lastRefreshAt = lastRefreshAt ?: updatedAt,
        updatedAt = updatedAt,
    )

private fun OpenAiAuthState.toSummary(): SettingsAuthenticationState = when (this) {
    is OpenAiAuthState.Authenticated -> SettingsAuthenticationState.Authenticated(
        credentials.accountId?.takeIf(String::isNotBlank),
        credentials.planType,
        credentials.email?.takeIf(String::isNotBlank),
    )
    is OpenAiAuthState.Unavailable -> SettingsAuthenticationState.Unavailable(this)
}
