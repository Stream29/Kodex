package io.github.stream29.kodex.openai.modelcatalog

import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.client.contract.OpenAiModelCatalogFetchResult
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.BuiltInModelCatalog
import io.github.stream29.kodex.openai.ModelCatalogSource
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.ModelsResponse
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ReasoningEffortPreset
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.openai.availableServiceTiers
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.contextWindowTokenStatus
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

private fun testCatalog(client: OpenAiClient): OpenAiModelCatalogStore =
    CoroutineScope(SupervisorJob() + Dispatchers.Default).ownedProviderModelCatalog(client = client, config = ProviderCatalogConfig("test", ProviderTarget("https://example.invalid", "test-token")))

private fun model(
    slug: String,
    contextWindow: Long? = 272_000L,
    maxContextWindow: Long? = contextWindow,
    autoCompactionTokenLimit: Long? = null,
    effectiveContextWindowPercent: Long = 95L,
): ModelInfo =
    ModelInfo(
        slug = OpenAiModelId(slug),
        displayName = slug,
        contextWindow = contextWindow,
        maxContextWindow = maxContextWindow,
        autoCompactionTokenLimit = autoCompactionTokenLimit,
        effectiveContextWindowPercent = effectiveContextWindowPercent,
    )

val gpt62ModelCatalogTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("GPT 6.3 and 6.2 fallback preserve distinct windows, service tiers, and single-agent reasoning") {
        val catalog = testCatalog(client = mockOpenAiClient { fetchModelCatalog { awaitCancellation() } })
        try {
            assertEquals(
                listOf("gpt-6.3-astra", "gpt-6.2-sol", "gpt-6.2-astra"),
                catalog.models.value.take(3).map { it.slug.value },
            )
            val astra63Requested = OpenAiModelId("provider/gpt-6.3-astra-preview")
            val astra63 = catalog.resolve(astra63Requested)
            assertEquals(astra63Requested, astra63.slug)
            assertEquals("GPT-6.3-Astra", astra63.displayName)
            assertEquals(272_000L, astra63.contextWindow)
            assertEquals(872_000L, astra63.maxContextWindow)
            assertEquals(ReasoningEffort.Low, astra63.defaultReasoningLevel)
            assertEquals(
                listOf(
                    ReasoningEffort.Low, ReasoningEffort.Medium, ReasoningEffort.High,
                    ReasoningEffort.XHigh, ReasoningEffort.Max, ReasoningEffort.Auto,
                ),
                astra63.supportedReasoningLevels.map { it.effort },
            )
            assertEquals(
                listOf(ServiceTier.Default, ServiceTier.Fast),
                astra63.availableServiceTiers(),
            )
            for ((slug, window) in listOf("gpt-6.2-sol" to 500_000L, "gpt-6.2-astra" to 272_000L)) {
                val requested = OpenAiModelId("provider/$slug-preview")
                val resolved = catalog.resolve(requested)
                assertEquals(requested, resolved.slug)
                assertEquals(window, resolved.contextWindow)
                assertEquals(872_000L, resolved.maxContextWindow)
                assertEquals(ReasoningEffort.Low, resolved.defaultReasoningLevel)
                assertEquals(
                    listOf(
                        ReasoningEffort.Low, ReasoningEffort.Medium, ReasoningEffort.High,
                        ReasoningEffort.XHigh, ReasoningEffort.Max,
                    ),
                    resolved.supportedReasoningLevels.map { it.effort },
                )
                assertEquals(
                    listOf(ServiceTier.Default, ServiceTier.Fast, ServiceTier.Ultrafast),
                    resolved.availableServiceTiers(),
                )
            }
        } finally {
            catalog.close()
        }
    }
}

val ultrafastModelCatalogTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("Ultrafast fallback is explicit and never merged into remote metadata") {
        assertEquals(
            listOf("gpt-6.2-sol", "gpt-6.2-astra", "gpt-6-astra", "gpt-6.1-sol"),
            BuiltInModelCatalog.filter { ServiceTier.Ultrafast in it.availableServiceTiers() }.map { it.slug.value },
        )
        val remote = model("gpt-6.2-astra")
        val catalog = testCatalog(
            client = mockOpenAiClient { fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(ModelsResponse(listOf(remote))) } },
        )
        try {
            val status = withTimeout(10.seconds) { catalog.status.first { it.lastAttempt != null } }
            assertEquals(ModelCatalogSource.Remote, status.source)
            val refreshed = catalog.models.value.single()
            assertEquals(remote.slug, refreshed.slug)
            assertEquals(ReasoningEffort.Low, refreshed.defaultReasoningLevel)
            assertEquals(remote.serviceTiers, refreshed.serviceTiers)
            assertEquals(listOf(ServiceTier.Default), refreshed.availableServiceTiers())
        } finally {
            catalog.close()
        }
    }
}

