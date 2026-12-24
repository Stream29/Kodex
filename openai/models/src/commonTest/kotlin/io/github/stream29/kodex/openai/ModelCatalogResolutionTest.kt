package io.github.stream29.kodex.openai

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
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
        val projection = projectEffectiveModel(base, rules)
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

        val untouched = projectEffectiveModel(base, emptyList())
        assertFalse(untouched.hasOverrideChange)
        assertEquals(ModelFieldSource.Base, untouched.contextWindowSource)
        assertEquals(ModelFieldSource.Base, untouched.effectiveContextWindowPercentSource)
        assertEquals(ModelFieldSource.Base, untouched.autoCompactionTokenLimitSource)
        assertTrue(untouched.warnings.isEmpty())
    }

    test("projectEffectiveModel reports strict two-state provenance (Rule or Base) independent of enrichment or 95 percent value") {
        val enrichedFromBuiltIn = enrichModelCatalog(
            models = listOf(
                ModelInfo(
                    slug = OpenAiModelId("gpt-6-sol"),
                    displayName = "gpt-6-sol",
                ),
            ),
        ).single()
        val explicitDefaultPercent = ModelInfo(
            slug = OpenAiModelId("gpt-6-explicit-95"),
            displayName = "Explicit 95",
            contextWindow = 300_000L,
            effectiveContextWindowPercent = DefaultEffectiveContextWindowPercent,
            autoCompactionTokenLimit = 240_000L,
        )
        val nonDefaultPercent = ModelInfo(
            slug = OpenAiModelId("gpt-6-custom-85"),
            displayName = "Custom 85",
            contextWindow = 300_000L,
            effectiveContextWindowPercent = 85L,
            autoCompactionTokenLimit = null,
        )
        val missingWindow = ModelInfo(
            slug = OpenAiModelId("gpt-6-no-window"),
            displayName = "No Window",
            contextWindow = null,
            maxContextWindow = null,
            effectiveContextWindowPercent = DefaultEffectiveContextWindowPercent,
            autoCompactionTokenLimit = null,
        )

        for (base in listOf(enrichedFromBuiltIn, explicitDefaultPercent, nonDefaultPercent, missingWindow)) {
            val noRule = projectEffectiveModel(base, emptyList())
            assertEquals(ModelFieldSource.Base, noRule.contextWindowSource)
            assertEquals(ModelFieldSource.Base, noRule.effectiveContextWindowPercentSource)
            assertEquals(ModelFieldSource.Base, noRule.autoCompactionTokenLimitSource)

            val rules = listOf(
                ProviderModelOverrideRule(pattern = "other-*", contextWindow = 100_000L),
                ProviderModelOverrideRule(pattern = "gpt-6*", contextWindow = 512_000L),
                ProviderModelOverrideRule(
                    pattern = base.slug.value,
                    effectiveContextWindowPercent = DefaultEffectiveContextWindowPercent,
                ),
            )
            val projected = projectEffectiveModel(base, rules)
            assertEquals(listOf(1, 2), projected.matchedRuleIndices)
            assertEquals(ModelFieldSource.Rule(1), projected.contextWindowSource)
            assertEquals(ModelFieldSource.Rule(2), projected.effectiveContextWindowPercentSource)
            assertEquals(ModelFieldSource.Base, projected.autoCompactionTokenLimitSource)
        }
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

    test("parseEffectiveContextWindowPercent accepts 1 through 100 with an optional percent sign") {
        assertEquals(1L, parseEffectiveContextWindowPercent("1"))
        assertEquals(95L, parseEffectiveContextWindowPercent("95"))
        assertEquals(95L, parseEffectiveContextWindowPercent("95%"))
        assertEquals(95L, parseEffectiveContextWindowPercent(" 95 % "))
        assertEquals(100L, parseEffectiveContextWindowPercent("100"))
        assertEquals(100L, parseEffectiveContextWindowPercent("100%"))
        for (raw in listOf(
            "", " ", "%", "0", "0%", "101", "101%", "95.5", "95.5%", "95%%", "%95",
            "+95", "-5", "abc", "９５", "9 5", "9223372036854775808",
        )) {
            assertNull(parseEffectiveContextWindowPercent(raw), "Expected invalid percentage: '$raw'")
        }
    }

    test("resolveModelInfo prefers direct prefixes over exact short-name fallback without early exit") {
        val fallbackOnlyCatalog = listOf(
            testModelInfo("gpt-5.5", contextWindow = 128_000L, displayName = "Short GPT-5.5"),
            testModelInfo("gpt-6.3-astra", contextWindow = 500_000L, displayName = "GPT-6.3-Astra"),
        )
        val fallbackResolved = resolveModelInfo(fallbackOnlyCatalog, OpenAiModelId("acme/gpt-5.5"))
        assertEquals(OpenAiModelId("acme/gpt-5.5"), fallbackResolved.slug)
        assertEquals("Short GPT-5.5", fallbackResolved.displayName)
        assertEquals(128_000L, fallbackResolved.contextWindow)

        val shortExactThenDirectPrefix = listOf(
            testModelInfo("gpt-5.5", contextWindow = 128_000L, displayName = "Short GPT-5.5"),
            testModelInfo("ac", contextWindow = 64_000L, displayName = "Direct Prefix ac"),
        )
        val directPrefixResolved = resolveModelInfo(shortExactThenDirectPrefix, OpenAiModelId("acme/gpt-5.5"))
        assertEquals(OpenAiModelId("acme/gpt-5.5"), directPrefixResolved.slug)
        assertEquals("Direct Prefix ac", directPrefixResolved.displayName)
        assertEquals(64_000L, directPrefixResolved.contextWindow)

        val longerDirectPrefixCatalog = listOf(
            testModelInfo("ac", contextWindow = 64_000L, displayName = "Direct Prefix ac"),
            testModelInfo("acme/gpt", contextWindow = 320_000L, displayName = "Direct Prefix acme/gpt"),
            testModelInfo("gpt-5.5", contextWindow = 128_000L, displayName = "Short GPT-5.5"),
        )
        val longerDirectResolved = resolveModelInfo(longerDirectPrefixCatalog, OpenAiModelId("acme/gpt-5.5"))
        assertEquals(OpenAiModelId("acme/gpt-5.5"), longerDirectResolved.slug)
        assertEquals("Direct Prefix acme/gpt", longerDirectResolved.displayName)
        assertEquals(320_000L, longerDirectResolved.contextWindow)

        val shorterThenLongerFallback = listOf(
            testModelInfo("gpt", contextWindow = 64_000L, displayName = "Short Prefix gpt"),
            testModelInfo("gpt-5.5", contextWindow = 128_000L, displayName = "Short GPT-5.5"),
        )
        val longerFallbackResolved = resolveModelInfo(shorterThenLongerFallback, OpenAiModelId("acme/gpt-5.5"))
        assertEquals("Short GPT-5.5", longerFallbackResolved.displayName)
        assertEquals(128_000L, longerFallbackResolved.contextWindow)
    }

    test("resolveModelInfo scans catalog once on short-name fallback and stops early on k-th direct exact match") {
        val fallbackCatalog = CountingModelList(
            listOf(
                testModelInfo("gpt-5.5", contextWindow = 128_000L),
                testModelInfo("gpt-6.3-astra", contextWindow = 500_000L),
            ),
        )
        val fallbackResolved = resolveModelInfo(fallbackCatalog, OpenAiModelId("acme/gpt-5.5"))
        assertEquals(OpenAiModelId("acme/gpt-5.5"), fallbackResolved.slug)
        assertEquals(128_000L, fallbackResolved.contextWindow)
        assertEquals(2, fallbackCatalog.readCount)

        val exactAtFirstCatalog = CountingModelList(
            listOf(
                testModelInfo("acme/gpt-5.5", contextWindow = 400_000L),
                testModelInfo("gpt-5.5", contextWindow = 128_000L),
                testModelInfo("gpt-6.3-astra", contextWindow = 500_000L),
            ),
        )
        val exactAtFirstResolved = resolveModelInfo(exactAtFirstCatalog, OpenAiModelId("acme/gpt-5.5"))
        assertEquals(400_000L, exactAtFirstResolved.contextWindow)
        assertEquals(1, exactAtFirstCatalog.readCount)

        val exactAtThirdCatalog = CountingModelList(
            listOf(
                testModelInfo("gpt-5.5", contextWindow = 128_000L),
                testModelInfo("ac", contextWindow = 64_000L),
                testModelInfo("acme/gpt-5.5", contextWindow = 400_000L),
                testModelInfo("gpt-6.3-astra", contextWindow = 500_000L),
            ),
        )
        val exactAtThirdResolved = resolveModelInfo(exactAtThirdCatalog, OpenAiModelId("acme/gpt-5.5"))
        assertEquals(400_000L, exactAtThirdResolved.contextWindow)
        assertEquals(3, exactAtThirdCatalog.readCount)

        val emptyCatalog = CountingModelList(emptyList())
        val emptyResolved = resolveModelInfo(emptyCatalog, OpenAiModelId("acme/gpt-5.5"))
        assertEquals(FallbackContextWindow, emptyResolved.contextWindow)
        assertEquals(0, emptyCatalog.readCount)
    }

    test("resolveModelInfo keeps first entry on duplicate IDs across all match paths and applies overrides after early exit") {
        val exactDupCatalog = CountingModelList(
            listOf(
                testModelInfo("acme/gpt-5.5", contextWindow = 111_000L, maxContextWindow = 888_000L, displayName = "first-exact"),
                testModelInfo("acme/gpt-5.5", contextWindow = 222_000L, maxContextWindow = 999_000L, displayName = "second-exact"),
                testModelInfo("gpt-6.3-astra", contextWindow = 500_000L),
            ),
        )
        val exactRules = listOf(
            ProviderModelOverrideRule(pattern = "acme/*", effectiveContextWindowPercent = 90L),
            ProviderModelOverrideRule(pattern = "acme/gpt-5.5", autoCompactionTokenLimit = 80_000L),
        )
        val exactResolved = resolveModelInfo(exactDupCatalog, OpenAiModelId("acme/gpt-5.5"), exactRules)
        assertEquals(1, exactDupCatalog.readCount)
        assertEquals("first-exact", exactResolved.displayName)
        assertEquals(111_000L, exactResolved.contextWindow)
        assertEquals(888_000L, exactResolved.maxContextWindow)
        assertEquals(90L, exactResolved.effectiveContextWindowPercent)
        assertEquals(80_000L, exactResolved.autoCompactionTokenLimit)

        val directPrefixDupCatalog = listOf(
            testModelInfo("acme/gpt", contextWindow = 130_000L, displayName = "first-direct-prefix"),
            testModelInfo("acme/gpt", contextWindow = 260_000L, displayName = "second-direct-prefix"),
        )
        val directPrefixResolved = resolveModelInfo(directPrefixDupCatalog, OpenAiModelId("acme/gpt-5.5"))
        assertEquals(OpenAiModelId("acme/gpt-5.5"), directPrefixResolved.slug)
        assertEquals("first-direct-prefix", directPrefixResolved.displayName)
        assertEquals(130_000L, directPrefixResolved.contextWindow)

        val shortExactDupCatalog = listOf(
            testModelInfo("gpt-5.5", contextWindow = 140_000L, displayName = "first-short-exact"),
            testModelInfo("gpt-5.5", contextWindow = 280_000L, displayName = "second-short-exact"),
        )
        val shortExactResolved = resolveModelInfo(shortExactDupCatalog, OpenAiModelId("acme/gpt-5.5"))
        assertEquals(OpenAiModelId("acme/gpt-5.5"), shortExactResolved.slug)
        assertEquals("first-short-exact", shortExactResolved.displayName)
        assertEquals(140_000L, shortExactResolved.contextWindow)

        val shortPrefixDupCatalog = listOf(
            testModelInfo("gpt-5", contextWindow = 150_000L, displayName = "first-short-prefix"),
            testModelInfo("gpt-5", contextWindow = 300_000L, displayName = "second-short-prefix"),
        )
        val shortPrefixResolved = resolveModelInfo(shortPrefixDupCatalog, OpenAiModelId("acme/gpt-5.5"))
        assertEquals(OpenAiModelId("acme/gpt-5.5"), shortPrefixResolved.slug)
        assertEquals("first-short-prefix", shortPrefixResolved.displayName)
        assertEquals(150_000L, shortPrefixResolved.contextWindow)

        val equalLengthDirectBeatsFallback = listOf(
            testModelInfo("gpt-5", contextWindow = 160_000L, displayName = "fallback-len-5"),
            testModelInfo("acme/", contextWindow = 320_000L, displayName = "direct-len-5"),
        )
        val equalLengthResolved = resolveModelInfo(equalLengthDirectBeatsFallback, OpenAiModelId("acme/gpt-5.5"))
        assertEquals("direct-len-5", equalLengthResolved.displayName)
        assertEquals(320_000L, equalLengthResolved.contextWindow)
    }

    test("resolveModelInfo falls back only for valid single-layer ASCII provider namespaces") {
        val catalog = listOf(
            testModelInfo("gpt-5.5", contextWindow = 128_000L, displayName = "Short GPT-5.5"),
        )

        val validIds = listOf(
            OpenAiModelId("acme_1-2/gpt-5.5"),
            OpenAiModelId("OpenAI_0-9/gpt-5.5"),
        )
        for (id in validIds) {
            val resolved = resolveModelInfo(catalog, id)
            assertEquals(id, resolved.slug)
            assertEquals("Short GPT-5.5", resolved.displayName)
            assertEquals(128_000L, resolved.contextWindow)
        }

        val invalidIds = listOf(
            OpenAiModelId("a/b/gpt-5.5"),
            OpenAiModelId("/gpt-5.5"),
            OpenAiModelId("acme/"),
            OpenAiModelId("ac.me/gpt-5.5"),
        )
        for (id in invalidIds) {
            val resolved = resolveModelInfo(catalog, id)
            assertEquals(id, resolved.slug)
            assertEquals(id.value, resolved.displayName)
            assertEquals(FallbackContextWindow, resolved.contextWindow)
            assertEquals(FallbackContextWindow, resolved.maxContextWindow)
            assertEquals(DefaultEffectiveContextWindowPercent, resolved.effectiveContextWindowPercent)
        }
    }

    test("resolveModelInfo matches override rules strictly against requested raw ID on short-name fallback") {
        val catalog = listOf(
            testModelInfo("gpt-5.5", contextWindow = 128_000L, maxContextWindow = 256_000L, displayName = "Short GPT-5.5"),
        )
        val shortNameExactRuleOnly = listOf(
            ProviderModelOverrideRule(
                pattern = "gpt-5.5",
                contextWindow = 999_000L,
                effectiveContextWindowPercent = 70L,
                autoCompactionTokenLimit = 50_000L,
            ),
        )
        val isolated = resolveModelInfo(catalog, OpenAiModelId("acme/gpt-5.5"), shortNameExactRuleOnly)
        assertEquals(OpenAiModelId("acme/gpt-5.5"), isolated.slug)
        assertEquals(128_000L, isolated.contextWindow)
        assertEquals(256_000L, isolated.maxContextWindow)
        assertEquals(DefaultEffectiveContextWindowPercent, isolated.effectiveContextWindowPercent)
        assertNull(isolated.autoCompactionTokenLimit)

        val combinedRules = shortNameExactRuleOnly + listOf(
            ProviderModelOverrideRule(pattern = "acme/*", contextWindow = 200_000L, effectiveContextWindowPercent = 85L),
            ProviderModelOverrideRule(pattern = "acme/gpt-5.5", autoCompactionTokenLimit = 150_000L),
        )
        val matched = resolveModelInfo(catalog, OpenAiModelId("acme/gpt-5.5"), combinedRules)
        assertEquals(OpenAiModelId("acme/gpt-5.5"), matched.slug)
        assertEquals("Short GPT-5.5", matched.displayName)
        assertEquals(200_000L, matched.contextWindow)
        assertEquals(256_000L, matched.maxContextWindow)
        assertEquals(85L, matched.effectiveContextWindowPercent)
        assertEquals(150_000L, matched.autoCompactionTokenLimit)
    }

    test("enrichModelCatalog, projectEffectiveModel, and exactModelOrNull preserve single-namespace matching and isolation") {
        val enriched = enrichModelCatalog(
            models = listOf(
                ModelInfo(slug = OpenAiModelId("acme/gpt-6.2-sol"), displayName = "Acme GPT-6.2-Sol"),
                ModelInfo(slug = OpenAiModelId("a/b/gpt-6.2-sol"), displayName = "Multi-Layer"),
                ModelInfo(slug = OpenAiModelId("acme/unknown-model"), displayName = "Unknown Namespaced"),
            ),
        ).associateBy { it.slug }

        val directHit = enrichModelCatalog(
            models = listOf(ModelInfo(slug = OpenAiModelId("gpt-6.2-sol"), displayName = "Direct GPT-6.2-Sol")),
        ).single()
        val enrichedValid = enriched.getValue(OpenAiModelId("acme/gpt-6.2-sol"))
        assertEquals(OpenAiModelId("acme/gpt-6.2-sol"), enrichedValid.slug)
        assertEquals(directHit.contextWindow, enrichedValid.contextWindow)
        assertEquals(directHit.maxContextWindow, enrichedValid.maxContextWindow)
        assertEquals(directHit.defaultReasoningLevel, enrichedValid.defaultReasoningLevel)
        assertEquals(directHit.supportedReasoningLevels, enrichedValid.supportedReasoningLevels)
        assertTrue(enrichedValid.serviceTiers.isEmpty())

        for (unmatchedId in listOf(OpenAiModelId("a/b/gpt-6.2-sol"), OpenAiModelId("acme/unknown-model"))) {
            val unchanged = enriched.getValue(unmatchedId)
            assertNull(unchanged.contextWindow)
            assertNull(unchanged.maxContextWindow)
            assertNull(unchanged.defaultReasoningLevel)
            assertTrue(unchanged.supportedReasoningLevels.isEmpty())
        }

        val namespacedNoWindow = ModelInfo(slug = OpenAiModelId("acme/gpt-5.5"), displayName = "Acme GPT-5.5")
        val fallbackBuiltIn = CountingModelList(
            listOf(
                testModelInfo("gpt-5.5", contextWindow = 128_000L),
                testModelInfo("gpt-6.3-astra", contextWindow = 500_000L),
            ),
        )
        val noRuleProjection = projectEffectiveModel(
            baseModel = namespacedNoWindow,
            rules = emptyList(),
            builtInCatalog = fallbackBuiltIn,
        )
        assertNull(noRuleProjection.contextWindow)
        assertEquals(ModelFieldSource.Base, noRuleProjection.contextWindowSource)
        assertTrue(noRuleProjection.warnings.isEmpty())
        assertEquals(2, fallbackBuiltIn.readCount)

        val raisedProjectionBuiltIn = CountingModelList(
            listOf(
                testModelInfo("gpt-5.5", contextWindow = 128_000L),
                testModelInfo("gpt-6.3-astra", contextWindow = 500_000L),
            ),
        )
        val raisedProjection = projectEffectiveModel(
            baseModel = namespacedNoWindow,
            rules = listOf(ProviderModelOverrideRule(pattern = "acme/gpt-5.5", contextWindow = 200_000L)),
            builtInCatalog = raisedProjectionBuiltIn,
        )
        assertEquals(200_000L, raisedProjection.contextWindow)
        assertTrue(ModelOverrideWarning.RaisedAboveCatalog in raisedProjection.warnings)
        assertEquals(2, raisedProjectionBuiltIn.readCount)

        val directPrefixOverShortBuiltIn = listOf(
            testModelInfo("gpt-5.5", contextWindow = 500_000L),
            testModelInfo("ac", contextWindow = 128_000L),
        )
        val directPrefixProjection = projectEffectiveModel(
            baseModel = namespacedNoWindow,
            rules = listOf(ProviderModelOverrideRule(pattern = "acme/gpt-5.5", contextWindow = 200_000L)),
            builtInCatalog = directPrefixOverShortBuiltIn,
        )
        assertTrue(ModelOverrideWarning.RaisedAboveCatalog in directPrefixProjection.warnings)

        val exactEarlyExitBuiltIn = CountingModelList(
            listOf(
                testModelInfo("gpt-5.5", contextWindow = 500_000L),
                testModelInfo("acme/gpt-5.5", contextWindow = 128_000L),
                testModelInfo("gpt-6.3-astra", contextWindow = 500_000L),
            ),
        )
        val exactEarlyExitProjection = projectEffectiveModel(
            baseModel = namespacedNoWindow,
            rules = listOf(ProviderModelOverrideRule(pattern = "acme/gpt-5.5", contextWindow = 200_000L)),
            builtInCatalog = exactEarlyExitBuiltIn,
        )
        assertTrue(ModelOverrideWarning.RaisedAboveCatalog in exactEarlyExitProjection.warnings)
        assertEquals(2, exactEarlyExitBuiltIn.readCount)

        val invalidNamespaceProjection = projectEffectiveModel(
            baseModel = ModelInfo(slug = OpenAiModelId("a/b/gpt-5.5"), displayName = "Multi-Layer"),
            rules = listOf(ProviderModelOverrideRule(pattern = "a/b/gpt-5.5", contextWindow = 400_000L)),
            builtInCatalog = listOf(testModelInfo("gpt-5.5", contextWindow = 128_000L)),
        )
        assertEquals(400_000L, invalidNamespaceProjection.contextWindow)
        assertFalse(ModelOverrideWarning.RaisedAboveCatalog in invalidNamespaceProjection.warnings)

        val admissionCatalog = listOf(
            testModelInfo("gpt-5.5", contextWindow = 128_000L),
            testModelInfo("gpt-6.3-astra", contextWindow = 500_000L),
        )
        assertNull(exactModelOrNull(admissionCatalog, OpenAiModelId("acme/gpt-5.5")))
        assertNull(
            exactModelOrNull(
                admissionCatalog,
                OpenAiModelId("acme/gpt-5.5"),
                listOf(ProviderModelOverrideRule(pattern = "acme/*", contextWindow = 300_000L)),
            ),
        )
        assertEquals(128_000L, exactModelOrNull(admissionCatalog, OpenAiModelId("gpt-5.5"))?.contextWindow)
    }

    test("applyModelOverrides and projectEffectiveModel preserve identity on miss and agree on overlapping multi-rule overrides") {
        val base = testModelInfo("gpt-6-sol", contextWindow = 272_000L, maxContextWindow = 872_000L)

        val emptyApplied = applyModelOverrides(emptyList(), base)
        val emptyProjected = projectEffectiveModel(base, emptyList())
        assertSame(base, emptyApplied)
        assertSame(base, emptyProjected.effective)
        assertTrue(emptyProjected.matchedRuleIndices.isEmpty())

        val nonMatchingRules = listOf(
            ProviderModelOverrideRule(pattern = "claude-*", contextWindow = 200_000L),
            ProviderModelOverrideRule(pattern = "gpt-5*", effectiveContextWindowPercent = 85L),
        )
        val unmatchedApplied = applyModelOverrides(nonMatchingRules, base)
        val unmatchedProjected = projectEffectiveModel(base, nonMatchingRules)
        assertSame(base, unmatchedApplied)
        assertSame(base, unmatchedProjected.effective)
        assertTrue(unmatchedProjected.matchedRuleIndices.isEmpty())

        val partialRules = listOf(
            ProviderModelOverrideRule(pattern = "gpt-6*", contextWindow = 320_000L),
        )
        val partialApplied = applyModelOverrides(partialRules, base)
        val partialProjected = projectEffectiveModel(base, partialRules)
        assertEquals(partialApplied, partialProjected.effective)
        assertEquals(listOf(0), partialProjected.matchedRuleIndices)
        assertEquals(ModelFieldSource.Rule(0), partialProjected.contextWindowSource)
        assertEquals(ModelFieldSource.Base, partialProjected.effectiveContextWindowPercentSource)
        assertEquals(ModelFieldSource.Base, partialProjected.autoCompactionTokenLimitSource)

        val overlappingRules = listOf(
            ProviderModelOverrideRule(
                pattern = "gpt-6*",
                contextWindow = 300_000L,
                effectiveContextWindowPercent = 90L,
            ),
            ProviderModelOverrideRule(
                pattern = "claude-*",
                contextWindow = 100_000L,
                autoCompactionTokenLimit = 50_000L,
            ),
            ProviderModelOverrideRule(
                pattern = "*-sol",
                contextWindow = 400_000L,
                autoCompactionTokenLimit = 320_000L,
            ),
            ProviderModelOverrideRule(
                pattern = "gpt-6-sol",
                effectiveContextWindowPercent = 88L,
            ),
        )
        val applied = applyModelOverrides(overlappingRules, base)
        val projected = projectEffectiveModel(base, overlappingRules)
        assertEquals(applied, projected.effective)
        assertEquals(listOf(0, 2, 3), projected.matchedRuleIndices)
        assertEquals(400_000L, applied.contextWindow)
        assertEquals(872_000L, applied.maxContextWindow)
        assertEquals(88L, applied.effectiveContextWindowPercent)
        assertEquals(320_000L, applied.autoCompactionTokenLimit)
        assertEquals(ModelFieldSource.Rule(2), projected.contextWindowSource)
        assertEquals(ModelFieldSource.Rule(3), projected.effectiveContextWindowPercentSource)
        assertEquals(ModelFieldSource.Rule(2), projected.autoCompactionTokenLimitSource)
    }

    test("enrichModelCatalog keeps remote order, deduplicates by first occurrence, preserves explicit metadata, and appends extra IDs") {
        val builtIn = BuiltInModelCatalog.first()
        val explicitWindow = (builtIn.contextWindow ?: 0L) + 100_000L
        val explicitMaxWindow = maxOf(explicitWindow, builtIn.maxContextWindow ?: 0L) + 200_000L
        val explicitReasoning = if (builtIn.defaultReasoningLevel == ReasoningEffort.High) {
            ReasoningEffort.Low
        } else {
            ReasoningEffort.High
        }
        val explicit = ModelInfo(
            slug = builtIn.slug,
            displayName = "explicit remote display",
            defaultReasoningLevel = explicitReasoning,
            supportedReasoningLevels = listOf(ReasoningEffortPreset(explicitReasoning, "explicit preset")),
            contextWindow = explicitWindow,
            maxContextWindow = explicitMaxWindow,
            autoCompactionTokenLimit = explicitWindow / 2,
            maxOutputTokens = 4_096L,
        )
        val duplicate = explicit.copy(displayName = "discarded duplicate", contextWindow = explicitWindow + 1L)
        val remoteUnknown = ModelInfo(slug = OpenAiModelId("relay-model"), displayName = "relay-model")
        val extraFirst = OpenAiModelId("extra-first")
        val extraSecond = OpenAiModelId("extra-second")

        val enriched = enrichModelCatalog(
            models = listOf(explicit, remoteUnknown, duplicate),
            extraModelIds = listOf(explicit.slug, extraFirst, extraSecond),
        )

        assertEquals(listOf(explicit.slug, remoteUnknown.slug, extraFirst, extraSecond), enriched.map { it.slug })
        assertEquals(explicit, enriched[0])
        assertEquals(remoteUnknown.slug.value, enriched[1].displayName)
        assertEquals(extraFirst.value, enriched[2].displayName)
        assertEquals(extraSecond.value, enriched[3].displayName)
        assertTrue(enriched.all { it.serviceTiers.isEmpty() })
    }
}

private fun testModelInfo(
    slug: String,
    contextWindow: Long? = 272_000L,
    maxContextWindow: Long? = contextWindow,
    displayName: String = slug,
): ModelInfo = ModelInfo(
    slug = OpenAiModelId(slug),
    displayName = displayName,
    contextWindow = contextWindow,
    maxContextWindow = maxContextWindow,
)

private class CountingModelList(
    private val items: List<ModelInfo>,
) : AbstractList<ModelInfo>() {
    var readCount: Int = 0
        private set

    override val size: Int
        get() = items.size

    override fun get(index: Int): ModelInfo {
        readCount += 1
        return items[index]
    }
}
