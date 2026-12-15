@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.openai.modelcatalog

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.ModelCatalogRefreshOutcome
import io.github.stream29.kodex.openai.ModelCatalogSource
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.ModelsResponse
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import io.github.stream29.kodex.openai.builtInCatalog
import io.github.stream29.kodex.openai.ProviderModelOverrideRule
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.openai.applyModelOverrides
import io.github.stream29.kodex.openai.availableServiceTiers
import io.github.stream29.kodex.openai.enrichModelCatalog
import io.github.stream29.kodex.openai.resolveModelInfo
import io.github.stream29.kodex.openai.client.contract.OpenAiModelCatalogFetchResult
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

private val TestBaseInstant = Instant.parse("2026-12-08T00:00:00Z")

val multiProviderModelCatalogTest by testSuite(testConfig = TestConfig.testScope(isEnabled = false)) {
    test("key rotation discards cached and late A results even after A to B to A") {
        runTest {
            val protocol = OpenAiResponsesProtocol.DeepSeekResponses
            val config = ProviderCatalogConfig("ds", ProviderTarget("https://example.invalid", "A", protocol = protocol))
            val late = CompletableDeferred<Unit>()
            var attempt = 0
            val client = mockOpenAiClient {
                fetchModelCatalogWithTarget {
                    when (++attempt) {
                        1 -> OpenAiModelCatalogFetchResult.Success(ModelsResponse(emptyList()))
                        2 -> {
                            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { late.await() }
                            OpenAiModelCatalogFetchResult.Success(ModelsResponse(listOf(ModelInfo(OpenAiModelId("stale"), "stale"))))
                        }
                        else -> OpenAiModelCatalogFetchResult.HttpFailure(401)
                    }
                }
            }
            val manager = MultiProviderModelCatalogManager(client, backgroundScope)
            try {
                manager.upsertProvider(config)
                runCurrent()
                assertEquals(emptyList(), manager.modelsFor("ds"))
                manager.upsertProvider(config.copy(target = config.target!!.copy(bearerToken = "B")))
                assertEquals(protocol.builtInCatalog, manager.modelsFor("ds"))
                runCurrent()
                manager.syncProviders(listOf(config))
                runCurrent()
                late.complete(Unit)
                runCurrent()
                assertEquals(3, attempt)
                assertEquals(protocol.builtInCatalog, manager.modelsFor("ds"))
                assertNull(manager.statusFor("ds")?.lastSucceededAt)
            } finally {
                late.complete(Unit)
                manager.close()
            }
        }
    }

    test("enrichModelCatalog overlays built-in window/reasoning without injecting serviceTiers and appends extraModelIds cleanly") {
        val remoteModels = listOf(
            // Standard OpenAI /v1/models style: missing contextWindow, reasoning, serviceTiers
            ModelInfo(slug = OpenAiModelId("gpt-6.2-sol"), displayName = "gpt-6.2-sol"),
            // Namespaced variant matching built-in prefix
            ModelInfo(slug = OpenAiModelId("openai/gpt-6.1-terra-preview"), displayName = "openai/gpt-6.1-terra-preview"),
            // Model with explicit remote window should NOT be overwritten by built-in
            ModelInfo(slug = OpenAiModelId("gpt-6.2-astra"), displayName = "Custom Astra", contextWindow = 128_000L),
            // Unknown relay model
            ModelInfo(slug = OpenAiModelId("relay-proprietary"), displayName = "relay-proprietary"),
        )
        val extraModelIds = listOf(
            OpenAiModelId("gpt-6.2-sol"), // already in remoteModels -> deduplicated
            OpenAiModelId("deepseek-r1-local"),
            OpenAiModelId("gpt-6-sol-fast-alias"),
        )
        val rules = listOf(
            ProviderModelOverrideRule(
                pattern = "gpt-6.2-sol",
                contextWindow = 400_000L,
                effectiveContextWindowPercent = 90L,
            ),
            ProviderModelOverrideRule(
                pattern = "deepseek-r1-local",
                contextWindow = 131_072L,
                effectiveContextWindowPercent = 85L,
            ),
        )

        val base = enrichModelCatalog(remoteModels, extraModelIds)
        val effective = base.map { applyModelOverrides(rules, it) }
        assertEquals(
            listOf(
                "gpt-6.2-sol",
                "openai/gpt-6.1-terra-preview",
                "gpt-6.2-astra",
                "relay-proprietary",
                "deepseek-r1-local",
                "gpt-6-sol-fast-alias",
            ),
            base.map { it.slug.value },
        )

        // BaseCatalog keeps built-in enriched window without overrides
        assertEquals(500_000L, base[0].contextWindow)
        val sol = effective[0]
        assertEquals(400_000L, sol.contextWindow)
        assertEquals(90L, sol.effectiveContextWindowPercent)
        assertEquals(ReasoningEffort.Low, sol.defaultReasoningLevel)
        assertEquals(ReasoningEffort.Max, sol.supportedReasoningLevels.last().effort)
        // Must NEVER inject Ultrafast or Fast tiers from BuiltInModelCatalog
        assertEquals(listOf(ServiceTier.Default), sol.availableServiceTiers())

        val terra = effective[1]
        assertEquals(500_000L, terra.contextWindow)
        assertEquals(872_000L, terra.maxContextWindow)
        assertEquals(ReasoningEffort.Low, terra.defaultReasoningLevel)
        assertTrue(terra.supportedReasoningLevels.isNotEmpty())
        assertEquals(listOf(ServiceTier.Default), terra.availableServiceTiers())

        val astra = effective[2]
        assertEquals(128_000L, astra.contextWindow)
        assertNull(astra.maxContextWindow)
        assertEquals(ReasoningEffort.Low, astra.defaultReasoningLevel)
        assertTrue(astra.supportedReasoningLevels.isNotEmpty())

        val relay = effective[3]
        assertNull(relay.contextWindow)
        assertNull(relay.defaultReasoningLevel)
        assertTrue(relay.supportedReasoningLevels.isEmpty())

        val deepseek = effective[4]
        assertEquals(131_072L, deepseek.contextWindow)
        assertEquals(85L, deepseek.effectiveContextWindowPercent)

        val solAlias = effective[5]
        assertEquals(272_000L, solAlias.contextWindow)
        assertEquals(ReasoningEffort.Medium, solAlias.defaultReasoningLevel)
        assertEquals(listOf(ServiceTier.Default), solAlias.availableServiceTiers())
    }

    test("resolveModelInfo supports longest prefix, single namespace fallback, and 272k unknown fallback") {
        val catalog = listOf(
            ModelInfo(slug = OpenAiModelId("gpt-6"), displayName = "GPT-6", contextWindow = 200_000L),
            ModelInfo(slug = OpenAiModelId("gpt-6.2-sol"), displayName = "GPT-6.2-Sol", contextWindow = 500_000L),
        )

        val prefixMatch = resolveModelInfo(catalog, OpenAiModelId("gpt-6.2-sol-2026"))
        assertEquals(OpenAiModelId("gpt-6.2-sol-2026"), prefixMatch.slug)
        assertEquals(500_000L, prefixMatch.contextWindow)

        val namespacedMatch = resolveModelInfo(catalog, OpenAiModelId("openai/gpt-6.2-sol"))
        assertEquals(OpenAiModelId("openai/gpt-6.2-sol"), namespacedMatch.slug)
        assertEquals(500_000L, namespacedMatch.contextWindow)

        val unknownFallback = resolveModelInfo(catalog, OpenAiModelId("unknown-model"))
        assertEquals(OpenAiModelId("unknown-model"), unknownFallback.slug)
        assertEquals(272_000L, unknownFallback.contextWindow)
        assertEquals(272_000L, unknownFallback.maxContextWindow)
    }

    test("MultiProviderModelCatalogManager isolates catalogs per provider and dynamically adds, updates, refreshes, and removes them") {
        runTest {
            val oauthTarget = ProviderTarget(
                baseUrl = "https://chatgpt.com/backend-api/codex",
                bearerToken = "oauth-token-1",
                chatGptAccountId = "acct-1",
            )
            val relayTarget = ProviderTarget(
                baseUrl = "https://relay.example.com/v1",
                bearerToken = "sk-relay-1",
                chatGptAccountId = null,
            )
            val relayCancelled = CompletableDeferred<Unit>()
            val fetchTargets = mutableListOf<ProviderTarget?>()
            var blockRelayFetch = false

            val client = mockOpenAiClient {
                fetchModelCatalogWithTarget { target ->
                    fetchTargets += target
                    when (target?.baseUrl) {
                        oauthTarget.baseUrl -> OpenAiModelCatalogFetchResult.Success(
                            ModelsResponse(
                                listOf(
                                    ModelInfo(
                                        slug = OpenAiModelId("gpt-6.2-sol"),
                                        displayName = "GPT-6.2-Sol",
                                        contextWindow = 500_000L,
                                    ),
                                ),
                            ),
                        )

                        relayTarget.baseUrl -> {
                            if (blockRelayFetch) {
                                try {
                                    awaitCancellation()
                                } finally {
                                    relayCancelled.complete(Unit)
                                }
                            }
                            OpenAiModelCatalogFetchResult.Success(
                                ModelsResponse(
                                    listOf(
                                        ModelInfo(slug = OpenAiModelId("gpt-6.2-sol"), displayName = "gpt-6.2-sol"),
                                        ModelInfo(slug = OpenAiModelId("relay-mini"), displayName = "relay-mini"),
                                    ),
                                ),
                            )
                        }

                        else -> OpenAiModelCatalogFetchResult.HttpFailure(404)
                    }
                }
            }

            val manager = MultiProviderModelCatalogManager(
                client = client,
                parentScope = backgroundScope,
                wallClock = { TestBaseInstant + testScheduler.currentTime.milliseconds },
                timeSource = testScheduler.timeSource,
                jitterFraction = { 0.0 },
            )

            try {
                manager.syncProviders(
                    listOf(
                        ProviderCatalogConfig(
                            providerId = "p-oauth",
                            target = oauthTarget,
                        ),
                        ProviderCatalogConfig(
                            providerId = "p-relay",
                            target = relayTarget,
                            extraModelIds = listOf(
                                OpenAiModelId("relay-custom-only"),
                            ),
                            fallbackModels = emptyList(),
                        ),
                        ProviderCatalogConfig(
                            providerId = "p-unavailable",
                            target = null,
                            fallbackModels = emptyList(),
                        ),
                    ),
                )

                runCurrent()

                // Verify isolated targets were used
                assertEquals(listOf<ProviderTarget?>(oauthTarget, relayTarget), fetchTargets)
                assertEquals(setOf("p-oauth", "p-relay", "p-unavailable"), manager.snapshots.value.keys)

                // OAuth provider catalog
                val oauthSnapshot = assertNotNull(manager.snapshots.value["p-oauth"])
                assertEquals(ModelCatalogSource.Remote, oauthSnapshot.status.source)
                assertEquals(listOf("gpt-6.2-sol"), oauthSnapshot.models.map { it.slug.value })

                // Relay provider catalog has built-in enrichment + extraModelIds (BaseCatalog only)
                val relaySnapshot = assertNotNull(manager.snapshots.value["p-relay"])
                assertEquals(ModelCatalogSource.Remote, relaySnapshot.status.source)
                assertEquals(
                    listOf("gpt-6.2-sol", "relay-mini", "relay-custom-only"),
                    relaySnapshot.models.map { it.slug.value },
                )
                assertEquals(500_000L, manager.resolve("p-relay", OpenAiModelId("gpt-6.2-sol")).contextWindow)
                assertNull(manager.resolve("p-relay", OpenAiModelId("relay-mini")).contextWindow)
                assertNull(manager.resolve("p-relay", OpenAiModelId("relay-custom-only")).contextWindow)

                // Unavailable provider did not fetch and returns Unavailable on manual refresh
                val unavailableResult = manager.refresh("p-unavailable")
                assertEquals(ModelCatalogRefreshOutcome.Unavailable, unavailableResult?.outcome)
                assertNull(manager.refresh("non-existent"))

                // Updating only extraModelIds updates the snapshot immediately without losing remote source or re-fetching
                val fetchesBeforeCustomEdit = fetchTargets.size
                manager.upsertProvider(
                    ProviderCatalogConfig(
                        providerId = "p-relay",
                        target = relayTarget,
                        extraModelIds = listOf(
                            OpenAiModelId("relay-second-extra"),
                        ),
                        fallbackModels = emptyList(),
                    ),
                )
                runCurrent()
                assertEquals(fetchesBeforeCustomEdit, fetchTargets.size)
                assertEquals(
                    listOf("gpt-6.2-sol", "relay-mini", "relay-second-extra"),
                    manager.modelsFor("p-relay").map { it.slug.value },
                )
                assertEquals(ModelCatalogSource.Remote, manager.statusFor("p-relay")?.source)

                // Updating bearer token on same provider triggers refresh with new token while retaining remote snapshot
                blockRelayFetch = true
                manager.upsertProvider(
                    ProviderCatalogConfig(
                        providerId = "p-relay",
                        target = relayTarget.copy(bearerToken = "sk-relay-rotated"),
                        extraModelIds = listOf(
                            OpenAiModelId("relay-second-extra"),
                        ),
                        fallbackModels = emptyList(),
                    ),
                )
                runCurrent()
                assertEquals("sk-relay-rotated", fetchTargets.last()?.bearerToken)

                // Removing provider cancels its in-flight fetch and removes it from snapshots
                manager.removeProvider("p-relay")
                runCurrent()
                assertTrue(relayCancelled.isCompleted)
                assertNull(manager.storeOrNull("p-relay"))
                assertNull(manager.snapshots.value["p-relay"])
            } finally {
                manager.close()
            }
        }
    }
}
