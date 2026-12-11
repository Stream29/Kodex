@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.providerssettings

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigChoice
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderCompactionStrategy
import io.github.stream29.kodex.app.settings.contract.ProviderHealth
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.app.settings.contract.ProviderSummary
import io.github.stream29.kodex.app.settings.contract.SettingsAccountUsageState
import io.github.stream29.kodex.app.settings.contract.TestProviderConnectionResult
import io.github.stream29.kodex.app.settings.contract.ToolRoutingSettings
import io.github.stream29.kodex.app.settings.contract.UpdateProviderRequest
import io.github.stream29.kodex.app.settings.contract.UpsertCodexApiProviderRequest
import io.github.stream29.kodex.app.settings.contract.UsageResetState
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.openai.CustomModelSpec
import io.github.stream29.kodex.openai.ModelCatalogRefreshOutcome
import io.github.stream29.kodex.openai.ModelCatalogRefreshResult
import io.github.stream29.kodex.openai.ModelCatalogSource
import io.github.stream29.kodex.openai.ModelCatalogStatus
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiSubscriptionPlan
import io.github.stream29.kodex.openai.accountusage.CodexAccountUsageSnapshot
import io.github.stream29.kodex.openai.accountusage.CodexRateLimitResetCredit
import io.github.stream29.kodex.openai.accountusage.CodexRateLimitResetCredits
import io.github.stream29.kodex.openai.accountusage.CodexRateLimitResetOutcome
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.*
import kotlin.time.Instant

