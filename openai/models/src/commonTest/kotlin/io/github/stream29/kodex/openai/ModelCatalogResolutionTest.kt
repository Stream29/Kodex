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

    test("published equals exact resolution and overrides never grant membership") {
        val baseCatalog = enumerateCatalogModels(
            remoteModels = listOf(
                ModelInfo(slug = OpenAiModelId("gpt-6-sol"), displayName = "GPT-6-Sol", contextWindow = 272_000L, maxContextWindow = 872_000L),
                ModelInfo(slug = OpenAiModelId("gpt-6.2-sol"), displayName = "GPT-6.2-Sol", contextWindow = 500_000L, maxContextWindow = 872_000L),
            ),
            effectiveExtraModelIds = listOf(OpenAiModelId("custom-local")),
            protocol = OpenAiResponsesProtocol.CodexApi,
            extraModelMetadata = emptyMap(),
        ).map { it.model }
        val rules = listOf(
            ProviderModelOverrideRule(pattern = "gpt-6*", contextWindow = 300_000L, effectiveContextWindowPercent = 92L),
            ProviderModelOverrideRule(pattern = "gpt-6-sol", contextWindow = 128_000L, autoCompactionTokenLimit = 100_000L),
            ProviderModelOverrideRule(pattern = "custom-*", contextWindow = 64_000L),
        )

        val publishedBySlug = baseCatalog.associate { it.slug to applyModelOverrides(rules, it) }
        for (base in baseCatalog) {
            assertEquals(publishedBySlug[base.slug], exactModelOrNull(baseCatalog, base.slug, rules))
        }

        // Later rule overrides earlier matching rule per field without erasing unspecified fields
        val exactSol = checkNotNull(exactModelOrNull(baseCatalog, OpenAiModelId("gpt-6-sol"), rules))
        assertEquals(128_000L, exactSol.contextWindow)
        assertEquals(872_000L, exactSol.maxContextWindow) // maxContextWindow is never rewritten
        assertEquals(128_000L, exactSol.resolvedContextWindow())
        assertEquals(92L, exactSol.effectiveContextWindowPercent)
        assertEquals(100_000L, exactSol.autoCompactionTokenLimit)

        assertNull(exactModelOrNull(baseCatalog, OpenAiModelId("gpt-6-sol-preview"), rules))
        assertNull(exactModelOrNull(baseCatalog, OpenAiModelId("custom-unlisted"), rules))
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

    test("catalog windows constrain compaction independently of explicit limits and output tokens") {
        val protocol = OpenAiResponsesProtocol.DeepSeekResponses
        val sparse = testModelInfo("relay", contextWindow = null)
        val reference = ExtraModelMetadata(contextWindow = 1_048_576L, maxOutputTokens = 393_216L)
        val remote = sparse.copy(contextWindow = 1_048_576L)
        val filled = projectCatalogModel(sparse, protocol, false, reference)
        assertEquals(reference, filled.contribution)
        for (row in listOf(remote, filled.model)) {
            val projection = projectEffectiveModel(row, emptyList())
            assertNull(projection.effective.autoCompactionTokenLimit)
            assertEquals(996_147L, projection.effectiveContextWindow)
            assertEquals(943_718L, projection.defaultCompaction.threshold)
            assertEquals(CompactionRequestSource.Window, projection.defaultCompaction.source)
            assertEquals(projection.defaultCompaction, projection.currentCompaction)
            assertEquals(581_398L, row.contextWindowTokenStatus(362_320L, null).tokensUntilCompaction)
        }
        val maxOnly = projectCatalogModel(sparse.copy(maxContextWindow = 128_000L), protocol, false, reference)
        assertNull(maxOnly.contribution?.contextWindow)
        assertEquals(115_200L, maxOnly.model.compactionThreshold())
        val explicit = projectCatalogModel(sparse.copy(autoCompactionTokenLimit = 980_000L), protocol, false, reference)
        assertEquals(980_000L, explicit.model.autoCompactionTokenLimit)
        assertEquals(943_718L, explicit.model.compactionThreshold())
    }

    test("session replaces the last matching limit without changing the provider default") {
        val base = testModelInfo("relay", 1_048_576L).copy(autoCompactionTokenLimit = 700_000L)
        val rules = listOf(
            ProviderModelOverrideRule("*", autoCompactionTokenLimit = 500_000L),
            ProviderModelOverrideRule("rel*", autoCompactionTokenLimit = 600_000L),
            ProviderModelOverrideRule("relay", effectiveContextWindowPercent = 95L),
        )
        val projection = projectEffectiveModel(base, rules, 800_000L)
        assertEquals(ModelFieldSource.Rule(1), projection.defaultCompaction.source)
        assertEquals(600_000L, projection.defaultCompaction.threshold)
        assertEquals(CompactionRequestSource.Session, projection.currentCompaction.source)
        assertEquals(800_000L, projection.compactionThreshold)
        assertEquals(projection.defaultCompaction, projectEffectiveModel(base, rules).currentCompaction)
        val restored = projectEffectiveModel(base, emptyList()).currentCompaction
        assertEquals(CompactionRequestSource.Model, restored.source)
        assertEquals(700_000L, restored.threshold)
    }

    test("only explicit requests survive a window increase even when every bound was tied") {
        val base = testModelInfo("relay", 200_000L).copy(effectiveContextWindowPercent = 90L)
        val raised = ProviderModelOverrideRule("*", contextWindow = 500_000L)
        val limit = ProviderModelOverrideRule("relay", autoCompactionTokenLimit = 180_000L)
        val before = projectEffectiveModel(base, emptyList(), 180_000L)
        assertEquals(180_000L, before.defaultCompaction.threshold)
        assertNull(before.defaultCompaction.requestedLimit)
        assertEquals(CompactionRequestSource.Window, before.defaultCompaction.source)
        assertEquals(CompactionRequestSource.Session, before.currentCompaction.source)
        val tied = setOf(CompactionConstraint.NinetyPercentOfContext, CompactionConstraint.EffectiveWindow)
        assertEquals(tied, before.defaultCompaction.constraints)
        assertEquals(tied + CompactionConstraint.RequestedLimit, before.currentCompaction.constraints)
        assertTrue(before.warnings.isEmpty())
        val after = projectEffectiveModel(base, listOf(raised), 180_000L)
        assertEquals(450_000L, after.defaultCompaction.threshold)
        assertEquals(180_000L, after.currentCompaction.threshold)
        assertEquals(setOf(CompactionConstraint.RequestedLimit), after.currentCompaction.constraints)
        val explicit = base.copy(autoCompactionTokenLimit = 180_000L)
        val sameValue = projectEffectiveModel(explicit, listOf(raised, limit))
        assertEquals(ModelFieldSource.Rule(1), sameValue.defaultCompaction.source)
        assertEquals(180_000L, sameValue.defaultCompaction.threshold)
        assertEquals(180_000L, projectEffectiveModel(explicit, listOf(raised)).defaultCompaction.threshold)
    }

    test("usable capacity clips the session request while unknown windows preserve only explicit limits") {
        val base = testModelInfo("relay", 200_000L).copy(effectiveContextWindowPercent = 80L)
        val clipped = projectEffectiveModel(base, emptyList(), 195_000L)
        assertEquals(180_000L, clipped.autoCompactionTokenLimit)
        assertEquals(160_000L, clipped.effectiveContextWindow)
        assertEquals(195_000L, clipped.currentCompaction.requestedLimit)
        assertEquals(160_000L, clipped.currentCompaction.threshold)
        assertEquals(setOf(CompactionConstraint.EffectiveWindow), clipped.currentCompaction.constraints)
        val sparse = testModelInfo("relay", contextWindow = null)
        val independent = projectEffectiveModel(sparse.copy(autoCompactionTokenLimit = 50_000L), emptyList())
        assertNull(independent.effectiveContextWindow)
        assertEquals(50_000L, independent.compactionThreshold)
        val unknown = projectEffectiveModel(sparse, emptyList()).currentCompaction
        assertEquals(CompactionBudget(CompactionRequestSource.Unknown, null, null, emptySet()), unknown)
        val session = projectEffectiveModel(sparse, emptyList(), 60_000L)
        assertEquals(unknown, session.defaultCompaction)
        assertEquals(60_000L, session.compactionThreshold)
    }

    test("floored compaction bounds and warnings remain exact across the positive Long range") {
        val base = testModelInfo("relay", Long.MAX_VALUE)
        val cap = 8_301_034_833_169_298_226L
        assertEquals(8_762_203_435_012_037_016L, base.effectiveContextWindow())
        assertEquals(Long.MAX_VALUE, base.copy(effectiveContextWindowPercent = 100L).effectiveContextWindow())
        assertEquals(92_233_720_368_547_758L, base.copy(effectiveContextWindowPercent = 1L).compactionThreshold())
        val projection = projectEffectiveModel(base, emptyList(), cap + 1L)
        assertEquals(cap, projection.compactionThreshold)
        assertEquals(setOf(CompactionConstraint.NinetyPercentOfContext), projection.currentCompaction.constraints)
        assertEquals(setOf(ModelOverrideWarning.AutoLimitCappedAtNinetyPercent), projection.warnings)
        assertTrue(projectEffectiveModel(base, emptyList(), cap).warnings.isEmpty())
        assertEquals(0L, testModelInfo("tiny", 1L).compactionThreshold())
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
        val enrichedFromBuiltIn = projectCatalogModel(
            ModelInfo(OpenAiModelId("gpt-6-sol"), "gpt-6-sol"), OpenAiResponsesProtocol.CodexApi, true,
        ).model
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

    test("exact resolution never shortens an ID and stops at the first exact match") {
        val fallbackCatalog = CountingModelList(
            listOf(
                testModelInfo("gpt-5.5", contextWindow = 128_000L),
                testModelInfo("gpt-6.3-astra", contextWindow = 500_000L),
            ),
        )
        assertNull(exactModelOrNull(fallbackCatalog, OpenAiModelId("acme/gpt-5.5")))
        assertEquals(2, fallbackCatalog.readCount)

        val exactAtFirstCatalog = CountingModelList(
            listOf(
                testModelInfo("acme/gpt-5.5", contextWindow = 400_000L),
                testModelInfo("gpt-5.5", contextWindow = 128_000L),
                testModelInfo("gpt-6.3-astra", contextWindow = 500_000L),
            ),
        )
        val exactAtFirstResolved = exactModelOrNull(exactAtFirstCatalog, OpenAiModelId("acme/gpt-5.5"))
        assertEquals(400_000L, exactAtFirstResolved?.contextWindow)
        assertEquals(1, exactAtFirstCatalog.readCount)

        val exactAtThirdCatalog = CountingModelList(
            listOf(
                testModelInfo("gpt-5.5", contextWindow = 128_000L),
                testModelInfo("ac", contextWindow = 64_000L),
                testModelInfo("acme/gpt-5.5", contextWindow = 400_000L),
                testModelInfo("gpt-6.3-astra", contextWindow = 500_000L),
            ),
        )
        val exactAtThirdResolved = exactModelOrNull(exactAtThirdCatalog, OpenAiModelId("acme/gpt-5.5"))
        assertEquals(400_000L, exactAtThirdResolved?.contextWindow)
        assertEquals(3, exactAtThirdCatalog.readCount)

        val emptyCatalog = CountingModelList(emptyList())
        assertNull(exactModelOrNull(emptyCatalog, OpenAiModelId("acme/gpt-5.5")))
        assertEquals(0, emptyCatalog.readCount)
    }

    test("exact resolution keeps first entry on duplicate IDs and applies overrides after early exit") {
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
        val exactResolved = checkNotNull(exactModelOrNull(exactDupCatalog, OpenAiModelId("acme/gpt-5.5"), exactRules))
        assertEquals(1, exactDupCatalog.readCount)
        assertEquals("first-exact", exactResolved.displayName)
        assertEquals(111_000L, exactResolved.contextWindow)
        assertEquals(888_000L, exactResolved.maxContextWindow)
        assertEquals(90L, exactResolved.effectiveContextWindowPercent)
        assertEquals(80_000L, exactResolved.autoCompactionTokenLimit)

    }

    test("only omitted fields contribute, and a synthesized default is never an online contribution") {
        val protocol = OpenAiResponsesProtocol.ChatGptOAuth
        val raw = ModelInfo(OpenAiModelId("gpt-6.3-astra"), "remote", defaultReasoningLevel = ReasoningEffort.Auto)
        val online = ExtraModelMetadata(922_000L, 128_000L, listOf(ReasoningEffort.Low, ReasoningEffort.High))
        val projected = projectCatalogModel(raw, protocol, true, online)
        assertEquals(online, projected.contribution)
        assertEquals(listOf(ReasoningEffort.Low, ReasoningEffort.High, ReasoningEffort.Auto), projected.model.availableReasoningEfforts())
        assertEquals(875_900L, projected.model.effectiveContextWindow())
        assertEquals(829_800L, projected.model.compactionThreshold())
        assertTrue(projected.model.serviceTiers.isEmpty())
        val explicit = raw.copy(maxContextWindow = 272_000L)
        val blocked = projectCatalogModel(explicit, protocol, false, online)
        assertEquals(ExtraModelMetadata(maxOutputTokens = 128_000L), blocked.contribution)
        assertNull(blocked.model.contextWindow)
        assertEquals(244_800L, blocked.model.compactionThreshold())
        assertTrue(blocked.model.supportedReasoningLevels.isEmpty())
        assertEquals(listOf(ReasoningEffort.Auto), blocked.model.availableReasoningEfforts(protocol))
    }

    test("projection respects protocol, case, namespace and exact version") {
        val protocol = OpenAiResponsesProtocol.CodexApi
        for (slug in listOf("acme/gpt-6.2-sol", "gpt-6.2-sol-preview", "GPT-6.2-sol")) {
            val row = ModelInfo(OpenAiModelId(slug), slug)
            assertEquals(row, projectCatalogModel(row, protocol, true).model)
        }
        val row = ModelInfo(OpenAiModelId("deepseek-flash"), "flash")
        assertEquals(row, projectCatalogModel(row, protocol, true).model)
        val deepSeek = OpenAiResponsesProtocol.DeepSeekResponses
        val filled = projectCatalogModel(row, deepSeek, true)
        assertEquals(ReasoningEffort.High, filled.model.defaultReasoningLevel)
        assertEquals(1_048_576L, filled.model.contextWindow)
        assertNull(filled.contribution)
        assertTrue(projectCatalogModel(row, deepSeek, false).model.availableReasoningEfforts(deepSeek).isEmpty())
    }

    test("preview and admission do not borrow budgets across namespaces") {
        val namespacedNoWindow = ModelInfo(slug = OpenAiModelId("acme/gpt-5.5"), displayName = "Acme GPT-5.5")
        val noRuleProjection = projectEffectiveModel(
            baseModel = namespacedNoWindow,
            rules = emptyList(),
        )
        assertNull(noRuleProjection.contextWindow)
        assertEquals(ModelFieldSource.Base, noRuleProjection.contextWindowSource)
        assertTrue(noRuleProjection.warnings.isEmpty())

        // D4: override preview warnings never borrow built-in windows when the base row lacks a window.
        val raisedWithoutBaseWindow = projectEffectiveModel(
            baseModel = namespacedNoWindow,
            rules = listOf(ProviderModelOverrideRule(pattern = "acme/gpt-5.5", contextWindow = 200_000L)),
        )
        assertEquals(200_000L, raisedWithoutBaseWindow.contextWindow)
        assertFalse(ModelOverrideWarning.RaisedAboveCatalog in raisedWithoutBaseWindow.warnings)

        val baseWithMaxWindowOnly = ModelInfo(
            slug = OpenAiModelId("acme/gpt-5.5"),
            displayName = "Acme GPT-5.5",
            maxContextWindow = 128_000L,
        )
        val raisedAboveMaxWindow = projectEffectiveModel(
            baseModel = baseWithMaxWindowOnly,
            rules = listOf(ProviderModelOverrideRule(pattern = "acme/gpt-5.5", contextWindow = 200_000L)),
        )
        assertEquals(200_000L, raisedAboveMaxWindow.contextWindow)
        assertTrue(ModelOverrideWarning.RaisedAboveCatalog in raisedAboveMaxWindow.warnings)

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

    test("enumeration keeps remote order, deduplicates by first occurrence, preserves explicit metadata, and appends extra IDs") {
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

        val enriched = enumerateCatalogModels(
            remoteModels = listOf(explicit, remoteUnknown, duplicate),
            effectiveExtraModelIds = listOf(explicit.slug, extraFirst, extraSecond),
            protocol = OpenAiResponsesProtocol.ChatGptOAuth,
            extraModelMetadata = mapOf(explicit.slug to ExtraModelMetadata(1L), extraFirst to ExtraModelMetadata(2L)),
        ).map { it.model }

        assertEquals(listOf(explicit.slug, remoteUnknown.slug, extraFirst, extraSecond), enriched.map { it.slug })
        assertEquals(explicit, enriched[0])
        assertEquals(remoteUnknown.slug.value, enriched[1].displayName)
        assertEquals(extraFirst.value, enriched[2].displayName)
        assertEquals(2L, enriched[2].contextWindow)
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
