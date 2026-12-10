@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.app.faketest.fakeDefaultBackendSettings
import io.github.stream29.kodex.app.faketest.fakeDeleteTestDirectory
import io.github.stream29.kodex.app.faketest.withFakeBackendServices
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderCompactionStrategy
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.app.settings.contract.ProviderSummary
import io.github.stream29.kodex.app.settings.contract.TestProviderConnectionResult
import io.github.stream29.kodex.app.settings.contract.ToolRoutingSettings
import io.github.stream29.kodex.app.settings.contract.UpdateProviderRequest
import io.github.stream29.kodex.app.settings.contract.UpsertCodexApiProviderRequest
import io.github.stream29.kodex.cli.rpc.RpcServices
import io.github.stream29.kodex.mcp.contract.ReservedMcpServerNames
import io.github.stream29.kodex.openai.CustomModelSpec
import io.github.stream29.kodex.openai.ModelCatalogRefreshOutcome
import io.github.stream29.kodex.openai.ModelCatalogRefreshResult
import io.github.stream29.kodex.openai.ModelCatalogSource
import io.github.stream29.kodex.openai.ModelCatalogStatus
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.rpc.client.RestoringRpcClient
import io.github.stream29.kodex.rpc.contract.GlobalRpc
import io.github.stream29.kodex.rpc.contract.http.AgentBusiness
import io.github.stream29.kodex.rpc.contract.http.FrontendBusiness
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.inmemory.withInMemoryRpc
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.OAuthAttemptStarted
import io.github.stream29.kodex.rpc.models.OAuthAttemptState
import io.github.stream29.kodex.rpc.models.OAuthChallenge
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import kotlinx.rpc.registerService
import kotlin.random.Random
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Instant

val cliAuthTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("provider and retired auth are reserved top-level CLI domains and provider subcommands appear in tool list") {
        assertTrue("auth" in ReservedMcpServerNames)
        assertTrue("provider" in ReservedMcpServerNames)
        val lines = collectToolListLines(KodexCommand()).filter { it.startsWith("kodex provider ") }
        assertEquals(
            setOf("list", "add-codex-api", "update", "delete", "test", "login", "routing", "models refresh"),
            lines.map { it.removePrefix("kodex provider ").substringBefore('\t') }.toSet(),
        )
    }

    test("retired kodex auth returns actionable replacement diagnostic without entering MCP or runtime") {
        for (args in listOf(
            listOf("auth"),
            listOf("auth", "list"),
            listOf("auth", "login", "--label", "work"),
            listOf("auth", "use", "cred-1"),
        )) {
            val errors = mutableListOf<String>()
            val code = dispatchCli(
                arguments = args,
                output = { message, error ->
                    assertTrue(error, args.toString())
                    errors += message
                },
                withMcpDomains = { _, _ -> fail("Retired auth must not query MCP domains: $args") },
                execute = { fail("Retired auth must not execute: $args") },
            )
            assertNotEquals(0, code, args.toString())
            assertContains(errors.single(), "kodex provider")
            assertContains(errors.single(), "kodex auth")
        }
    }

    test("provider CLI flags validate mutual exclusions, compaction strategy, and custom model specs at parse time") {
        val invalidCases = listOf(
            listOf("provider", "login", "--label", "work", "--relogin", "prov-1") to "--label",
            listOf("provider", "add-codex-api", "--label", "Relay", "--base-url", "https://relay.invalid/v1") to "--api-key",
            listOf(
                "provider", "add-codex-api", "--label", "Relay", "--base-url", "https://relay.invalid/v1",
                "--api-key", "sk-1", "--api-key-stdin",
            ) to "--api-key",
            listOf(
                "provider", "add-codex-api", "--label", "Relay", "--base-url", "https://relay.invalid/v1",
                "--api-key", "sk-1", "--compaction", "disabled", "--summary-model", "gpt-5-mini",
            ) to "--summary-model",
            listOf(
                "provider", "add-codex-api", "--label", "Relay", "--base-url", "https://relay.invalid/v1",
                "--api-key", "sk-1", "--custom-model", "gpt-custom:0",
            ) to "context_window_tokens",
            listOf(
                "provider", "update", "prov-1", "--api-key", "sk-1", "--api-key-stdin",
            ) to "--api-key",
            listOf(
                "provider", "update", "prov-1", "--image-model", "gpt-image-1", "--clear-image-model",
            ) to "--clear-image-model",
            listOf(
                "provider", "update", "prov-1", "--custom-model", "m1", "--clear-custom-models",
            ) to "--clear-custom-models",
            listOf(
                "provider", "update", "prov-1", "--summary-model", "gpt-5-mini",
            ) to "--summary-model",
        )
        for ((args, expectedDiagnostic) in invalidCases) {
            val errors = mutableListOf<String>()
            val code = dispatchCli(
                arguments = args,
                output = { message, error ->
                    assertTrue(error, args.toString())
                    errors += message
                },
                withMcpDomains = { _, _ -> fail("provider is built-in") },
            ) { fail("Invalid usage must not execute: $args") }
            assertNotEquals(0, code, args.toString())
            assertContains(errors.single(), expectedDiagnostic, ignoreCase = true)
        }
    }

    test("provider list, login, add-codex-api, update, test, models refresh, routing, and delete operate against GlobalBusiness") {
        val home = Path(SystemTemporaryDirectory, "kodex-cli-provider-${Random.nextLong()}")
        val now = Instant.fromEpochSeconds(1_700_000_000)
        val initialSettings = fakeDefaultBackendSettings().let {
            val provider = assertIs<AgentProviderSelection.Responses>(it.newSession.providerConfig)
            it.copy(
                newSession = it.newSession.copy(providerConfig = provider.copy(providerId = "prov-oauth")),
                toolRouting = ToolRoutingSettings(webSearchProviderId = "prov-oauth", imageProviderId = null),
            )
        }
        val settingsFlow = MutableStateFlow(initialSettings)
        val providers = mutableListOf(
            ProviderSummary(
                id = "prov-oauth",
                label = "Work OAuth",
                protocol = ProviderProtocol.ChatGptOAuth,
                capabilities = setOf(ProviderCapability.Llm, ProviderCapability.WebSearch, ProviderCapability.Image),
                compactionStrategy = ProviderCompactionStrategy.RemoteV2,
                email = "work@example.test",
                lastRefreshAt = now,
                updatedAt = now,
            ),
        )
        val startedTargets = mutableListOf<OAuthTarget>()
        val upserts = mutableListOf<UpsertCodexApiProviderRequest>()
        val updates = mutableListOf<UpdateProviderRequest>()
        val refreshedIds = mutableListOf<String>()
        val deletedIds = mutableListOf<String>()
        var nextTestResult = TestProviderConnectionResult(ok = true, modelCount = 4, latencyMs = 12L)
        try {
            withFakeBackendServices(home = home) { backend ->
                val rpcProbe = object : GlobalRpc by backend.global {
                    override suspend fun getSettings(): BackendSettings = settingsFlow.value
                    override fun getSettingsFlow(): Flow<BackendSettings> = settingsFlow.asStateFlow()
                    override suspend fun compareAndSetSettings(expect: BackendSettings, update: BackendSettings): Boolean {
                        if (settingsFlow.value != expect) return false
                        settingsFlow.value = update
                        return true
                    }
                    override suspend fun listProviders(): List<ProviderSummary> = providers.toList()
                    override suspend fun upsertCodexApiProvider(request: UpsertCodexApiProviderRequest): ProviderSummary {
                        upserts += request
                        val summary = ProviderSummary(
                            id = "prov-codex-1",
                            label = request.label,
                            protocol = ProviderProtocol.CodexApi,
                            capabilities = request.capabilities,
                            compactionStrategy = request.compactionStrategy,
                            baseUrl = request.baseUrl,
                            apiKeyMasked = "sk-...9999",
                            imageModel = request.imageModel,
                            customModels = request.customModels,
                            updatedAt = now,
                        )
                        providers += summary
                        return summary
                    }
                    override suspend fun updateProvider(request: UpdateProviderRequest): ProviderSummary {
                        updates += request
                        val idx = providers.indexOfFirst { it.id == request.id }
                        val existing = providers[idx]
                        val updated = existing.copy(
                            label = request.label ?: existing.label,
                            baseUrl = request.baseUrl ?: existing.baseUrl,
                            capabilities = request.capabilities ?: existing.capabilities,
                            compactionStrategy = request.compactionStrategy ?: existing.compactionStrategy,
                            imageModel = if (request.clearImageModel) null else (request.imageModel ?: existing.imageModel),
                            customModels = request.customModels ?: existing.customModels,
                        )
                        providers[idx] = updated
                        return updated
                    }
                    override suspend fun deleteProvider(providerId: String): Boolean {
                        deletedIds += providerId
                        return providers.removeAll { it.id == providerId }
                    }
                    override suspend fun testProviderConnection(providerId: String): TestProviderConnectionResult = nextTestResult
                    override suspend fun refreshProviderModelCatalog(providerId: String): ModelCatalogRefreshResult {
                        refreshedIds += providerId
                        return ModelCatalogRefreshResult(
                            outcome = ModelCatalogRefreshOutcome.Succeeded,
                            status = ModelCatalogStatus(source = ModelCatalogSource.Remote, modelCount = 6),
                        )
                    }
                }
                withInMemoryRpc(registerServices = { registerService<GlobalRpc> { rpcProbe } }) { raw ->
                    val base = RpcServices(RestoringRpcClient(raw)).asFrontendBusiness()
                    val globalWithOAuth = object : GlobalBusiness by base.global {
                        override suspend fun startOAuthAttempt(target: OAuthTarget): OAuthAttemptStarted {
                            startedTargets += target
                            return OAuthAttemptStarted(
                                AttemptRef("AAAAAAAAAAAAAAAAAAAAAA"),
                                OAuthChallenge.DeviceCode("https://auth.openai.com/codex/device", "CLI-9988"),
                            )
                        }
                        override fun observeOAuthAttempt(ref: AttemptRef): Flow<OAuthAttemptState> =
                            flowOf(OAuthAttemptState.WaitingForCallback, OAuthAttemptState.Committed)
                    }
                    val services = object : FrontendBusiness {
                        override val global: GlobalBusiness = globalWithOAuth
                        override val agent: AgentBusiness = base.agent
                    }

                    suspend fun runProvider(vararg args: String, stdin: String = ""): Triple<Int, List<String>, List<String>> {
                        val out = mutableListOf<String>()
                        val err = mutableListOf<String>()
                        val code = dispatchCliWithToolRpc(
                            arguments = listOf("provider") + args,
                            output = { msg, isErr -> (if (isErr) err else out) += msg },
                            resolveBackend = { CloudBackendConfig("https://kodex.example.test", "fixture-token") },
                            openServices = { _, use -> use(services) },
                            executeTool = { cmd, svc ->
                                executeCliToolCommand(
                                    cmd, svc,
                                    readStdin = { stdin },
                                    writeStdout = { out += it },
                                    writeStderr = { err += it },
                                )
                            },
                        ) { leaf, invokeTool -> invokeTool(leaf as KodexToolLeafCommand) }
                        return Triple(code, out, err)
                    }

                    // 1. list
                    val (listCode, listOut, _) = runProvider("list")
                    assertEquals(0, listCode)
                    val listed = CliToolJson.decodeFromString(CliProviderListOutput.serializer(), listOut.single())
                    assertEquals("prov-oauth", listed.defaultProviderId)
                    assertEquals(ToolRoutingSettings(webSearchProviderId = "prov-oauth", imageProviderId = null), listed.toolRouting)
                    assertEquals(listOf("prov-oauth"), listed.providers.map { it.id })

                    // 2. login (new + relogin)
                    val (loginCode, loginOut, loginErr) = runProvider("login", "--label", "Personal")
                    assertEquals(0, loginCode, loginErr.joinToString())
                    assertContains(loginErr.single(), "https://auth.openai.com/codex/device")
                    assertContains(loginErr.single(), "CLI-9988")
                    val loginParsed = CliToolJson.decodeFromString(CliProviderLoginOutput.serializer(), loginOut.single())
                    assertEquals("committed", loginParsed.status)
                    assertNull(loginParsed.reloginProviderId)

                    val (reloginCode, reloginOut, _) = runProvider("login", "--relogin", "prov-oauth")
                    assertEquals(0, reloginCode)
                    assertEquals(
                        "prov-oauth",
                        CliToolJson.decodeFromString(CliProviderLoginOutput.serializer(), reloginOut.single()).reloginProviderId,
                    )
                    assertEquals(
                        listOf<OAuthTarget>(
                            OAuthTarget.OpenAi(OpenAiOAuthTarget.CreateNew("Personal")),
                            OAuthTarget.OpenAi(OpenAiOAuthTarget.Relogin("prov-oauth")),
                        ),
                        startedTargets,
                    )

                    // 3. add-codex-api (via --api-key-stdin with capabilities, compaction, custom-model)
                    val (addCode, addOut, addErr) = runProvider(
                        "add-codex-api",
                        "--label", "Relay",
                        "--base-url", "https://relay.example.test/v1",
                        "--api-key-stdin",
                        "--capability", "llm",
                        "--capability", "image",
                        "--compaction", "local_summary",
                        "--summary-model", "gpt-5-mini",
                        "--image-model", "gpt-image-1",
                        "--custom-model", "relay-pro:200000:90",
                        stdin = "  sk-secret-9999 \n",
                    )
                    assertEquals(0, addCode, addErr.joinToString())
                    val created = CliToolJson.decodeFromString(ProviderSummary.serializer(), addOut.single())
                    assertEquals("prov-codex-1", created.id)
                    assertEquals(
                        UpsertCodexApiProviderRequest(
                            id = null,
                            label = "Relay",
                            baseUrl = "https://relay.example.test/v1",
                            apiKey = "sk-secret-9999",
                            capabilities = setOf(ProviderCapability.Llm, ProviderCapability.Image),
                            compactionStrategy = ProviderCompactionStrategy.LocalSummary(OpenAiModelId("gpt-5-mini")),
                            imageModel = "gpt-image-1",
                            customModels = listOf(CustomModelSpec("relay-pro", 200_000L, 90L)),
                        ),
                        upserts.single(),
                    )

                    // 4. update
                    val (updCode, updOut, _) = runProvider(
                        "update", "prov-codex-1",
                        "--label", "Relay-Renamed",
                        "--compaction", "disabled",
                        "--clear-image-model",
                        "--clear-custom-models",
                    )
                    assertEquals(0, updCode)
                    val updated = CliToolJson.decodeFromString(ProviderSummary.serializer(), updOut.single())
                    assertEquals("Relay-Renamed", updated.label)
                    assertEquals(ProviderCompactionStrategy.Disabled, updated.compactionStrategy)
                    assertNull(updated.imageModel)
                    assertTrue(updated.customModels.isEmpty())
                    assertEquals(1, updates.size)

                    // 5. test (ok=true -> 0, ok=false -> 1)
                    val (testOkCode, testOkOut, _) = runProvider("test", "prov-codex-1")
                    assertEquals(0, testOkCode)
                    assertTrue(CliToolJson.decodeFromString(TestProviderConnectionResult.serializer(), testOkOut.single()).ok)

                    nextTestResult = TestProviderConnectionResult(ok = false, message = "HTTP 401")
                    val (testFailCode, testFailOut, _) = runProvider("test", "prov-codex-1")
                    assertEquals(1, testFailCode)
                    assertFalse(CliToolJson.decodeFromString(TestProviderConnectionResult.serializer(), testFailOut.single()).ok)

                    // 6. models refresh
                    val (refreshCode, refreshOut, _) = runProvider("models", "refresh", "prov-codex-1")
                    assertEquals(0, refreshCode)
                    assertEquals(listOf("prov-codex-1"), refreshedIds)
                    assertEquals(
                        ModelCatalogRefreshOutcome.Succeeded,
                        CliToolJson.decodeFromString(ModelCatalogRefreshResult.serializer(), refreshOut.single()).outcome,
                    )

                    // 7. routing (inspect, update, clear with none)
                    val (routeReadCode, routeReadOut, _) = runProvider("routing")
                    assertEquals(0, routeReadCode)
                    assertEquals(
                        ToolRoutingSettings(webSearchProviderId = "prov-oauth", imageProviderId = null),
                        CliToolJson.decodeFromString(ToolRoutingSettings.serializer(), routeReadOut.single()),
                    )

                    val (routeSetCode, routeSetOut, _) = runProvider("routing", "--image", "prov-codex-1", "--web-search", "none")
                    assertEquals(0, routeSetCode)
                    val updatedRouting = CliToolJson.decodeFromString(ToolRoutingSettings.serializer(), routeSetOut.single())
                    assertEquals(ToolRoutingSettings(webSearchProviderId = null, imageProviderId = "prov-codex-1"), updatedRouting)
                    assertEquals(updatedRouting, settingsFlow.value.toolRouting)

                    // 8. delete
                    val (delCode, delOut, _) = runProvider("delete", "prov-codex-1")
                    assertEquals(0, delCode)
                    val deleted = CliToolJson.decodeFromString(CliProviderDeleteOutput.serializer(), delOut.single())
                    assertEquals(CliProviderDeleteOutput("prov-codex-1", deleted = true), deleted)
                    assertEquals(listOf("prov-codex-1"), deletedIds)
                }
            }
        } finally {
            fakeDeleteTestDirectory(home)
        }
    }
}