val openAiModelCatalogTest by testSuite(testConfig = TestConfig.testScope(isEnabled = false)) {
    test("starts with the bundled Codex model catalog") {
        val catalog = testCatalog(
            client = mockOpenAiClient {
                fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(ModelsResponse(BuiltInModelCatalog)) }
            },
        )
        try {
            assertEquals(
                listOf(
                    "gpt-6.3-astra",
                    "gpt-6.2-sol",
                    "gpt-6.2-astra",
                    "gpt-6.1-terra",
                    "gpt-6-astra",
                    "gpt-6.1-sol",
                    "gpt-6-sol",
                    "gpt-6-luna",
                    "gpt-5.6-sol",
                    "gpt-5.6-terra",
                    "gpt-5.6-luna",
                    "gpt-5.5",
                    "codex-auto-review",
                ),
                catalog.models.value.map { it.slug.value },
            )
            assertEquals(500_000L, catalog.resolve(OpenAiModelId("gpt-6.1-terra")).contextWindow)
            assertEquals(872_000L, catalog.resolve(OpenAiModelId("gpt-6.1-terra")).maxContextWindow)
            assertEquals(ReasoningEffort.Low, catalog.resolve(OpenAiModelId("gpt-6.1-terra")).defaultReasoningLevel)
            assertEquals(500_000L, catalog.resolve(OpenAiModelId("gpt-6.1-sol")).contextWindow)
            assertEquals(872_000L, catalog.resolve(OpenAiModelId("gpt-6.1-sol")).maxContextWindow)
            assertEquals(ReasoningEffort.Low, catalog.resolve(OpenAiModelId("gpt-6.1-sol")).defaultReasoningLevel)
            assertEquals(
                ReasoningEffort.Max,
                catalog.resolve(OpenAiModelId("gpt-6.1-sol")).supportedReasoningLevels.last().effort,
            )
        } finally {
            catalog.close()
        }
    }

    test("resolves the longest matching model prefix and keeps the requested slug") {
        val catalog = testCatalog(
            client = mockOpenAiClient {
                fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(ModelsResponse(BuiltInModelCatalog)) }
            },
        )
        try {
            val resolved = catalog.resolve(OpenAiModelId("gpt-5.6-luna-preview"))

            assertEquals(OpenAiModelId("gpt-5.6-luna-preview"), resolved.slug)
            assertEquals("GPT-5.6-Luna", resolved.displayName)
        } finally {
            catalog.close()
        }
    }

    test("resolves one provider namespace segment but not multiple segments") {
        val catalog = testCatalog(
            client = mockOpenAiClient {
                fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(ModelsResponse(BuiltInModelCatalog)) }
            },
        )
        try {
            assertEquals(
                "GPT-5.6-Luna",
                catalog.resolve(OpenAiModelId("provider/gpt-5.6-luna")).displayName,
            )
            assertEquals(
                "provider/nested/gpt-5.6-luna",
                catalog.resolve(OpenAiModelId("provider/nested/gpt-5.6-luna")).displayName,
            )
        } finally {
            catalog.close()
        }
    }

    test("keeps the built-in catalog until the remote refresh completes") {
        val remoteStarted = CompletableDeferred<Unit>()
        val continueRemote = CompletableDeferred<Unit>()
        val catalog = testCatalog(
            client = mockOpenAiClient {
                fetchModelCatalog {
                    remoteStarted.complete(Unit)
                    continueRemote.await()
                    OpenAiModelCatalogFetchResult.Success(ModelsResponse())
                }
            },
        )
        try {
            withTimeout(10.seconds) { remoteStarted.await() }
            assertEquals(BuiltInModelCatalog, catalog.models.value)
            continueRemote.complete(Unit)
            assertEquals(
                emptyList(),
                withTimeout(10.seconds) { catalog.models.first { it.isEmpty() } },
            )
        } finally {
            continueRemote.complete(Unit)
            catalog.close()
        }
    }

    test("publishes the remote catalog") {
        val freshModel = model("fresh-model")
        val catalog = testCatalog(
            client = mockOpenAiClient {
                fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(ModelsResponse(listOf(freshModel))) }
            },
        )
        try {
            assertEquals(
                listOf(freshModel),
                withTimeout(10.seconds) { catalog.models.first { it == listOf(freshModel) } },
            )
        } finally {
            catalog.close()
        }
    }

    test("normalizes duplicate remote reasoning presets at startup") {
        val providerMax = ReasoningEffortPreset(ReasoningEffort.Max, "Provider Max")
        val legacyUltra = ReasoningEffortPreset(ReasoningEffort.Max, "Legacy Ultra")
        val future = ReasoningEffortPreset(ReasoningEffort.Custom("future"), "Future")
        val remoteModel = model("normalized-model").copy(
            defaultReasoningLevel = ReasoningEffort.Max,
            supportedReasoningLevels = listOf(providerMax, legacyUltra, future),
        )
        val expectedModel = remoteModel.copy(
            supportedReasoningLevels = listOf(providerMax, future),
        )
        val catalog = testCatalog(
            client = mockOpenAiClient {
                fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(ModelsResponse(listOf(remoteModel))) }
            },
        )
        try {
            val startupModels = withTimeout(10.seconds) {
                catalog.models.first { models ->
                    models.singleOrNull()?.slug == remoteModel.slug
                }
            }
            assertEquals(listOf(expectedModel), startupModels)
            assertEquals(listOf(expectedModel), catalog.models.value)
        } finally {
            catalog.close()
        }
    }

    test("close cancels a pending startup refresh") {
        val remoteStarted = CompletableDeferred<Unit>()
        val remoteCancelled = CompletableDeferred<Unit>()
        val catalog = testCatalog(
            client = mockOpenAiClient {
                fetchModelCatalog {
                    remoteStarted.complete(Unit)
                    try {
                        awaitCancellation()
                    } finally {
                        remoteCancelled.complete(Unit)
                    }
                }
            },
        )
        try {
            withTimeout(10.seconds) { remoteStarted.await() }
            catalog.close()
            withTimeout(10.seconds) { remoteCancelled.await() }
        } finally {
            catalog.close()
        }
    }

    test("calculates the smaller auto-compaction and context-window budget") {
        val status = model(
            slug = "budget-model",
            contextWindow = 1_000L,
            autoCompactionTokenLimit = 850L,
            effectiveContextWindowPercent = 95L,
        ).contextWindowTokenStatus(
            activeContextTokens = 800L,
            configuredAutoCompactionTokenLimit = null,
        )

        assertEquals(850L, status.autoCompactionTokenLimit)
        assertEquals(950L, status.effectiveContextWindow)
        assertEquals(50L, status.tokensUntilCompaction)
    }

}
