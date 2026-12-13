package io.github.stream29.kodex.rpc.server

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ReasoningEffortPreset
import io.github.stream29.kodex.openai.RequestUserInputMode
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.rpc.models.SessionSpawnRejection
import kotlin.test.*
import kotlin.time.Instant

private val rootCwd = AgentCwd("alpha", "/root")
private val childCwd = AgentCwd("beta", "/child")
private val responses = AgentProviderConfig.Responses("provider", OpenAiModelId("known"))
private val acpA = AcpClientConfig("acp-a", "ACP A", "alpha", command = "fixture", updatedAt = Instant.DISTANT_PAST)
private val acpB = AcpClientConfig("acp-b", "ACP B", "beta", command = "fixture", defaults = mapOf("mode" to "base"),
    updatedAt = Instant.DISTANT_PAST)
private val acpAConfig = AgentProviderConfig.Acp(acpA.id)
private val acpBConfig = AgentProviderConfig.Acp(acpB.id, mapOf("mode" to "explicit"))

private fun source(config: AgentProviderConfig) = KodexAgentSettings(
    rootCwd,
    runner = AgentRunnerSettings.fresh(config),
    requestUserInputMode = RequestUserInputMode.NoQuestion,
    turnId = "source-turn",
)

val agentCreationTest by testSuite {
    for ((name, base, requested, profile) in listOf(
        Case("Responses → Responses inherits config", responses, null, null),
        Case("Responses → ACP binds the target host", responses, acpBConfig, acpB),
        Case("ACP → Responses requires an explicit config", acpAConfig, responses, null),
        Case("ACP → ACP binds the explicit target profile", acpAConfig, acpBConfig, acpB),
    )) {
        test(name) {
            val selection = (requested as? AgentProviderConfig.Responses)?.toSelection() ?: requested as? AgentProviderConfig.Acp
            val actual = assertIs<AgentCreation.Ready>(resolveAgentCreation(
                source(base), KodexNewSessionSettings(), childCwd, selection, null, null, profile, responses.providerId, emptyList(),
            ))
            assertEquals(childCwd, actual.settings.cwd)
            assertEquals("", actual.directory.launchBaseDirectory)
            assertEquals(AgentRunnerSettings.fresh(requested ?: base), actual.settings.runner)
            assertEquals(RequestUserInputMode.NoQuestion, actual.settings.requestUserInputMode)
            assertEquals("", actual.settings.turnId)
        }
    }

    test("inherited ACP and explicitly wrong ACP bindings both reject cross-environment creation") {
        for (requested in listOf(null, acpAConfig)) {
            assertEquals(
                AgentCreation.Rejected(SessionSpawnRejection.InvalidConfiguration),
                resolveAgentCreation(source(acpAConfig), KodexNewSessionSettings(), childCwd, requested, null, null, acpA, null, emptyList()),
            )
        }
    }

    test("relative paths use the direct source only on the same environment; absolute and home paths may cross") {
        fun decide(cwd: AgentCwd) =
            resolveAgentCreation(source(responses), KodexNewSessionSettings(), cwd, null, null, null, null, responses.providerId, emptyList())
        assertEquals(rootCwd.path, assertIs<AgentCreation.Ready>(decide(rootCwd.copy(path = "sub"))).directory.launchBaseDirectory)
        assertEquals(AgentCreation.Rejected(SessionSpawnRejection.InvalidDirectory), decide(childCwd.copy(path = "sub")))
        for (path in listOf("/child", "~", "~/child")) {
            assertEquals(path, assertIs<AgentCreation.Ready>(decide(childCwd.copy(path = path))).directory.path)
        }
    }

    test("no-source default ACP uses its own environment and home; only a sole online environment can supply an absent default") {
        val defaults = KodexNewSessionSettings("beta", AgentProviderConfig.Acp(acpB.id), RequestUserInputMode.NoQuestion)
        val resolved = assertIs<AgentCreation.Ready>(resolveAgentCreation(
            null, defaults, null, null, RequestUserInputMode.AskUser, "alpha", acpB, null, emptyList(),
        ))
        assertEquals(AgentCwd("beta", "~"), resolved.settings.cwd)
        assertEquals(AgentProviderConfig.Acp(acpB.id, acpB.defaults), resolved.settings.runner.providerConfig)
        assertEquals(RequestUserInputMode.AskUser, resolved.settings.requestUserInputMode)
        assertEquals(
            AgentCwd("only-online", "~"),
            assertIs<AgentCreation.Ready>(resolveAgentCreation(
                null, KodexNewSessionSettings(), null, null, null, "only-online", null, responses.providerId, emptyList(),
            )).settings.cwd,
        )
        assertEquals(
            AgentCreation.Rejected(SessionSpawnRejection.EnvironmentRequired),
            resolveAgentCreation(null, KodexNewSessionSettings(), null, null, null, null, null, null, emptyList()),
        )
    }

    test("explicit Responses selection validates provider, model, reasoning effort and tier") {
        val model = ModelInfo(
            responses.model, "Known", supportedReasoningLevels = listOf(
                ReasoningEffortPreset(ReasoningEffort.Medium, "Medium"),
                ReasoningEffortPreset(ReasoningEffort.Auto, "Auto"),
                ReasoningEffortPreset(ReasoningEffort.Custom("future-mode"), "Future"),
            ),
        )
        val noAutoModel = ModelInfo(
            OpenAiModelId("no-auto"), "No Auto", supportedReasoningLevels = listOf(
                ReasoningEffortPreset(ReasoningEffort.Medium, "Medium"),
            ),
        )
        fun decide(config: AgentProviderConfig.Responses, exists: Boolean = true, catalog: List<ModelInfo> = listOf(model, noAutoModel)) = resolveAgentCreation(
            source(responses), KodexNewSessionSettings(), childCwd, config.toSelection(), null, null, null,
            config.providerId.takeIf { exists }, catalog,
        )
        assertIs<AgentCreation.Ready>(decide(responses))
        assertIs<AgentCreation.Ready>(decide(responses.copy(reasoningEffort = ReasoningEffort.Auto)))
        assertEquals(AgentCreation.Rejected(SessionSpawnRejection.ProviderUnavailable), decide(responses, exists = false))
        for (invalid in listOf(
            responses.copy(model = OpenAiModelId("missing")),
            responses.copy(reasoningEffort = ReasoningEffort.High),
            responses.copy(model = noAutoModel.slug, reasoningEffort = ReasoningEffort.Auto),
            responses.copy(reasoningEffort = ReasoningEffort.Custom("future-mode")),
            responses.copy(serviceTier = ServiceTier.Ultrafast),
        )) {
            assertEquals(AgentCreation.Rejected(SessionSpawnRejection.InvalidConfiguration), decide(invalid))
        }
        assertEquals(
            AgentCreation.Rejected(SessionSpawnRejection.InvalidConfiguration),
            decide(responses.copy(reasoningEffort = ReasoningEffort.Custom("future-mode")), catalog = emptyList()),
        )
    }

    test("shared resolver binds omitted, inherited and explicit selections without falling back from an unavailable binding") {
        val available = mutableSetOf("server-default", responses.providerId, "explicit")
        val resolver = AgentCreationResolver(resolveResponsesProvider = { id ->
            (id ?: "server-default").takeIf { it in available }
        })
        val modelOnly = AgentProviderSelection.Responses(model = OpenAiModelId("model-only"), reasoningEffort = ReasoningEffort.High)
        suspend fun decide(base: KodexAgentSettings?, selection: AgentProviderSelection? = null) =
            resolver.resolve(base, rootCwd, selection, null) { emptyList() }

        assertEquals("server-default", (assertIs<AgentCreation.Ready>(decide(null)).settings.runner.providerConfig as AgentProviderConfig.Responses).providerId)
        assertEquals(responses, assertIs<AgentCreation.Ready>(decide(source(responses))).settings.runner.providerConfig)
        assertEquals(modelOnly.bind(responses.providerId), assertIs<AgentCreation.Ready>(
            decide(source(responses), modelOnly)).settings.runner.providerConfig)
        assertEquals(modelOnly.bind("explicit"), assertIs<AgentCreation.Ready>(
            decide(source(responses), modelOnly.copy(providerId = "explicit"))).settings.runner.providerConfig)
        available.remove(responses.providerId)
        val unavailable = AgentCreation.Rejected(SessionSpawnRejection.ProviderUnavailable)
        assertEquals(unavailable, decide(source(responses), modelOnly))
        assertEquals(unavailable, decide(null, modelOnly.copy(providerId = "deleted")))
        assertEquals(unavailable, decide(null, modelOnly.copy(providerId = " ")))
        available.clear()
        assertEquals(unavailable, decide(null))
    }

    test("DefaultWebSearchModel defaults to gpt-6.2-sol") {
        assertEquals(OpenAiModelId("gpt-6.2-sol"), DefaultWebSearchModel)
    }
}

private data class Case(
    val name: String,
    val base: AgentProviderConfig,
    val requested: AgentProviderConfig?,
    val profile: AcpClientConfig?,
)
