package io.github.stream29.kodex.provider

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Recorded
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.rpc.models.BoundSetting.MissingOrIncompatible
import io.github.stream29.kodex.rpc.models.BoundSetting.Resolved
import io.github.stream29.kodex.rpc.models.BoundSetting.Unset
import io.github.stream29.kodex.rpc.models.LegacyRunnerRef
import io.github.stream29.kodex.rpc.models.LegacyTitleRef
import io.github.stream29.kodex.rpc.models.RecordedRunnerSetting
import io.github.stream29.kodex.rpc.models.RecordedTitleSetting
import io.github.stream29.kodex.rpc.models.SettingChoice
import io.github.stream29.kodex.rpc.models.SettingChoice.Set
import io.github.stream29.kodex.rpc.models.SharedSettingsPatch
import io.github.stream29.kodex.rpc.models.evalSharedSettings
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

val sharedSettingsResourcesTest by testSuite {
    val tenant = ResourceOwner.Tenant(TenantId("00000000-0000-4000-8000-000000000011"))
    val user = ResourceOwner.User(UserId("00000000-0000-4000-8000-000000000001"), tenant.tenantId)
    val other = ResourceOwner.User(UserId("00000000-0000-4000-8000-000000000002"), tenant.tenantId)
    val foreign = ResourceOwner.Tenant(TenantId("00000000-0000-4000-8000-000000000012"))
    val platform = ResourceOwner.Platform
    val model = OpenAiModelId("m")
    val codex: RecordedRunnerSetting = Recorded.Current(LlmConfig.Codex("p", model, ReasoningEffort.Medium))
    val titleCodex: RecordedTitleSetting = Recorded.Current(LlmConfig.Codex("p", model, ReasoningEffort.Low))
    val patch = SharedSettingsPatch(
        defaultRunner = Set(codex), sessionTitle = Set(titleCodex), webSearchProvider = Set("p"), imageProvider = Set("p"),
    )
    val empty = SharedSettingsPatch()

    test("all provider routes follow the holder's downward closure, not the editor's privileges") {
        for (holder in listOf(user, tenant)) for (target in listOf(platform, tenant, user, other, foreign)) {
            val provider = SharedProviderResource(target, ProviderCapability.entries.toSet(), ProviderProtocol.ChatGptOAuth)
            val index = SharedSettingsResources(mapOf("p" to provider), emptyMap(), emptyMap())
            val bound = index.bind(holder, evalSharedSettings(patch, empty))
            if (target == platform || target == tenant || target == holder) {
                bound.requireValidReferences()
                assertEquals(BoundSharedResources(Unset, Resolved(codex), Resolved(titleCodex), Resolved("p"), Resolved("p")), bound)
            } else {
                assertFailsWith<IllegalArgumentException> { bound.requireValidReferences() }
                assertEquals(
                    BoundSharedResources(
                        Unset, MissingOrIncompatible(codex), MissingOrIncompatible(titleCodex),
                        MissingOrIncompatible("p"), MissingOrIncompatible("p"),
                    ), bound,
                )
            }
        }
    }

    test("provider protocol and maxCapabilities gate current and legacy LLM bindings") {
        val deepSeek: RecordedRunnerSetting = Recorded.Current(LlmConfig.DeepSeek("d", model, ReasoningEffort.Medium))
        val gemini: RecordedRunnerSetting = Recorded.Current(LlmConfig.Gemini("g", model))
        val legacyRunner: RecordedRunnerSetting = Recorded.Legacy(LegacyRunnerRef("p", model))
        val legacyTitle: RecordedTitleSetting = Recorded.Legacy(LegacyTitleRef("g", model))
        val index = SharedSettingsResources(
            mapOf(
                "p" to SharedProviderResource(tenant, ProviderCapability.entries.toSet(), ProviderProtocol.CodexApi),
                "d" to SharedProviderResource(tenant, setOf(ProviderCapability.Llm), ProviderProtocol.DeepSeekResponses),
                "g" to SharedProviderResource(tenant, ProviderCapability.entries.toSet(), ProviderProtocol.GeminiInteractions),
            ), emptyMap(), emptyMap(),
        )
        assertEquals(
            BoundSharedResources(
                Unset, Resolved(legacyRunner), MissingOrIncompatible(legacyTitle),
                MissingOrIncompatible("p"), Resolved("p"),
            ),
            index.bind(
                user,
                evalSharedSettings(
                    SharedSettingsPatch(
                        defaultRunner = Set(legacyRunner), sessionTitle = Set(legacyTitle),
                        webSearchProvider = Set("p"), imageProvider = Set("p"),
                    ),
                    empty,
                ),
            ),
        )
        assertEquals(
            BoundSharedResources(
                Unset, Resolved(deepSeek), Resolved(Recorded.Current(LlmConfig.Gemini("g", model))),
                MissingOrIncompatible("g"), MissingOrIncompatible("g"),
            ),
            index.bind(
                user,
                evalSharedSettings(
                    SharedSettingsPatch(
                        defaultRunner = Set(deepSeek),
                        sessionTitle = Set(Recorded.Current(LlmConfig.Gemini("g", model))),
                        webSearchProvider = Set("g"),
                        imageProvider = Set("g"),
                    ),
                    empty,
                ),
            ),
        )
        val geminiOnCodex: RecordedRunnerSetting = Recorded.Current(LlmConfig.Gemini("p", model))
        assertEquals(
            Resolved(gemini),
            index.bind(user, evalSharedSettings(SharedSettingsPatch(defaultRunner = Set(gemini)), empty)).defaultRunner,
        )
        assertEquals(
            MissingOrIncompatible(geminiOnCodex),
            index.bind(user, evalSharedSettings(SharedSettingsPatch(defaultRunner = Set(geminiOnCodex)), empty)).defaultRunner,
        )
    }

    test("a missing, disabled, or nested-unset personal choice never re-enters inheritance") {
        val index = SharedSettingsResources(
            mapOf(
                "p" to SharedProviderResource(tenant, ProviderCapability.entries.toSet(), ProviderProtocol.ChatGptOAuth),
                "limited" to SharedProviderResource(user, setOf(ProviderCapability.Image), ProviderProtocol.ChatGptOAuth),
            ), emptyMap(), emptyMap(),
        )
        val unavailable: RecordedTitleSetting = Recorded.Current(LlmConfig.Codex("missing", model, ReasoningEffort.Low))
        val unsetEffort: RecordedRunnerSetting = Recorded.Legacy(
            LegacyRunnerRef("p", model, reasoningEffort = SettingChoice.Unset),
        )
        val unsetTier: RecordedRunnerSetting = Recorded.Legacy(
            LegacyRunnerRef("p", model, serviceTier = SettingChoice.Unset),
        )
        val unsetTitle: RecordedTitleSetting = Recorded.Legacy(
            LegacyTitleRef("p", model, reasoningEffort = SettingChoice.Unset),
        )
        val personal = SharedSettingsPatch(
            defaultRunner = Set(unsetEffort),
            sessionTitle = Set(unavailable),
            webSearchProvider = Set("limited"),
            imageProvider = SettingChoice.Unset,
        )
        assertEquals(
            BoundSharedResources(
                Unset, MissingOrIncompatible(unsetEffort), MissingOrIncompatible(unavailable),
                MissingOrIncompatible("limited"), Unset,
            ),
            index.bind(user, evalSharedSettings(personal, patch)),
        )
        assertEquals(
            BoundSharedResources(
                Unset, MissingOrIncompatible(unsetTier), MissingOrIncompatible(unsetTitle), Resolved("p"), Resolved("p"),
            ),
            index.bind(
                user,
                evalSharedSettings(
                    SharedSettingsPatch(defaultRunner = Set(unsetTier), sessionTitle = Set(unsetTitle)),
                    patch,
                ),
            ),
        )
    }

    test("ACP requires both holder to client and client to environment edges") {
        val acp: RecordedRunnerSetting = Recorded.Current(LlmConfig.Acp("client", emptyMap()))
        val workspace = AgentCwd("env", "/work ")
        val selected = SharedSettingsPatch(defaultRunner = Set(acp), defaultWorkspace = Set(workspace))
        for (client in listOf(tenant, user, other, foreign)) for (env in listOf(tenant, user, other, foreign)) {
            val index = SharedSettingsResources(
                emptyMap(), mapOf("env" to env), mapOf("client" to SharedAcpResource(client, "env")),
            )
            val bound = index.bind(user, evalSharedSettings(selected, empty))
            val reachable = client == tenant && env == tenant || client == user && (env == tenant || env == user)
            assertEquals(if (reachable) Resolved(acp) else MissingOrIncompatible(acp), bound.defaultRunner)
            assertEquals(if (env == tenant || env == user) Resolved(workspace) else MissingOrIncompatible(workspace), bound.defaultWorkspace)
        }
    }

    test("defaultWorkspace validates whole directory values and binds only by exact environmentId") {
        val exact = AgentCwd(" env-a ", "/work ")
        val home = AgentCwd("env-a", "~/notes ")
        val win = AgentCwd("env-a", "C:\\")
        val index = SharedSettingsResources(
            emptyMap(),
            mapOf(" env-a " to user, "env-a" to tenant, "platform-env" to platform),
            emptyMap(),
        )
        for (dir in listOf(exact, home, win)) {
            val bound = index.bind(user, evalSharedSettings(SharedSettingsPatch(defaultWorkspace = Set(dir)), empty))
            bound.requireValidReferences()
            assertEquals(Resolved(dir), bound.defaultWorkspace)
        }
        val untrimmedMiss = SharedSettingsResources(emptyMap(), mapOf("env-a" to user), emptyMap())
            .bind(user, evalSharedSettings(SharedSettingsPatch(defaultWorkspace = Set(exact)), empty))
        assertEquals(MissingOrIncompatible(exact), untrimmedMiss.defaultWorkspace)
        assertFailsWith<IllegalArgumentException> { untrimmedMiss.requireValidReferences() }

        val platformDir = AgentCwd("platform-env", "/work")
        val platformBound = index.bind(user, evalSharedSettings(SharedSettingsPatch(defaultWorkspace = Set(platformDir)), empty))
        assertEquals(MissingOrIncompatible(platformDir), platformBound.defaultWorkspace)
        assertFailsWith<IllegalArgumentException> { platformBound.requireValidReferences() }

        val missingOverride = AgentCwd("missing", "/work")
        val noFallback = index.bind(
            user,
            evalSharedSettings(
                SharedSettingsPatch(defaultWorkspace = Set(missingOverride)),
                SharedSettingsPatch(defaultWorkspace = Set(home)),
            ),
        )
        assertEquals(MissingOrIncompatible(missingOverride), noFallback.defaultWorkspace)

        for (invalid in listOf(AgentCwd("env-a", "relative"), AgentCwd("missing", "/a\u0000b"))) {
            assertFailsWith<IllegalArgumentException> {
                index.bind(user, evalSharedSettings(SharedSettingsPatch(defaultWorkspace = Set(invalid)), empty))
            }
        }
    }

    test("provider deletion clears matching current and legacy tuples atomically, preserving ACP and other namespaces") {
        val removed = patch.withoutProvider("p")
        assertEquals(
            SharedSettingsPatch(
                defaultRunner = SettingChoice.Unset, sessionTitle = SettingChoice.Unset,
                webSearchProvider = SettingChoice.Unset, imageProvider = SettingChoice.Unset,
            ), removed,
        )
        assertEquals(removed, removed.withoutProvider("p"))
        val legacyPatch = SharedSettingsPatch(
            defaultRunner = Set(Recorded.Legacy(LegacyRunnerRef("p", model))),
            sessionTitle = Set(Recorded.Legacy(LegacyTitleRef("p", model))),
        )
        assertEquals(
            SharedSettingsPatch(defaultRunner = SettingChoice.Unset, sessionTitle = SettingChoice.Unset),
            legacyPatch.withoutProvider("p"),
        )
        val unrelated = SharedSettingsPatch(
            defaultRunner = Set(Recorded.Current(LlmConfig.Acp("p", emptyMap()))),
            sessionTitle = Set(Recorded.Current(LlmConfig.Gemini("other", model))),
            defaultWorkspace = Set(AgentCwd("p", "/work ")),
            imageProvider = Set("another"),
        )
        assertEquals(unrelated, unrelated.withoutProvider("p"))
    }
}
