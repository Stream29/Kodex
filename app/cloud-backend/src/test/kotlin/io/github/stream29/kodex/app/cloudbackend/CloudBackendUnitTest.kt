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
    test("TrustedProxyAllowlist matches IPv4/IPv6 CIDRs, IPv4-mapped IPv6, and rejects invalid entries") {
        val allowlist = TrustedProxyAllowlist(listOf("127.0.0.1/32", "10.20.0.0/16", "::1/128", "fc00::/7"))
        assertTrue(allowlist.isTrusted("127.0.0.1"))
        assertTrue(allowlist.isTrusted("::ffff:127.0.0.1"))
        assertTrue(allowlist.isTrusted("10.20.30.40"))
        assertFalse(allowlist.isTrusted("10.21.0.1"))
        assertTrue(allowlist.isTrusted("::1"))
        assertTrue(allowlist.isTrusted("[::1]"))
        assertTrue(allowlist.isTrusted("fd12:3456:789a::1"))
        assertFalse(allowlist.isTrusted("2001:db8::1"))
        assertFalse(allowlist.isTrusted("evil.example"))
        assertFalse(allowlist.isTrusted(null))

        assertFailsWith<IllegalArgumentException> {
            TrustedProxyAllowlist(listOf("not-an-ip/24"))
        }
        assertFailsWith<IllegalArgumentException> {
            TrustedProxyAllowlist(listOf("10.0.0.0/33"))
        }
    }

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

    test("originsMatch normalizes default ports and rejects mismatched or malformed origins") {
        assertTrue(originsMatch("https://kodex.example.com", "https://kodex.example.com:443"))
        assertTrue(originsMatch("HTTPS://KODEX.EXAMPLE.COM:443", "https://kodex.example.com"))
        assertTrue(originsMatch("http://127.0.0.1:80", "http://127.0.0.1"))
        assertTrue(originsMatch("https://127.0.0.1:8443", "https://127.0.0.1:8443"))
        assertFalse(originsMatch("http://kodex.example.com", "https://kodex.example.com"))
        assertFalse(originsMatch("https://evil.example", "https://kodex.example.com"))
        assertFalse(originsMatch("https://kodex.example.com:8443", "https://kodex.example.com:8444"))
        assertFalse(originsMatch("https://kodex.example.com/path", "https://kodex.example.com"))
        assertFalse(originsMatch("null", "https://kodex.example.com"))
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
