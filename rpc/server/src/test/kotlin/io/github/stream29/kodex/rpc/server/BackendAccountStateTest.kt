@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.rpc.server

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.settings.contract.SettingsAccountUsageState
import io.github.stream29.kodex.app.settings.contract.SettingsAuthenticationState
import io.github.stream29.kodex.cli.auth.BackendOpenAiCredentialStore
import io.github.stream29.kodex.cli.auth.CredentialWritePayload
import io.github.stream29.kodex.cli.auth.InMemoryOpenAiCredentialRepository
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.accountusage.CodexRateLimitResetOutcome
import io.github.stream29.kodex.openai.client.contract.OpenAiLoginClient
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.*
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

val backendAccountStateTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("only the exact nonblank credit reaches the provider and refresh failure retains its outcome") {
        coroutineScope {
            val auth = createAccountTestStore(this)
            val requests = mutableListOf<CodexRateLimitResetConsumeRequest>()
            var failReload = false
            val client = mockOpenAiClient {
                getCodexAccountUsage {
                    if (failReload) error("Synthetic usage refresh failure.")
                    OpenAiResult.Success(CodexAccountUsageResponse())
                }
                listCodexRateLimitResetCredits {
                    OpenAiResult.Success(CodexRateLimitResetCreditsResponse(availableCount = 2))
                }
                getCodexTokenUsageProfile { OpenAiResult.Success(CodexTokenUsageProfile()) }
                consumeCodexRateLimitResetCredit { request, account ->
                    assertEquals("account-one", account.accountId)
                    requests += request
                    failReload = true
                    OpenAiResult.Success(CodexRateLimitResetConsumeResponse(CodexRateLimitResetConsumeCode.Reset))
                }
            }
            val state = BackendAccountState(this, auth.store, client)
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
            val auth = createAccountTestStore(this)
            val seen = mutableListOf<String?>()
            var result = CodexRateLimitResetConsumeCode.NoCredit
            val client = mockOpenAiClient {
                getCodexAccountUsage { OpenAiResult.Success(CodexAccountUsageResponse()) }
                listCodexRateLimitResetCredits { OpenAiResult.Success(CodexRateLimitResetCreditsResponse(availableCount = 1)) }
                getCodexTokenUsageProfile { OpenAiResult.Success(CodexTokenUsageProfile()) }
                consumeCodexRateLimitResetCredit { request, _ ->
                    seen += request.creditId
                    OpenAiResult.Success(CodexRateLimitResetConsumeResponse(result))
                }
            }
            val state = BackendAccountState(this, auth.store, client)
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
    test("account switch clears fallback and cannot erase an already received consume result") {
        coroutineScope {
            val auth = createAccountTestStore(this)
            val secondFetch = CompletableDeferred<Unit>()
            val client = mockOpenAiClient {
                getCodexAccountUsage {
                    if ((auth.store.state.value as? OpenAiAuthState.Authenticated)?.credentials?.accountId == "account-two") {
                        secondFetch.complete(Unit)
                        awaitCancellation()
                    }
                    OpenAiResult.Success(CodexAccountUsageResponse())
                }
                listCodexRateLimitResetCredits { OpenAiResult.Success(CodexRateLimitResetCreditsResponse(availableCount = 1)) }
                getCodexTokenUsageProfile { OpenAiResult.Success(CodexTokenUsageProfile()) }
                consumeCodexRateLimitResetCredit { _, _ ->
                    auth.activeId.value = "cred-2"
                    // The selected ID changes before the store publishes the new account. Return
                    // the response only after the switch, otherwise the reset's own refresh can
                    // enter the deliberately stalled account-two fetch under its operation lock.
                    withTimeout(5.seconds) {
                        auth.store.state.first {
                            (it as? OpenAiAuthState.Authenticated)?.credentials?.accountId == "account-two"
                        }
                    }
                    OpenAiResult.Success(CodexRateLimitResetConsumeResponse(CodexRateLimitResetConsumeCode.Reset))
                }
            }
            val state = BackendAccountState(this, auth.store, client)
            try {
                state.accountUsage.first { it is SettingsAccountUsageState.Available }
                assertEquals(CodexRateLimitResetOutcome.Reset, state.consumeUsageReset("chosen"))
                withTimeout(5.seconds) { secondFetch.await() }
                val loading = state.accountUsage.first { it is SettingsAccountUsageState.Loading }
                assertNull(assertIs<SettingsAccountUsageState.Loading>(loading).previous)
            } finally {
                state.close()
                auth.close()
            }
        }
    }
    test("authentication projection excludes credentials and observer cancellation leaves the shared store alive") {
        coroutineScope {
            val auth = createAccountTestStore(this)
            var requests = 0
            val client = mockOpenAiClient {
                getCodexAccountUsage { requests++; OpenAiResult.Success(CodexAccountUsageResponse()) }
                listCodexRateLimitResetCredits { OpenAiResult.Success(CodexRateLimitResetCreditsResponse(availableCount = 0)) }
                getCodexTokenUsageProfile { OpenAiResult.Success(CodexTokenUsageProfile()) }
            }
            val state = BackendAccountState(this, auth.store, client)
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
    val activeId: MutableStateFlow<String?>,
    val store: BackendOpenAiCredentialStore,
) : AutoCloseable {
    override fun close() = store.close()
}

private suspend fun createAccountTestStore(scope: CoroutineScope): AccountTestAuthStore {
    val now = Instant.fromEpochSeconds(1_700_000_000)
    val repo = InMemoryOpenAiCredentialRepository()
    repo.createNew(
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
    repo.createNew(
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
    val activeId = MutableStateFlow<String?>("cred-1")
    val loginClient = object : OpenAiLoginClient {
        override fun authorizationUrl(request: OpenAiLoginAuthorization): String = error("unused")
        override suspend fun exchangeAuthorizationCode(request: OpenAiAuthorizationCodeExchange) = error("unused")
        override suspend fun refreshSubscriptionTokens(refreshToken: String) = error("unused")
    }
    val clock = object : Clock {
        override fun now(): Instant = now
    }
    val store = BackendOpenAiCredentialStore(
        owner = scope,
        repository = repo,
        selectedCredentialId = activeId,
        loginClient = loginClient,
        clock = clock,
        waitMaintenance = { awaitCancellation() },
    )
    store.start()
    return AccountTestAuthStore(activeId, store)
}
