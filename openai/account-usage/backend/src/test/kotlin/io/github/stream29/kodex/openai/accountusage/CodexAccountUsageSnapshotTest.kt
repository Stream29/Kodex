package io.github.stream29.kodex.openai.accountusage

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.CodexAccountRateLimitStatus
import io.github.stream29.kodex.openai.CodexAccountUsageResponse
import io.github.stream29.kodex.openai.CodexRateLimitResetCredit
import io.github.stream29.kodex.openai.CodexRateLimitResetCreditsResponse
import io.github.stream29.kodex.openai.CodexRateLimitResetCreditsSummary
import io.github.stream29.kodex.openai.CodexRateLimitWindow
import io.github.stream29.kodex.openai.CodexTokenUsageProfile
import io.github.stream29.kodex.openai.CodexTokenUsageProfileStats
import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import io.github.stream29.kodex.openai.ProviderTarget
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Instant

val codexAccountUsageSnapshotTest by testSuite {
    test("maps rate limits, available credits, and token usage") {
        val fetchedAt = Instant.parse("2026-08-08T01:00:00Z")
        val snapshot = buildAccountUsageSnapshot(
            usage = CodexAccountUsageResponse(
                rateLimit = CodexAccountRateLimitStatus(
                    allowed = true,
                    limitReached = false,
                    primaryWindow = CodexRateLimitWindow(
                        usedPercent = 42,
                        limitWindowSeconds = 18_000,
                        resetAfterSeconds = 900,
                        resetAt = 1_786_165_200,
                    ),
                ),
                rateLimitResetCredits = CodexRateLimitResetCreditsSummary(availableCount = 3),
            ),
            resetCredits = CodexRateLimitResetCreditsResponse(
                credits = listOf(
                    CodexRateLimitResetCredit(
                        id = "later",
                        resetType = "codex_rate_limits",
                        status = "available",
                        grantedAt = "2026-08-08T00:00:00Z",
                        expiresAt = "2026-08-10T00:00:00Z",
                    ),
                    CodexRateLimitResetCredit(
                        id = "used",
                        resetType = "codex_rate_limits",
                        status = "redeemed",
                        grantedAt = "2026-08-08T00:00:00Z",
                    ),
                    CodexRateLimitResetCredit(
                        id = "earlier",
                        resetType = "codex_rate_limits",
                        status = "available",
                        grantedAt = "invalid",
                        expiresAt = "2026-08-09T00:00:00Z",
                        title = " Full reset ",
                    ),
                ),
                availableCount = 2,
            ),
            tokenUsage = CodexTokenUsageProfile(
                CodexTokenUsageProfileStats(lifetimeTokens = 123_456),
            ),
            fetchedAt = fetchedAt,
        )

        assertEquals(42L, snapshot.rateLimits.single().primaryWindow?.usedPercent)
        assertEquals(2L, snapshot.resetCredits.availableCount)
        assertEquals(listOf("earlier", "later"), snapshot.resetCredits.credits?.map { it.id })
        assertNull(snapshot.resetCredits.credits?.first()?.grantedAt)
        assertEquals("Full reset", snapshot.resetCredits.credits?.first()?.title)
        assertEquals(123_456L, snapshot.tokenUsage?.lifetimeTokens)
        assertEquals(fetchedAt, snapshot.fetchedAt)
    }

    test("falls back to summary count when optional sections are unavailable") {
        val snapshot = buildAccountUsageSnapshot(
            usage = CodexAccountUsageResponse(
                rateLimitResetCredits = CodexRateLimitResetCreditsSummary(availableCount = 4),
            ),
            resetCredits = null,
            tokenUsage = null,
            unavailableSections = setOf(
                CodexAccountUsageSection.ResetCreditDetails,
                CodexAccountUsageSection.TokenUsage,
            ),
            fetchedAt = Instant.parse("2026-08-08T01:00:00Z"),
        )

        assertEquals(4L, snapshot.resetCredits.availableCount)
        assertNull(snapshot.resetCredits.credits)
        assertNull(snapshot.tokenUsage)
        assertEquals(
            setOf(
                CodexAccountUsageSection.ResetCreditDetails,
                CodexAccountUsageSection.TokenUsage,
            ),
            snapshot.unavailableSections,
        )
    }

    test("usage states retain only their explicitly provided snapshot") {
        val snapshot = buildAccountUsageSnapshot(
            usage = CodexAccountUsageResponse(),
            resetCredits = null,
            tokenUsage = null,
            fetchedAt = Instant.parse("2026-08-08T01:00:00Z"),
        )

        assertSame(snapshot, CodexAccountUsageState.Available(snapshot).snapshotOrNull())
        assertSame(snapshot, CodexAccountUsageState.Loading(snapshot).snapshotOrNull())
        assertSame(snapshot, CodexAccountUsageState.Failed("failure", snapshot).snapshotOrNull())
        assertSame(
            snapshot,
            CodexAccountUsageState.Redeeming(
                snapshot,
                CodexRateLimitResetAttempt("attempt"),
            ).snapshotOrNull(),
        )
        assertNull(CodexAccountUsageState.Loading().snapshotOrNull())
    }

    test("sameCodexUsageAccount identifies accounts by accountId, normalized accountBaseUrl, and bearer fallback") {
        val accountAToken1 = ProviderTarget(
            baseUrl = "https://chatgpt.com/backend-api/codex",
            bearerToken = "token-a-1",
            chatGptAccountId = "acct-a",
            accountBaseUrl = "https://chatgpt.com/backend-api",
            protocol = OpenAiResponsesProtocol.ChatGptOAuth,
        )
        val accountAToken2TrailingSlash = ProviderTarget(
            baseUrl = "https://chatgpt.com/backend-api/codex",
            bearerToken = "token-a-2",
            chatGptAccountId = "acct-a",
            accountBaseUrl = "https://chatgpt.com/backend-api///",
            protocol = OpenAiResponsesProtocol.ChatGptOAuth,
        )
        val accountADifferentBaseUrl = accountAToken1.copy(
            accountBaseUrl = "https://other.example/backend-api",
        )
        val accountANullBaseUrl = accountAToken1.copy(accountBaseUrl = null)
        val accountABlankBaseUrl = accountAToken1.copy(accountBaseUrl = "   ")
        val accountB = accountAToken1.copy(chatGptAccountId = "acct-b")

        assertTrue(accountAToken1.sameCodexUsageAccount(accountAToken2TrailingSlash))
        assertTrue(accountAToken2TrailingSlash.sameCodexUsageAccount(accountAToken1))
        assertFalse(accountAToken1.sameCodexUsageAccount(accountADifferentBaseUrl))
        assertFalse(accountAToken1.sameCodexUsageAccount(accountANullBaseUrl))
        assertTrue(accountANullBaseUrl.sameCodexUsageAccount(accountABlankBaseUrl))
        assertFalse(accountAToken1.sameCodexUsageAccount(accountB))

        val missingAccountIdToken1 = ProviderTarget(
            baseUrl = "https://chatgpt.com/backend-api/codex",
            bearerToken = "token-fallback-1",
            chatGptAccountId = null,
            accountBaseUrl = "https://chatgpt.com/backend-api",
            protocol = OpenAiResponsesProtocol.ChatGptOAuth,
        )
        val blankAccountIdSameToken = missingAccountIdToken1.copy(
            chatGptAccountId = "   ",
            accountBaseUrl = "https://chatgpt.com/backend-api/",
        )
        val missingAccountIdDifferentToken = missingAccountIdToken1.copy(
            bearerToken = "token-fallback-2",
        )
        val presentAccountIdSameToken = missingAccountIdToken1.copy(
            chatGptAccountId = "acct-a",
        )

        assertTrue(missingAccountIdToken1.sameCodexUsageAccount(blankAccountIdSameToken))
        assertFalse(missingAccountIdToken1.sameCodexUsageAccount(missingAccountIdDifferentToken))
        assertFalse(missingAccountIdToken1.sameCodexUsageAccount(presentAccountIdSameToken))
    }

    test("AccountBoundState.projectFor exposes state only for the matching account key") {
        val keyA = ProviderTarget(
            baseUrl = "https://chatgpt.com/backend-api/codex",
            bearerToken = "token-a",
            chatGptAccountId = "acct-a",
            accountBaseUrl = "https://chatgpt.com/backend-api",
            protocol = OpenAiResponsesProtocol.ChatGptOAuth,
        ).accountKey()
        val keyB = ProviderTarget(
            baseUrl = "https://chatgpt.com/backend-api/codex",
            bearerToken = "token-b",
            chatGptAccountId = "acct-b",
            accountBaseUrl = "https://chatgpt.com/backend-api",
            protocol = OpenAiResponsesProtocol.ChatGptOAuth,
        ).accountKey()
        val snapshot = buildAccountUsageSnapshot(
            usage = CodexAccountUsageResponse(),
            resetCredits = null,
            tokenUsage = null,
            fetchedAt = Instant.parse("2026-08-08T01:00:00Z"),
        )
        val states = listOf(
            CodexAccountUsageState.Loading(snapshot),
            CodexAccountUsageState.Available(snapshot),
            CodexAccountUsageState.Failed("failure", snapshot),
            CodexAccountUsageState.Redeeming(snapshot, CodexRateLimitResetAttempt("attempt-1", "credit-a")),
        )

        for (state in states) {
            assertEquals(
                CodexAccountUsageState.Loading(),
                AccountBoundState(accountKey = null, state = state).projectFor(keyA),
            )
            assertSame(
                state,
                AccountBoundState(accountKey = keyA, state = state).projectFor(keyA),
            )
            assertEquals(
                CodexAccountUsageState.Loading(),
                AccountBoundState(accountKey = keyA, state = state).projectFor(keyB),
            )
        }
    }

    test("containsAvailableResetCredit requires available credit details containing the exact credit id") {
        val fetchedAt = Instant.parse("2026-08-08T01:00:00Z")
        val withAvailableCredits = buildAccountUsageSnapshot(
            usage = CodexAccountUsageResponse(),
            resetCredits = CodexRateLimitResetCreditsResponse(
                credits = listOf(
                    CodexRateLimitResetCredit(
                        id = "credit-b-1",
                        resetType = "codex_rate_limits",
                        status = "available",
                        grantedAt = "2026-08-08T00:00:00Z",
                    ),
                    CodexRateLimitResetCredit(
                        id = "credit-redeemed",
                        resetType = "codex_rate_limits",
                        status = "redeemed",
                        grantedAt = "2026-08-08T00:00:00Z",
                    ),
                ),
                availableCount = 1,
            ),
            tokenUsage = null,
            fetchedAt = fetchedAt,
        )
        assertTrue(withAvailableCredits.containsAvailableResetCredit("credit-b-1"))
        assertFalse(withAvailableCredits.containsAvailableResetCredit("credit-a-1"))
        assertFalse(withAvailableCredits.containsAvailableResetCredit("credit-redeemed"))
        assertFalse(withAvailableCredits.containsAvailableResetCredit(" credit-b-1 "))
        assertFalse(withAvailableCredits.containsAvailableResetCredit(""))

        val withEmptyCredits = buildAccountUsageSnapshot(
            usage = CodexAccountUsageResponse(),
            resetCredits = CodexRateLimitResetCreditsResponse(
                credits = emptyList(),
                availableCount = 0,
            ),
            tokenUsage = null,
            fetchedAt = fetchedAt,
        )
        assertFalse(withEmptyCredits.containsAvailableResetCredit("credit-b-1"))

        val withNullCredits = buildAccountUsageSnapshot(
            usage = CodexAccountUsageResponse(
                rateLimitResetCredits = CodexRateLimitResetCreditsSummary(availableCount = 2),
            ),
            resetCredits = null,
            tokenUsage = null,
            fetchedAt = fetchedAt,
        )
        assertFalse(withNullCredits.containsAvailableResetCredit("credit-b-1"))

        val withUnavailableDetailsSection = buildAccountUsageSnapshot(
            usage = CodexAccountUsageResponse(),
            resetCredits = CodexRateLimitResetCreditsResponse(
                credits = listOf(
                    CodexRateLimitResetCredit(
                        id = "credit-b-1",
                        resetType = "codex_rate_limits",
                        status = "available",
                        grantedAt = "2026-08-08T00:00:00Z",
                    ),
                ),
                availableCount = 1,
            ),
            tokenUsage = null,
            unavailableSections = setOf(CodexAccountUsageSection.ResetCreditDetails),
            fetchedAt = fetchedAt,
        )
        assertFalse(withUnavailableDetailsSection.containsAvailableResetCredit("credit-b-1"))
    }
}
