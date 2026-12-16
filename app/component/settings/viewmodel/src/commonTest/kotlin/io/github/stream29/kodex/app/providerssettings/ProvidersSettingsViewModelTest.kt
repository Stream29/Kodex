@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.providerssettings

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpAccountUsageState
import io.github.stream29.kodex.acp.contract.AcpAccountUsageUnavailableReason
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigChoice
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderCompactionStrategy
import io.github.stream29.kodex.app.settings.contract.ProviderHealth
import io.github.stream29.kodex.app.settings.contract.ProviderImageModelPatch
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.app.settings.contract.ProviderSummary
import io.github.stream29.kodex.app.settings.contract.SettingsAccountUsageState
import io.github.stream29.kodex.app.settings.contract.TestProviderConnectionResult
import io.github.stream29.kodex.app.settings.contract.ToolRoutingSettings
import io.github.stream29.kodex.app.settings.contract.UpdateProviderRequest
import io.github.stream29.kodex.app.settings.contract.UpsertApiKeyProviderRequest
import io.github.stream29.kodex.app.settings.contract.UsageResetState
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.openai.ModelCatalogRefreshOutcome
import io.github.stream29.kodex.openai.ModelCatalogRefreshResult
import io.github.stream29.kodex.openai.ModelCatalogSource
import io.github.stream29.kodex.openai.ModelCatalogStatus
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiSubscriptionPlan
import io.github.stream29.kodex.openai.ProviderModelOverrideRule
import io.github.stream29.kodex.openai.accountusage.CodexAccountUsageSnapshot
import io.github.stream29.kodex.openai.accountusage.CodexRateLimitResetCredit
import io.github.stream29.kodex.openai.accountusage.CodexRateLimitResetCredits
import io.github.stream29.kodex.openai.accountusage.CodexRateLimitResetOutcome
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.*
import kotlin.time.Instant