val providersSettingsViewModelTest by testSuite {
    test("adds Codex API provider with custom models, validates required fields, and respects protocol capability bounds") {
        runTest {
            val ds = FakeProvidersDataSource()
            val vm = createProvidersSettingsViewModel(ds, this)
            try {
                vm.openAddCodexApi()
                val edit = assertIs<ProvidersSettingsDialog.EditProvider>(vm.state.value.dialog)
                // Missing label -> error
                vm.saveProviderDraft(edit.token)
                assertNotNull((vm.state.value.dialog as ProvidersSettingsDialog.EditProvider).error)

                vm.updateProviderDraft(edit.token) {
                    it.copy(
                        label = "Code4AI Plus",
                        baseUrl = "https://code4ai.top/v1",
                        apiKey = "sk-secret",
                        // Attempting to add WebSearch on CodexApi must be stripped by protocol upper bound
                        capabilities = setOf(ProviderCapability.Llm, ProviderCapability.WebSearch, ProviderCapability.Image),
                        compactionKind = CompactionStrategyKind.LocalSummary,
                        summaryModel = "gpt-5.6-terra",
                        imageModel = "gpt-image-1.5",
                        customModelsText = "gpt-5.6-sol, my-custom:272000",
                    )
                }
                val updatedDraft = (vm.state.value.dialog as ProvidersSettingsDialog.EditProvider).draft
                assertEquals(setOf(ProviderCapability.Llm, ProviderCapability.Image), updatedDraft.capabilities)

                vm.saveProviderDraft(edit.token)
                runCurrent()
                assertEquals(ProvidersSettingsDialog.Hidden, vm.state.value.dialog)
                val req = ds.upsertedCodexApi.single()
                assertEquals("Code4AI Plus", req.label)
                assertEquals("https://code4ai.top/v1", req.baseUrl)
                assertEquals("sk-secret", req.apiKey)
                assertEquals(setOf(ProviderCapability.Llm, ProviderCapability.Image), req.capabilities)
                assertEquals(ProviderCompactionStrategy.LocalSummary(OpenAiModelId("gpt-5.6-terra")), req.compactionStrategy)
                assertEquals("gpt-image-1.5", req.imageModel)
                assertEquals(
                    listOf(CustomModelSpec("gpt-5.6-sol"), CustomModelSpec("my-custom", 272000L)),
                    req.customModels,
                )
            } finally {
                vm.close()
            }
        }
    }

    test("provider details enforces capability bounds, prevents empty capabilities, tests connection, refreshes models, and handles OAuth usage + reset") {
        runTest {
            val ds = FakeProvidersDataSource()
            val oauth = oauthProvider("p-oauth", "Personal Plus")
            val relay = codexApiProvider("p-relay", "Relay")
            ds.providerCatalogs.value = listOf(
                ProviderCatalogEntry(oauth, listOf(ModelInfo(OpenAiModelId("gpt-5.4"), "GPT 5.4")), catalogStatus(1)),
                ProviderCatalogEntry(relay, listOf(ModelInfo(OpenAiModelId("gpt-5.6-sol"), "GPT 5.6 Sol")), catalogStatus(1)),
            )
            val vm = createProvidersSettingsViewModel(ds, this)
            try {
                // CodexApi rejects WebSearch toggle
                vm.openProviderDetails(relay.id)
                vm.toggleProviderCapability(relay.id, ProviderCapability.WebSearch, true)
                assertNotNull((vm.state.value.dialog as ProvidersSettingsDialog.ProviderDetails).error)
                assertTrue(ds.updatedProviders.isEmpty())

                // Cannot disable last capability
                vm.toggleProviderCapability(relay.id, ProviderCapability.Llm, false)
                assertNotNull((vm.state.value.dialog as ProvidersSettingsDialog.ProviderDetails).error)
                assertTrue(ds.updatedProviders.isEmpty())

                // Enable Image on relay
                vm.toggleProviderCapability(relay.id, ProviderCapability.Image, true)
                runCurrent()
                assertEquals(setOf(ProviderCapability.Llm, ProviderCapability.Image), ds.updatedProviders.last().capabilities)

                // Test connection & refresh models
                vm.testProviderConnection(relay.id)
                runCurrent()
                val testState = assertIs<ProviderConnectionTestState.Completed>(vm.state.value.testStates[relay.id])
                assertTrue(testState.result.ok)
                assertEquals(3, testState.result.modelCount)

                vm.refreshProviderModels(relay.id)
                runCurrent()
                assertEquals(
                    ModelCatalogRefreshOutcome.Succeeded,
                    vm.state.value.catalogRefreshStates[relay.id]?.lastOutcome,
                )

                // Open OAuth details -> observes usage + refreshes once + supports usage reset
                vm.openProviderDetails(oauth.id)
                runCurrent()
                assertEquals(listOf(oauth.id), ds.usageRefreshes)
                val details = assertIs<ProvidersSettingsDialog.ProviderDetails>(vm.state.value.dialog)
                assertIs<SettingsAccountUsageState.Available>(details.usage)

                vm.requestProviderUsageReset(oauth.id)
                val resetVm = assertNotNull(vm.usageReset.value)
                assertIs<UsageResetState.Choosing>(resetVm.state.value)
                resetVm.select("credit-1")
                val confirming = assertIs<UsageResetState.Confirming>(resetVm.state.value)
                resetVm.confirm(confirming)
                runCurrent()
                assertEquals(listOf(oauth.id to "credit-1"), ds.consumedResets)

                // OAuth add and relogin forward OpenAiOAuthTarget
                vm.requestAddChatGptOAuth("Work")
                vm.requestReloginProvider(oauth.id)
                assertEquals(
                    listOf(OpenAiOAuthTarget.CreateNew("Work"), OpenAiOAuthTarget.Relogin(oauth.id)),
                    ds.loginTargets,
                )
            } finally {
                vm.close()
            }
        }
    }

    test("ACP clients list, add, edit, probe options, delete, and online badge sync") {
        runTest {
            val ds = FakeProvidersDataSource()
            ds.environments.value = listOf(env("env-1", "thinkpad-ubuntu", EnvironmentStatus.Online))
            ds.acpClientsData += AcpClientConfig(
                id = "acp-1",
                name = "agy",
                environmentId = "env-1",
                environmentName = "thinkpad-ubuntu",
                command = "agy",
                args = listOf("--acp"),
                online = true,
                updatedAt = Instant.fromEpochMilliseconds(0L),
            )
            val vm = createProvidersSettingsViewModel(ds, this)
            try {
                vm.showPage()
                runCurrent()
                assertEquals(1, vm.state.value.acpClients.size)
                assertTrue(vm.state.value.acpClients.single().online)

                // Environment goes offline -> client online badge syncs
                ds.environments.value = listOf(env("env-1", "thinkpad-ubuntu", EnvironmentStatus.Offline))
                runCurrent()
                assertFalse(vm.state.value.acpClients.single().online)

                // Probe options
                ds.environments.value = listOf(env("env-1", "thinkpad-ubuntu", EnvironmentStatus.Online))
                runCurrent()
                vm.openAcpClientDetails("acp-1")
                vm.probeAcpClientOptions("acp-1")
                runCurrent()
                assertEquals(1, vm.state.value.acpClients.single().cachedConfigOptions.size)

                val failure = IllegalStateException("ACP command exited with status 127", IllegalArgumentException("/opt/acp is missing"))
                ds.probeFailure = failure
                vm.probeAcpClientOptions("acp-1")
                runCurrent()
                val details = assertIs<ProvidersSettingsDialog.AcpClientDetails>(vm.state.value.dialog)
                val diagnostic = assertNotNull(details.probeError)
                assertContains(diagnostic, "ACP command exited with status 127")
                assertContains(diagnostic, "/opt/acp is missing")
                assertFalse(details.probing)
                assertEquals(1, vm.state.value.acpClients.single().cachedConfigOptions.size)

                // Add ACP client
                vm.openAddAcpClient()
                val add = assertIs<ProvidersSettingsDialog.EditAcpClient>(vm.state.value.dialog)
                vm.updateAcpClientDraft(add.token) {
                    it.copy(name = "claude-code", environmentId = "env-1", command = "claude-code-acp", argsText = "--stdio")
                }
                vm.saveAcpClientDraft(add.token)
                runCurrent()
                assertEquals(2, vm.state.value.acpClients.size)
                assertEquals(ProvidersSettingsDialog.Hidden, vm.state.value.dialog)

                // Delete ACP client with confirmation
                vm.requestDeleteAcpClient("acp-1")
                val del = assertIs<ProvidersSettingsDialog.DeleteAcpClient>(vm.state.value.dialog)
                vm.confirmDeleteAcpClient(del.token)
                runCurrent()
                assertEquals(listOf("acp-1"), ds.deletedAcpClients)
                assertEquals(1, vm.state.value.acpClients.size)
            } finally {
                vm.close()
            }
        }
    }

    test("tool routing filters eligible providers and admits BackendSettings.toolRouting CAS updates") {
        runTest {
            val ds = FakeProvidersDataSource()
            val oauth = oauthProvider("p-oauth", "Personal Plus")
            val relay = codexApiProvider("p-relay", "Relay", setOf(ProviderCapability.Llm, ProviderCapability.Image))
            ds.providerCatalogs.value = listOf(
                ProviderCatalogEntry(oauth, emptyList(), catalogStatus(0)),
                ProviderCatalogEntry(relay, emptyList(), catalogStatus(0)),
            )
            val vm = createProvidersSettingsViewModel(ds, this)
            try {
                assertEquals(listOf(oauth.id), vm.state.value.webSearchProviders.map { it.id })
                assertEquals(listOf(oauth.id, relay.id), vm.state.value.imageProviders.map { it.id })

                vm.setWebSearchProvider(oauth.id)
                vm.setImageProvider(relay.id)
                assertEquals(
                    listOf(
                        ToolRoutingSettings() to ToolRoutingSettings(webSearchProviderId = oauth.id),
                        ToolRoutingSettings(webSearchProviderId = oauth.id) to ToolRoutingSettings(
                            webSearchProviderId = oauth.id,
                            imageProviderId = relay.id,
                        ),
                    ),
                    ds.toolRoutingWrites,
                )
                vm.setWebSearchProvider(null)
                assertEquals(null, ds.toolRouting.value.webSearchProviderId)
                assertEquals(relay.id, ds.toolRouting.value.imageProviderId)
            } finally {
                vm.close()
            }
        }
    }
}

