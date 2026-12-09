@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.openai.accountusage

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.CodexAccountRateLimitStatus
import io.github.stream29.kodex.openai.CodexAccountUsageResponse
import io.github.stream29.kodex.openai.CodexRateLimitResetConsumeCode
import io.github.stream29.kodex.openai.CodexRateLimitResetConsumeResponse
import io.github.stream29.kodex.openai.CodexRateLimitResetCreditsResponse
import io.github.stream29.kodex.openai.CodexRateLimitWindow
import io.github.stream29.kodex.openai.CodexTokenUsageProfile
import io.github.stream29.kodex.openai.OpenAiAuthState
import io.github.stream29.kodex.openai.OpenAiResult
import io.github.stream29.kodex.openai.OpenAiSubscriptionAuthState
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.client.contract.OpenAiAuthStore
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.assertEquals
import kotlin.test.assertIs

val codexAccountUsageStoreTargetTest by testSuite(testConfig = TestConfig.testScope(isEnabled = false)) {
    test("per-provider targetFlow routes usage and reset requests to the provider target and isolates account switches") {
        runTest {
            val targetA = ProviderTarget(
                baseUrl = "https://chatgpt.com/backend-api/codex",
                bearerToken = "tok-a",
                chatGptAccountId = "acct-a",
                accountBaseUrl = "https://chatgpt.com/backend-api",
            )
            val targetB = ProviderTarget(
                baseUrl = "https://chatgpt.com/backend-api/codex",
                bearerToken = "tok-b",
                chatGptAccountId = "acct-b",
                accountBaseUrl = "https://chatgpt.com/backend-api",
            )
            val observedUsageTargets = mutableListOf<ProviderTarget?>()
            val observedConsumeTargets = mutableListOf<ProviderTarget?>()

            val client = mockOpenAiClient {
                getCodexAccountUsageWithTarget { target ->
                    observedUsageTargets += target
                    val percent = if (target?.chatGptAccountId == "acct-a") 25L else 80L
                    OpenAiResult.Success(
                        CodexAccountUsageResponse(
                            rateLimit = CodexAccountRateLimitStatus(
                                allowed = true,
                                limitReached = false,
                                primaryWindow = CodexRateLimitWindow(
                                    usedPercent = percent,
                                    limitWindowSeconds = 18_000,
                                    resetAfterSeconds = 600,
                                    resetAt = 1_800_000_000,
                                ),
                            ),
                        ),
                    )
                }
                listCodexRateLimitResetCreditsWithTarget {
                    OpenAiResult.Success(CodexRateLimitResetCreditsResponse(credits = emptyList(), availableCount = 1))
                }
                getCodexTokenUsageProfileWithTarget {
                    OpenAiResult.Success(CodexTokenUsageProfile())
                }
                consumeCodexRateLimitResetCreditWithTarget { _, _, target ->
                    observedConsumeTargets += target
                    OpenAiResult.Success(CodexRateLimitResetConsumeResponse(code = CodexRateLimitResetConsumeCode.Reset))
                }
            }

            val targets = MutableStateFlow<ProviderTarget?>(targetA)
            val store = backgroundScope.ownedCodexAccountUsageStore(client = client, targetFlow = targets)
            try {
                runCurrent()
                val availableA = assertIs<CodexAccountUsageState.Available>(store.state.value)
                assertEquals(25L, availableA.snapshot.rateLimits.single().primaryWindow?.usedPercent)
                assertEquals(listOf<ProviderTarget?>(targetA), observedUsageTargets)

                val attempt = store.createResetAttempt()
                val outcome = store.consumeResetAttempt(attempt)
                assertEquals(CodexRateLimitResetOutcome.Reset, outcome)
                assertEquals(listOf<ProviderTarget?>(targetA), observedConsumeTargets)

                // Switching to targetB fetches usage for acct-b
                targets.value = targetB
                runCurrent()
                val availableB = assertIs<CodexAccountUsageState.Available>(store.state.value)
                assertEquals(80L, availableB.snapshot.rateLimits.single().primaryWindow?.usedPercent)
                assertEquals(targetB, observedUsageTargets.last())

                // Clearing target transitions to Unavailable
                targets.value = null
                runCurrent()
                assertEquals(CodexAccountUsageState.Unavailable, store.state.value)
            } finally {
                store.close()
            }
        }
    }

    test("authStore with targetForAccount routes requests through derived ProviderTarget") {
        runTest {
            val authStore = object : OpenAiAuthStore {
                override val state = MutableStateFlow<OpenAiAuthState>(
                    OpenAiAuthState.Authenticated(
                        OpenAiSubscriptionAuthState(
                            accessToken = "oauth-tok-1",
                            accountId = "acct-oauth-1",
                            credentialId = "prov-1",
                        ),
                    ),
                )
            }
            var capturedTarget: ProviderTarget? = null
            val client = mockOpenAiClient {
                getCodexAccountUsageWithTarget { target ->
                    capturedTarget = target
                    OpenAiResult.Success(CodexAccountUsageResponse())
                }
                listCodexRateLimitResetCreditsWithTarget {
                    OpenAiResult.Success(CodexRateLimitResetCreditsResponse(credits = emptyList(), availableCount = 0))
                }
                getCodexTokenUsageProfileWithTarget {
                    OpenAiResult.Success(CodexTokenUsageProfile())
                }
            }

            val store = backgroundScope.ownedCodexAccountUsageStore(
                client = client,
                authStore = authStore,
                targetForAccount = { creds ->
                    ProviderTarget(
                        baseUrl = "https://chatgpt.com/backend-api/codex",
                        bearerToken = creds.accessToken,
                        chatGptAccountId = creds.accountId,
                        accountBaseUrl = "https://custom-account.example.com/backend-api",
                    )
                },
            )
            try {
                runCurrent()
                assertIs<CodexAccountUsageState.Available>(store.state.value)
                assertEquals("oauth-tok-1", capturedTarget?.bearerToken)
                assertEquals("acct-oauth-1", capturedTarget?.chatGptAccountId)
                assertEquals("https://custom-account.example.com/backend-api", capturedTarget?.accountBaseUrl)
            } finally {
                store.close()
            }
        }
    }
}
