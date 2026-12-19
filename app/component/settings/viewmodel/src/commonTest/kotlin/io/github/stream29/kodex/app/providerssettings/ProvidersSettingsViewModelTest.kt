package io.github.stream29.kodex.app.providerssettings

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpAccountUsageState
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.openai.ModelCatalogSource
import io.github.stream29.kodex.openai.ModelCatalogStatus
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.*
import kotlin.time.Instant

val providerUsagePanelTest by testSuite {
    test("Opening reads cached usage, refresh publishes its response, and leaving cancels the pending wait") {
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val source = UsagePanelSource()
        val model = createProvidersSettingsViewModel(source, scope)
        try {
            model.showPage()
            assertTrue(source.calls.isEmpty())
            model.openProviderDetail("oauth")
            assertEquals(SettingsAccountUsageState.Failed("cached"), model.state.value.detailUsage)
            model.refreshProviderUsage("oauth")
            assertEquals(SettingsAccountUsageState.Failed("updated"), model.state.value.detailUsage)
            model.openAcpClientDetail("client")
            assertEquals(AcpAccountUsageState.Idle, model.state.value.acpClientUsage)
            model.refreshAcpClientUsage("client")
            assertIs<AcpAccountUsageState.Loading>(model.state.value.acpClientUsage)
            source.pending.complete(AcpAccountUsageState.Failed("updated"))
            assertEquals(AcpAccountUsageState.Failed("updated"), model.state.value.acpClientUsage)
            source.pending = CompletableDeferred()
            model.refreshAcpClientUsage("client")
            model.navigateToOverview()
            source.pending.complete(AcpAccountUsageState.Failed("late"))
            assertNull(model.state.value.acpClientUsage)
            assertEquals(listOf("get oauth", "refresh oauth", "get client", "refresh client", "refresh client"), source.calls)
        } finally {
            model.close()
            scope.cancel()
        }
    }
}

private class UsagePanelSource : ProvidersSettingsDataSource {
    private val now = Instant.fromEpochMilliseconds(0)
    val calls = mutableListOf<String>()
    var pending = CompletableDeferred<AcpAccountUsageState>()
    override val toolRouting = MutableStateFlow(ToolRoutingSettings())
    override val environments = MutableStateFlow(emptyList<EnvironmentDescriptor>())
    override val providerCatalogs = MutableStateFlow(listOf(ProviderCatalogEntry(
        ProviderSummary("oauth", "OAuth", ProviderProtocol.ChatGptOAuth, setOf(ProviderCapability.Llm),
            ProviderCompactionStrategy.RemoteV2, updatedAt = now),
        emptyList(), ModelCatalogStatus(ModelCatalogSource.BuiltIn, 0),
    )))
    override suspend fun listAcpClientConfigs() =
        listOf(AcpClientConfig("client", "ACP", "local", command = "agy", updatedAt = now))
    override suspend fun getProviderAccountUsage(providerId: String): SettingsAccountUsageState {
        calls += "get $providerId"
        return SettingsAccountUsageState.Failed("cached")
    }
    override suspend fun refreshProviderAccountUsage(providerId: String): SettingsAccountUsageState {
        calls += "refresh $providerId"
        return SettingsAccountUsageState.Failed("updated")
    }
    override suspend fun getAcpClientAccountUsage(clientId: String): AcpAccountUsageState {
        calls += "get $clientId"
        return AcpAccountUsageState.Idle
    }
    override suspend fun refreshAcpClientAccountUsage(clientId: String, maxAgeSeconds: Long?): AcpAccountUsageState {
        calls += "refresh $clientId"
        return pending.await()
    }
    override fun reportFailure(failure: Throwable): Nothing = throw failure
    override fun openChatGptOAuthLogin(target: OpenAiOAuthTarget): Nothing = error("unused")
    override suspend fun upsertApiKeyProvider(request: UpsertApiKeyProviderRequest): Nothing = error("unused")
    override suspend fun updateProvider(request: UpdateProviderRequest): Nothing = error("unused")
    override suspend fun deleteProvider(providerId: String): Nothing = error("unused")
    override suspend fun testProviderConnection(providerId: String): Nothing = error("unused")
    override suspend fun refreshProviderModelCatalog(providerId: String): Nothing = error("unused")
    override suspend fun consumeProviderUsageReset(providerId: String, creditId: String): Nothing = error("unused")
    override suspend fun upsertAcpClientConfig(
        id: String?, name: String, environmentId: String, command: String, args: List<String>, defaults: Map<String, String>,
    ): Nothing = error("unused")
    override suspend fun deleteAcpClientConfig(id: String): Nothing = error("unused")
    override suspend fun probeAcpClientConfigOptions(id: String): Nothing = error("unused")
    override fun admitToolRouting(expected: ToolRoutingSettings, requested: ToolRoutingSettings): Nothing = error("unused")
}

val acpClientArgsCodecTest by testSuite {
    test("ACP argument encoding round-trips complex arguments and rejects malformed input") {
        // Direct codec coverage: empty, plain tokens, spaces, empty string, duplicates, leading '[', invalid JSON, NUL.
        assertEquals("", formatAcpClientArgs(emptyList()))
        assertEquals(AcpClientArgsParseResult.Valid(emptyList()), parseAcpClientArgs("   "))
        assertEquals("acp --fast", formatAcpClientArgs(listOf("acp", "--fast")))
        assertEquals(AcpClientArgsParseResult.Valid(listOf("acp", "--fast")), parseAcpClientArgs("  acp\t--fast  "))
        assertEquals("-v -v", formatAcpClientArgs(listOf("-v", "-v")))
        assertEquals(AcpClientArgsParseResult.Valid(listOf("-v", "-v")), parseAcpClientArgs("-v -v"))
        for (complex in listOf(
            listOf("--dir", "/my path/with spaces"),
            listOf(""),
            listOf(" "),
            listOf("[literal-bracket]"),
            listOf("plain", "--flag=a b", ""),
        )) {
            val formatted = formatAcpClientArgs(complex)
            assertTrue(formatted.startsWith("["), "Expected JSON array encoding for $complex, got $formatted")
            assertEquals(AcpClientArgsParseResult.Valid(complex), parseAcpClientArgs(formatted))
        }
        assertIs<AcpClientArgsParseResult.Invalid>(parseAcpClientArgs("[unclosed"))
        assertIs<AcpClientArgsParseResult.Invalid>(parseAcpClientArgs("[1, 2]"))
        assertIs<AcpClientArgsParseResult.Invalid>(parseAcpClientArgs("""["ok", null]"""))
        assertIs<AcpClientArgsParseResult.Invalid>(parseAcpClientArgs("a\u0000b"))
        assertIs<AcpClientArgsParseResult.Invalid>(parseAcpClientArgs("""["a\u0000b"]"""))
    }
}
