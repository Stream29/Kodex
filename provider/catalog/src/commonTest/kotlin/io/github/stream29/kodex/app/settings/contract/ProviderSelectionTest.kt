@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.settings.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.FixedLegacyResponses
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.cli.sessiontitle.DefaultSessionTitleModel
import io.github.stream29.kodex.openai.ModelCatalogRowSource
import io.github.stream29.kodex.openai.ModelCatalogSource
import io.github.stream29.kodex.openai.ModelCatalogStatus
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.ModelServiceTier
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ReasoningEffortPreset
import io.github.stream29.kodex.openai.ServiceTier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class ProviderSelectionTest {
    private val newSessionModel = OpenAiModelId("gpt-6.2-sol")
    private val deepSeekModel = OpenAiModelId("deepseek-flash")
    private val customModel = OpenAiModelId("custom-configured")
    private val geminiCustomModel = OpenAiModelId("gemini-custom")

    @Test
    fun exactProviderLookupRejectsMissingCapabilityMismatchAndProtocolShadowing() {
        val imageOnly = entry(
            id = "codex-id",
            protocol = ProviderProtocol.CodexApi,
            capabilities = setOf(ProviderCapability.Image),
        )
        val codex = entry(id = "codex-id", protocol = ProviderProtocol.CodexApi)
        val gemini = entry(id = "gemini-id", protocol = ProviderProtocol.GeminiInteractions)
        val duplicateProtocolCodex = entry(id = "gemini-id", protocol = ProviderProtocol.CodexApi)
        val catalog = listOf(imageOnly, codex, gemini, duplicateProtocolCodex)

        assertEquals(codex, catalog.llmProviderFor("codex-id"))
        assertEquals(codex, catalog.responsesProviderFor("codex-id"))
        assertEquals(gemini, catalog.llmProviderFor("gemini-id"))
        assertNull(catalog.responsesProviderFor("gemini-id"))
        assertNull(catalog.llmProviderFor("missing"))
        assertNull(catalog.responsesProviderFor("missing"))
        assertNull(catalog.llmProviderFor(""))
        assertNull(catalog.responsesProviderFor(""))
    }

    @Test
    fun pickerRowsPreserveOrderAndAllowEmptyServiceTiers() {
        val noTierModel = model(
            slug = "no-tier",
            defaultEffort = ReasoningEffort.Medium,
            efforts = listOf(ReasoningEffort.Low, ReasoningEffort.Medium),
        )
        val unknownAndStandardOnly = model(
            slug = "unknown-tier",
            defaultEffort = ReasoningEffort.High,
            efforts = listOf(ReasoningEffort.High),
            tiers = listOf("default", "future-tier"),
        )
        val specialOrdered = model(
            slug = "special-tier",
            defaultEffort = ReasoningEffort.Low,
            efforts = listOf(ReasoningEffort.Low, ReasoningEffort.High),
            tiers = listOf("ultrafast", "default", "priority", "priority", "unknown"),
        )
        val apiBlocked = model(
            slug = "api-blocked",
            defaultEffort = ReasoningEffort.Medium,
            efforts = listOf(ReasoningEffort.Medium),
            supportedInApi = false,
        )
        val imageOnly = model(
            slug = "image-only",
            defaultEffort = ReasoningEffort.Medium,
            efforts = listOf(ReasoningEffort.Medium),
            inputModalities = listOf("image"),
        )
        val codexApi = entry(
            id = "codex-api",
            protocol = ProviderProtocol.CodexApi,
            baseModels = listOf(noTierModel, unknownAndStandardOnly, specialOrdered, apiBlocked, imageOnly, noTierModel),
            extraModelIds = listOf(noTierModel.slug, customModel),
        )
        val rows = codexApi.modelPickerRows()
        assertEquals(
            listOf(
                noTierModel.slug to ModelCatalogRowSource.Remote,
                unknownAndStandardOnly.slug to ModelCatalogRowSource.Remote,
                specialOrdered.slug to ModelCatalogRowSource.Remote,
                apiBlocked.slug to ModelCatalogRowSource.Remote,
                imageOnly.slug to ModelCatalogRowSource.Remote,
                customModel to ModelCatalogRowSource.Configured,
            ),
            rows.map { it.row.model.slug to it.row.source },
        )
        assertTrue(rows[0].selectable)
        assertEquals(emptyList(), rows[0].tiers)
        assertTrue(rows[1].selectable)
        assertEquals(emptyList(), rows[1].tiers)
        assertEquals(listOf(ServiceTier.Fast, ServiceTier.Ultrafast), rows[2].tiers)
        assertFalse(rows[3].selectable)
        assertEquals(emptyList(), rows[3].efforts)
        assertEquals(emptyList(), rows[3].tiers)
        assertFalse(rows[4].selectable)
        assertTrue(rows[5].selectable)
        assertEquals(emptyList(), rows[5].tiers)

        val oauth = entry(
            id = "oauth",
            protocol = ProviderProtocol.ChatGptOAuth,
            baseModels = listOf(apiBlocked),
        )
        assertTrue(oauth.modelPickerRows().single().selectable)

        val deepSeek = entry(
            id = "ds",
            protocol = ProviderProtocol.DeepSeekResponses,
            baseModels = listOf(
                model(
                    slug = "ds-invalid-only",
                    defaultEffort = ReasoningEffort.Auto,
                    efforts = listOf(ReasoningEffort.None, ReasoningEffort.Auto),
                ),
            ),
            extraModelIds = listOf(customModel),
        )
        val dsRows = deepSeek.modelPickerRows()
        assertFalse(dsRows[0].selectable)
        assertEquals(emptyList(), dsRows[0].tiers)
        assertTrue(dsRows[1].selectable)
        assertEquals(
            listOf(
                ReasoningEffort.Minimal,
                ReasoningEffort.Low,
                ReasoningEffort.Medium,
                ReasoningEffort.High,
                ReasoningEffort.XHigh,
                ReasoningEffort.Max,
            ),
            dsRows[1].efforts,
        )
        assertEquals(emptyList(), dsRows[1].tiers)

        val gemini = entry(
            id = "gem",
            protocol = ProviderProtocol.GeminiInteractions,
            baseModels = listOf(model(slug = GeminiDefaultModel.value, efforts = emptyList())),
            extraModelIds = listOf(geminiCustomModel),
        )
        assertTrue(gemini.modelPickerRows().all { it.selectable && it.tiers.isEmpty() })
    }

    @Test
    fun acceptsEnforcesProtocolBranchExactRowAndTierWithoutDowngrade() {
        val fastRow = model(
            slug = newSessionModel.value,
            defaultEffort = ReasoningEffort.Low,
            efforts = listOf(ReasoningEffort.Low, ReasoningEffort.Medium, ReasoningEffort.High),
            tiers = listOf(ServiceTier.Fast.requestValue),
        )
        val noTierRow = fastRow.copy(serviceTiers = emptyList())
        val blockedRemote = model(
            slug = customModel.value,
            defaultEffort = ReasoningEffort.Medium,
            efforts = listOf(ReasoningEffort.Medium),
            inputModalities = emptyList(),
        )
        val codexWithFast = entry(
            id = "codex",
            protocol = ProviderProtocol.CodexApi,
            baseModels = listOf(fastRow, blockedRemote),
            extraModelIds = listOf(customModel),
        )
        val codexWithoutFast = codexWithFast.copy(baseModels = listOf(noTierRow, blockedRemote))
        val oauth = entry(
            id = "oauth",
            protocol = ProviderProtocol.ChatGptOAuth,
            baseModels = listOf(noTierRow),
            extraModelIds = listOf(customModel),
        )
        val deepSeek = entry(
            id = "ds",
            protocol = ProviderProtocol.DeepSeekResponses,
            baseModels = listOf(
                model(
                    slug = deepSeekModel.value,
                    defaultEffort = ReasoningEffort.High,
                    efforts = listOf(ReasoningEffort.Low, ReasoningEffort.High, ReasoningEffort.None, ReasoningEffort.Auto),
                ),
            ),
            extraModelIds = listOf(customModel),
        )
        val gemini = entry(
            id = "gem",
            protocol = ProviderProtocol.GeminiInteractions,
            baseModels = listOf(model(slug = GeminiDefaultModel.value, efforts = listOf(ReasoningEffort.Low))),
            extraModelIds = listOf(geminiCustomModel),
        )
        val disconnected = codexWithFast.copy(effectiveExtraModelIds = null)
        val builtInOnly = codexWithFast.copy(
            catalogStatus = ModelCatalogStatus(source = ModelCatalogSource.BuiltIn, modelCount = 0),
        )
        val imageOnly = entry(
            id = "codex",
            protocol = ProviderProtocol.CodexApi,
            capabilities = setOf(ProviderCapability.Image),
            baseModels = listOf(fastRow),
        )

        val codexFast = LlmConfig.Codex("codex", newSessionModel, ReasoningEffort.Medium, ServiceTier.Fast)
        val codexStandard = LlmConfig.Codex("codex", newSessionModel, ReasoningEffort.Medium, tier = null)
        val codexUltrafast = LlmConfig.Codex("codex", newSessionModel, ReasoningEffort.Medium, ServiceTier.Ultrafast)
        val dsHigh = LlmConfig.DeepSeek("ds", deepSeekModel, ReasoningEffort.High)
        val gemNull = LlmConfig.Gemini("gem", GeminiDefaultModel, thinkingLevel = null)
        val gemLow = LlmConfig.Gemini("gem", GeminiDefaultModel, thinkingLevel = ReasoningEffort.Low)
        val gemHigh = LlmConfig.Gemini("gem", GeminiDefaultModel, thinkingLevel = ReasoningEffort.High)
        val acp = LlmConfig.Acp("client-1", emptyMap())

        assertTrue(codexWithFast.accepts(codexFast))
        assertTrue(codexWithFast.accepts(codexStandard))
        assertFalse(codexWithFast.accepts(codexUltrafast))
        assertFalse(codexWithoutFast.accepts(codexFast))
        assertTrue(codexWithoutFast.accepts(codexStandard))
        assertFalse(codexWithFast.accepts(LlmConfig.Codex("codex", customModel, ReasoningEffort.Medium)))
        assertTrue(oauth.accepts(LlmConfig.Codex("oauth", customModel, ReasoningEffort.Medium, tier = null)))
        assertFalse(oauth.accepts(LlmConfig.Codex("oauth", customModel, ReasoningEffort.Medium, tier = ServiceTier.Fast)))

        assertTrue(deepSeek.accepts(dsHigh))
        assertFalse(deepSeek.accepts(LlmConfig.DeepSeek("ds", deepSeekModel, ReasoningEffort.None)))
        assertFalse(deepSeek.accepts(LlmConfig.DeepSeek("ds", deepSeekModel, ReasoningEffort.Auto)))
        assertTrue(deepSeek.accepts(LlmConfig.DeepSeek("ds", customModel, ReasoningEffort.Minimal)))

        assertTrue(gemini.accepts(gemNull))
        assertTrue(gemini.accepts(gemLow))
        assertFalse(gemini.accepts(gemHigh))
        assertTrue(gemini.accepts(LlmConfig.Gemini("gem", geminiCustomModel, thinkingLevel = null)))

        // Cross-protocol, wrong-ID, ACP, disconnected, search-only, and BuiltIn checks.
        assertFalse(codexWithFast.accepts(LlmConfig.Codex("other", newSessionModel, ReasoningEffort.Medium)))
        assertFalse(codexWithFast.accepts(LlmConfig.DeepSeek("codex", newSessionModel, ReasoningEffort.Medium)))
        assertFalse(codexWithFast.accepts(LlmConfig.Gemini("codex", newSessionModel)))
        assertFalse(deepSeek.accepts(LlmConfig.Codex("ds", deepSeekModel, ReasoningEffort.High)))
        assertFalse(deepSeek.accepts(LlmConfig.Gemini("ds", deepSeekModel)))
        assertFalse(gemini.accepts(LlmConfig.Codex("gem", GeminiDefaultModel, ReasoningEffort.Low)))
        assertFalse(gemini.accepts(LlmConfig.DeepSeek("gem", GeminiDefaultModel, ReasoningEffort.Low)))
        for (candidate in listOf(codexWithFast, oauth, deepSeek, gemini)) {
            assertFalse(candidate.accepts(acp))
        }
        assertFalse(disconnected.accepts(codexStandard))
        assertFalse(imageOnly.accepts(codexStandard))
        assertFalse(builtInOnly.accepts(codexStandard))
        assertTrue(builtInOnly.accepts(LlmConfig.Codex("codex", customModel, ReasoningEffort.Medium)))
    }

    @Test
    fun recommendUsesRemoteOnlyNeverSetsSpecialTierAndAlwaysSatisfiesAccepts() {
        val codexPreferred = entry(
            id = "codex",
            protocol = ProviderProtocol.ChatGptOAuth,
            baseModels = listOf(
                model(
                    slug = newSessionModel.value,
                    defaultEffort = ReasoningEffort.Low,
                    efforts = listOf(ReasoningEffort.Low, ReasoningEffort.Medium, ReasoningEffort.High),
                    tiers = listOf(ServiceTier.Fast.requestValue, ServiceTier.Ultrafast.requestValue),
                ),
                model(
                    slug = DefaultSessionTitleModel.value,
                    defaultEffort = ReasoningEffort.Medium,
                    efforts = listOf(ReasoningEffort.Low, ReasoningEffort.Medium),
                    tiers = listOf(ServiceTier.Fast.requestValue),
                ),
            ),
        )
        assertEquals(
            LlmConfig.Codex("codex", newSessionModel, ReasoningEffort.Medium, tier = null),
            codexPreferred.recommend(forTitle = false),
        )
        assertEquals(
            LlmConfig.Codex("codex", DefaultSessionTitleModel, ReasoningEffort.Low, tier = null),
            codexPreferred.recommend(forTitle = true),
        )

        val codexFallback = entry(
            id = "codex-fb",
            protocol = ProviderProtocol.CodexApi,
            baseModels = listOf(
                model(
                    slug = newSessionModel.value,
                    defaultEffort = ReasoningEffort.Medium,
                    efforts = listOf(ReasoningEffort.Medium),
                    supportedInApi = false,
                ),
                model(
                    slug = "multi-no-default",
                    defaultEffort = null,
                    efforts = listOf(ReasoningEffort.Low, ReasoningEffort.High),
                ),
                model(
                    slug = "single-no-default",
                    defaultEffort = null,
                    efforts = listOf(ReasoningEffort.High),
                ),
                model(
                    slug = newSessionModel.value,
                    defaultEffort = ReasoningEffort.Medium,
                    efforts = listOf(ReasoningEffort.Medium),
                    supportedInApi = true,
                ),
            ),
            extraModelIds = listOf(DefaultSessionTitleModel),
        )
        assertEquals(
            LlmConfig.Codex("codex-fb", OpenAiModelId("single-no-default"), ReasoningEffort.High, tier = null),
            codexFallback.recommend(forTitle = false),
        )
        assertEquals(
            LlmConfig.Codex("codex-fb", OpenAiModelId("single-no-default"), ReasoningEffort.High, tier = null),
            codexFallback.recommend(forTitle = true),
        )

        val codexConfiguredOnly = entry(
            id = "codex-cfg",
            protocol = ProviderProtocol.CodexApi,
            extraModelIds = listOf(newSessionModel, DefaultSessionTitleModel),
        )
        assertNull(codexConfiguredOnly.recommend(forTitle = false))
        assertNull(codexConfiguredOnly.recommend(forTitle = true))

        val codexBuiltIn = codexPreferred.copy(
            catalogStatus = ModelCatalogStatus(source = ModelCatalogSource.BuiltIn, modelCount = 0),
        )
        assertNull(codexBuiltIn.recommend(forTitle = false))

        val deepSeek = entry(
            id = "ds",
            protocol = ProviderProtocol.DeepSeekResponses,
            baseModels = listOf(
                model(slug = "ds-null", defaultEffort = null, efforts = listOf(ReasoningEffort.High)),
                model(
                    slug = "ds-custom",
                    defaultEffort = ReasoningEffort.Custom("future"),
                    efforts = listOf(ReasoningEffort.High),
                ),
                model(
                    slug = deepSeekModel.value,
                    defaultEffort = ReasoningEffort.High,
                    efforts = listOf(ReasoningEffort.Low, ReasoningEffort.High),
                ),
            ),
        )
        assertEquals(
            LlmConfig.DeepSeek("ds", deepSeekModel, ReasoningEffort.High),
            deepSeek.recommend(forTitle = false),
        )
        assertEquals(
            LlmConfig.DeepSeek("ds", deepSeekModel, ReasoningEffort.High),
            deepSeek.recommend(forTitle = true),
        )

        val deepSeekNoDefault = entry(
            id = "ds-none",
            protocol = ProviderProtocol.DeepSeekResponses,
            baseModels = listOf(
                model(slug = deepSeekModel.value, defaultEffort = ReasoningEffort.Auto, efforts = listOf(ReasoningEffort.High)),
            ),
            extraModelIds = listOf(customModel),
        )
        assertNull(deepSeekNoDefault.recommend(forTitle = false))

        val deepSeekFallback = entry(
            id = "ds-fb",
            protocol = ProviderProtocol.DeepSeekResponses,
            baseModels = listOf(
                model(slug = "ds-null", defaultEffort = null, efforts = listOf(ReasoningEffort.High)),
                model(
                    slug = "ds-custom",
                    defaultEffort = ReasoningEffort.Custom("future"),
                    efforts = listOf(ReasoningEffort.High),
                ),
                model(slug = "ds-auto", defaultEffort = ReasoningEffort.Auto, efforts = listOf(ReasoningEffort.Auto, ReasoningEffort.Low)),
                model(slug = "ds-valid", defaultEffort = ReasoningEffort.Low, efforts = listOf(ReasoningEffort.Low)),
            ),
        )
        assertEquals(
            LlmConfig.DeepSeek("ds-fb", OpenAiModelId("ds-valid"), ReasoningEffort.Low),
            deepSeekFallback.recommend(forTitle = false),
        )
        assertEquals(
            LlmConfig.DeepSeek("ds-fb", OpenAiModelId("ds-valid"), ReasoningEffort.Low),
            deepSeekFallback.recommend(forTitle = true),
        )

        val geminiHydrogenNoThinking = entry(
            id = "gem",
            protocol = ProviderProtocol.GeminiInteractions,
            baseModels = listOf(model(slug = GeminiDefaultModel.value, efforts = emptyList())),
        )
        val geminiOtherOnly = entry(
            id = "gem-other",
            protocol = ProviderProtocol.GeminiInteractions,
            baseModels = listOf(model(slug = "gemini-4-neon", efforts = listOf(ReasoningEffort.High))),
            extraModelIds = listOf(GeminiDefaultModel),
        )
        assertEquals(
            LlmConfig.Gemini("gem", GeminiDefaultModel, thinkingLevel = null),
            geminiHydrogenNoThinking.recommend(forTitle = false),
        )
        assertEquals(
            LlmConfig.Gemini("gem", GeminiDefaultModel, thinkingLevel = null),
            geminiHydrogenNoThinking.recommend(forTitle = true),
        )
        assertNull(geminiOtherOnly.recommend(forTitle = false))
        assertNull(geminiOtherOnly.recommend(forTitle = true))

        val allEntries = listOf(
            codexPreferred,
            codexFallback,
            codexConfiguredOnly,
            codexBuiltIn,
            deepSeek,
            deepSeekNoDefault,
            deepSeekFallback,
            geminiHydrogenNoThinking,
            geminiOtherOnly,
        )
        for (candidate in allEntries) {
            for (forTitle in listOf(false, true)) {
                val recommended = candidate.recommend(forTitle)
                if (recommended != null) {
                    assertTrue(candidate.accepts(recommended))
                }
            }
        }
    }

    @Test
    fun resolveLegacyResponsesPreservesPurposeDefaultsNormalizesAliasesAndRejectsMismatches() {
        val luna = model(
            slug = DefaultSessionTitleModel.value,
            defaultEffort = ReasoningEffort.Medium,
            efforts = listOf(
                ReasoningEffort.Low,
                ReasoningEffort.Medium,
                ReasoningEffort.Custom("ultra"),
                ReasoningEffort.Custom("persistent"),
            ),
            tiers = listOf(ServiceTier.Fast.requestValue),
        )
        val codex = entry(
            id = "codex",
            protocol = ProviderProtocol.ChatGptOAuth,
            baseModels = listOf(luna),
            extraModelIds = listOf(customModel),
        )
        val codexNoFast = codex.copy(baseModels = listOf(luna.copy(serviceTiers = emptyList())))
        val deepSeek = entry(
            id = "ds",
            protocol = ProviderProtocol.DeepSeekResponses,
            baseModels = listOf(
                model(
                    slug = deepSeekModel.value,
                    defaultEffort = ReasoningEffort.High,
                    efforts = listOf(ReasoningEffort.Low, ReasoningEffort.High, ReasoningEffort.Max, ReasoningEffort.Auto),
                ),
            ),
            extraModelIds = listOf(customModel),
        )
        val gemini = entry(
            id = "gem",
            protocol = ProviderProtocol.GeminiInteractions,
            baseModels = listOf(model(slug = GeminiDefaultModel.value, efforts = listOf(ReasoningEffort.Low))),
        )

        // Purpose-specific Default effort resolves lazily; explicit effort stays fixed.
        assertEquals(
            LlmConfig.Codex("codex", DefaultSessionTitleModel, ReasoningEffort.Low, tier = null),
            codex.resolveLegacyResponses("codex", DefaultSessionTitleModel, effort = null, tier = null, forTitle = true),
        )
        assertEquals(
            LlmConfig.Codex("codex", DefaultSessionTitleModel, ReasoningEffort.Medium, tier = null),
            codex.resolveLegacyResponses("codex", DefaultSessionTitleModel, effort = null, tier = null, forTitle = false),
        )
        assertEquals(
            LlmConfig.Codex("codex", DefaultSessionTitleModel, ReasoningEffort.Medium, tier = null),
            codex.resolveLegacyResponses("codex", DefaultSessionTitleModel, effort = ReasoningEffort.Medium, tier = null, forTitle = true),
        )
        assertEquals(
            LlmConfig.Codex("codex", DefaultSessionTitleModel, ReasoningEffort.Low, tier = ServiceTier.Fast),
            codex.resolveLegacyResponses("codex", DefaultSessionTitleModel, effort = null, tier = ServiceTier.Fast, forTitle = true),
        )
        assertNull(
            codexNoFast.resolveLegacyResponses("codex", DefaultSessionTitleModel, effort = null, tier = ServiceTier.Fast, forTitle = false),
        )
        assertEquals(
            LlmConfig.Codex("codex", customModel, ReasoningEffort.Medium, tier = null),
            codex.resolveLegacyResponses("codex", customModel, effort = null, tier = null, forTitle = false),
        )
        assertNull(
            codex.resolveLegacyResponses("codex", customModel, effort = null, tier = ServiceTier.Fast, forTitle = false),
        )
        assertNull(
            deepSeek.resolveLegacyResponses("ds", customModel, effort = null, tier = null, forTitle = false),
        )
        assertEquals(
            LlmConfig.DeepSeek("ds", customModel, ReasoningEffort.Minimal),
            deepSeek.resolveLegacyResponses("ds", customModel, effort = ReasoningEffort.Minimal, tier = null, forTitle = false),
        )
        assertNull(
            deepSeek.resolveLegacyResponses("ds", deepSeekModel, effort = ReasoningEffort.High, tier = ServiceTier.Fast, forTitle = false),
        )

        // OpenAI alias normalization vs DeepSeek / unknown rejection.
        assertEquals(
            LlmConfig.Codex("codex", DefaultSessionTitleModel, ReasoningEffort.Max, tier = ServiceTier.Fast),
            codex.resolveLegacyResponses(
                FixedLegacyResponses("codex", DefaultSessionTitleModel, ReasoningEffort.Custom("ultra"), ServiceTier.Fast),
            ),
        )
        assertEquals(
            LlmConfig.Codex("codex", DefaultSessionTitleModel, ReasoningEffort.Auto, tier = null),
            codex.resolveLegacyResponses(
                FixedLegacyResponses("codex", DefaultSessionTitleModel, ReasoningEffort.Custom("persistent"), tier = null),
            ),
        )
        assertNull(
            codex.resolveLegacyResponses(
                FixedLegacyResponses("codex", DefaultSessionTitleModel, ReasoningEffort.Custom("future"), tier = null),
            ),
        )
        assertNull(
            codexNoFast.resolveLegacyResponses(
                FixedLegacyResponses("codex", DefaultSessionTitleModel, ReasoningEffort.Medium, ServiceTier.Fast),
            ),
        )
        assertEquals(
            LlmConfig.DeepSeek("ds", deepSeekModel, ReasoningEffort.High),
            deepSeek.resolveLegacyResponses(
                FixedLegacyResponses("ds", deepSeekModel, ReasoningEffort.High, tier = null),
            ),
        )
        assertNull(
            deepSeek.resolveLegacyResponses(
                FixedLegacyResponses("ds", deepSeekModel, ReasoningEffort.Custom("ultra"), tier = null),
            ),
        )
        assertNull(
            deepSeek.resolveLegacyResponses(
                FixedLegacyResponses("ds", deepSeekModel, ReasoningEffort.Auto, tier = null),
            ),
        )
        assertNull(
            deepSeek.resolveLegacyResponses(
                FixedLegacyResponses("ds", deepSeekModel, ReasoningEffort.High, ServiceTier.Fast),
            ),
        )
        assertNull(
            codex.resolveLegacyResponses(
                FixedLegacyResponses("other", DefaultSessionTitleModel, ReasoningEffort.Medium, tier = null),
            ),
        )
        assertNull(
            gemini.resolveLegacyResponses(
                FixedLegacyResponses("gem", GeminiDefaultModel, ReasoningEffort.Low, tier = null),
            ),
        )
        assertNull(
            codex.copy(effectiveExtraModelIds = null).resolveLegacyResponses(
                FixedLegacyResponses("codex", DefaultSessionTitleModel, ReasoningEffort.Medium, tier = null),
            ),
        )
        assertNull(
            codex.resolveLegacyResponses(
                FixedLegacyResponses("codex", OpenAiModelId("missing"), ReasoningEffort.Medium, tier = null),
            ),
        )
    }

    @Test
    fun defaultEffortIgnoresEmptyTiersAndSeparatesRemoteFromConfigured() {
        val codex = entry(
            id = "codex",
            protocol = ProviderProtocol.CodexApi,
            baseModels = listOf(
                model(
                    slug = newSessionModel.value,
                    defaultEffort = ReasoningEffort.Low,
                    efforts = listOf(ReasoningEffort.Low, ReasoningEffort.Medium),
                ),
                model(
                    slug = DefaultSessionTitleModel.value,
                    defaultEffort = ReasoningEffort.Medium,
                    efforts = listOf(ReasoningEffort.Low, ReasoningEffort.Medium),
                ),
            ),
            extraModelIds = listOf(customModel),
        )
        val codexEfforts = codex.modelPickerRows().associate { it.row.model.slug to it.defaultEffort }
        assertEquals(ReasoningEffort.Medium, codexEfforts[newSessionModel])
        assertEquals(ReasoningEffort.Medium, codexEfforts[DefaultSessionTitleModel])
        assertEquals(ReasoningEffort.Medium, codexEfforts[customModel])

        val deepSeek = entry(
            id = "ds",
            protocol = ProviderProtocol.DeepSeekResponses,
            extraModelIds = listOf(customModel),
        )
        assertNull(deepSeek.modelPickerRows().single().defaultEffort)

        val gemini = entry(
            id = "gem",
            protocol = ProviderProtocol.GeminiInteractions,
            baseModels = listOf(
                model(
                    slug = GeminiDefaultModel.value,
                    defaultEffort = ReasoningEffort.High,
                    efforts = listOf(ReasoningEffort.Low, ReasoningEffort.High),
                ),
            ),
            extraModelIds = listOf(geminiCustomModel),
        )
        val geminiEfforts = gemini.modelPickerRows().associate { it.row.model.slug to it.defaultEffort }
        assertEquals(ReasoningEffort.High, geminiEfforts[GeminiDefaultModel])
        assertNull(geminiEfforts[geminiCustomModel])
    }

    private fun entry(
        id: String,
        protocol: ProviderProtocol,
        capabilities: Set<ProviderCapability> = setOf(ProviderCapability.Llm),
        baseModels: List<ModelInfo> = emptyList(),
        extraModelIds: List<OpenAiModelId> = emptyList(),
        effectiveExtraModelIds: List<OpenAiModelId>? = extraModelIds,
        source: ModelCatalogSource = ModelCatalogSource.Remote,
    ): ProviderCatalogEntry = ProviderCatalogEntry(
        provider = ProviderSummary(
            id = id,
            label = id,
            protocol = protocol,
            capabilities = capabilities,
            compactionStrategy = if (protocol == ProviderProtocol.GeminiInteractions) {
                ProviderCompactionStrategy.Disabled
            } else {
                ProviderCompactionStrategy.LocalSummary()
            },
            extraModelIds = extraModelIds,
            updatedAt = Instant.fromEpochSeconds(0),
        ),
        baseModels = baseModels,
        catalogStatus = ModelCatalogStatus(
            source = source,
            modelCount = if (source == ModelCatalogSource.Remote) baseModels.distinctBy { it.slug }.size else 0,
        ),
        effectiveExtraModelIds = effectiveExtraModelIds,
    )

    private fun model(
        slug: String,
        defaultEffort: ReasoningEffort? = null,
        efforts: List<ReasoningEffort> = emptyList(),
        tiers: List<String> = emptyList(),
        inputModalities: List<String>? = null,
        supportedInApi: Boolean? = null,
    ): ModelInfo = ModelInfo(
        slug = OpenAiModelId(slug),
        displayName = slug,
        defaultReasoningLevel = defaultEffort,
        supportedReasoningLevels = efforts.map { ReasoningEffortPreset(it, it.wireName) },
        serviceTiers = tiers.map { ModelServiceTier(it, it, it) },
        inputModalities = inputModalities,
        supportedInApi = supportedInApi,
    )
}
