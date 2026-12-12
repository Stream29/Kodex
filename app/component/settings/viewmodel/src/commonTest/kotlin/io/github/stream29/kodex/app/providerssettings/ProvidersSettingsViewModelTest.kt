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
import io.github.stream29.kodex.app.settings.contract.UpsertCodexApiProviderRequest
import io.github.stream29.kodex.app.settings.contract.UsageResetState
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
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
                vm.openAddCodexApi()
                val add = assertIs<ProvidersDialog.AddCodexApi>(vm.state.value.dialog)
                // Missing label -> error
                vm.saveAddCodexApi(add.token)
                assertNotNull((vm.state.value.dialog as ProvidersDialog.AddCodexApi).error)

                vm.updateAddCodexApiDraft(add.token) {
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
                val updatedDraft = (vm.state.value.dialog as ProvidersDialog.AddCodexApi).draft
                assertEquals(setOf(ProviderCapability.Llm, ProviderCapability.Image), updatedDraft.capabilities)

                vm.saveAddCodexApi(add.token)
                runCurrent()
                assertEquals(ProvidersDialog.Hidden, vm.state.value.dialog)
                val req = ds.upsertedCodexApi.single()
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
    val upsertedCodexApi = mutableListOf<UpsertCodexApiProviderRequest>()
    val updatedProviders = mutableListOf<UpdateProviderRequest>()
    val deletedProviders = mutableListOf<String>()
    val usageRefreshes = mutableListOf<String>()
    val consumedResets = mutableListOf<Pair<String, String>>()
    val acpClientsData = mutableListOf<AcpClientConfig>()
    val deletedAcpClients = mutableListOf<String>()
    val acpUsageRefreshes = mutableListOf<Pair<String, Long?>>()
    var acpUsageRefresh: suspend (String, Long?) -> Unit = { _, _ -> }
    private val acpUsage = mutableMapOf<String, MutableStateFlow<AcpAccountUsageState>>()

    override fun observeAcpClientAccountUsage(clientId: String): Flow<AcpAccountUsageState> =
        acpUsage.getOrPut(clientId) {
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
