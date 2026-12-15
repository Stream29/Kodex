@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.openai.modelcatalog

import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CoroutineScope
import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import io.github.stream29.kodex.openai.ProviderTarget
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.BuiltInModelCatalog
import io.github.stream29.kodex.openai.ModelCatalogFailureReason
import io.github.stream29.kodex.openai.ModelCatalogRefreshOutcome
import io.github.stream29.kodex.openai.ModelCatalogSource
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.ModelsResponse
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.client.contract.OpenAiModelCatalogFetchResult
import io.github.stream29.kodex.openai.client.contract.OpenAiRetryAfter
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant



private fun acct(id: String, token: String = id): ProviderCatalogConfig = ProviderCatalogConfig(
    "test", ProviderTarget("https://example.invalid", token, id, protocol = OpenAiResponsesProtocol.ChatGptOAuth),
    enrichWithBuiltIn = false,
)

private fun remoteEntry(slug: String): ModelInfo =
    ModelInfo(slug = OpenAiModelId(slug), displayName = slug, contextWindow = 500_000L, maxContextWindow = 872_000L)

private val BaseInstant = Instant.parse("2026-12-07T00:00:00Z")

val modelCatalogRefreshAndScheduleTest by testSuite(testConfig = TestConfig.testScope(isEnabled = false)) {
    test("transient failures back off 30s, 1m, 2m, 4m, 5m with jitter, recover, and then refresh every 15m") {
        runTest {
            val auth = MutableStateFlow(acct("a"))
            var attempts = 0
            val responses = ArrayDeque<OpenAiModelCatalogFetchResult>(
                listOf(
                    OpenAiModelCatalogFetchResult.TransportFailure(timedOut = false), // #1 -> 30s * 1.1 = 33s
                    OpenAiModelCatalogFetchResult.HttpFailure(503),                   // #2 -> 60s * 1.1 = 66s
                    OpenAiModelCatalogFetchResult.HttpFailure(408),                   // #3 -> 120s * 1.1 = 132s
                    OpenAiModelCatalogFetchResult.TransportFailure(timedOut = true),  // #4 -> 240s * 1.1 = 264s
                    OpenAiModelCatalogFetchResult.HttpFailure(500),                   // #5 -> 300s * 1.1 = 330s
                    OpenAiModelCatalogFetchResult.HttpFailure(502),                   // #6 -> capped 300s * 1.1 = 330s
                    OpenAiModelCatalogFetchResult.Success(ModelsResponse(listOf(remoteEntry("gpt-6.1-terra")))),
                    OpenAiModelCatalogFetchResult.Success(ModelsResponse(listOf(remoteEntry("gpt-6.2-sol")))),
                ),
            )
            val client = mockOpenAiClient {
                fetchModelCatalog {
                    attempts++
                    responses.removeFirst()
                }
            }
            val catalog = OpenAiModelCatalogStoreImpl(
                scope = CoroutineScope(backgroundScope.coroutineContext + SupervisorJob(backgroundScope.coroutineContext[Job])),
                client = client,
                providerConfigFlow = auth,
                wallClock = { BaseInstant + testScheduler.currentTime.milliseconds },
                timeSource = testScheduler.timeSource,
                jitterFraction = { 0.1 },
            )
            try {
                runCurrent()
                assertEquals(1, attempts)
                assertEquals(ModelCatalogSource.BuiltIn, catalog.status.value.source)
                assertEquals(ModelCatalogFailureReason.ConnectionFailed, catalog.status.value.lastAttempt?.failureReason)
                assertEquals(BaseInstant + 33.seconds, catalog.status.value.nextAutoRefreshAt)

                advanceTimeBy(32.seconds); runCurrent()
                assertEquals(1, attempts)
                advanceTimeBy(1.seconds); runCurrent()
                assertEquals(2, attempts)
                assertEquals(ModelCatalogFailureReason.HttpStatus, catalog.status.value.lastAttempt?.failureReason)
                assertEquals(503, catalog.status.value.lastAttempt?.httpStatus)

                advanceTimeBy(66.seconds); runCurrent()
                assertEquals(3, attempts)
                assertEquals(408, catalog.status.value.lastAttempt?.httpStatus)

                advanceTimeBy(132.seconds); runCurrent()
                assertEquals(4, attempts)
                assertEquals(ModelCatalogFailureReason.Timeout, catalog.status.value.lastAttempt?.failureReason)

                advanceTimeBy(264.seconds); runCurrent()
                assertEquals(5, attempts)

                advanceTimeBy(330.seconds); runCurrent()
                assertEquals(6, attempts)
                assertEquals(502, catalog.status.value.lastAttempt?.httpStatus)

                // #7 succeeds -> source Remote, resets backoff, schedules 15m periodic refresh
                advanceTimeBy(330.seconds); runCurrent()
                assertEquals(7, attempts)
                assertEquals(ModelCatalogSource.Remote, catalog.status.value.source)
                assertEquals(listOf(OpenAiModelId("gpt-6.1-terra")), catalog.models.value.map { it.slug })
                assertNotNull(catalog.status.value.lastSucceededAt)
                assertEquals(catalog.status.value.lastSucceededAt!! + 15.minutes, catalog.status.value.nextAutoRefreshAt)

                // 15m later -> periodic refresh #8
                advanceTimeBy(14.minutes + 59.seconds); runCurrent()
                assertEquals(7, attempts)
                advanceTimeBy(1.seconds); runCurrent()
                assertEquals(8, attempts)
                assertEquals(listOf(OpenAiModelId("gpt-6.2-sol")), catalog.models.value.map { it.slug })
            } finally {
                catalog.close()
            }
        }
    }

    test("429 Retry-After governs auto and manual refresh and survives same-account credential renewal") {
        runTest {
            val auth = MutableStateFlow(acct("a", "tok-1"))
            var attempts = 0
            val responses = ArrayDeque<OpenAiModelCatalogFetchResult>(
                listOf(
                    OpenAiModelCatalogFetchResult.HttpFailure(429, OpenAiRetryAfter.Delay(90.seconds)),
                    OpenAiModelCatalogFetchResult.Success(ModelsResponse(listOf(remoteEntry("gpt-6.1-terra")))),
                ),
            )
            val client = mockOpenAiClient {
                fetchModelCatalog {
                    attempts++
                    responses.removeFirst()
                }
            }
            val catalog = OpenAiModelCatalogStoreImpl(
                scope = CoroutineScope(backgroundScope.coroutineContext + SupervisorJob(backgroundScope.coroutineContext[Job])),
                client = client,
                providerConfigFlow = auth,
                wallClock = { BaseInstant + testScheduler.currentTime.milliseconds },
                timeSource = testScheduler.timeSource,
                jitterFraction = { 0.0 },
            )
            try {
                runCurrent()
                assertEquals(1, attempts)
                assertEquals(BaseInstant + 90.seconds, catalog.status.value.nextAutoRefreshAt)

                // Manual refresh even after 20s (>10s cooldown) is still blocked by 90s Retry-After
                advanceTimeBy(20.seconds); runCurrent()
                val blocked = catalog.refresh()
                assertEquals(ModelCatalogRefreshOutcome.Cooldown, blocked.outcome)
                assertEquals(BaseInstant + 90.seconds, blocked.retryAfterAt)
                assertEquals(1, attempts)

                // Same-account token renewal MUST NOT clear Retry-After
                auth.value = acct("a", "tok-2")
                runCurrent()
                assertEquals(1, attempts)
                val stillBlocked = catalog.refresh()
                assertEquals(ModelCatalogRefreshOutcome.Cooldown, stillBlocked.outcome)
                assertEquals(BaseInstant + 90.seconds, stillBlocked.retryAfterAt)

                // Once 90s passes, automatic refresh runs and succeeds
                advanceTimeBy(70.seconds); runCurrent()
                assertEquals(2, attempts)
                assertEquals(ModelCatalogSource.Remote, catalog.status.value.source)
            } finally {
                catalog.close()
            }
        }
    }

    test("401/403 and decode failures keep last snapshot, use 15m interval instead of short backoff, and retry on auth change") {
        runTest {
            val auth = MutableStateFlow(acct("a", "tok-1"))
            var attempts = 0
            val responses = ArrayDeque<OpenAiModelCatalogFetchResult>(
                listOf(
                    OpenAiModelCatalogFetchResult.Success(ModelsResponse(listOf(remoteEntry("gpt-6.1-terra")))),
                    OpenAiModelCatalogFetchResult.HttpFailure(403),
                    OpenAiModelCatalogFetchResult.DecodeFailure,
                    OpenAiModelCatalogFetchResult.Success(ModelsResponse(listOf(remoteEntry("gpt-6.2-sol")))),
                ),
            )
            val client = mockOpenAiClient {
                fetchModelCatalog {
                    attempts++
                    responses.removeFirst()
                }
            }
            val catalog = OpenAiModelCatalogStoreImpl(
                scope = CoroutineScope(backgroundScope.coroutineContext + SupervisorJob(backgroundScope.coroutineContext[Job])),
                client = client,
                providerConfigFlow = auth,
                wallClock = { BaseInstant + testScheduler.currentTime.milliseconds },
                timeSource = testScheduler.timeSource,
                jitterFraction = { 0.0 },
            )
            try {
                runCurrent()
                assertEquals(1, attempts)
                assertEquals(ModelCatalogSource.Remote, catalog.status.value.source)

                advanceTimeBy(15.seconds); runCurrent()
                val failed403 = catalog.refresh()
                assertEquals(ModelCatalogRefreshOutcome.Failed, failed403.outcome)
                assertEquals(ModelCatalogSource.Remote, failed403.status.source)
                assertEquals(listOf(OpenAiModelId("gpt-6.1-terra")), catalog.models.value.map { it.slug })
                assertEquals(403, failed403.status.lastAttempt?.httpStatus)
                assertEquals(BaseInstant + 15.seconds + 15.minutes, failed403.status.nextAutoRefreshAt)

                // No short 30s retry!
                advanceTimeBy(2.minutes); runCurrent()
                assertEquals(2, attempts)

                // Manual refresh gets DecodeFailure -> still 15m, keeps remote snapshot
                val failedDecode = catalog.refresh()
                assertEquals(ModelCatalogRefreshOutcome.Failed, failedDecode.outcome)
                assertEquals(ModelCatalogFailureReason.DecodeFailed, failedDecode.status.lastAttempt?.failureReason)
                assertEquals(ModelCatalogSource.Remote, failedDecode.status.source)

                // Same-account auth credential update triggers immediate retry
                auth.value = acct("a", "tok-2")
                runCurrent()
                assertEquals(4, attempts)
                assertEquals(listOf(OpenAiModelId("gpt-6.2-sol")), catalog.models.value.map { it.slug })
            } finally {
                catalog.close()
            }
        }
    }

    test("coalesces concurrent refreshes, enforces 10s manual cooldown, marks equal-to-builtin as remote, and isolates caller disconnect") {
        runTest {
            val auth = MutableStateFlow(acct("a"))
            var attempts = 0
            val gate1 = CompletableDeferred<Unit>()
            val gate2 = CompletableDeferred<Unit>()
            val client = mockOpenAiClient {
                fetchModelCatalog {
                    attempts++
                    when (attempts) {
                        1 -> {
                            gate1.await()
                            // Exact same list as BuiltInModelCatalog -> source must STILL be Remote!
                            OpenAiModelCatalogFetchResult.Success(ModelsResponse(BuiltInModelCatalog))
                        }
                        else -> {
                            gate2.await()
                            OpenAiModelCatalogFetchResult.Success(ModelsResponse(listOf(remoteEntry("gpt-6.1-terra"))))
                        }
                    }
                }
            }
            val catalog = OpenAiModelCatalogStoreImpl(
                scope = CoroutineScope(backgroundScope.coroutineContext + SupervisorJob(backgroundScope.coroutineContext[Job])),
                client = client,
                providerConfigFlow = auth,
                wallClock = { BaseInstant + testScheduler.currentTime.milliseconds },
                timeSource = testScheduler.timeSource,
                jitterFraction = { 0.0 },
            )
            try {
                runCurrent()
                assertEquals(1, attempts)
                assertTrue(catalog.status.value.refreshing)

                // Two concurrent manual calls join the in-flight startup fetch -> still only 1 upstream call
                val m1 = async { catalog.refresh() }
                val m2 = async { catalog.refresh() }
                runCurrent()
                assertEquals(1, attempts)

                gate1.complete(Unit)
                val r1 = m1.await()
                val r2 = m2.await()
                assertEquals(ModelCatalogRefreshOutcome.Succeeded, r1.outcome)
                assertEquals(ModelCatalogRefreshOutcome.Succeeded, r2.outcome)
                assertEquals(ModelCatalogSource.Remote, r1.status.source)
                assertEquals(BuiltInModelCatalog, catalog.models.value)

                // Immediately calling refresh() hits 10s cooldown
                val cooled = catalog.refresh()
                assertEquals(ModelCatalogRefreshOutcome.Cooldown, cooled.outcome)
                assertEquals(BaseInstant + 10.seconds, cooled.retryAfterAt)
                assertEquals(1, attempts)

                // After 10s, manual refresh ignores 15m freshness; cancelling the caller does NOT cancel the shared fetch
                advanceTimeBy(10.seconds); runCurrent()
                val callerJob = launch { catalog.refresh() }
                runCurrent()
                assertEquals(2, attempts)
                assertTrue(catalog.status.value.refreshing)
                callerJob.cancelAndJoin()
                runCurrent()
                assertTrue(catalog.status.value.refreshing)

                gate2.complete(Unit)
                runCurrent()
                assertFalse(catalog.status.value.refreshing)
                assertEquals(listOf(OpenAiModelId("gpt-6.1-terra")), catalog.models.value.map { it.slug })
            } finally {
                gate1.complete(Unit)
                gate2.complete(Unit)
                catalog.close()
            }
        }
    }

    test("A -> B -> A prevents late first-A response from overwriting second-A and discards previous snapshot/diagnostics on switch") {
        runTest {
            val auth = MutableStateFlow(acct("a", "a-1"))
            val releaseFirstA = CompletableDeferred<Unit>()
            val firstACancelled = CompletableDeferred<Unit>()
            var attempts = 0
            val client = mockOpenAiClient {
                fetchModelCatalog {
                    attempts++
                    when (attempts) {
                        1 -> {
                            try {
                                awaitCancellation()
                            } catch (_: CancellationException) {
                                firstACancelled.complete(Unit)
                                withContext(NonCancellable) { releaseFirstA.await() }
                            }
                            OpenAiModelCatalogFetchResult.Success(ModelsResponse(listOf(remoteEntry("stale-a"))))
                        }
                        2 -> OpenAiModelCatalogFetchResult.Success(ModelsResponse(listOf(remoteEntry("account-b"))))
                        else -> OpenAiModelCatalogFetchResult.Success(ModelsResponse(listOf(remoteEntry("fresh-a"))))
                    }
                }
            }
            val catalog = OpenAiModelCatalogStoreImpl(
                scope = CoroutineScope(backgroundScope.coroutineContext + SupervisorJob(backgroundScope.coroutineContext[Job])),
                client = client,
                providerConfigFlow = auth,
                wallClock = { BaseInstant + testScheduler.currentTime.milliseconds },
                timeSource = testScheduler.timeSource,
                jitterFraction = { 0.0 },
            )
            try {
                runCurrent()
                val waitingA = async { catalog.refresh() }
                runCurrent()

                // Switch A -> B: supersedes waitingA, cancels firstA, loads account-b
                auth.value = acct("b", "b-1")
                runCurrent()
                assertTrue(firstACancelled.isCompleted)
                assertEquals(ModelCatalogRefreshOutcome.Superseded, waitingA.await().outcome)
                assertEquals(listOf(OpenAiModelId("account-b")), catalog.models.value.map { it.slug })

                // Switch B -> A: discards account-b immediately and re-fetches fresh-a
                auth.value = acct("a", "a-2")
                runCurrent()
                assertEquals(listOf(OpenAiModelId("fresh-a")), catalog.models.value.map { it.slug })

                // Late first-A completion MUST NOT overwrite fresh-a!
                releaseFirstA.complete(Unit)
                runCurrent()
                assertEquals(listOf(OpenAiModelId("fresh-a")), catalog.models.value.map { it.slug })

                catalog.close()
                assertEquals(ModelCatalogRefreshOutcome.Unavailable, catalog.refresh().outcome)
            } finally {
                releaseFirstA.complete(Unit)
                catalog.close()
            }
        }
    }

    test("20s refresh budget enforces timeout and close cancels without recording upstream failure") {
        runTest {
            val auth = MutableStateFlow(acct("a"))
            val client = mockOpenAiClient {
                fetchModelCatalog { awaitCancellation() }
            }
            val catalog = OpenAiModelCatalogStoreImpl(
                scope = CoroutineScope(backgroundScope.coroutineContext + SupervisorJob(backgroundScope.coroutineContext[Job])),
                client = client,
                providerConfigFlow = auth,
                wallClock = { BaseInstant + testScheduler.currentTime.milliseconds },
                timeSource = testScheduler.timeSource,
                jitterFraction = { 0.0 },
            )
            try {
                runCurrent()
                assertTrue(catalog.status.value.refreshing)
                advanceTimeBy(20.seconds); runCurrent()
                assertFalse(catalog.status.value.refreshing)
                assertEquals(ModelCatalogFailureReason.Timeout, catalog.status.value.lastAttempt?.failureReason)

                // Start another refresh and close while in flight -> Unavailable, does not overwrite lastAttempt
                val beforeCloseAttempt = catalog.status.value.lastAttempt
                val pending = async { catalog.refresh() }
                runCurrent()
                catalog.close()
                runCurrent()
                assertEquals(ModelCatalogRefreshOutcome.Unavailable, pending.await().outcome)
                assertEquals(beforeCloseAttempt, catalog.status.value.lastAttempt)
            } finally {
                catalog.close()
            }
        }
    }
}