private fun catalogStatus(count: Int) = ModelCatalogStatus(ModelCatalogSource.Remote, count)

private fun oauthProvider(id: String, label: String) = ProviderSummary(
    id = id,
    label = label,
    protocol = ProviderProtocol.ChatGptOAuth,
    capabilities = setOf(ProviderCapability.Llm, ProviderCapability.WebSearch, ProviderCapability.Image),
    compactionStrategy = ProviderCompactionStrategy.RemoteV2,
    email = "user@example.com",
    planType = OpenAiSubscriptionPlan.Plus,
    health = ProviderHealth.Active,
    updatedAt = Instant.fromEpochMilliseconds(0L),
)

private fun codexApiProvider(
    id: String,
    label: String,
    capabilities: Set<ProviderCapability> = setOf(ProviderCapability.Llm),
) = ProviderSummary(
    id = id,
    label = label,
    protocol = ProviderProtocol.CodexApi,
    capabilities = capabilities,
    compactionStrategy = ProviderCompactionStrategy.LocalSummary(),
    baseUrl = "https://relay.example/v1",
    apiKeyMasked = "sk-...9999",
    imageModel = "gpt-image-1.5",
    health = ProviderHealth.Active,
    updatedAt = Instant.fromEpochMilliseconds(0L),
)

