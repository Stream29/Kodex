@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.rpc.models

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Recorded
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderCompactionStrategy
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.app.settings.contract.ProviderSummary
import io.github.stream29.kodex.app.settings.contract.accepts
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.openai.ModelCatalogSource
import io.github.stream29.kodex.openai.ModelCatalogStatus
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.ModelServiceTier
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ReasoningEffortPreset
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.rpc.models.SettingChoice.Default
import io.github.stream29.kodex.rpc.models.SettingChoice.Set
import io.github.stream29.kodex.rpc.models.SettingChoice.Unset
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.time.Instant

val sharedSettingsAlgebraTest by testSuite {
    fun catalogEntry(
        id: String,
        protocol: ProviderProtocol,
        models: List<ModelInfo>,
    ): ProviderCatalogEntry = ProviderCatalogEntry(
        provider = ProviderSummary(
            id = id,
            label = id,
            protocol = protocol,
            capabilities = setOf(ProviderCapability.Llm),
            compactionStrategy = if (protocol == ProviderProtocol.GeminiInteractions) {
                ProviderCompactionStrategy.Disabled
            } else {
                ProviderCompactionStrategy.LocalSummary()
            },
            updatedAt = Instant.fromEpochSeconds(0),
        ),
        baseModels = models,
        catalogStatus = ModelCatalogStatus(
            source = ModelCatalogSource.Remote,
            modelCount = models.distinctBy { it.slug }.size,
        ),
        effectiveExtraModelIds = emptyList(),
    )

    fun modelInfo(
        slug: String,
        defaultEffort: ReasoningEffort? = null,
        efforts: List<ReasoningEffort> = emptyList(),
        tiers: List<String> = emptyList(),
    ): ModelInfo = ModelInfo(
        slug = OpenAiModelId(slug),
        displayName = slug,
        defaultReasoningLevel = defaultEffort,
        supportedReasoningLevels = efforts.map { ReasoningEffortPreset(it, it.wireName) },
        serviceTiers = tiers.map { ModelServiceTier(it, it, it) },
    )

    test("Default is a two-sided identity and the first explicit decision wins under either association") {
        val choices = listOf(Default, Unset, Set(false), Set(true))
        for (a in choices) {
            assertEquals(a, Default overrideOr a)
            assertEquals(a, a overrideOr Default)
            for (b in choices) for (c in choices) {
                val expected = listOf(a, b, c).firstOrNull { it != Default } ?: Default
                assertEquals(expected, (a overrideOr b) overrideOr c)
                assertEquals(expected, a overrideOr (b overrideOr c))
                assertEquals(expected, evalSettingChoice(a, b, c))
            }
        }
    }

    test("binding an unavailable override never selects a compatible tenant fallback") {
        fun bind(user: SettingChoice<String>): BoundSetting<String> =
            bindSettingChoice(evalSettingChoice(user, Set("shared"), Unset)) { it == "shared" }
        assertEquals(BoundSetting.MissingOrIncompatible("gone"), bind(Set("gone")))
        assertEquals(BoundSetting.Resolved("shared"), bind(Default))
        assertEquals(BoundSetting.Unset, bind(Unset))
    }

    test("system defaults disable all five references and runner and title inherit atomically") {
        val empty = SharedSettingsPatch()
        assertEquals(
            EffectiveSharedSettings(Set(NewLineKey.ShiftEnter), Unset, Unset, Unset, Unset, Unset, Set(true), Set(true)),
            evalSharedSettings(empty, empty),
        )
        val model = OpenAiModelId("model")
        val tenant = SharedSettingsPatch(
            defaultRunner = Set(Recorded.Current(LlmConfig.Codex("shared", model, ReasoningEffort.High, ServiceTier.Fast))),
            sessionTitle = Set(Recorded.Current(LlmConfig.Codex("shared", model, ReasoningEffort.Low, ServiceTier.Fast))),
        )
        val userCurrent = SharedSettingsPatch(
            defaultRunner = Set(Recorded.Current(LlmConfig.Codex("shared", model, ReasoningEffort.Low))),
            sessionTitle = Set(Recorded.Current(LlmConfig.Codex("shared", model, ReasoningEffort.Medium))),
        )
        val currentResult = evalSharedSettings(userCurrent, tenant)
        assertEquals(userCurrent.defaultRunner, currentResult.defaultRunner)
        assertEquals(userCurrent.sessionTitle, currentResult.sessionTitle)

        val userLegacy = SharedSettingsPatch(
            defaultRunner = Set(Recorded.Legacy(LegacyRunnerRef("shared", model))),
            sessionTitle = Set(Recorded.Legacy(LegacyTitleRef("shared", model))),
        )
        val legacyResult = evalSharedSettings(userLegacy, tenant)
        assertEquals(userLegacy.defaultRunner, legacyResult.defaultRunner)
        assertEquals(userLegacy.sessionTitle, legacyResult.sessionTitle)

        val userUnset = SharedSettingsPatch(defaultRunner = Unset, sessionTitle = Unset)
        val unsetResult = evalSharedSettings(userUnset, tenant)
        assertEquals(Unset, unsetResult.defaultRunner)
        assertEquals(Unset, unsetResult.sessionTitle)
    }

    test("absent keys inherit and current selections omit standard tier and null thinking across codecs") {
        val codec = SharedSettingsPatch.serializer()
        assertEquals(SharedSettingsPatch(), Json.decodeFromString(codec, "{}"))
        val model = OpenAiModelId("model")
        val patches = listOf(
            SharedSettingsPatch(
                newLineKey = Set(NewLineKey.Enter),
                defaultWorkspace = Set(AgentCwd("env", "/repo ")),
                defaultRunner = Set(Recorded.Current(LlmConfig.Codex("p", model, ReasoningEffort.Low, tier = null))),
                sessionTitle = Set(Recorded.Current(LlmConfig.Gemini("p", model, thinkingLevel = null))),
                imageProvider = Unset,
                gitRoot = Set(false),
            ),
            SharedSettingsPatch(
                defaultWorkspace = Set(AgentCwd("env", "~/notes ")),
                defaultRunner = Set(Recorded.Current(LlmConfig.Codex("p", model, ReasoningEffort.High, ServiceTier.Fast))),
                sessionTitle = Set(Recorded.Current(LlmConfig.Codex("p", model, ReasoningEffort.Low, ServiceTier.Flex))),
            ),
            SharedSettingsPatch(
                defaultWorkspace = Set(AgentCwd("win", "C:\\work ")),
                defaultRunner = Set(Recorded.Current(LlmConfig.Codex("p", model, ReasoningEffort.High, ServiceTier.Ultrafast))),
                sessionTitle = Set(Recorded.Current(LlmConfig.DeepSeek("p", model, ReasoningEffort.High))),
            ),
            SharedSettingsPatch(
                defaultRunner = Set(Recorded.Current(LlmConfig.Gemini("p", model, ReasoningEffort.Low))),
                sessionTitle = Set(Recorded.Current(LlmConfig.Codex("p", model, ReasoningEffort.Medium, tier = null))),
            ),
            SharedSettingsPatch(
                defaultRunner = Set(Recorded.Current(LlmConfig.Acp("client", emptyMap()))),
            ),
            SharedSettingsPatch(
                defaultRunner = Set(Recorded.Current(LlmConfig.Acp("client", mapOf("mode" to "plan")))),
            ),
        )
        for (value in patches) {
            for ((encoded, decoded) in listOf(
                Json.encodeToString(codec, value) to Json.decodeFromString(codec, Json.encodeToString(codec, value)),
                BusinessJson.encode(codec, value) to BusinessJson.decode(codec, BusinessJson.encode(codec, value)),
            )) {
                assertEquals(value, decoded)
                val root = Json.parseToJsonElement(encoded).jsonObject
                val workspaceValue = root["defaultWorkspace"]?.jsonObject?.get("value")?.jsonObject
                val workspaceConfig = (value.defaultWorkspace as? Set<*>)?.value as? AgentCwd
                if (workspaceConfig != null) {
                    assertFalse("defaultEnvironment" in root)
                    assertEquals(JsonPrimitive(workspaceConfig.environmentId), workspaceValue?.get("environmentId"))
                    assertEquals(JsonPrimitive(workspaceConfig.path), workspaceValue?.get("path"))
                }
                val runnerValue = (root["defaultRunner"]?.jsonObject?.get("value"))?.jsonObject
                val runnerConfig = ((value.defaultRunner as? Set<*>)?.value as? Recorded.Current<*>)?.value
                if (runnerValue != null) {
                    assertNotEquals(JsonPrimitive("current"), runnerValue["type"])
                    assertNotEquals(JsonPrimitive("legacy"), runnerValue["type"])
                    if (runnerConfig is LlmConfig.Codex && runnerConfig.tier == null) {
                        assertFalse("tier" in runnerValue)
                    }
                    if (runnerConfig is LlmConfig.Gemini && runnerConfig.thinkingLevel == null) {
                        assertFalse("thinkingLevel" in runnerValue)
                    }
                }
                val titleValue = (root["sessionTitle"]?.jsonObject?.get("value"))?.jsonObject
                val titleConfig = ((value.sessionTitle as? Set<*>)?.value as? Recorded.Current<*>)?.value
                if (titleValue != null) {
                    assertNotEquals(JsonPrimitive("current"), titleValue["type"])
                    assertNotEquals(JsonPrimitive("legacy"), titleValue["type"])
                    if (titleConfig is LlmConfig.Codex && titleConfig.tier == null) {
                        assertFalse("tier" in titleValue)
                    }
                    if (titleConfig is LlmConfig.Gemini && titleConfig.thinkingLevel == null) {
                        assertFalse("thinkingLevel" in titleValue)
                    }
                }
            }
        }
        // Explicit null optional fields are accepted on decode and omitted on re-encode.
        val withNulls = """{"defaultRunner":{"type":"set","value":{"type":"codex","providerId":"p","model":"model","effort":"high","tier":null}},"sessionTitle":{"type":"set","value":{"type":"gemini_interactions","providerId":"p","model":"model","thinkingLevel":null}}}"""
        val expected = SharedSettingsPatch(
            defaultRunner = Set(Recorded.Current(LlmConfig.Codex("p", model, ReasoningEffort.High, tier = null))),
            sessionTitle = Set(Recorded.Current(LlmConfig.Gemini("p", model, thinkingLevel = null))),
        )
        assertEquals(expected, Json.decodeFromString(codec, withNulls))
        assertEquals(expected, BusinessJson.decode(codec, withNulls))
        val reencoded = Json.parseToJsonElement(BusinessJson.encode(codec, expected)).jsonObject
        assertFalse("tier" in reencoded.getValue("defaultRunner").jsonObject.getValue("value").jsonObject)
        assertFalse("thinkingLevel" in reencoded.getValue("sessionTitle").jsonObject.getValue("value").jsonObject)
    }

    test("legacy v0.21.2 patches preserve three-state semantics and upgrade ACP losslessly") {
        val codec = SharedSettingsPatch.serializer()
        val model = OpenAiModelId("fixture-model")
        val titleModel = OpenAiModelId("fixture-title-model")

        val nestedOmittedRaw = """{"defaultRunner":{"type":"set","value":{"type":"responses","providerId":"fixture-provider","model":"fixture-model"}},"sessionTitle":{"type":"set","value":{"providerId":"fixture-title","model":"fixture-title-model"}}}"""
        val explicitNestedDefaultRaw = """{"defaultRunner":{"type":"set","value":{"type":"responses","providerId":"fixture-provider","model":"fixture-model","reasoningEffort":{"type":"default"},"serviceTier":{"type":"default"}}},"sessionTitle":{"type":"set","value":{"providerId":"fixture-title","model":"fixture-title-model","reasoningEffort":{"type":"default"}}}}"""
        val expectedDefault = SharedSettingsPatch(
            defaultRunner = Set(Recorded.Legacy(LegacyRunnerRef("fixture-provider", model, Default, Default))),
            sessionTitle = Set(Recorded.Legacy(LegacyTitleRef("fixture-title", titleModel, Default))),
        )
        assertEquals(expectedDefault, Json.decodeFromString(codec, nestedOmittedRaw))
        assertEquals(expectedDefault, BusinessJson.decode(codec, nestedOmittedRaw))
        assertEquals(expectedDefault, Json.decodeFromString(codec, explicitNestedDefaultRaw))
        assertEquals(expectedDefault, BusinessJson.decode(codec, explicitNestedDefaultRaw))

        val explicitStandardRaw = """{"defaultRunner":{"type":"set","value":{"type":"responses","providerId":"fixture-provider","model":"fixture-model","reasoningEffort":{"type":"set","value":"medium"},"serviceTier":{"type":"set","value":"default"}}},"sessionTitle":{"type":"set","value":{"providerId":"fixture-title","model":"fixture-title-model","reasoningEffort":{"type":"set","value":"medium"}}}}"""
        val expectedStandard = SharedSettingsPatch(
            defaultRunner = Set(
                Recorded.Legacy(
                    LegacyRunnerRef("fixture-provider", model, Set(ReasoningEffort.Medium), Set(LegacyServiceTier.Default)),
                ),
            ),
            sessionTitle = Set(Recorded.Legacy(LegacyTitleRef("fixture-title", titleModel, Set(ReasoningEffort.Medium)))),
        )
        assertEquals(expectedStandard, Json.decodeFromString(codec, explicitStandardRaw))
        assertEquals(expectedStandard, BusinessJson.decode(codec, explicitStandardRaw))
        assertNotEquals(expectedDefault, expectedStandard)

        val nestedUnsetRaw = """{"defaultRunner":{"type":"set","value":{"type":"responses","providerId":"fixture-provider","model":"fixture-model","reasoningEffort":{"type":"unset"},"serviceTier":{"type":"unset"}}},"sessionTitle":{"type":"set","value":{"providerId":"fixture-title","model":"fixture-title-model","reasoningEffort":{"type":"unset"}}}}"""
        val expectedUnset = SharedSettingsPatch(
            defaultRunner = Set(Recorded.Legacy(LegacyRunnerRef("fixture-provider", model, Unset, Unset))),
            sessionTitle = Set(Recorded.Legacy(LegacyTitleRef("fixture-title", titleModel, Unset))),
        )
        assertEquals(expectedUnset, Json.decodeFromString(codec, nestedUnsetRaw))
        assertEquals(expectedUnset, BusinessJson.decode(codec, nestedUnsetRaw))
        assertNotEquals(expectedDefault, expectedUnset)

        val missingProviderRaw = """{"defaultRunner":{"type":"set","value":{"type":"responses","providerId":"deleted-provider","model":"fixture-model","serviceTier":{"type":"set","value":"flex"}}}}"""
        val missingProvider = Json.decodeFromString(codec, missingProviderRaw)
        assertEquals(missingProvider, BusinessJson.decode(codec, missingProviderRaw))
        assertEquals(
            SharedSettingsPatch(
                defaultRunner = Set(
                    Recorded.Legacy(LegacyRunnerRef("deleted-provider", model, Default, Set(LegacyServiceTier.Flex))),
                ),
            ),
            missingProvider,
        )

        val customAndPriority = SharedSettingsPatch(
            defaultRunner = Set(
                Recorded.Legacy(
                    LegacyRunnerRef("p", model, Set(ReasoningEffort.Custom("ultra")), Set(LegacyServiceTier.Fast)),
                ),
            ),
            sessionTitle = Set(
                Recorded.Legacy(LegacyTitleRef("p", titleModel, Set(ReasoningEffort.Custom("future")))),
            ),
        )

        for (value in listOf(expectedDefault, expectedStandard, expectedUnset, missingProvider, customAndPriority)) {
            assertEquals(value, Json.decodeFromString(codec, Json.encodeToString(codec, value)))
            assertEquals(value, BusinessJson.decode(codec, BusinessJson.encode(codec, value)))
        }

        val standardWire = Json.parseToJsonElement(BusinessJson.encode(codec, expectedStandard)).jsonObject
        assertEquals(
            JsonPrimitive("default"),
            standardWire.getValue("defaultRunner").jsonObject
                .getValue("value").jsonObject
                .getValue("serviceTier").jsonObject
                .getValue("value"),
        )
        val acpLegacyRaw = """{"defaultRunner":{"type":"set","value":{"type":"acp","clientConfigId":"fixture-client","opts":{"mode":"plan"}}}}"""
        val acpLegacy = Json.decodeFromString(codec, acpLegacyRaw)
        assertEquals(acpLegacy, BusinessJson.decode(codec, acpLegacyRaw))
        assertEquals(
            SharedSettingsPatch(defaultRunner = Set(Recorded.Current(LlmConfig.Acp("fixture-client", mapOf("mode" to "plan"))))),
            acpLegacy,
        )
        val acpWire = Json.parseToJsonElement(BusinessJson.encode(codec, acpLegacy)).jsonObject
            .getValue("defaultRunner").jsonObject.getValue("value").jsonObject
        assertFalse("opts" in acpWire)
        assertEquals(acpLegacy, BusinessJson.decode(codec, BusinessJson.encode(codec, acpLegacy)))

        val acpOmittedRaw = """{"defaultRunner":{"type":"set","value":{"type":"acp","clientConfigId":"fixture-client"}}}"""
        val acpOmitted = Json.decodeFromString(codec, acpOmittedRaw)
        assertEquals(acpOmitted, BusinessJson.decode(codec, acpOmittedRaw))
        assertEquals(
            SharedSettingsPatch(defaultRunner = Set(Recorded.Current(LlmConfig.Acp("fixture-client", emptyMap())))),
            acpOmitted,
        )
    }

    test("legacy resolution runs only after layer selection and never downgrades or falls back") {
        val titleModel = OpenAiModelId("gpt-6-luna")
        val deepSeekModel = OpenAiModelId("deepseek-flash")
        val codex = catalogEntry(
            "codex",
            ProviderProtocol.ChatGptOAuth,
            listOf(
                modelInfo(
                    slug = titleModel.value,
                    defaultEffort = ReasoningEffort.Medium,
                    efforts = listOf(
                        ReasoningEffort.Low,
                        ReasoningEffort.Medium,
                        ReasoningEffort.Custom("ultra"),
                        ReasoningEffort.Custom("persistent"),
                    ),
                    tiers = listOf(ServiceTier.Fast.requestValue),
                ),
            ),
        )
        val codexNoFast = catalogEntry(
            "codex",
            ProviderProtocol.ChatGptOAuth,
            listOf(
                modelInfo(
                    slug = titleModel.value,
                    defaultEffort = ReasoningEffort.Medium,
                    efforts = listOf(ReasoningEffort.Low, ReasoningEffort.Medium),
                ),
            ),
        )
        val deepSeek = catalogEntry(
            "ds",
            ProviderProtocol.DeepSeekResponses,
            listOf(
                modelInfo(
                    slug = deepSeekModel.value,
                    defaultEffort = ReasoningEffort.High,
                    efforts = listOf(ReasoningEffort.Low, ReasoningEffort.High, ReasoningEffort.Max),
                ),
            ),
        )
        val gemini = catalogEntry(
            "gem",
            ProviderProtocol.GeminiInteractions,
            listOf(modelInfo(slug = "gemini-4-hydrogen", efforts = listOf(ReasoningEffort.Low))),
        )

        val tenant = SharedSettingsPatch(
            defaultRunner = Set(Recorded.Current(LlmConfig.Codex("codex", titleModel, ReasoningEffort.Medium, ServiceTier.Fast))),
            sessionTitle = Set(Recorded.Current(LlmConfig.Codex("codex", titleModel, ReasoningEffort.Low, ServiceTier.Fast))),
        )
        val entries = mapOf("codex" to codexNoFast, "ds" to deepSeek, "gem" to gemini)
        fun bindRunner(user: SharedSettingsPatch, catalog: Map<String, ProviderCatalogEntry> = entries): BoundSetting<RecordedRunnerSetting> {
            val evaluated = evalSharedSettings(user, tenant).defaultRunner
            return bindSettingChoice(evaluated) { recorded ->
                when (recorded) {
                    is Recorded.Current -> when (val cfg = recorded.value) {
                        is LlmConfig.Structured -> catalog[cfg.providerId]?.accepts(cfg) == true
                        is LlmConfig.Acp -> false
                    }
                    is Recorded.Legacy -> catalog[recorded.value.providerId]?.let { recorded.value.resolve(it) } != null
                }
            }
        }

        // Purpose defaults stay distinct after layer selection; tenant Fast is never borrowed.
        assertEquals(
            LlmConfig.Codex("codex", titleModel, ReasoningEffort.Medium, tier = null),
            LegacyRunnerRef("codex", titleModel, Default, Default).resolve(codex),
        )
        assertEquals(
            LlmConfig.Codex("codex", titleModel, ReasoningEffort.Low, tier = null),
            LegacyTitleRef("codex", titleModel, Default).resolve(codex),
        )
        assertEquals(
            LlmConfig.Codex("codex", titleModel, ReasoningEffort.Medium, tier = null),
            LegacyTitleRef("codex", titleModel, Set(ReasoningEffort.Medium)).resolve(codex),
        )
        assertEquals(
            LlmConfig.Codex("codex", titleModel, ReasoningEffort.Medium, tier = null),
            LegacyRunnerRef("codex", titleModel, Default, Set(LegacyServiceTier.Default)).resolve(codex),
        )
        assertEquals(
            LlmConfig.Codex("codex", titleModel, ReasoningEffort.Max, tier = ServiceTier.Fast),
            LegacyRunnerRef("codex", titleModel, Set(ReasoningEffort.Custom("ultra")), Set(LegacyServiceTier.Fast)).resolve(codex),
        )
        assertEquals(
            LlmConfig.Codex("codex", titleModel, ReasoningEffort.Auto, tier = null),
            LegacyRunnerRef("codex", titleModel, Set(ReasoningEffort.Custom("persistent")), Default).resolve(codex),
        )

        // DeepSeek accepts Default and explicit "default" tier as standard, rejects special tiers and aliases.
        assertEquals(
            LlmConfig.DeepSeek("ds", deepSeekModel, ReasoningEffort.High),
            LegacyRunnerRef("ds", deepSeekModel, Default, Default).resolve(deepSeek),
        )
        assertEquals(
            LlmConfig.DeepSeek("ds", deepSeekModel, ReasoningEffort.High),
            LegacyRunnerRef("ds", deepSeekModel, Default, Set(LegacyServiceTier.Default)).resolve(deepSeek),
        )
        assertNull(LegacyRunnerRef("ds", deepSeekModel, Default, Set(LegacyServiceTier.Fast)).resolve(deepSeek))
        assertNull(LegacyRunnerRef("ds", deepSeekModel, Set(ReasoningEffort.Custom("ultra")), Default).resolve(deepSeek))
        assertNull(LegacyRunnerRef("gem", OpenAiModelId("gemini-4-hydrogen"), Default, Default).resolve(gemini))
        assertNull(LegacyTitleRef("gem", OpenAiModelId("gemini-4-hydrogen"), Default).resolve(gemini))

        // Nested Unset and lost Fast never downgrade or fall back to tenant.
        val nestedEffortUnset = LegacyRunnerRef("codex", titleModel, Unset, Default)
        val nestedTierUnset = LegacyRunnerRef("codex", titleModel, Default, Unset)
        val staleFast = LegacyRunnerRef("codex", titleModel, Default, Set(LegacyServiceTier.Fast))
        assertNull(nestedEffortUnset.resolve(codex))
        assertNull(nestedTierUnset.resolve(codex))
        assertNull(LegacyTitleRef("codex", titleModel, Unset).resolve(codex))
        assertNull(staleFast.resolve(codexNoFast))
        assertEquals(
            BoundSetting.MissingOrIncompatible(Recorded.Legacy(nestedEffortUnset)),
            bindRunner(SharedSettingsPatch(defaultRunner = Set(Recorded.Legacy(nestedEffortUnset)))),
        )
        assertEquals(
            BoundSetting.MissingOrIncompatible(Recorded.Legacy(nestedTierUnset)),
            bindRunner(SharedSettingsPatch(defaultRunner = Set(Recorded.Legacy(nestedTierUnset)))),
        )
        assertEquals(
            BoundSetting.MissingOrIncompatible(Recorded.Legacy(staleFast)),
            bindRunner(SharedSettingsPatch(defaultRunner = Set(Recorded.Legacy(staleFast)))),
        )
        assertEquals(BoundSetting.Unset, bindRunner(SharedSettingsPatch(defaultRunner = Unset)))
        assertEquals(
            BoundSetting.Resolved(Recorded.Current(LlmConfig.Codex("codex", titleModel, ReasoningEffort.Medium, ServiceTier.Fast))),
            bindRunner(SharedSettingsPatch(), mapOf("codex" to codex)),
        )
        assertEquals(
            listOf(null, ServiceTier.Fast, ServiceTier.Flex, ServiceTier.Ultrafast),
            LegacyServiceTier.entries.map { it.specialTier },
        )
        val titleUnset = LegacyTitleRef("codex", titleModel, Unset)
        assertEquals(
            BoundSetting.MissingOrIncompatible(Recorded.Legacy(titleUnset)),
            bindSettingChoice(evalSharedSettings(SharedSettingsPatch(sessionTitle = Set(Recorded.Legacy(titleUnset))), tenant).sessionTitle) {
                when (it) {
                    is Recorded.Current -> entries[it.value.providerId]?.accepts(it.value) == true
                    is Recorded.Legacy -> entries[it.value.providerId]?.let { entry -> it.value.resolve(entry) } != null
                }
            },
        )
    }

    test("invalid setting shapes and Recorded wrappers are rejected strictly") {
        val codec = SharedSettingsPatch.serializer()
        val base = """"providerId":"p","model":"m""""
        val invalidRunners = listOf(
            """{$base}""",
            """{"type":"current","value":{"type":"codex",$base,"effort":"high"}}""",
            """{"type":"legacy","value":{$base}}""",
            """{"type":"responses","family":"codex",$base,"effort":"high"}""",
            """{"type":"responses",$base,"effort":"high"}""",
            """{"type":"responses",$base,"tier":"priority"}""",
            """{"type":"responses",$base,"reasoningEffort":null}""",
            """{"type":"responses",$base,"serviceTier":null}""",
            """{"type":"responses",$base,"serviceTier":"priority"}""",
            """{"type":"responses",$base,"serviceTier":{"type":"set","value":"unknown"}}""",
            """{"type":"responses",$base,"serviceTier":{"type":"set","value":null}}""",
            """{"type":"responses","providerId":" ","model":"m"}""",
            """{"type":"codex",$base,"effort":"high","tier":"default"}""",
            """{"type":"codex",$base,"effort":"custom"}""",
            """{"type":"codex",$base,"effort":{"type":"default"}}""",
            """{"type":"deepseek",$base,"effort":"high","tier":"priority"}""",
            """{"type":"deepseek",$base,"effort":"high","tier":null}""",
            """{"type":"gemini_interactions",$base,"reasoningEffort":"low"}""",
            """{"type":"acp","clientConfigId":"a","opts":{},"overrides":{}}""",
            """{"type":"acp","clientConfigId":"a","opts":null}""",
            """{"type":"acp","clientConfigId":"a","overrides":null}""",
            """{"type":"acp","clientConfigId":"a","opts":{"k":"v"},"extra":1}""",
            """null""",
            """"responses"""",
            """[]""",
        )
        for (raw in invalidRunners) {
            val payload = """{"defaultRunner":{"type":"set","value":$raw}}"""
            assertFailsWith<IllegalArgumentException> { Json.decodeFromString(codec, payload) }
            assertFailsWith<IllegalArgumentException> { BusinessJson.decode(codec, payload) }
        }
        val invalidTitles = listOf(
            """{"type":"acp","clientConfigId":"a","overrides":{}}""",
            """{"type":"responses",$base}""",
            """{"type":"current","value":{"type":"codex",$base,"effort":"low"}}""",
            """{"type":"legacy","value":{$base}}""",
            """{"type":null,$base}""",
            """{$base,"serviceTier":{"type":"default"}}""",
            """{$base,"reasoningEffort":null}""",
            """{"type":"codex",$base,"effort":"low","tier":"default"}""",
        )
        for (raw in invalidTitles) {
            val payload = """{"sessionTitle":{"type":"set","value":$raw}}"""
            assertFailsWith<IllegalArgumentException> { Json.decodeFromString(codec, payload) }
            assertFailsWith<IllegalArgumentException> { BusinessJson.decode(codec, payload) }
        }
        assertFailsWith<SerializationException> {
            Json.decodeFromString(codec, """{"defaultRunner":{"type":"default","value":$JsonNull}}""")
        }
    }

    test("normalization is idempotent, preserves root and rejects blank and NUL paths") {
        val keys = mapOf(
            " /// " to "/", " /a///b c//" to "/a/b c", "~//.agents/" to "~/.agents",
            "/a / / / " to "/a", "/a/ / / / " to "/a", "/ / /" to "/", "/a /b c" to "/a /b c",
            "\u3000/a\u00a0/\u2007//" to "/a", "c:/// /" to "c:/", "C:/" to "C:/", "C: /" to "C:",
            "C:dir/" to "C:dir", "É:/" to "É:", "C:\\" to "C:\\", "//z" to "/z", ".././" to "../.",
        )
        for ((raw, expected) in keys) {
            assertEquals(expected, normalizeContextPath(raw))
            assertEquals(expected, normalizeContextPath(expected))
        }
        for (raw in listOf("", " \t", "\u3000\u00a0", "/a\u0000/b", "/a/\u0000")) {
            assertFailsWith<IllegalArgumentException> { normalizeContextPath(raw) }
        }
    }

    test("settings directories require non-blank NUL-free absolute or explicit home paths without trimming") {
        val valid = listOf(
            AgentCwd("env-a", "/"),
            AgentCwd("env-a", "/repo"),
            AgentCwd("env-a", "/repo/"),
            AgentCwd("env-a", "/repo "),
            AgentCwd("env-a", "/a  b/c "),
            AgentCwd("env-a", "~"),
            AgentCwd("env-a", "~/"),
            AgentCwd("env-a", "~/.agents "),
            AgentCwd("env-a", "~\\"),
            AgentCwd("env-a", "~\\notes "),
            AgentCwd("win", "C:/"),
            AgentCwd("win", "c:/repo"),
            AgentCwd("win", "C:\\"),
            AgentCwd("win", "C:\\repo "),
            AgentCwd("win", "\\\\server\\share"),
            AgentCwd("win", "\\\\server\\share\\"),
            AgentCwd("win", "\\\\server\\share "),
            AgentCwd("win", "\\\\server\\share\\dir "),
            AgentCwd("win", "\\\\server/share"),
            AgentCwd("win", "\\\\server/share/dir "),
            AgentCwd("win", "\\\\server\\share/dir"),
            AgentCwd("win", "\\\\s\\x"),
            AgentCwd("env-a", "//server/share"),
            AgentCwd(" env-a ", "/repo"),
        )
        for (dir in valid) {
            assertEquals(dir, requireSettingsDirectory(dir))
        }
        for (path in listOf("", " \t", "\u3000\u00a0")) {
            assertFailsWith<IllegalArgumentException> { requireSettingsDirectory(AgentCwd("env-a", path)) }
        }
        for (envId in listOf("", " \t")) {
            assertFailsWith<IllegalArgumentException> { requireSettingsDirectory(AgentCwd(envId, "/repo")) }
        }
        val invalid = listOf(
            AgentCwd("env\u0000a", "/repo"),
            AgentCwd("env-a", "/a\u0000/b"),
            AgentCwd("env-a", "/a/\u0000"),
            AgentCwd("env-a", "~\u0000"),
            AgentCwd("env-a", "C:/\u0000"),
            AgentCwd("env-a", "repo"),
            AgentCwd("env-a", "./a"),
            AgentCwd("env-a", "../a"),
            AgentCwd("env-a", "."),
            AgentCwd("env-a", ".."),
            AgentCwd("env-a", " /repo"),
            AgentCwd("env-a", " ~"),
            AgentCwd("env-a", "C:"),
            AgentCwd("env-a", "C:dir"),
            AgentCwd("env-a", "C:dir/"),
            AgentCwd("env-a", "É:/"),
            AgentCwd("env-a", "\\"),
            AgentCwd("env-a", "\\repo"),
            AgentCwd("win", "\\\\"),
            AgentCwd("win", "\\\\\\"),
            AgentCwd("win", "\\\\/"),
            AgentCwd("win", "\\\\server"),
            AgentCwd("win", "\\\\server\\"),
            AgentCwd("win", "\\\\server/"),
            AgentCwd("win", "\\\\server\\\\share"),
            AgentCwd("win", "\\\\server/\\share"),
            AgentCwd("win", "\\\\server\\/share"),
            AgentCwd("win", "\\\\server//share"),
            AgentCwd("win", "\\\\\\server\\share"),
            AgentCwd("win", " \\\\server\\share"),
            AgentCwd("win", "\\\\server\\share\u0000"),
            AgentCwd("win", "\\\\server\u0000\\share"),
            AgentCwd("env-a", "~user"),
            AgentCwd("env-a", "~user/dir"),
            AgentCwd("env-a", "~user\\dir"),
            AgentCwd("env-a", "~ "),
        )
        for (dir in invalid) {
            assertFailsWith<IllegalArgumentException> { requireSettingsDirectory(dir) }
        }
    }

    test("tenant difference precedes stable custom union by exact AgentCwd value") {
        val a1 = AgentCwd("env-a", "/repo")
        val b1 = AgentCwd("env-b", "/repo")
        val a2 = AgentCwd("env-a", "/other")
        val c1 = AgentCwd("env-c", "~/notes ")
        val gone = AgentCwd("env-a", "/gone")
        val tenant = listOf(a1, b1, a1, a2)
        val rejected = listOf(a1, gone)
        val custom = listOf(b1, c1, a1, c1)
        assertEquals(listOf(b1, a2, c1, a1), effectiveContextDirs(tenant, rejected, custom))

        val colonLeft = AgentCwd("x", "C:/repo")
        val colonRight = AgentCwd("x:C", "/repo")
        val uncBase = AgentCwd("win", "\\\\server\\share")
        val uncSpace = AgentCwd("win", "\\\\server\\share ")
        val uncSlash = AgentCwd("win", "\\\\server/share")
        val exactForms = listOf(
            AgentCwd("env-a", "/a/"),
            AgentCwd("env-a", "/a"),
            AgentCwd("env-a", "/a "),
            AgentCwd("env-a", "c:/"),
            AgentCwd("env-a", "C:/"),
            AgentCwd("env-a", "C:\\"),
            uncBase,
            uncSpace,
            uncSlash,
            colonLeft,
            colonRight,
        )
        assertEquals(exactForms, effectiveContextDirs(exactForms, emptyList(), emptyList()))
        assertEquals(
            listOf(uncSpace, uncSlash),
            effectiveContextDirs(listOf(uncBase, uncSpace, uncSlash), listOf(uncBase), emptyList()),
        )
        assertEquals(
            listOf(AgentCwd("env-a", "/a/")),
            effectiveContextDirs(listOf(AgentCwd("env-a", "/a/")), listOf(AgentCwd("env-a", "/a")), emptyList()),
        )
        assertEquals(
            listOf(colonRight),
            effectiveContextDirs(listOf(colonLeft, colonRight), listOf(colonLeft), emptyList()),
        )
    }

    test("effectiveContextDirs validates raw inputs while snapshot projection compares exact AgentCwd values") {
        val aSlash = AgentCwd("env-a", "/a/")
        val aPlain = AgentCwd("env-a", "/a")
        val aSpace = AgentCwd("env-a", "/a ")
        val driveRoot = AgentCwd("win", "C:/")
        val driveLower = AgentCwd("win", "c:/")
        val home = AgentCwd("env-b", "~/.agents ")
        val canonical = SharedSettingsSnapshot(
            userPatch = SharedSettingsPatch(defaultWorkspace = Set(home)),
            tenantPatch = SharedSettingsPatch(),
            tenantContextDirs = listOf(driveRoot, aPlain, aSlash, aSpace, driveLower),
            rejectedTenantContextDirs = listOf(aPlain, driveRoot),
            userCustomContextDirs = listOf(aSlash, aPlain, driveRoot, home),
            userRevision = 1,
            tenantRevision = 1,
        )
        val expected = listOf(aSlash, aSpace, driveLower, aPlain, driveRoot, home)
        assertEquals(expected, canonical.effectiveContextDirs)
        assertEquals(
            expected,
            effectiveContextDirs(
                canonical.tenantContextDirs,
                canonical.rejectedTenantContextDirs,
                canonical.userCustomContextDirs,
            ),
        )
        val snapshotCodec = SharedSettingsSnapshot.serializer()
        val encoded = Json.encodeToString(snapshotCodec, canonical)
        assertEquals(canonical, Json.decodeFromString(snapshotCodec, encoded))
        assertEquals(canonical, BusinessJson.decode(snapshotCodec, BusinessJson.encode(snapshotCodec, canonical)))

        for (invalidDir in listOf(AgentCwd("env-a", "relative"), AgentCwd("win", "\\\\"), AgentCwd("win", "\\\\server"))) {
            assertFailsWith<IllegalArgumentException> {
                effectiveContextDirs(listOf(invalidDir), emptyList(), emptyList())
            }
            assertFailsWith<IllegalArgumentException> {
                effectiveContextDirs(listOf(aPlain), listOf(invalidDir), emptyList())
            }
            assertFailsWith<IllegalArgumentException> {
                effectiveContextDirs(listOf(aPlain), emptyList(), listOf(invalidDir))
            }
        }
        val relative = AgentCwd("env-a", "relative")
        // Snapshot projection compares exact AgentCwd values without re-validating or normalizing.
        val unvalidated = canonical.copy(
            tenantContextDirs = listOf(relative, aSlash),
            rejectedTenantContextDirs = listOf(aPlain),
            userCustomContextDirs = emptyList(),
        )
        assertEquals(listOf(relative, aSlash), unvalidated.effectiveContextDirs)
    }

    test("crossed revisions preserve hidden rejections and derive both projections from the selected layers") {
        val oldWorkspace = AgentCwd("env-old", "/old")
        val newWorkspace = AgentCwd("env-new", "/new")
        val dirX = AgentCwd("env-a", "/x")
        val dirY = AgentCwd("env-b", "/y")
        val base = SharedSettingsSnapshot(
            userPatch = SharedSettingsPatch(), tenantPatch = SharedSettingsPatch(defaultWorkspace = Set(oldWorkspace)),
            tenantContextDirs = listOf(dirY), rejectedTenantContextDirs = listOf(dirX),
            userCustomContextDirs = listOf(dirX), userRevision = 1, tenantRevision = 1,
        )
        val accepted = base.copy(rejectedTenantContextDirs = emptyList())
        assertEquals(listOf(dirY, dirX), base.effectiveContextDirs)
        assertEquals(base.effectiveContextDirs, accepted.effectiveContextDirs)
        assertNotEquals(base, accepted)
        val user = base.copy(userPatch = SharedSettingsPatch(newLineKey = Set(NewLineKey.Enter)), userRevision = 2)
        val tenant = base.copy(
            tenantPatch = SharedSettingsPatch(defaultWorkspace = Set(newWorkspace)),
            tenantContextDirs = listOf(dirX, dirY), tenantRevision = 2,
        )
        val combined = user.copy(
            tenantPatch = tenant.tenantPatch, tenantContextDirs = tenant.tenantContextDirs,
            tenantRevision = tenant.tenantRevision,
        )
        assertEquals(combined, tenant.copy(
            userPatch = user.userPatch, rejectedTenantContextDirs = user.rejectedTenantContextDirs,
            userCustomContextDirs = user.userCustomContextDirs, userRevision = user.userRevision,
        ))
        assertEquals(listOf(dirX), combined.rejectedTenantContextDirs)
        assertEquals(listOf(dirY, dirX), combined.effectiveContextDirs)
        assertEquals(listOf(dirY), combined.copy(userCustomContextDirs = emptyList()).effectiveContextDirs)
        assertEquals(listOf(dirX, dirY), combined.copy(
            userPatch = SharedSettingsPatch(), rejectedTenantContextDirs = emptyList(),
        ).effectiveContextDirs)
        assertEquals(
            EffectiveSharedSettings(Set(NewLineKey.Enter), Set(newWorkspace), Unset, Unset, Unset, Unset, Set(true), Set(true)),
            combined.effective,
        )
        val explicit = combined.copy(userPatch = user.userPatch.copy(defaultWorkspace = Set(newWorkspace)))
        assertEquals(combined.effective, explicit.effective)
        assertNotEquals(combined, explicit)
        assertEquals(Set(oldWorkspace), combined.copy(tenantPatch = base.tenantPatch).effective.defaultWorkspace)
        assertEquals(Set(newWorkspace), explicit.copy(tenantPatch = base.tenantPatch).effective.defaultWorkspace)
        assertEquals(Unset, combined.copy(userPatch = user.userPatch.copy(defaultWorkspace = Unset)).effective.defaultWorkspace)
        assertNotEquals(combined, combined.copy(userRevision = 3))
        assertNotEquals(combined, combined.copy(tenantRevision = 3))
    }
}
