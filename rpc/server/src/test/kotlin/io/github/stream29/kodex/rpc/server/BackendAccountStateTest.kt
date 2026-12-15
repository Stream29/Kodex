@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.openai.client.contract.OpenAiModelCatalogFetchResult
import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.settings.contract.SettingsAccountUsageState
import io.github.stream29.kodex.app.settings.contract.SettingsAuthenticationState
import io.github.stream29.kodex.cli.auth.BackendProviderStore
import io.github.stream29.kodex.cli.auth.CredentialWritePayload
import io.github.stream29.kodex.cli.auth.InMemoryProviderRepository
import io.github.stream29.kodex.cli.settings.UnifiedSettings
import io.github.stream29.kodex.cli.settings.UnifiedSettingsPersistence
import io.github.stream29.kodex.cli.settings.UnifiedSettingsStore
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.accountusage.CodexRateLimitResetOutcome
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.contract.OpenAiLoginClient
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.test.*
import kotlin.time.Clock
import kotlin.time.Instant

val backendAccountStateTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("only the exact nonblank credit reaches the provider and refresh failure retains its outcome") {
        coroutineScope {
            val requests = mutableListOf<CodexRateLimitResetConsumeRequest>()
            var failReload = false
            val client = mockOpenAiClient {
                fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(ModelsResponse()) }
                getCodexAccountUsage {
                    if (failReload) error("Synthetic usage refresh failure.")
                    OpenAiResult.Success(CodexAccountUsageResponse())
                }
                listCodexRateLimitResetCredits {
                    OpenAiResult.Success(CodexRateLimitResetCreditsResponse(availableCount = 2))
                }
                getCodexTokenUsageProfile { OpenAiResult.Success(CodexTokenUsageProfile()) }
                consumeCodexRateLimitResetCredit { request, account ->
                    assertEquals("account-one", account.chatGptAccountId)
                    requests += request
                    failReload = true
                    OpenAiResult.Success(CodexRateLimitResetConsumeResponse(CodexRateLimitResetConsumeCode.Reset))
                }
            }
            val auth = createAccountTestStore(this, client)
            val state = BackendAccountState(this, auth.store)
            try {
                state.accountUsage.first { it is SettingsAccountUsageState.Available }
                assertFailsWith<IllegalArgumentException> { state.consumeUsageReset(" ") }
                assertTrue(requests.isEmpty())
                assertEquals(CodexRateLimitResetOutcome.Reset, state.consumeUsageReset("specific-credit"))
                assertEquals("specific-credit", requests.single().creditId)
                assertTrue(requests.single().redeemRequestId.isNotBlank())
                state.accountUsage.first { it is SettingsAccountUsageState.Failed }
            } finally {
                state.close()
                auth.close()
            }
        }
    }

    test("all definitive outcomes remain values without retries or automatic replacement credits") {
        coroutineScope {
            val seen = mutableListOf<String?>()
            var result = CodexRateLimitResetConsumeCode.NoCredit
            val client = mockOpenAiClient {
                fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(ModelsResponse()) }
                getCodexAccountUsage { OpenAiResult.Success(CodexAccountUsageResponse()) }
                listCodexRateLimitResetCredits { OpenAiResult.Success(CodexRateLimitResetCreditsResponse(availableCount = 1)) }
                getCodexTokenUsageProfile { OpenAiResult.Success(CodexTokenUsageProfile()) }
                consumeCodexRateLimitResetCredit { request, _ ->
                    seen += request.creditId
                    OpenAiResult.Success(CodexRateLimitResetConsumeResponse(result))
                }
            }
            val auth = createAccountTestStore(this, client)
            val state = BackendAccountState(this, auth.store)
            try {
                state.accountUsage.first { it is SettingsAccountUsageState.Available }
                for ((code, outcome) in listOf(
                    CodexRateLimitResetConsumeCode.NoCredit to CodexRateLimitResetOutcome.NoCredit,
                    CodexRateLimitResetConsumeCode.AlreadyRedeemed to CodexRateLimitResetOutcome.AlreadyRedeemed,
                    CodexRateLimitResetConsumeCode.NothingToReset to CodexRateLimitResetOutcome.NothingToReset,
                )) {
                    result = code
                    assertEquals(outcome, state.consumeUsageReset("chosen"))
                }
                assertEquals(listOf<String?>("chosen", "chosen", "chosen"), seen)
            } finally {
                state.close()
                auth.close()
            }
        }
    }

    test("per-provider account usage stays isolated across OAuth providers") {
        coroutineScope {
            val client = mockOpenAiClient {
                fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(ModelsResponse()) }
                getCodexAccountUsage { OpenAiResult.Success(CodexAccountUsageResponse()) }
                listCodexRateLimitResetCredits { OpenAiResult.Success(CodexRateLimitResetCreditsResponse(availableCount = 1)) }
                getCodexTokenUsageProfile { OpenAiResult.Success(CodexTokenUsageProfile()) }
                consumeCodexRateLimitResetCredit { _, _ ->
                    OpenAiResult.Success(CodexRateLimitResetConsumeResponse(CodexRateLimitResetConsumeCode.Reset))
                }
            }
            val auth = createAccountTestStore(this, client)
            val state = BackendAccountState(this, auth.store)
            try {
                state.getProviderAccountUsageFlow("cred-1").first { it is SettingsAccountUsageState.Available }
                state.getProviderAccountUsageFlow("cred-2").first { it is SettingsAccountUsageState.Available }
                assertEquals(CodexRateLimitResetOutcome.Reset, state.consumeProviderUsageReset("cred-1", "chosen"))
                assertIs<SettingsAccountUsageState.Available>(state.getProviderAccountUsage("cred-2"))
            } finally {
                state.close()
                auth.close()
            }
        }
    }

    test("authentication projection excludes credentials and observer cancellation leaves the shared store alive") {
        coroutineScope {
            var requests = 0
            val client = mockOpenAiClient {
                fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(ModelsResponse()) }
                getCodexAccountUsage { requests++; OpenAiResult.Success(CodexAccountUsageResponse()) }
                listCodexRateLimitResetCredits { OpenAiResult.Success(CodexRateLimitResetCreditsResponse(availableCount = 0)) }
                getCodexTokenUsageProfile { OpenAiResult.Success(CodexTokenUsageProfile()) }
            }
            val auth = createAccountTestStore(this, client)
            val state = BackendAccountState(this, auth.store)
            try {
                val summary = assertIs<SettingsAuthenticationState.Authenticated>(state.authentication.value)
                assertEquals("account-one", summary.accountId)
                assertFalse("private-access-token" in summary.toString())
                state.accountUsage.first { it is SettingsAccountUsageState.Available }
                val observer = launch { state.accountUsage.collect() }
                observer.cancelAndJoin()
                val before = requests
                state.refreshAccountUsage()
                assertTrue(requests > before)
            } finally {
                state.close()
                auth.close()
            }
        }
    }
}