private fun env(id: String, name: String, status: EnvironmentStatus) = EnvironmentDescriptor(
    environmentId = EnvironmentId(id),
    displayName = name,
    hostname = name,
    osPlatform = OsPlatform.Linux,
    status = status,
    capabilities = EnvironmentCapabilities(),
)

private class FakeProvidersDataSource : ProvidersSettingsDataSource {
    override val providerCatalogs = MutableStateFlow<List<ProviderCatalogEntry>>(emptyList())
    override val toolRouting = MutableStateFlow(ToolRoutingSettings())
    override val environments = MutableStateFlow<List<EnvironmentDescriptor>>(emptyList())
    override val operationFailure = MutableStateFlow(false)

    val loginTargets = mutableListOf<OpenAiOAuthTarget>()
    val upsertedCodexApi = mutableListOf<UpsertCodexApiProviderRequest>()
    val updatedProviders = mutableListOf<UpdateProviderRequest>()
    val deletedProviders = mutableListOf<String>()
    val usageRefreshes = mutableListOf<String>()
    val consumedResets = mutableListOf<Pair<String, String>>()
    val acpClientsData = mutableListOf<AcpClientConfig>()
    val deletedAcpClients = mutableListOf<String>()
    var probeFailure: Throwable? = null
    val toolRoutingWrites = mutableListOf<Pair<ToolRoutingSettings, ToolRoutingSettings>>()

    private val usageFlow = MutableStateFlow<SettingsAccountUsageState>(
        SettingsAccountUsageState.Available(
            CodexAccountUsageSnapshot(
                rateLimits = emptyList(),
                resetCredits = CodexRateLimitResetCredits(
                    availableCount = 1L,
                    credits = listOf(
                        CodexRateLimitResetCredit(
                            id = "credit-1",
                            title = "5h reset",
                            description = "Resets 5h limit",
                            grantedAt = Instant.fromEpochMilliseconds(0L),
                            expiresAt = null,
                        ),
                    ),
                ),
                fetchedAt = Instant.fromEpochMilliseconds(0L),
            ),
        ),
    )

    override fun openChatGptOAuthLogin(target: OpenAiOAuthTarget) {
        loginTargets += target
    }

    override suspend fun upsertCodexApiProvider(request: UpsertCodexApiProviderRequest): ProviderSummary {
        upsertedCodexApi += request
        val summary = ProviderSummary(
            id = request.id ?: "prov-new-${upsertedCodexApi.size}",
            label = request.label,
            protocol = ProviderProtocol.CodexApi,
            capabilities = request.capabilities,
            compactionStrategy = request.compactionStrategy,
            baseUrl = request.baseUrl,
            apiKeyMasked = "sk-...xxxx",
            imageModel = request.imageModel,
            customModels = request.customModels,
            updatedAt = Instant.fromEpochMilliseconds(0L),
        )
        providerCatalogs.value = providerCatalogs.value + ProviderCatalogEntry(summary, emptyList(), catalogStatus(0))
        return summary
    }

