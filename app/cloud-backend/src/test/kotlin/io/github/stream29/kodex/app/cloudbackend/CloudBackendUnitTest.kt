package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentruntime.contract.ExecutionReconfigureHooks
import io.github.stream29.kodex.agentstate.contract.ResponsesExplicitFields
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRejection
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.postgres.PostgresSslMode
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderCompactionStrategy
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.app.settings.contract.ProviderSummary
import io.github.stream29.kodex.app.settings.contract.builtInModels
import io.github.stream29.kodex.app.settings.contract.chooseResponses
import io.github.stream29.kodex.openai.ModelCatalogSource
import io.github.stream29.kodex.openai.ModelCatalogStatus
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

val cloudBackendUnitTest by testSuite {
    test("validateTransportConfig refuses plain HTTP unless trustedProxies or insecureHttp is supplied") {
        // Non-loopback without TLS, trustedProxies, or insecureHttp -> rejected
        assertFailsWith<IllegalArgumentException> {
            validateTransportConfig(
                CloudBackendServerConfig(host = "0.0.0.0", port = 8080),
            )
        }
        // Loopback without TLS, trustedProxies, or insecureHttp -> rejected
        assertFailsWith<IllegalArgumentException> {
            validateTransportConfig(
                CloudBackendServerConfig(host = "127.0.0.1", port = 8080),
            )
        }
        // Allowed with trustedProxies
        val proxyAllowlist = validateTransportConfig(
            CloudBackendServerConfig(
                host = "0.0.0.0",
                port = 8080,
                trustedProxies = listOf("10.0.0.0/8"),
            ),
        )
        assertTrue(proxyAllowlist.isTrusted("10.1.2.3"))

        // Allowed with explicit insecureHttp
        validateTransportConfig(
            CloudBackendServerConfig(
                host = "127.0.0.1",
                port = 8080,
                insecureHttp = true,
            ),
        )
    }

    test("Postgres SSL modes decode only supported values") {
        assertEquals(PostgresSslMode.Disable, parsePostgresSslMode("disable"))
        assertEquals(PostgresSslMode.Require, parsePostgresSslMode("REQUIRE"))
        assertEquals(PostgresSslMode.VerifyCa, parsePostgresSslMode("verify-ca"))
        assertEquals(PostgresSslMode.VerifyFull, parsePostgresSslMode("verify-full"))
        assertFailsWith<IllegalArgumentException> { parsePostgresSslMode("prefer") }
    }

    test("execution validation preserves explicit options and rejects invalid provider choices") {
        fun catalog(id: String, protocol: ProviderProtocol): ProviderCatalogEntry {
            val models = protocol.builtInModels()
            return ProviderCatalogEntry(
                ProviderSummary(
                    id, id, protocol, setOf(ProviderCapability.Llm), ProviderCompactionStrategy.LocalSummary(),
                    updatedAt = kotlin.time.Instant.fromEpochMilliseconds(0),
                ),
                models,
                ModelCatalogStatus(source = ModelCatalogSource.Remote, modelCount = models.size),
            )
        }
        val catalogs = listOf(
            catalog("p-openai", ProviderProtocol.CodexApi),
            catalog("ds", ProviderProtocol.DeepSeekResponses),
        ).associateBy { it.provider.id }
        val validator = CloudExecutionTargetValidator(
            bridge = CloudEnvironmentRuntimeBridge(),
            findAcpClient = { null },
            resolveGemini = { null },
            resolveResponses = { old, patch ->
                val id = patch.providerId ?: old?.providerId ?: "ds"
                catalogs[id]?.chooseResponses(old?.toSelection(), patch.model, patch.reasoningEffort, patch.serviceTier)?.bind(id)
            },
        )
        val cwd = AgentCwd("local", "/workspace")
        val base = AgentProviderConfig.Responses("p-openai", OpenAiModelId("gpt-6.3-astra"), ReasoningEffort.Medium)
        val previous = KodexAgentSettings(cwd = cwd, runner = AgentRunnerSettings.fresh(base))
        val old = previous.runner as AgentRunnerSettings.Responses
        val options = old.copy(parallelToolCalls = true, promptCacheKey = "private")
        val providerOnly = ResponsesExplicitFields(providerId = true, model = false, reasoningEffort = false, serviceTier = false)
        val switched = assertIs<ExecutionReconfigureHooks.Validation.Accepted>(
            validator.validate(previous, cwd, base.copy(providerId = "ds"), providerOnly, options),
        )
        val deepSeek = AgentProviderConfig.Responses("ds", OpenAiModelId("deepseek-flash"), ReasoningEffort.High)
        assertEquals(deepSeek, switched.normalizedConfig)
        assertEquals(options.copy(providerConfig = deepSeek), switched.normalizedResponsesOptions)
        val cleared = assertIs<ExecutionReconfigureHooks.Validation.Accepted>(
            validator.validate(previous, cwd, base.copy(providerId = "ds"), providerOnly, options.copy(promptCacheKey = null)),
        )
        assertEquals(options.copy(providerConfig = deepSeek, promptCacheKey = null), cleared.normalizedResponsesOptions)
        assertIs<ExecutionReconfigureHooks.Validation.Rejected>(
            validator.validate(previous, cwd, deepSeek.copy(reasoningEffort = ReasoningEffort.Medium)),
        )

        val rejected = assertIs<ExecutionReconfigureHooks.Validation.Rejected>(
            validator.validate(previous, cwd, base.copy(reasoningEffort = ReasoningEffort.Custom("future-mode"))),
        )
        assertEquals(SwitchLlmRejection.Unsupported, rejected.reason)
        assertTrue("future-mode" in rejected.detail)

        for (effort in listOf(ReasoningEffort.Max, ReasoningEffort.Auto)) {
            val accepted = assertIs<ExecutionReconfigureHooks.Validation.Accepted>(
                validator.validate(previous, cwd, base.copy(reasoningEffort = effort), responsesOptions = options),
            )
            assertEquals(base.copy(reasoningEffort = effort), accepted.normalizedConfig)
            assertEquals(options.copy(providerConfig = base.copy(reasoningEffort = effort)), accepted.normalizedResponsesOptions)
        }
    }
}