private class AccountTestAuthStore(
    val unified: UnifiedSettingsStore,
    val store: BackendProviderStore,
) : AutoCloseable {
    override fun close() = store.close()
}

private suspend fun createAccountTestStore(
    scope: CoroutineScope,
    client: OpenAiClient,
): AccountTestAuthStore {
    val now = Instant.fromEpochSeconds(1_700_000_000)
    val repo = InMemoryProviderRepository()
    repo.createOAuth(
        id = "cred-1",
        label = "Primary",
        payload = CredentialWritePayload(
            authMode = "chatgpt",
            accountId = "account-one",
            email = null,
            planType = null,
            tokens = OpenAiSubscriptionTokens("id-one", "private-access-token", "refresh-one", "account-one"),
            expiresAt = Instant.fromEpochSeconds(1_700_100_000),
            lastRefreshAt = now,
        ),
        now = now,
    )
    repo.createOAuth(
        id = "cred-2",
        label = "Secondary",
        payload = CredentialWritePayload(
            authMode = "chatgpt",
            accountId = "account-two",
            email = null,
            planType = null,
            tokens = OpenAiSubscriptionTokens("id-two", "second", "refresh-two", "account-two"),
            expiresAt = Instant.fromEpochSeconds(1_700_100_000),
            lastRefreshAt = now,
        ),
        now = now,
    )
    val unified = UnifiedSettingsStore.open(
        object : UnifiedSettingsPersistence {
            private var value: UnifiedSettings? = null
            override suspend fun load(defaults: UnifiedSettings): UnifiedSettings = value ?: defaults
            override suspend fun save(value: UnifiedSettings) {
                this.value = value
            }
        },
        defaultBackendSettings().copy(
            newSession = defaultBackendSettings().newSession.copy(providerConfig = FixtureProvider.toSelection().copy(providerId = "cred-1")),
        ),
    )
    val loginClient = object : OpenAiLoginClient {
        override fun authorizationUrl(request: OpenAiLoginAuthorization): String = error("unused")
        override suspend fun exchangeAuthorizationCode(request: OpenAiAuthorizationCodeExchange) = error("unused")
        override suspend fun refreshSubscriptionTokens(refreshToken: String) = error("unused")
    }
    val clock = object : Clock {
        override fun now(): Instant = now
    }
    val store = BackendProviderStore(
        owner = scope,
        repository = repo,
        settingsStore = unified.backendStore,
        loginClient = loginClient,
        openAiClient = client,
        clock = clock,
        waitMaintenance = { awaitCancellation() },
    )
    store.start()
    return AccountTestAuthStore(unified, store)
}