    override suspend fun updateProvider(request: UpdateProviderRequest): ProviderSummary {
        updatedProviders += request
        val existing = providerCatalogs.value.first { it.provider.id == request.id }.provider
        val updated = existing.copy(
            label = request.label ?: existing.label,
            baseUrl = request.baseUrl ?: existing.baseUrl,
            capabilities = request.capabilities ?: existing.capabilities,
            compactionStrategy = request.compactionStrategy ?: existing.compactionStrategy,
            imageModel = if (request.clearImageModel) null else (request.imageModel ?: existing.imageModel),
            customModels = request.customModels ?: existing.customModels,
        )
        providerCatalogs.value = providerCatalogs.value.map {
            if (it.provider.id == request.id) it.copy(provider = updated) else it
        }
        return updated
    }

    override suspend fun deleteProvider(providerId: String): Boolean {
        deletedProviders += providerId
        providerCatalogs.value = providerCatalogs.value.filterNot { it.provider.id == providerId }
        return true
    }

    override suspend fun testProviderConnection(providerId: String): TestProviderConnectionResult =
        TestProviderConnectionResult(ok = true, modelCount = 3, latencyMs = 42L)

    override suspend fun refreshProviderModelCatalog(providerId: String): ModelCatalogRefreshResult =
        ModelCatalogRefreshResult(ModelCatalogRefreshOutcome.Succeeded, catalogStatus(3))

    override fun observeProviderAccountUsage(providerId: String): Flow<SettingsAccountUsageState> = usageFlow

    override suspend fun refreshProviderAccountUsage(providerId: String) {
        usageRefreshes += providerId
    }

    override suspend fun consumeProviderUsageReset(providerId: String, creditId: String): CodexRateLimitResetOutcome {
        consumedResets += providerId to creditId
        return CodexRateLimitResetOutcome.Reset
    }

    override suspend fun listAcpClientConfigs(): List<AcpClientConfig> = acpClientsData.toList()

    override suspend fun upsertAcpClientConfig(
        id: String?,
        name: String,
        environmentId: String,
        command: String,
        args: List<String>,
        defaults: Map<String, String>,
    ): AcpClientConfig {
        val saved = AcpClientConfig(
            id = id ?: "acp-new-${acpClientsData.size + 1}",
            name = name,
            environmentId = environmentId,
            environmentName = environmentId,
            command = command,
            args = args,
            defaults = defaults,
            online = true,
            updatedAt = Instant.fromEpochMilliseconds(0L),
        )
        acpClientsData.removeAll { it.id == saved.id }
        acpClientsData += saved
        return saved
    }

    override suspend fun deleteAcpClientConfig(id: String): Boolean {
        deletedAcpClients += id
        acpClientsData.removeAll { it.id == id }
        return true
    }

    override suspend fun probeAcpClientConfigOptions(id: String): AcpClientConfig {
        probeFailure?.let { throw it }
        val current = acpClientsData.first { it.id == id }
        val probed = current.copy(
            cachedConfigOptions = listOf(
                AcpConfigOption(
                    id = "model",
                    name = "Model",
                    currentValue = "gemini-4-carbon",
                    options = listOf(AcpConfigChoice("gemini-4-carbon", "Gemini 4 Carbon")),
                ),
            ),
        )
        acpClientsData.removeAll { it.id == id }
        acpClientsData += probed
        return probed
    }

    override fun admitToolRouting(expected: ToolRoutingSettings, requested: ToolRoutingSettings): Boolean {
        toolRoutingWrites += expected to requested
        if (toolRouting.value == expected) {
            toolRouting.value = requested
        }
        return true
    }

    override fun reportFailure(failure: Throwable) {
        operationFailure.value = true
    }

    override fun dismissFailure() {
        operationFailure.value = false
    }
}
