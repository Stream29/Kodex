package io.github.stream29.kodex.openai

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

val modelCatalogResolutionTest by testSuite {
    test("matchesModelPattern enforces case-sensitive full-string star-glob semantics") {
        assertTrue(matchesModelPattern("*", "gpt-6.2-sol"))
        assertTrue(matchesModelPattern("*", "openai/gpt-6.2-sol"))
        assertTrue(matchesModelPattern("gpt-6*", "gpt-6.2-sol"))
        assertTrue(matchesModelPattern("gpt-6*-sol", "gpt-6.2-sol"))
        assertTrue(matchesModelPattern("gpt-6*-sol", "gpt-6-sol"))
        assertTrue(matchesModelPattern("a*b*c", "axxbxxbxxc"))
        assertTrue(matchesModelPattern("****", "anything/at/all"))

        assertFalse(matchesModelPattern("gpt-6*", "GPT-6.2-sol"))
        assertFalse(matchesModelPattern("gpt-6.2-sol", "gpt-6.2-sol-2026"))
        assertFalse(matchesModelPattern("gpt-6.2-sol", "openai/gpt-6.2-sol"))
        assertFalse(matchesModelPattern("a*b*c", "axxbxx"))
        assertFalse(matchesModelPattern("a*b", "acbd"))
    }

    test("validation rejects duplicate patterns, duplicate extra model IDs, and wildcard model IDs") {
        validateExtraModelIds(listOf(OpenAiModelId("custom-a"), OpenAiModelId("org/custom-b")))
        assertFailsWith<IllegalArgumentException> {
            validateExtraModelIds(listOf(OpenAiModelId("gpt-6*")))
        }
        assertFailsWith<IllegalArgumentException> {
            validateExtraModelIds(listOf(OpenAiModelId("dup"), OpenAiModelId("dup")))
        }
        assertFailsWith<IllegalArgumentException> {
            validateExtraModelIds(listOf(OpenAiModelId(" padded ")))
        }

        val ruleA = ProviderModelOverrideRule(pattern = "gpt-6*", contextWindow = 256_000L)
        val ruleB = ProviderModelOverrideRule(pattern = "gpt-6.2-sol", effectiveContextWindowPercent = 90L)
        validateModelOverrideRules(listOf(ruleA, ruleB))
        assertFailsWith<IllegalArgumentException> {
            validateModelOverrideRules(listOf(ruleA, ruleA.copy(contextWindow = 300_000L)))
        }
    }

    test("resolveModelInfo obeys closure invariants: published equals resolve for Base and exact rules never leak via prefix") {
        val baseCatalog = enrichModelCatalog(
            models = listOf(
                ModelInfo(slug = OpenAiModelId("gpt-6-sol"), displayName = "GPT-6-Sol", contextWindow = 272_000L, maxContextWindow = 872_000L),
                ModelInfo(slug = OpenAiModelId("gpt-6.2-sol"), displayName = "GPT-6.2-Sol", contextWindow = 500_000L, maxContextWindow = 872_000L),
            ),
            extraModelIds = listOf(OpenAiModelId("custom-local")),
        )
        val rules = listOf(
            ProviderModelOverrideRule(pattern = "gpt-6*", contextWindow = 300_000L, effectiveContextWindowPercent = 92L),
            ProviderModelOverrideRule(pattern = "gpt-6-sol", contextWindow = 128_000L, autoCompactionTokenLimit = 100_000L),
            ProviderModelOverrideRule(pattern = "custom-*", contextWindow = 64_000L),
        )

        val publishedBySlug = baseCatalog.associate { it.slug to applyModelOverrides(rules, it) }
        for (base in baseCatalog) {
            assertEquals(publishedBySlug[base.slug], resolveModelInfo(baseCatalog, base.slug, rules))
        }

        // Later rule overrides earlier matching rule per field without erasing unspecified fields
        val exactSol = resolveModelInfo(baseCatalog, OpenAiModelId("gpt-6-sol"), rules)
        assertEquals(128_000L, exactSol.contextWindow)
        assertEquals(872_000L, exactSol.maxContextWindow) // maxContextWindow is never rewritten
        assertEquals(128_000L, exactSol.resolvedContextWindow())
        assertEquals(92L, exactSol.effectiveContextWindowPercent)
        assertEquals(100_000L, exactSol.autoCompactionTokenLimit)

        // Exact rule for "gpt-6-sol" MUST NOT leak to unlisted suffix "gpt-6-sol-preview"!
        // Only the wildcard "gpt-6*" matches "gpt-6-sol-preview".
        val unlistedSuffix = resolveModelInfo(baseCatalog, OpenAiModelId("gpt-6-sol-preview"), rules)
        assertEquals(OpenAiModelId("gpt-6-sol-preview"), unlistedSuffix.slug)
        assertEquals(300_000L, unlistedSuffix.contextWindow)
        assertEquals(92L, unlistedSuffix.effectiveContextWindowPercent)
        assertNull(unlistedSuffix.autoCompactionTokenLimit)

        // Unknown model falls back to 272k, then applies rules matching its raw slug
        val unknownMatched = resolveModelInfo(baseCatalog, OpenAiModelId("custom-unlisted"), rules)
        assertEquals(64_000L, unknownMatched.contextWindow)
        assertEquals(FallbackContextWindow, unknownMatched.maxContextWindow)
        assertEquals(64_000L, unknownMatched.resolvedContextWindow())

        val unknownUnmatched = resolveModelInfo(baseCatalog, OpenAiModelId("totally-unknown"), rules)
        assertEquals(FallbackContextWindow, unknownUnmatched.contextWindow)
        assertEquals(FallbackContextWindow, unknownUnmatched.maxContextWindow)
    }

    test("compactionThreshold handles pct < 90, session > model.auto, and auto > 0.9W consistently") {
        // pct < 90: effectiveContextWindow = 80% * 200k = 160k < 90% * 200k = 180k
        val lowPctModel = ModelInfo(
            slug = OpenAiModelId("low-pct"),
            displayName = "Low Pct",
            contextWindow = 200_000L,
            effectiveContextWindowPercent = 80L,
            autoCompactionTokenLimit = 180_000L,
        )
        assertEquals(180_000L, lowPctModel.resolvedAutoCompactionTokenLimit(null))
        assertEquals(160_000L, lowPctModel.effectiveContextWindow())
        assertEquals(160_000L, lowPctModel.compactionThreshold(null))
        assertEquals(60_000L, lowPctModel.contextWindowTokenStatus(100_000L, null).tokensUntilCompaction)

        // sessionLimit replaces model.autoCompactionTokenLimit (even when higher than model.auto), still capped at 90%W
        val modelWithAuto = ModelInfo(
            slug = OpenAiModelId("auto-model"),
            displayName = "Auto Model",
            contextWindow = 500_000L,
            effectiveContextWindowPercent = 95L,
            autoCompactionTokenLimit = 100_000L,
        )
        assertEquals(100_000L, modelWithAuto.compactionThreshold(null))
        assertEquals(300_000L, modelWithAuto.compactionThreshold(300_000L))
        assertEquals(450_000L, modelWithAuto.compactionThreshold(480_000L)) // capped at 90% of 500k
        assertEquals(150_000L, modelWithAuto.contextWindowTokenStatus(300_000L, 480_000L).tokensUntilCompaction)

        // model.auto > 0.9W is capped at 0.9W
        val cappedAutoModel = ModelInfo(
            slug = OpenAiModelId("capped"),
            displayName = "Capped",
            contextWindow = 200_000L,
            effectiveContextWindowPercent = 95L,
            autoCompactionTokenLimit = 195_000L,
        )
        assertEquals(180_000L, cappedAutoModel.compactionThreshold(null))
    }

    test("projectEffectiveModel reports field provenance and all three warning types accurately") {
        val base = ModelInfo(
            slug = OpenAiModelId("gpt-6-sol"),
            displayName = "GPT-6-Sol",
            contextWindow = 272_000L,
            maxContextWindow = 872_000L,
        )
        val rules = listOf(
            ProviderModelOverrideRule(
                pattern = "gpt-6*",
                contextWindow = 400_000L,
                effectiveContextWindowPercent = 80L,
                autoCompactionTokenLimit = 380_000L,
            ),
        )
        val projection = projectEffectiveModel(base, rules, catalogSource = ModelCatalogSource.Remote)
        assertTrue(projection.hasOverrideChange)
        assertEquals(listOf(0), projection.matchedRuleIndices)
        assertEquals(400_000L, projection.contextWindow)
        assertEquals(ModelFieldSource.Rule(0), projection.contextWindowSource)
        assertEquals(80L, projection.effectiveContextWindowPercent)
        assertEquals(ModelFieldSource.Rule(0), projection.effectiveContextWindowPercentSource)
        assertEquals(360_000L, projection.autoCompactionTokenLimit)
        assertEquals(ModelFieldSource.Rule(0), projection.autoCompactionTokenLimitSource)
        assertEquals(320_000L, projection.effectiveContextWindow)
        assertEquals(320_000L, projection.compactionThreshold)
        assertEquals(
            setOf(
                ModelOverrideWarning.RaisedAboveCatalog,
                ModelOverrideWarning.AutoLimitCappedAtNinetyPercent,
                ModelOverrideWarning.UsableWindowBelowAutoLimit,
            ),
            projection.warnings,
        )

        val untouched = projectEffectiveModel(base, emptyList(), catalogSource = ModelCatalogSource.BuiltIn)
        assertFalse(untouched.hasOverrideChange)
        assertEquals(ModelFieldSource.BuiltIn, untouched.contextWindowSource)
        assertEquals(ModelFieldSource.BuiltIn, untouched.effectiveContextWindowPercentSource)
        assertEquals(ModelFieldSource.Fallback, untouched.autoCompactionTokenLimitSource)
        assertTrue(untouched.warnings.isEmpty())
    }

    test("parseHumanTokenCount parses plain integers and decimal k/m suffixes without float drift") {
        assertEquals(256_000L, parseHumanTokenCount("256000"))
        assertEquals(256_000L, parseHumanTokenCount("256,000"))
        assertEquals(256_000L, parseHumanTokenCount("256_000"))
        assertEquals(256_000L, parseHumanTokenCount("256k"))
        assertEquals(256_000L, parseHumanTokenCount("256K"))
        assertEquals(272_500L, parseHumanTokenCount("272.5k"))
        assertEquals(1_000_000L, parseHumanTokenCount("1m"))
        assertEquals(1_250_000L, parseHumanTokenCount("1.25M"))
        assertNull(parseHumanTokenCount(""))
        assertNull(parseHumanTokenCount("0"))
        assertNull(parseHumanTokenCount("0k"))
        assertNull(parseHumanTokenCount("-10k"))
        assertNull(parseHumanTokenCount("1.5"))
        assertNull(parseHumanTokenCount("1.2345k"))
        assertNull(parseHumanTokenCount("abc"))
    }
}
