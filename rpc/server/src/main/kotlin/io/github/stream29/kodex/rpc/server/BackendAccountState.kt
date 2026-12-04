package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.app.settings.contract.CloudOpenAiCredentialSummary
import io.github.stream29.kodex.app.settings.contract.SettingsAccountUsageState
import io.github.stream29.kodex.app.settings.contract.SettingsAuthenticationState
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.cli.auth.BackendOpenAiCredentialStore
import io.github.stream29.kodex.openai.OpenAiAuthState
import io.github.stream29.kodex.openai.accountusage.CodexAccountUsageState
import io.github.stream29.kodex.openai.accountusage.CodexAccountUsageStore
import io.github.stream29.kodex.openai.accountusage.CodexRateLimitResetOutcome
import io.github.stream29.kodex.openai.accountusage.ownedCodexAccountUsageStore
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class BackendAccountState(
    scope: CoroutineScope,
    private val credentialStore: BackendOpenAiCredentialStore,
    client: OpenAiClient,
) : AutoCloseable {
    private val owner = scope.supervisorChildScope()
    private val usage: CodexAccountUsageStore = owner.ownedCodexAccountUsageStore(client, credentialStore)
    private val reset = Mutex()
    val authentication: StateFlow<SettingsAuthenticationState> =
        credentialStore.state.map { it.toSummary() }.stateIn(
            owner, SharingStarted.Eagerly, credentialStore.state.value.toSummary(),
        )
    val openAiCredentials: StateFlow<List<CloudOpenAiCredentialSummary>> = credentialStore.credentials
    val accountUsage: StateFlow<SettingsAccountUsageState> =
        usage.state.map { it.toSummary() }.stateIn(owner, SharingStarted.Eagerly, usage.state.value.toSummary())

    suspend fun renameOpenAiCredential(id: String, label: String): CloudOpenAiCredentialSummary =
        credentialStore.rename(id, label)

    suspend fun refreshAccountUsage(): Unit = usage.refresh()

    suspend fun consumeUsageReset(creditId: String): CodexRateLimitResetOutcome {
        if (creditId.isBlank()) throw globalRejection(BusinessErrorCode.INVALID_REQUEST, "A specific reset credit is required.")
        return reset.withLock {
            usage.consumeResetAttempt(usage.createResetAttempt(creditId))
        }
    }

    override fun close() {
        try { usage.close() } finally { owner.cancel() }
    }

    internal suspend fun closeAndJoin() {
        close()
        owner.cancelAndJoin()
    }
}

private fun OpenAiAuthState.toSummary(): SettingsAuthenticationState = when (this) {
    is OpenAiAuthState.Authenticated -> SettingsAuthenticationState.Authenticated(
        credentials.accountId?.takeIf(String::isNotBlank), credentials.planType,
        credentials.email?.takeIf(String::isNotBlank),
    )
    is OpenAiAuthState.Unavailable -> SettingsAuthenticationState.Unavailable(this)
}

private fun CodexAccountUsageState.toSummary(): SettingsAccountUsageState = when (this) {
    CodexAccountUsageState.Unavailable -> SettingsAccountUsageState.Unavailable
    is CodexAccountUsageState.Loading -> SettingsAccountUsageState.Loading(previous)
    is CodexAccountUsageState.Available -> SettingsAccountUsageState.Available(snapshot)
    is CodexAccountUsageState.Failed -> SettingsAccountUsageState.Failed(message, previous)
    is CodexAccountUsageState.Redeeming -> SettingsAccountUsageState.Redeeming(snapshot)
}