val providersSettingsViewModelTest by testSuite {
    test("ACP detail refresh follows the active route and Escape restores the originating row") {
        runTest {
            val source = FakeProvidersDataSource()
            val blockedRefresh = CompletableDeferred<Unit>()
            source.acpUsageRefresh = { client, _ ->
                if (client == "first") withContext(NonCancellable) {
                    blockedRefresh.await()
                    error("late response from first client")
                }
            }
            val profile = AcpClientConfig("first", "First", "env", command = "agy", updatedAt = Instant.fromEpochMilliseconds(0))
            source.acpClientsData += listOf(profile, profile.copy(id = "second"), profile.copy(id = "unsupported", command = "codex"))
            val vm = createProvidersSettingsViewModel(source, backgroundScope)
            try {
                vm.showPage()
                runCurrent()
                vm.openAcpClientDetail("first")
                assertEquals(ProvidersRoute.AcpClientDetail("first"), vm.state.value.route)
                runCurrent()
                assertEquals(listOf<Pair<String, Long?>>("first" to 60L), source.acpUsageRefreshes)
                vm.openAcpClientDetail("second")
                runCurrent()
                assertEquals(AcpAccountUsageState.Idle, vm.state.value.acpClientUsage)
                blockedRefresh.complete(Unit)
                runCurrent()
                assertEquals(AcpAccountUsageState.Idle, vm.state.value.acpClientUsage)
                vm.refreshAcpClientUsage("second")
                runCurrent()
                assertEquals(listOf("first" to 60L, "second" to 60L, "second" to null), source.acpUsageRefreshes)
                vm.openEditAcpClient("second")
                assertIs<ProvidersDialog.EditAcpClient>(vm.state.value.dialog)
                assertTrue(vm.handleEscape())
                assertEquals(ProvidersRoute.AcpClientDetail("second"), vm.state.value.route)
                assertTrue(vm.handleEscape())
                assertEquals("second", vm.state.value.returnFocusAcpClientId)
                assertNull(vm.state.value.acpClientUsage)
                assertFalse(vm.handleEscape())
                vm.openAcpClientDetail("unsupported")
                assertEquals(AcpAccountUsageState.Unavailable(AcpAccountUsageUnavailableReason.UnsupportedClient),
                    vm.state.value.acpClientUsage)
                source.acpClientsData.removeAll { it.id == "unsupported" }
                vm.refreshAcpClients()
                runCurrent()
                assertEquals(ProvidersRoute.Overview, vm.state.value.route)
                assertNull(vm.state.value.acpClientUsage)
            } finally {
                blockedRefresh.complete(Unit)
                vm.close()
            }
        }
    }

    test("adds Codex API provider, validates required fields, and enforces protocol capability bounds") {
        runTest {
            val ds = FakeProvidersDataSource()
            val vm = createProvidersSettingsViewModel(ds, this)
            try {
                vm.openAddApiKey(ProviderProtocol.CodexApi)
                val add = assertIs<ProvidersDialog.AddApiKey>(vm.state.value.dialog)
                assertEquals("", add.draft.baseUrl)
                // Missing label -> error
                vm.saveAddApiKey(add.token)
                assertNotNull((vm.state.value.dialog as ProvidersDialog.AddApiKey).error)

                vm.updateAddApiKeyDraft(add.token) {
                    it.copy(
                        label = "Code4AI Plus",
                        baseUrl = "https://code4ai.top/v1",
                        apiKey = "sk-secret",
                        // Attempting to add WebSearch on CodexApi must be stripped by protocol upper bound
                        capabilities = setOf(ProviderCapability.Llm, ProviderCapability.WebSearch, ProviderCapability.Image),
                        compactionKind = CompactionStrategyKind.LocalSummary,
                        summaryModel = "gpt-5.6-terra",
                        imageModel = "gpt-image-1.5",
                    )
                }
                val updatedDraft = (vm.state.value.dialog as ProvidersDialog.AddApiKey).draft
                assertEquals(setOf(ProviderCapability.Llm, ProviderCapability.Image), updatedDraft.capabilities)

                vm.saveAddApiKey(add.token)
                runCurrent()
                assertEquals(ProvidersDialog.Hidden, vm.state.value.dialog)
                val req = ds.upsertedApiKeys.single()
                assertEquals(ProviderProtocol.CodexApi, req.protocol)
                assertNull(req.id)
                assertNull(req.expectedGeneration)
                assertEquals("Code4AI Plus", req.label)
                assertEquals("https://code4ai.top/v1", req.baseUrl)
                assertEquals("sk-secret", req.apiKey)
                assertEquals(setOf(ProviderCapability.Llm, ProviderCapability.Image), req.capabilities)
                assertEquals(ProviderCompactionStrategy.LocalSummary(OpenAiModelId("gpt-5.6-terra")), req.compactionStrategy)
                assertEquals("gpt-image-1.5", req.imageModel)
            } finally {
                vm.close()
            }
        }
    }

    test("DeepSeek creation pins protocol, prefills the official URL and allows only supported settings") {
        runTest {
            val ds = FakeProvidersDataSource()
            val vm = createProvidersSettingsViewModel(ds, this)
            try {
                vm.openAddApiKey(ProviderProtocol.ChatGptOAuth)
                assertEquals(ProvidersDialog.Hidden, vm.state.value.dialog)
                vm.openAddApiKey(ProviderProtocol.CodexApi)
                val stale = assertIs<ProvidersDialog.AddApiKey>(vm.state.value.dialog)
                vm.openAddApiKey(ProviderProtocol.DeepSeekResponses)
                val add = assertIs<ProvidersDialog.AddApiKey>(vm.state.value.dialog)
                assertEquals("https://api.deepseek.com", add.draft.baseUrl)
                assertEquals(setOf(ProviderCapability.Llm), add.draft.capabilities)
                assertEquals(CompactionStrategyKind.LocalSummary, add.draft.compactionKind)
                vm.updateAddApiKeyDraft(stale.token) { it.copy(apiKey = "stale-key") }
                vm.updateAddApiKeyDraft(add.token) { it.copy(label = "DeepSeek") }
                vm.saveAddApiKey(add.token)
                assertNotNull(assertIs<ProvidersDialog.AddApiKey>(vm.state.value.dialog).error)
                vm.updateAddApiKeyDraft(add.token) { it.copy(baseUrl = " ", apiKey = "test-key") }
                vm.saveAddApiKey(add.token)
                assertNotNull(assertIs<ProvidersDialog.AddApiKey>(vm.state.value.dialog).error)
                vm.updateAddApiKeyDraft(add.token) {
                    it.copy(
                        protocol = ProviderProtocol.CodexApi,
                        baseUrl = " https://relay.example.test/v1 ",
                        capabilities = ProviderCapability.entries.toSet(),
                        imageModel = "unsupported",
                        compactionKind = CompactionStrategyKind.RemoteV2,
                        summaryModel = "deepseek-flash",
                    )
                }
                vm.saveAddApiKey(add.token)
                runCurrent()
                val request = ds.upsertedApiKeys.single()
                assertEquals(ProviderProtocol.DeepSeekResponses, request.protocol)
                assertEquals("https://relay.example.test/v1", request.baseUrl)
                assertEquals(setOf(ProviderCapability.Llm, ProviderCapability.WebSearch), request.capabilities)
                assertEquals(ProviderCompactionStrategy.LocalSummary(OpenAiModelId("deepseek-flash")), request.compactionStrategy)
                assertNull(request.imageModel)
                assertEquals(ProvidersDialog.Hidden, vm.state.value.dialog)
            } finally {
                vm.close()
            }
        }
    }

    test("DeepSeek details keep the key on blank edits, support key rotation and reject unsupported operations") {
        runTest {
            val ds = FakeProvidersDataSource()
            val provider = codexApiProvider("ds", "DeepSeek", generation = 7L).copy(
                protocol = ProviderProtocol.DeepSeekResponses,
                baseUrl = "https://api.deepseek.com",
                capabilities = setOf(ProviderCapability.Llm),
                compactionStrategy = ProviderCompactionStrategy.LocalSummary(),
                imageModel = null,
            )
            ds.providerCatalogs.value = listOf(ProviderCatalogEntry(provider, emptyList(), catalogStatus(0)))
            val vm = createProvidersSettingsViewModel(ds, this)
            try {
                vm.openProviderDetail(provider.id)
                vm.toggleProviderCapability(provider.id, ProviderCapability.Image, true)
                vm.setProviderCompactionKind(provider.id, CompactionStrategyKind.RemoteV2)
                vm.openEditImageModel(provider.id)
                vm.setImageProvider(provider.id)
                vm.setWebSearchProvider(provider.id)
                runCurrent()
                assertEquals(ProvidersDialog.Hidden, vm.state.value.dialog)
                assertTrue(ds.toolRoutingWrites.isEmpty())
                assertTrue(ds.updatedProviders.isEmpty())
                assertTrue(ds.usageRefreshes.isEmpty())
                vm.testProviderConnection(provider.id)
                runCurrent()
                assertIs<ProviderConnectionTestState.Completed>(vm.state.value.testStates[provider.id])
                vm.openEditConnection(provider.id)
                val edit = assertIs<ProvidersDialog.EditConnection>(vm.state.value.dialog)
                assertEquals("", edit.draft.apiKey)
                vm.updateConnectionDraft(edit.token) {
                    it.copy(protocol = ProviderProtocol.ChatGptOAuth, baseUrl = "https://relay.example.test", apiKey = " ")
                }
                vm.saveConnectionDraft(edit.token)
                runCurrent()
                val patch = ds.updatedProviders.single()
                assertEquals(7L, patch.expectedGeneration)
                assertEquals("https://relay.example.test", patch.baseUrl)
                assertNull(patch.apiKey)
                assertNull(vm.state.value.testStates[provider.id])
                vm.openEditConnection(provider.id)
                val rotate = assertIs<ProvidersDialog.EditConnection>(vm.state.value.dialog)
                vm.updateConnectionDraft(rotate.token) { it.copy(apiKey = " replacement ") }
                vm.saveConnectionDraft(rotate.token)
                runCurrent()
                assertEquals(8L, ds.updatedProviders.last().expectedGeneration)
                assertEquals("replacement", ds.updatedProviders.last().apiKey)
                vm.setProviderCompactionKind(provider.id, CompactionStrategyKind.Disabled)
                runCurrent()
                assertEquals(ProviderCompactionStrategy.Disabled, ds.updatedProviders.last().compactionStrategy)
                vm.toggleProviderCapability(provider.id, ProviderCapability.WebSearch, true)
                runCurrent()
                assertEquals(provider.id, vm.state.value.webSearchProviders.single().id)
                vm.setWebSearchProvider(provider.id)
                runCurrent()
                assertEquals(provider.id, ds.toolRoutingWrites.single().second.webSearchProviderId)
            } finally {
                vm.close()
            }
        }
    }

    test("dual-axis route and dialog state, layered Esc, OAuth relogin route preservation, and usage reset") {
        runTest {
            val ds = FakeProvidersDataSource()
            val oauth = oauthProvider("p-oauth", "Personal Plus", generation = 2L)
            val relay = codexApiProvider("p-relay", "Relay", generation = 1L)
            ds.providerCatalogs.value = listOf(
                ProviderCatalogEntry(oauth, listOf(ModelInfo(OpenAiModelId("gpt-5.4"), "GPT 5.4")), catalogStatus(1)),
                ProviderCatalogEntry(relay, listOf(ModelInfo(OpenAiModelId("gpt-5.6-sol"), "GPT 5.6 Sol")), catalogStatus(1)),
            )
            val vm = createProvidersSettingsViewModel(ds, this)
            try {
                // On Overview with no dialog -> handleEscape returns false (caller closes Settings)
                assertEquals(ProvidersRoute.Overview, vm.state.value.route)
                assertFalse(vm.handleEscape())

                // Drill into OAuth ProviderDetail -> observes usage + refreshes once
                vm.openProviderDetail(oauth.id)
                runCurrent()
                assertEquals(ProvidersRoute.ProviderDetail(oauth.id), vm.state.value.route)
                assertEquals(listOf(oauth.id), ds.usageRefreshes)
                assertIs<SettingsAccountUsageState.Available>(vm.state.value.detailUsage)

                // Re-login preserves ProviderDetail route
                vm.requestReloginProvider(oauth.id)
                assertEquals(ProvidersRoute.ProviderDetail(oauth.id), vm.state.value.route)
                assertEquals<List<OpenAiOAuthTarget>>(listOf(OpenAiOAuthTarget.Relogin(oauth.id)), ds.loginTargets)

                // Open usage reset modal -> Esc layer 1 closes usage reset only
                vm.requestProviderUsageReset(oauth.id)
                val resetVm = assertNotNull(vm.usageReset.value)
                assertIs<UsageResetState.Choosing>(resetVm.state.value)
                assertTrue(vm.handleEscape())
                assertNull(vm.usageReset.value)
                assertEquals(ProvidersRoute.ProviderDetail(oauth.id), vm.state.value.route)

                // Consume usage reset credit end-to-end
                vm.requestProviderUsageReset(oauth.id)
                val resetVm2 = assertNotNull(vm.usageReset.value)
                resetVm2.select("credit-1")
                val confirming = assertIs<UsageResetState.Confirming>(resetVm2.state.value)
                resetVm2.confirm(confirming)
                runCurrent()
                assertEquals(listOf(oauth.id to "credit-1"), ds.consumedResets)
                vm.dismissUsageReset()

                // Open EditConnection modal -> Esc layer 2 closes dialog only (stays on ProviderDetail)
                vm.openEditConnection(oauth.id)
                assertIs<ProvidersDialog.EditConnection>(vm.state.value.dialog)
                assertTrue(vm.handleEscape())
                assertEquals(ProvidersDialog.Hidden, vm.state.value.dialog)
                assertEquals(ProvidersRoute.ProviderDetail(oauth.id), vm.state.value.route)

                // Esc layer 3 returns from ProviderDetail to Overview with originating row focus target
                assertTrue(vm.handleEscape())
                assertEquals(ProvidersRoute.Overview, vm.state.value.route)
                assertEquals(oauth.id, vm.state.value.returnFocusProviderId)

                // Esc layer 4 on Overview returns false
                assertFalse(vm.handleEscape())

                // OAuth create new forwards CreateNew target
                vm.requestAddChatGptOAuth("Work")
                assertEquals(
                    listOf(OpenAiOAuthTarget.Relogin(oauth.id), OpenAiOAuthTarget.CreateNew("Work")),
                    ds.loginTargets,
                )
            } finally {
                vm.close()
            }
        }
    }

    test("capability bounds, instant CAS compaction with remembered summary model, connection edit clears test/refresh states") {
        runTest {
            val ds = FakeProvidersDataSource()
            val relay = codexApiProvider(
                id = "p-relay",
                label = "Relay",
                capabilities = setOf(ProviderCapability.Llm),
                generation = 5L,
            )
            ds.providerCatalogs.value = listOf(
                ProviderCatalogEntry(
                    provider = relay,
                    baseModels = listOf(
                        ModelInfo(OpenAiModelId("gpt-5.4"), "GPT 5.4", contextWindow = 272_000L),
                        ModelInfo(OpenAiModelId("gpt-5.4-mini"), "GPT 5.4 Mini", contextWindow = 272_000L),
                    ),
                    catalogStatus = catalogStatus(2),
                ),
            )
            val vm = createProvidersSettingsViewModel(ds, this)
            try {
                vm.openProviderDetail(relay.id)
                runCurrent()

                // CodexApi rejects WebSearch toggle
                vm.toggleProviderCapability(relay.id, ProviderCapability.WebSearch, true)
                assertNotNull(vm.state.value.detailError)
                assertTrue(ds.updatedProviders.isEmpty())

                // Cannot disable last capability
                vm.toggleProviderCapability(relay.id, ProviderCapability.Llm, false)
                assertNotNull(vm.state.value.detailError)
                assertTrue(ds.updatedProviders.isEmpty())

                // Enable Image -> sends expectedGeneration = 5, increments to 6
                vm.toggleProviderCapability(relay.id, ProviderCapability.Image, true)
                runCurrent()
                assertEquals(5L, ds.updatedProviders.last().expectedGeneration)
                assertEquals(setOf(ProviderCapability.Llm, ProviderCapability.Image), ds.updatedProviders.last().capabilities)

                // Update and clear Image model via whole-value ProviderImageModelPatch
                vm.openEditImageModel(relay.id)
                val imgDlg = assertIs<ProvidersDialog.EditImageModel>(vm.state.value.dialog)
                vm.updateImageModelDraft(imgDlg.token, "  ")
                vm.saveImageModel(imgDlg.token)
                runCurrent()
                assertEquals(ProviderImageModelPatch(null), ds.updatedProviders.last().imageModel)
                assertNull(vm.state.value.activeDetailProvider?.imageModel)

                // Select summary model, switch to RemoteV2, switch back to LocalSummary -> preserves summary model!
                vm.setProviderSummaryModel(relay.id, OpenAiModelId("gpt-5.4-mini"))
                runCurrent()
                assertEquals(
                    ProviderCompactionStrategy.LocalSummary(OpenAiModelId("gpt-5.4-mini")),
                    vm.state.value.activeDetailProvider?.compactionStrategy,
                )
                vm.setProviderCompactionKind(relay.id, CompactionStrategyKind.RemoteV2)
                runCurrent()
                assertEquals(ProviderCompactionStrategy.RemoteV2, vm.state.value.activeDetailProvider?.compactionStrategy)
                vm.setProviderCompactionKind(relay.id, CompactionStrategyKind.LocalSummary)
                runCurrent()
                assertEquals(
                    ProviderCompactionStrategy.LocalSummary(OpenAiModelId("gpt-5.4-mini")),
                    vm.state.value.activeDetailProvider?.compactionStrategy,
                )

                // Test connection & refresh catalog populate maps
                vm.testProviderConnection(relay.id)
                vm.refreshProviderModels(relay.id)
                runCurrent()
                assertIs<ProviderConnectionTestState.Completed>(vm.state.value.testStates[relay.id])
                assertEquals(ModelCatalogRefreshOutcome.Succeeded, vm.state.value.catalogRefreshStates[relay.id]?.lastOutcome)

                // Editing connection clears testStates and catalogRefreshStates immediately on save
                vm.openEditConnection(relay.id)
                val connDlg = assertIs<ProvidersDialog.EditConnection>(vm.state.value.dialog)
                vm.updateConnectionDraft(connDlg.token) {
                    it.copy(label = "Relay Updated", baseUrl = "https://new-relay.example/v1", apiKey = "sk-rotated")
                }
                vm.saveConnectionDraft(connDlg.token)
                runCurrent()
                assertEquals(ProvidersDialog.Hidden, vm.state.value.dialog)
                assertNull(vm.state.value.testStates[relay.id])
                assertNull(vm.state.value.catalogRefreshStates[relay.id])
                assertEquals("Relay Updated", vm.state.value.activeDetailProvider?.label)

                // Disabling LLM leaves Image-only provider (L2 hides Compaction & Models when Llm not in capabilities)
                vm.toggleProviderCapability(relay.id, ProviderCapability.Llm, false)
                runCurrent()
                assertEquals(setOf(ProviderCapability.Image), vm.state.value.activeDetailProvider?.capabilities)
            } finally {
                vm.close()
            }
        }
    }

    test("extra models and override rules CRUD, move up/down, validation, and CAS conflict retains draft with reload") {
        runTest {
            val ds = FakeProvidersDataSource()
            val oauth = oauthProvider("p-oauth", "Personal Plus", generation = 10L)
            ds.providerCatalogs.value = listOf(
                ProviderCatalogEntry(
                    provider = oauth,
                    baseModels = listOf(
                        ModelInfo(OpenAiModelId("gpt-5.4"), "GPT 5.4", contextWindow = 272_000L),
                        ModelInfo(OpenAiModelId("gpt-5.4-mini"), "GPT 5.4 Mini", contextWindow = 272_000L),
                    ),
                    catalogStatus = catalogStatus(2),
                ),
            )
            val vm = createProvidersSettingsViewModel(ds, this)
            try {
                vm.openProviderDetail(oauth.id)
                runCurrent()

                // Extra model ID: rejects wildcard '*', accepts exact slug on OAuth too
                vm.openAddExtraModel(oauth.id)
                val extraDlg = assertIs<ProvidersDialog.AddExtraModel>(vm.state.value.dialog)
                vm.updateAddExtraModelDraft(extraDlg.token, "gpt-5*")
                vm.saveAddExtraModel(extraDlg.token)
                assertNotNull((vm.state.value.dialog as ProvidersDialog.AddExtraModel).error)

                vm.updateAddExtraModelDraft(extraDlg.token, "my-custom-model")
                vm.saveAddExtraModel(extraDlg.token)
                runCurrent()
                assertEquals(ProvidersDialog.Hidden, vm.state.value.dialog)
                assertEquals(listOf(OpenAiModelId("my-custom-model")), vm.state.value.activeDetailProvider?.extraModelIds)

                // Add rule #1 with decimal k suffix
                vm.openAddRule(oauth.id)
                val r1Dlg = assertIs<ProvidersDialog.EditRule>(vm.state.value.dialog)
                // Empty rule fields rejected
                vm.updateRuleDraft(r1Dlg.token) { it.copy(pattern = "gpt-5*") }
                vm.saveRuleDraft(r1Dlg.token)
                assertNotNull((vm.state.value.dialog as ProvidersDialog.EditRule).error)

                vm.updateRuleDraft(r1Dlg.token) {
                    it.copy(pattern = "gpt-5*", contextWindowText = "256k", usablePercentText = "95", autoCompactionLimitText = "200k")
                }
                vm.saveRuleDraft(r1Dlg.token)
                runCurrent()
                assertEquals(ProvidersDialog.Hidden, vm.state.value.dialog)

                // Add rule #2
                vm.openAddRule(oauth.id)
                val r2Dlg = assertIs<ProvidersDialog.EditRule>(vm.state.value.dialog)
                // Duplicate pattern rejected
                vm.updateRuleDraft(r2Dlg.token) { it.copy(pattern = "gpt-5*", contextWindowText = "300k") }
                vm.saveRuleDraft(r2Dlg.token)
                assertNotNull((vm.state.value.dialog as ProvidersDialog.EditRule).error)

                vm.updateRuleDraft(r2Dlg.token) { it.copy(pattern = "gpt-5.4", contextWindowText = "1m") }
                vm.saveRuleDraft(r2Dlg.token)
                runCurrent()
                assertEquals(
                    listOf(
                        ProviderModelOverrideRule("gpt-5*", contextWindow = 256_000L, effectiveContextWindowPercent = 95L, autoCompactionTokenLimit = 200_000L),
                        ProviderModelOverrideRule("gpt-5.4", contextWindow = 1_000_000L),
                    ),
                    vm.state.value.activeDetailProvider?.modelOverrides,
                )

                // Move rule #2 up to #1 inside EditRule dialog
                vm.openEditRule(oauth.id, 1)
                val editR2 = assertIs<ProvidersDialog.EditRule>(vm.state.value.dialog)
                vm.moveRuleInDialog(editR2.token, -1)
                runCurrent()
                val afterMove = assertIs<ProvidersDialog.EditRule>(vm.state.value.dialog)
                assertEquals(0, afterMove.ruleIndex)
                assertEquals(
                    listOf("gpt-5.4", "gpt-5*"),
                    vm.state.value.activeDetailProvider?.modelOverrides?.map { it.pattern },
                )

                // Simulate external edit bumping generation -> CAS conflict keeps draft open with "Changed elsewhere, reload"
                ds.bumpGeneration(oauth.id)
                runCurrent()
                vm.updateRuleDraft(afterMove.token) { it.copy(contextWindowText = "512k") }
                vm.saveRuleDraft(afterMove.token)
                runCurrent()
                val conflicted = assertIs<ProvidersDialog.EditRule>(vm.state.value.dialog)
                assertTrue(conflicted.generationConflict)
                assertEquals(ProviderGenerationConflictMessage, conflicted.error)
                assertEquals("512k", conflicted.draft.contextWindowText)

                // Reload refreshes generation & clears conflict; Remove deletes rule atomically
                vm.reloadDialog(conflicted.token)
                val reloaded = assertIs<ProvidersDialog.EditRule>(vm.state.value.dialog)
                assertFalse(reloaded.generationConflict)
                assertNull(reloaded.error)
                assertEquals(vm.state.value.activeDetailProvider?.generation, reloaded.expectedGeneration)

                vm.removeRuleInDialog(reloaded.token)
                runCurrent()
                assertEquals(ProvidersDialog.Hidden, vm.state.value.dialog)
                assertEquals(listOf("gpt-5*"), vm.state.value.activeDetailProvider?.modelOverrides?.map { it.pattern })

                // Remove extra model inline
                vm.removeExtraModelId(oauth.id, OpenAiModelId("my-custom-model"))
                runCurrent()
                assertTrue(vm.state.value.activeDetailProvider?.extraModelIds.orEmpty().isEmpty())
            } finally {
                vm.close()
            }
        }
    }

    test("remote provider deletion automatically returns ProviderDetail to Overview and clears transient state") {
        runTest {
            val ds = FakeProvidersDataSource()
            val relay = codexApiProvider("p-relay", "Relay")
            ds.providerCatalogs.value = listOf(ProviderCatalogEntry(relay, emptyList(), catalogStatus(0)))
            val vm = createProvidersSettingsViewModel(ds, this)
            try {
                vm.openProviderDetail(relay.id)
                vm.testProviderConnection(relay.id)
                runCurrent()
                assertIs<ProviderConnectionTestState.Completed>(vm.state.value.testStates[relay.id])
                vm.openEditConnection(relay.id)
                assertIs<ProvidersDialog.EditConnection>(vm.state.value.dialog)

                // Deleted elsewhere
                ds.providerCatalogs.value = emptyList()
                runCurrent()
                assertEquals(ProvidersRoute.Overview, vm.state.value.route)
                assertEquals(ProvidersDialog.Hidden, vm.state.value.dialog)
                assertTrue(vm.state.value.testStates.isEmpty())
                assertTrue(vm.state.value.catalogRefreshStates.isEmpty())
            } finally {
                vm.close()
            }
        }
    }

    test("unified EditAcpClient dialog supports list, online sync, probe options, edit, and delete") {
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

                // Environment goes offline -> online badge syncs
                ds.environments.value = listOf(env("env-1", "thinkpad-ubuntu", EnvironmentStatus.Offline))
                runCurrent()
                assertFalse(vm.state.value.acpClients.single().online)

                // Open unified EditAcpClient dialog & probe options (preserving unsaved draft edits!)
                ds.environments.value = listOf(env("env-1", "thinkpad-ubuntu", EnvironmentStatus.Online))
                runCurrent()
                vm.openEditAcpClient("acp-1")
                val edit = assertIs<ProvidersDialog.EditAcpClient>(vm.state.value.dialog)
                vm.updateAcpClientDraft(edit.token) { it.copy(name = "agy-edited") }
                vm.probeAcpClientOptions("acp-1")
                runCurrent()
                val afterProbe = assertIs<ProvidersDialog.EditAcpClient>(vm.state.value.dialog)
                assertEquals("agy-edited", afterProbe.draft.name)
                assertEquals(1, afterProbe.draft.cachedConfigOptions.size)
                assertEquals(1, vm.state.value.acpClients.single().cachedConfigOptions.size)

                // Probe failure preserves full cause chain without clearing cached options
                ds.probeFailure = IllegalStateException("ACP command exited with status 127", IllegalArgumentException("/opt/acp is missing"))
                vm.probeAcpClientOptions("acp-1")
                runCurrent()
                val failed = assertIs<ProvidersDialog.EditAcpClient>(vm.state.value.dialog)
                val diagnostic = assertNotNull(failed.probeError)
                assertContains(diagnostic, "ACP command exited with status 127")
                assertContains(diagnostic, "/opt/acp is missing")
                assertFalse(failed.probing)

                // Add new ACP client
                vm.openAddAcpClient()
                val add = assertIs<ProvidersDialog.EditAcpClient>(vm.state.value.dialog)
                vm.updateAcpClientDraft(add.token) {
                    it.copy(name = "claude-code", environmentId = "env-1", command = "claude-code-acp", argsText = "--stdio")
                }
                vm.saveAcpClientDraft(add.token)
                runCurrent()
                assertEquals(2, vm.state.value.acpClients.size)
                assertEquals(ProvidersDialog.Hidden, vm.state.value.dialog)

                // Delete ACP client with confirmation
                vm.requestDeleteAcpClient("acp-1")
                val del = assertIs<ProvidersDialog.DeleteAcpClient>(vm.state.value.dialog)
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
                assertNull(ds.toolRouting.value.webSearchProviderId)
                assertEquals(relay.id, ds.toolRouting.value.imageProviderId)
            } finally {
                vm.close()
            }
        }
    }

    test("lossless ACP args codec round-trips complex arguments, preserves untrimmed command, and pins existing client environment") {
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

        runTest {
            val ds = FakeProvidersDataSource()
            ds.environments.value = listOf(
                env("env-1", "Env One", EnvironmentStatus.Online),
                env("env-2", "Env Two", EnvironmentStatus.Online),
            )
            val cached = listOf(
                AcpConfigOption("model", "Model", currentValue = "m1", options = listOf(AcpConfigChoice("m1", "M1"))),
            )
            val originalCommand = "  /opt/my cli/agy  "
            val originalArgs = listOf("--path", "a b", "")
            ds.acpClientsData += AcpClientConfig(
                id = "acp-complex",
                name = "Complex",
                environmentId = "env-1",
                environmentName = "Env One",
                command = originalCommand,
                args = originalArgs,
                defaults = mapOf("model" to "m1"),
                cachedConfigOptions = cached,
                online = true,
                updatedAt = Instant.fromEpochMilliseconds(0L),
            )
            val vm = createProvidersSettingsViewModel(ds, this)
            try {
                vm.showPage()
                runCurrent()
                vm.openEditAcpClient("acp-complex")
                val edit = assertIs<ProvidersDialog.EditAcpClient>(vm.state.value.dialog)
                assertFalse(edit.draft.isNew)
                assertEquals(originalCommand, edit.draft.command)
                assertEquals(originalArgs, edit.draft.parsedArgs)
                assertEquals(cached, edit.draft.visibleCachedConfigOptions(ds.acpClientsData.single()))

                // Attempt to mutate clientId / environmentId on an existing client must be ignored by ViewModel.
                vm.updateAcpClientDraft(edit.token) {
                    it.copy(clientId = "hijacked", environmentId = "env-2", name = "Complex Renamed")
                }
                val afterRenameDraft = assertIs<ProvidersDialog.EditAcpClient>(vm.state.value.dialog).draft
                assertEquals("acp-complex", afterRenameDraft.clientId)
                assertEquals("env-1", afterRenameDraft.environmentId)
                assertFalse(afterRenameDraft.hasUnsavedLaunchChanges(ds.acpClientsData.single()))

                // Save rename-only: untrimmed command, complex args, and cached options remain intact.
                vm.saveAcpClientDraft(edit.token)
                runCurrent()
                assertEquals(ProvidersDialog.Hidden, vm.state.value.dialog)
                val saved = vm.state.value.acpClients.single()
                assertEquals("Complex Renamed", saved.name)
                assertEquals("env-1", saved.environmentId)
                assertEquals(originalCommand, saved.command)
                assertEquals(originalArgs, saved.args)
                assertEquals(cached, saved.cachedConfigOptions)
            } finally {
                vm.close()
            }
        }
    }

    test("unsaved ACP launch edits hide old probed options, disable probe, keep defaults, restore on revert, and preserve draft on save conflict") {
        runTest {
            val ds = FakeProvidersDataSource()
            ds.environments.value = listOf(env("env-1", "Env One", EnvironmentStatus.Online))
            val cached = listOf(
                AcpConfigOption("model", "Model", currentValue = "m1", options = listOf(AcpConfigChoice("m1", "M1"))),
            )
            ds.acpClientsData += AcpClientConfig(
                id = "acp-1",
                name = "AGY",
                environmentId = "env-1",
                environmentName = "Env One",
                command = "agy",
                args = listOf("acp"),
                defaults = mapOf("model" to "m1"),
                cachedConfigOptions = cached,
                online = true,
                updatedAt = Instant.fromEpochMilliseconds(0L),
            )
            var probeCalls = 0
            ds.probeAcpClientHook = { id ->
                probeCalls++
                ds.defaultProbeAcpClientConfigOptions(id)
            }
            val vm = createProvidersSettingsViewModel(ds, this)
            try {
                vm.showPage()
                runCurrent()
                vm.openEditAcpClient("acp-1")
                val edit = assertIs<ProvidersDialog.EditAcpClient>(vm.state.value.dialog)
                val savedBefore = vm.state.value.acpClients.single()
                assertFalse(edit.draft.hasUnsavedLaunchChanges(savedBefore))
                assertEquals(cached, edit.draft.visibleCachedConfigOptions(savedBefore))

                // Modify args in draft -> unsaved launch change hides stale probed options, keeps manual defaults, blocks probe.
                vm.updateAcpClientDraft(edit.token) { it.copy(argsText = "acp --beta") }
                val dirty = assertIs<ProvidersDialog.EditAcpClient>(vm.state.value.dialog)
                assertTrue(dirty.draft.hasUnsavedLaunchChanges(savedBefore))
                assertTrue(dirty.draft.visibleCachedConfigOptions(savedBefore).isEmpty())
                assertEquals(mapOf("model" to "m1"), dirty.draft.defaults)
                vm.probeAcpClientOptions("acp-1")
                runCurrent()
                assertEquals(0, probeCalls)
                assertFalse(assertIs<ProvidersDialog.EditAcpClient>(vm.state.value.dialog).probing)

                // Revert args back -> cached options become visible again.
                vm.updateAcpClientDraft(edit.token) { it.copy(argsText = "acp") }
                val reverted = assertIs<ProvidersDialog.EditAcpClient>(vm.state.value.dialog)
                assertFalse(reverted.draft.hasUnsavedLaunchChanges(savedBefore))
                assertEquals(cached, reverted.draft.visibleCachedConfigOptions(savedBefore))

                // Invalid JSON args -> validation error prevents save and keeps draft open.
                vm.updateAcpClientDraft(edit.token) { it.copy(argsText = "[broken") }
                vm.saveAcpClientDraft(edit.token)
                runCurrent()
                val invalidDlg = assertIs<ProvidersDialog.EditAcpClient>(vm.state.value.dialog)
                assertNotNull(invalidDlg.error)
                assertEquals("[broken", invalidDlg.draft.argsText)

                // Server failure during save keeps draft edits and surfaces diagnostic.
                vm.updateAcpClientDraft(edit.token) { it.copy(argsText = "acp --beta") }
                ds.upsertAcpClientHook = { _, _, _, _, _, _ ->
                    throw BusinessCallException(
                        BusinessCallFailure.Reported(
                            BusinessError(
                                BusinessErrorCode.ACP_CLIENT_CONFIG_CONFLICT,
                                "req-conflict",
                                BusinessEffect.NotApplied,
                                details = buildJsonObject { put("message", "Changing the environment is rejected.") },
                            ),
                        ),
                        "upsertAcpClientConfig",
                    )
                }
                vm.saveAcpClientDraft(edit.token)
                runCurrent()
                val conflictDlg = assertIs<ProvidersDialog.EditAcpClient>(vm.state.value.dialog)
                assertFalse(conflictDlg.saving)
                assertContains(assertNotNull(conflictDlg.error), "Changing the environment is rejected.")
                assertEquals("acp --beta", conflictDlg.draft.argsText)

                // Clear injected failure -> save succeeds, clears stale cache, and reopen allows probing new launch key.
                ds.upsertAcpClientHook = null
                vm.saveAcpClientDraft(edit.token)
                runCurrent()
                assertEquals(ProvidersDialog.Hidden, vm.state.value.dialog)
                val updated = vm.state.value.acpClients.single()
                assertEquals(listOf("acp", "--beta"), updated.args)
                assertTrue(updated.cachedConfigOptions.isEmpty())

                vm.openEditAcpClient("acp-1")
                val reopened = assertIs<ProvidersDialog.EditAcpClient>(vm.state.value.dialog)
                assertEquals("acp --beta", reopened.draft.argsText)
                assertFalse(reopened.draft.hasUnsavedLaunchChanges(updated))
                vm.probeAcpClientOptions("acp-1")
                runCurrent()
                assertEquals(1, probeCalls)
                assertEquals(1, vm.state.value.acpClients.single().cachedConfigOptions.size)

                // Referenced client delete failure keeps DeleteAcpClient dialog open with conflict diagnostic.
                ds.referencedAcpClientIds += "acp-1"
                vm.requestDeleteAcpClient("acp-1")
                val delDlg = assertIs<ProvidersDialog.DeleteAcpClient>(vm.state.value.dialog)
                vm.confirmDeleteAcpClient(delDlg.token)
                runCurrent()
                val failedDel = assertIs<ProvidersDialog.DeleteAcpClient>(vm.state.value.dialog)
                assertFalse(failedDel.deleting)
                assertContains(assertNotNull(failedDel.error), "referenced")
                assertEquals(1, vm.state.value.acpClients.size)
            } finally {
                vm.close()
            }
        }
    }

    test("epoch fencing discards late ACP probes and refreshes, detail K-change restarts usage without rename churn, and G116 EOF avoids spin") {
        runTest {
            val ds = FakeProvidersDataSource()
            ds.environments.value = listOf(env("env-1", "Env One", EnvironmentStatus.Online))
            ds.acpClientsData += AcpClientConfig(
                id = "acp-1",
                name = "AGY",
                environmentId = "env-1",
                environmentName = "Env One",
                command = "agy",
                args = listOf("acp"),
                online = true,
                updatedAt = Instant.fromEpochMilliseconds(0L),
            )
            var usageObserveCalls = 0
            val usageStreams = mutableListOf<MutableStateFlow<AcpAccountUsageState>>()
            var emitImmediateEof = false
            ds.observeAcpUsageHook = { _ ->
                usageObserveCalls++
                if (emitImmediateEof) {
                    flow { emit(AcpAccountUsageState.Idle) }
                } else {
                    MutableStateFlow<AcpAccountUsageState>(AcpAccountUsageState.Idle).also { usageStreams += it }
                }
            }
            val vm = createProvidersSettingsViewModel(ds, backgroundScope)
            try {
                vm.showPage()
                runCurrent()
                vm.openAcpClientDetail("acp-1")
                runCurrent()
                assertEquals(1, usageObserveCalls)
                assertEquals(listOf<Pair<String, Long?>>("acp-1" to 60L), ds.acpUsageRefreshes)

                // 1) Rename-only edit does NOT restart usage observation or re-probe usage.
                vm.openEditAcpClient("acp-1")
                val renameDlg = assertIs<ProvidersDialog.EditAcpClient>(vm.state.value.dialog)
                vm.updateAcpClientDraft(renameDlg.token) { it.copy(name = "AGY Renamed") }
                vm.saveAcpClientDraft(renameDlg.token)
                runCurrent()
                assertEquals(1, usageObserveCalls)
                assertEquals(1, ds.acpUsageRefreshes.size)

                // 2) Launch-key edit on detail restarts usage observation cleanly.
                vm.openEditAcpClient("acp-1")
                val editKDlg = assertIs<ProvidersDialog.EditAcpClient>(vm.state.value.dialog)
                vm.updateAcpClientDraft(editKDlg.token) { it.copy(argsText = "acp --v2") }
                vm.saveAcpClientDraft(editKDlg.token)
                runCurrent()
                assertEquals(2, usageObserveCalls)
                assertEquals(2, ds.acpUsageRefreshes.size)

                // 3) Late probe from K_v2 resolving AFTER edit to K_v3 does not pollute K_v3 cache.
                val slowProbe = CompletableDeferred<AcpClientConfig>()
                ds.probeAcpClientHook = { slowProbe.await() }
                vm.probeAcpClientOptions("acp-1")
                runCurrent()
                assertTrue(vm.state.value.acpClientProbing)
                vm.openEditAcpClient("acp-1")
                val editV3 = assertIs<ProvidersDialog.EditAcpClient>(vm.state.value.dialog)
                vm.updateAcpClientDraft(editV3.token) { it.copy(argsText = "acp --v3") }
                vm.saveAcpClientDraft(editV3.token)
                runCurrent()
                slowProbe.complete(
                    ds.acpClientsData.single().copy(
                        args = listOf("acp", "--v2"),
                        cachedConfigOptions = listOf(AcpConfigOption("model", "Model", currentValue = "stale")),
                    ),
                )
                runCurrent()
                assertTrue(vm.state.value.acpClients.single().cachedConfigOptions.isEmpty())

                // 4) G116 EOF with unchanged launch key retries at most once (anti-spin guard).
                ds.probeAcpClientHook = null
                emitImmediateEof = true
                val beforeEofCalls = usageObserveCalls
                vm.navigateToOverview()
                vm.openAcpClientDetail("acp-1")
                runCurrent()
                // Initial observation -> immediate EOF -> 1 retry -> immediate EOF -> stops (total 2 calls).
                assertEquals(beforeEofCalls + 2, usageObserveCalls)

                // 5) Late list refresh resolving AFTER delete does not resurrect deleted client.
                emitImmediateEof = false
                vm.navigateToOverview()
                val staleList = CompletableDeferred<List<AcpClientConfig>>()
                val staleSnapshot = ds.acpClientsData.toList()
                ds.listAcpClientsHook = { staleList.await() }
                vm.refreshAcpClients()
                runCurrent()
                vm.requestDeleteAcpClient("acp-1")
                val delDlg = assertIs<ProvidersDialog.DeleteAcpClient>(vm.state.value.dialog)
                vm.confirmDeleteAcpClient(delDlg.token)
                runCurrent()
                assertTrue(vm.state.value.acpClients.isEmpty())
                staleList.complete(staleSnapshot)
                runCurrent()
                assertTrue(vm.state.value.acpClients.isEmpty())
            } finally {
                vm.close()
            }
        }
    }
}

