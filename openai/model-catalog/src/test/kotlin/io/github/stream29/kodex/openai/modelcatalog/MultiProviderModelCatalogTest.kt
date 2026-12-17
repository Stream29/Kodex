package io.github.stream29.kodex.openai.modelcatalog

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ProviderModelOverrideRule
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.openai.applyModelOverrides
import io.github.stream29.kodex.openai.availableServiceTiers
import io.github.stream29.kodex.openai.enrichModelCatalog
import io.github.stream29.kodex.openai.resolveModelInfo
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

val multiProviderModelCatalogTest by testSuite {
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
}