private fun catalogStatus(count: Int) = ModelCatalogStatus(ModelCatalogSource.Remote, count)

private fun oauthProvider(
    id: String,
    label: String,
    generation: Long = 0L,
) = ProviderSummary(
    id = id,
    label = label,
    protocol = ProviderProtocol.ChatGptOAuth,
    capabilities = setOf(ProviderCapability.Llm, ProviderCapability.WebSearch, ProviderCapability.Image),
    compactionStrategy = ProviderCompactionStrategy.RemoteV2,
    email = "user@example.com",
    planType = OpenAiSubscriptionPlan.Plus,
    health = ProviderHealth.Active,
    generation = generation,
    updatedAt = Instant.fromEpochMilliseconds(0L),
)

private fun codexApiProvider(
    id: String,
    label: String,
    capabilities: Set<ProviderCapability> = setOf(ProviderCapability.Llm),
    generation: Long = 0L,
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
    generation = generation,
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
    val operationFailure = MutableStateFlow(false)

    val loginTargets = mutableListOf<OpenAiOAuthTarget>()
    val upsertedApiKeys = mutableListOf<UpsertApiKeyProviderRequest>()
    val updatedProviders = mutableListOf<UpdateProviderRequest>()
    val deletedProviders = mutableListOf<String>()
    val usageRefreshes = mutableListOf<String>()
    val consumedResets = mutableListOf<Pair<String, String>>()
    val acpClientsData = mutableListOf<AcpClientConfig>()
    val referencedAcpClientIds = mutableSetOf<String>()
    val deletedAcpClients = mutableListOf<String>()
    val acpUsageRefreshes = mutableListOf<Pair<String, Long?>>()
    var acpUsageRefresh: suspend (String, Long?) -> Unit = { _, _ -> }
    var observeAcpUsageHook: ((String) -> Flow<AcpAccountUsageState>)? = null
    var listAcpClientsHook: (suspend () -> List<AcpClientConfig>)? = null
    var upsertAcpClientHook: (suspend (String?, String, String, String, List<String>, Map<String, String>) -> AcpClientConfig)? = null
    var probeAcpClientHook: (suspend (String) -> AcpClientConfig)? = null
    private val acpUsage = mutableMapOf<String, MutableStateFlow<AcpAccountUsageState>>()

    override fun observeAcpClientAccountUsage(clientId: String): Flow<AcpAccountUsageState> =
        observeAcpUsageHook?.invoke(clientId) ?: acpUsage.getOrPut(clientId) {
            MutableStateFlow(if (acpClientsData.firstOrNull { it.id == clientId }?.command == "agy") {
                AcpAccountUsageState.Idle
            } else {
                AcpAccountUsageState.Unavailable(AcpAccountUsageUnavailableReason.UnsupportedClient)
            })
        }

    override suspend fun refreshAcpClientAccountUsage(clientId: String, maxAgeSeconds: Long?) {
        acpUsageRefreshes += clientId to maxAgeSeconds
        acpUsageRefresh(clientId, maxAgeSeconds)
    }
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

    fun bumpGeneration(providerId: String) {
        providerCatalogs.value = providerCatalogs.value.map { entry ->
            if (entry.provider.id == providerId) {
                entry.copy(provider = entry.provider.copy(generation = entry.provider.generation + 1L))
            } else {
                entry
            }
        }
    }

    override fun openChatGptOAuthLogin(target: OpenAiOAuthTarget) {
        loginTargets += target
    }

    override suspend fun upsertApiKeyProvider(request: UpsertApiKeyProviderRequest): ProviderSummary {
        upsertedApiKeys += request
        val summary = ProviderSummary(
            id = request.id ?: "prov-new-${upsertedApiKeys.size}",
            label = request.label,
            protocol = request.protocol,
            capabilities = request.capabilities,
            compactionStrategy = request.compactionStrategy,
            baseUrl = request.resolvedBaseUrl,
            apiKeyMasked = "sk-...xxxx",
            imageModel = request.imageModel,
            extraModelIds = request.extraModelIds,
            modelOverrides = request.modelOverrides,
            generation = 0L,
            updatedAt = Instant.fromEpochMilliseconds(0L),
        )
        providerCatalogs.value = providerCatalogs.value + ProviderCatalogEntry(summary, emptyList(), catalogStatus(0))
        return summary
    }

    override suspend fun updateProvider(request: UpdateProviderRequest): ProviderSummary {
        updatedProviders += request
        val existing = providerCatalogs.value.first { it.provider.id == request.id }.provider
        if (request.expectedGeneration != existing.generation) {
            throw BusinessCallException(
                failure = BusinessCallFailure.Reported(
                    BusinessError(
                        code = BusinessErrorCode.PROVIDER_GENERATION_CONFLICT,
                        requestId = "test-conflict",
                    ),
                ),
                routeId = "updateProvider",
            )
        }
        val updated = existing.copy(
            label = request.label ?: existing.label,
            baseUrl = request.baseUrl ?: existing.baseUrl,
            capabilities = request.capabilities ?: existing.capabilities,
            compactionStrategy = request.compactionStrategy ?: existing.compactionStrategy,
            imageModel = if (request.imageModel != null) request.imageModel!!.value else existing.imageModel,
            extraModelIds = request.extraModelIds ?: existing.extraModelIds,
            modelOverrides = request.modelOverrides ?: existing.modelOverrides,
            generation = existing.generation + 1L,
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

    override suspend fun listAcpClientConfigs(): List<AcpClientConfig> =
        listAcpClientsHook?.invoke() ?: acpClientsData.toList()

    override suspend fun upsertAcpClientConfig(
        id: String?,
        name: String,
        environmentId: String,
        command: String,
        args: List<String>,
        defaults: Map<String, String>,
    ): AcpClientConfig {
        upsertAcpClientHook?.let { return it(id, name, environmentId, command, args, defaults) }
        val resolvedId = id ?: "acp-new-${acpClientsData.size + 1}"
        val existing = acpClientsData.firstOrNull { it.id == resolvedId }
        if (existing != null && existing.environmentId != environmentId) {
            throw BusinessCallException(
                BusinessCallFailure.Reported(
                    BusinessError(
                        code = BusinessErrorCode.ACP_CLIENT_CONFIG_CONFLICT,
                        requestId = "test-acp-env-conflict",
                        effect = BusinessEffect.NotApplied,
                        details = buildJsonObject {
                            put("message", "Changing the environment of ACP client '$resolvedId' requires creating a new ACP client configuration.")
                        },
                    ),
                ),
                "upsertAcpClientConfig",
            )
        }
        val sameLaunchKey = existing != null &&
            existing.environmentId == environmentId &&
            existing.command == command &&
            existing.args == args
        val saved = AcpClientConfig(
            id = resolvedId,
            name = name,
            environmentId = environmentId,
            environmentName = environmentId,
            command = command,
            args = args,
            defaults = defaults,
            cachedConfigOptions = if (sameLaunchKey) existing.cachedConfigOptions else emptyList(),
            online = true,
            updatedAt = Instant.fromEpochMilliseconds(0L),
        )
        acpClientsData.removeAll { it.id == saved.id }
        acpClientsData += saved
        return saved
    }

    override suspend fun deleteAcpClientConfig(id: String): Boolean {
        if (id in referencedAcpClientIds) {
            throw BusinessCallException(
                BusinessCallFailure.Reported(
                    BusinessError(
                        code = BusinessErrorCode.ACP_CLIENT_CONFIG_CONFLICT,
                        requestId = "test-acp-delete-conflict",
                        effect = BusinessEffect.NotApplied,
                        details = buildJsonObject {
                            put("message", "ACP client profile '$id' is referenced by an existing session.")
                        },
                    ),
                ),
                "deleteAcpClientConfig",
            )
        }
        deletedAcpClients += id
        acpClientsData.removeAll { it.id == id }
        return true
    }

    override suspend fun probeAcpClientConfigOptions(id: String): AcpClientConfig =
        probeAcpClientHook?.invoke(id) ?: defaultProbeAcpClientConfigOptions(id)

    fun defaultProbeAcpClientConfigOptions(id: String): AcpClientConfig {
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

    override fun admitToolRouting(expected: ToolRoutingSettings, requested: ToolRoutingSettings) {
        toolRoutingWrites += expected to requested
        if (toolRouting.value == expected) {
            toolRouting.value = requested
        }
    }

    override fun reportFailure(failure: Throwable) {
        operationFailure.value = true
    }

}
