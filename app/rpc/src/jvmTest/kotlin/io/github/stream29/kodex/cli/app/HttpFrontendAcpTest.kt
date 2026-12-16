@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigChoice
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalSummary
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.ExecutionRunnerTarget
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.rpc.models.AgentTurnError
import kotlinx.coroutines.flow.map
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.app.agent.contract.AgentCoreSyncState
import io.github.stream29.kodex.app.agent.contract.AgentHistoryActionState
import io.github.stream29.kodex.app.agent.contract.ComposerLifecycle
import io.github.stream29.kodex.app.application.contract.FrontendToastSeverity
import io.github.stream29.kodex.app.providerssettings.ProvidersDialog
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationResult
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeMenuSelection
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeRunnerConfiguration
import io.github.stream29.kodex.app.session.contract.PersistedSessionLifecycleState
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksSnapshot
import io.github.stream29.kodex.app.settings.contract.SettingsPage
import io.github.stream29.kodex.app.workingdirectory.contract.WorkspaceDirectoryViewModel
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessSseContentType
import io.github.stream29.kodex.cli.rpc.RpcAgentViewModel
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningContext
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ReasoningSummary
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import io.github.stream29.kodex.rpc.client.http.BusinessHttpReply
import io.github.stream29.kodex.rpc.client.http.BusinessHttpRequest
import io.github.stream29.kodex.rpc.client.http.BusinessHttpTransport
import io.github.stream29.kodex.rpc.client.http.BusinessTransportUnavailable
import io.github.stream29.kodex.rpc.client.http.businessHttpClient
import io.github.stream29.kodex.rpc.contract.http.AgentBusinessRoutes as Agent
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.BusinessParameters
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes as Global
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentRoutes as Stateless
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.CliFrontendSettings
import io.github.stream29.kodex.rpc.models.DirectoryListResult
import io.github.stream29.kodex.rpc.models.DirectoryQueryFailure
import io.github.stream29.kodex.rpc.models.OAuthAttemptState
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRejection
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionResult
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Instant

val httpFrontendAcpTest by testSuite {
    test("the HTTP application binds the unified catalogs, workspace options, and Providers Settings ACP clients") {
        val requests = mutableListOf<String>()
        var profile = AcpClientConfig(
            id = "test-client", name = "Test client", environmentId = "desktop", environmentName = "desktop",
            command = "fixture-acp", defaults = mapOf("model" to "initial"), online = true,
            updatedAt = Instant.fromEpochMilliseconds(0),
        )
        val client = object : BusinessHttpClient {
            @Suppress("UNCHECKED_CAST")
            override suspend fun <P, B, R> unary(
                route: BusinessHttpRoute<P, B, R>, parameters: P, body: B, mayRetry: () -> Boolean,
            ): R = when (route) {
                Global.listDirectories -> DirectoryListResult.Failure(DirectoryQueryFailure.EnvironmentOffline)
                Global.listSessionGroupHeads -> emptyList<Nothing>()
                Global.listTaskSessions -> UnifiedTasksSnapshot(emptyList())
                Global.listAcpClientConfigs -> listOf(profile)
                Global.upsertAcpClientConfig -> {
                    val update = body as BusinessRequests.UpsertAcpClientConfig
                    assertEquals(profile.id, update.id)
                    if (update.environmentId != profile.environmentId) {
                        throw BusinessCallException(
                            BusinessCallFailure.Reported(
                                BusinessError(BusinessErrorCode.ACP_CLIENT_CONFIG_CONFLICT, "conflict", BusinessEffect.NotApplied),
                            ),
                            route.id,
                        )
                    }
                    val sameLaunchKey = update.command == profile.command && update.args == profile.args
                    profile.copy(
                        name = update.name,
                        command = update.command,
                        args = update.args,
                        defaults = update.defaults,
                        cachedConfigOptions = if (sameLaunchKey) profile.cachedConfigOptions else emptyList(),
                    ).also { profile = it }
                }
                else -> error("Unexpected call ${route.id}")
            } as R

            @Suppress("UNCHECKED_CAST")
            override fun <P, B, R> snapshots(route: BusinessHttpRoute<P, B, R>, parameters: P, body: B): Flow<R> = flow {
                when (route.id) {
                    Global.getFrontendSettingsFlow.id -> emit(CliFrontendSettings() as R)
                    Global.getSettingsFlow.id -> emit(testBackendSettings() as R)
                    Global.getProvidersFlow.id, Global.getProviderCatalogsFlow.id,
                    Global.getMcpServersFlow.id, Global.getEnvironmentsFlow.id -> emit(emptyList<Nothing>() as R)
                }
                if (route === Global.unifiedSessionCatalogNonce) {
                    requests += "catalog changes"
                    emit(0L as R)
                }
                awaitCancellation()
            }

            override fun oauthAttemptStates(ref: AttemptRef): Flow<OAuthAttemptState> = emptyFlow()
            override suspend fun followText(start: BusinessParameters.Output, isCurrent: () -> Boolean, apply: (UInt, String) -> Unit) =
                error("Unexpected output request")
        }

        withFrontendApplication(httpFrontendServices(client), workingDirectory = "/workspace") { app ->
            val root = app.viewModel
            val sessions = assertNotNull(root.sessionCatalog)
            val tasks = assertNotNull(root.tasksCatalog)
            val observeSessions = launch { sessions.observeGroups(flow { emit(null) }) { throw it } }
            val observeTasks = launch { tasks.observeTasks { throw it } }
            try {
                assertTrue(sessions.state.first { it.groups != null }.groups.orEmpty().isEmpty())
                assertEquals(5, tasks.state.first { it.groups != null }.groups?.size)
                val directory = root.openWorkingDirectoryPopup(root.newSession)
                val picker = assertIs<WorkspaceDirectoryViewModel>(directory.viewModel)
                assertTrue(picker.environments.value.isEmpty())
                assertTrue(root.dismissPopup(directory))
            } finally {
                observeSessions.cancelAndJoin()
                observeTasks.cancelAndJoin()
            }
            assertEquals(listOf("catalog changes"), requests)

            val popup = root.openSettingsPopup(null, SettingsPage.Providers)
            val child = popup.viewModel.global.providersSettings
            val initial = child.state.first { !it.acpClientsLoading && it.acpClients.isNotEmpty() }.acpClients.single()
            assertEquals(profile, initial)
            child.openEditAcpClient(initial.id)
            val editing = assertIs<ProvidersDialog.EditAcpClient>(child.state.value.dialog)
            child.updateAcpClientDraft(editing.token) { it.copy(defaults = mapOf("model" to "updated")) }
            child.saveAcpClientDraft(editing.token)
            child.state.first { it.acpClients.singleOrNull()?.defaults?.get("model") == "updated" }
            assertEquals(mapOf("model" to "updated"), profile.defaults)
            assertTrue(root.dismissPopup(popup))
        }
    }

    test("shared acpClients state syncs immediately across Providers and NewSession while epoch fencing discards stale list responses") {
        val desktopEnv = EnvironmentDescriptor(
            environmentId = EnvironmentId("desktop"),
            displayName = "Desktop",
            hostname = "desktop",
            osPlatform = OsPlatform.Linux,
            status = EnvironmentStatus.Online,
            capabilities = EnvironmentCapabilities(),
        )
        val cachedOption = AcpConfigOption(
            id = "model",
            name = "Model",
            currentValue = "m1",
            options = listOf(AcpConfigChoice("m1", "M1")),
        )
        val profiles = linkedMapOf(
            "test-client" to AcpClientConfig(
                id = "test-client",
                name = "Test client",
                environmentId = "desktop",
                environmentName = "Desktop",
                command = "fixture-acp",
                args = listOf("--v1"),
                defaults = mapOf("model" to "m1"),
                cachedConfigOptions = listOf(cachedOption),
                online = true,
                updatedAt = Instant.fromEpochMilliseconds(0),
            ),
        )
        val referencedIds = mutableSetOf<String>()
        var nextListGate: Pair<CompletableDeferred<Unit>, CompletableDeferred<List<AcpClientConfig>>>? = null
        val client = object : BusinessHttpClient {
            @Suppress("UNCHECKED_CAST")
            override suspend fun <P, B, R> unary(
                route: BusinessHttpRoute<P, B, R>, parameters: P, body: B, mayRetry: () -> Boolean,
            ): R = when (route) {
                Global.listDirectories -> DirectoryListResult.Failure(DirectoryQueryFailure.EnvironmentOffline)
                Global.listSessionGroupHeads -> emptyList<Nothing>()
                Global.listTaskSessions -> UnifiedTasksSnapshot(emptyList())
                Global.listAcpClientConfigs -> {
                    val gate = nextListGate
                    if (gate != null) {
                        nextListGate = null
                        gate.first.complete(Unit)
                        gate.second.await()
                    } else {
                        profiles.values.toList()
                    }
                }
                Global.upsertAcpClientConfig -> {
                    val update = body as BusinessRequests.UpsertAcpClientConfig
                    val id = update.id ?: "generated"
                    val existing = profiles[id]
                    if (existing != null && existing.environmentId != update.environmentId) {
                        throw BusinessCallException(
                            BusinessCallFailure.Reported(
                                BusinessError(BusinessErrorCode.ACP_CLIENT_CONFIG_CONFLICT, "env-conflict", BusinessEffect.NotApplied),
                            ),
                            route.id,
                        )
                    }
                    val sameLaunch = existing != null &&
                        existing.command == update.command &&
                        existing.args == update.args
                    val saved = AcpClientConfig(
                        id = id,
                        name = update.name,
                        environmentId = update.environmentId,
                        environmentName = "Desktop",
                        command = update.command,
                        args = update.args,
                        defaults = update.defaults,
                        cachedConfigOptions = if (sameLaunch) existing.cachedConfigOptions else emptyList(),
                        online = true,
                        updatedAt = Instant.fromEpochMilliseconds(1),
                    )
                    profiles[id] = saved
                    saved
                }
                Global.probeAcpClientConfigOptions -> {
                    val req = body as BusinessRequests.ProbeAcpClientConfig
                    val current = profiles.getValue(req.id)
                    val probed = current.copy(cachedConfigOptions = listOf(cachedOption.copy(currentValue = "m2")))
                    profiles[req.id] = probed
                    probed
                }
                Global.deleteAcpClientConfig -> {
                    val req = body as BusinessRequests.DeleteAcpClientConfig
                    if (req.id in referencedIds) {
                        throw BusinessCallException(
                            BusinessCallFailure.Reported(
                                BusinessError(BusinessErrorCode.ACP_CLIENT_CONFIG_CONFLICT, "ref-conflict", BusinessEffect.NotApplied),
                            ),
                            route.id,
                        )
                    }
                    profiles.remove(req.id) != null
                }
                else -> error("Unexpected call ${route.id}")
            } as R

            @Suppress("UNCHECKED_CAST")
            override fun <P, B, R> snapshots(route: BusinessHttpRoute<P, B, R>, parameters: P, body: B): Flow<R> = flow {
                when (route) {
                    Global.getFrontendSettingsFlow -> emit(CliFrontendSettings() as R)
                    Global.getSettingsFlow -> emit(testBackendSettings().copy(
                        newSession = KodexNewSessionSettings(defaultEnvironmentId = "desktop"),
                    ) as R)
                    Global.getProvidersFlow, Global.getProviderCatalogsFlow, Global.getMcpServersFlow -> emit(emptyList<Nothing>() as R)
                    Global.getEnvironmentsFlow -> emit(listOf(desktopEnv) as R)
                    Global.unifiedSessionCatalogNonce -> emit(0L as R)
                    else -> {}
                }
                awaitCancellation()
            }

            override fun oauthAttemptStates(ref: AttemptRef): Flow<OAuthAttemptState> = emptyFlow()
            override suspend fun followText(start: BusinessParameters.Output, isCurrent: () -> Boolean, apply: (UInt, String) -> Unit) =
                error("Unexpected output request")
        }

        withFrontendApplication(httpFrontendServices(client), workingDirectory = "/workspace") { app ->
            val root = app.viewModel
            val popup = root.openSettingsPopup(null, SettingsPage.Providers)
            val providers = popup.viewModel.global.providersSettings
            val newSessionSettings = popup.viewModel.newSession
            providers.state.first { !it.acpClientsLoading && it.acpClients.size == 1 }
            newSessionSettings.state.first { it.acpClients.singleOrNull()?.args == listOf("--v1") }

            // Start a slow list refresh capturing the stale snapshot before editing launch args.
            val staleSnapshot = profiles.values.toList()
            val staleListEntered = CompletableDeferred<Unit>()
            val staleListGate = CompletableDeferred<List<AcpClientConfig>>()
            nextListGate = staleListEntered to staleListGate
            providers.refreshAcpClients()
            staleListEntered.await()

            // Edit launch args while the stale refresh is in flight -> shared state updates immediately.
            providers.openEditAcpClient("test-client")
            val editing = assertIs<ProvidersDialog.EditAcpClient>(providers.state.value.dialog)
            providers.updateAcpClientDraft(editing.token) { it.copy(argsText = "--v2") }
            providers.saveAcpClientDraft(editing.token)
            val afterSave = newSessionSettings.state.first { it.acpClients.singleOrNull()?.args == listOf("--v2") }
            assertTrue(afterSave.acpClients.single().cachedConfigOptions.isEmpty())

            // Completing the stale list refresh must NOT overwrite the newer saved profile.
            staleListGate.complete(staleSnapshot)
            providers.state.first { !it.acpClientsLoading }
            assertEquals(listOf("--v2"), newSessionSettings.state.value.acpClients.single().args)

            // Probe updates shared state immediately.
            providers.probeAcpClientOptions("test-client")
            val afterProbe = newSessionSettings.state.first {
                it.acpClients.singleOrNull()?.cachedConfigOptions?.singleOrNull()?.currentValue == "m2"
            }
            assertEquals(listOf("--v2"), afterProbe.acpClients.single().args)

            // Delete removes from shared state immediately and stale list response cannot resurrect it.
            val resurrectEntered = CompletableDeferred<Unit>()
            val resurrectGate = CompletableDeferred<List<AcpClientConfig>>()
            nextListGate = resurrectEntered to resurrectGate
            providers.refreshAcpClients()
            resurrectEntered.await()
            providers.requestDeleteAcpClient("test-client")
            val del = assertIs<ProvidersDialog.DeleteAcpClient>(providers.state.value.dialog)
            providers.confirmDeleteAcpClient(del.token)
            newSessionSettings.state.first { it.acpClients.isEmpty() }
            resurrectGate.complete(staleSnapshot)
            providers.state.first { !it.acpClientsLoading }
            assertTrue(newSessionSettings.state.value.acpClients.isEmpty())
            assertTrue(root.dismissPopup(popup))
        }
    }

    test("ACP runner sessions enable canRevertAndFork on history views, allow revert/fork, rename, and surface turn errors to toasts") {
        withExecutionFixture(AgentRunnerSettings.Acp(AgentProviderConfig.Acp("test-client"))) { app, agent, fixture ->
            assertTrue(agent.history.canRevertAndFork.value)
            assertTrue(agent.historyIndex.canRevertAndFork.value)
            val requestId = agent.requestHistoryRevert(1, 1L)
            assertEquals(AgentHistoryActionState.ConfirmRevert(requestId, 1, 1L), agent.historyAction.value)
            agent.dismissHistoryRevert(requestId)
            assertEquals(AgentId(99), agent.forkHistory(1, 1L))
            assertEquals(listOf(1 to 1L), fixture.forkedAt)
            agent.revertHistory(1, 1L)
            assertEquals(listOf(1 to 1L), fixture.revertedAt)
            checkNotNull(app.viewModel.navigation.value.selectedSession).rename("Renamed ACP")
            assertEquals(listOf("Renamed ACP"), fixture.renamedTo)

            fixture.emitError(TurnError("cmd-toast", "switchLlm", "AgentBusy", "Cannot switch right now"))
            val toast = app.toasts.first { list -> list.any { it.severity == FrontendToastSeverity.Error } }
                .first { it.severity == FrontendToastSeverity.Error }
            assertContains(toast.message, "Cannot switch right now")
        }
    }

    test("bound ACP config projects live observations separately and submits async 202 configuration intents") {
        val known = AcpConfigOption("model", "Model", "model", currentValue = "last-model")
        val runner = AgentRunnerSettings.Acp(
            AgentProviderConfig.Acp("test-client"),
            lastKnownConfigOptions = listOf(known),
        )
        withExecutionFixture(runner) { _, agent, fixture ->
            val runtime = agent.runtimeConfiguration
            val projected = assertIs<RuntimeRunnerConfiguration.Acp>(runtime.state.value.runner)
            assertEquals(listOf(known), projected.lastKnownConfigOptions)
            assertTrue(projected.configOptions.isEmpty())
            val runtimeChange = async { runtime.select(RuntimeMenuSelection.AcpOption("model", "new-model")) }
            fixture.controls.first { it.commands.isNotEmpty() }
            assertFalse(runtimeChange.isCompleted)
            val request = fixture.switches.single()
            assertEquals(ExecutionConfigurationIntent.Patch.AcpOption("model", "new-model"), request.intent)
            assertEquals(RevertClock(1L), request.targetEpoch)
            fixture.rejectLatest()
            val rejected = assertIs<RuntimeConfigurationResult.Rejected>(runtimeChange.await())
            assertEquals(ReconfigureAgentExecutionRejection.AgentBusy, rejected.rejection.reason)
            assertContains(rejected.message, request.commandId)
            assertContains(rejected.message, "Busy")
        }
    }

    test("runtime uses patches for same-model effort and tier edits and targets for explicit switches") {
        val provider = AgentProviderConfig.Responses("provider", OpenAiModelId("current"), ReasoningEffort.High)
        val runner = AgentRunnerSettings.Responses(
            provider, reasoningSummary = ReasoningSummary.Detailed, reasoningContext = ReasoningContext.AllTurns,
        )
        withExecutionFixture(runner) { _, agent, fixture ->
            fixture.rejectImmediately = true
            val runtime = agent.runtimeConfiguration
            assertEquals(RuntimeConfigurationResult.Applied, runtime.updateModelConfiguration(
                provider.providerId, provider.model, provider.reasoningEffort, provider.serviceTier,
            ))
            assertTrue(fixture.switches.isEmpty())
            runtime.updateModelConfiguration(null, provider.model, ReasoningEffort.XHigh, ServiceTier.Default)
            runtime.updateModelConfiguration(provider.providerId, provider.model, provider.reasoningEffort, ServiceTier.Fast)
            assertEquals(
                listOf(
                    ExecutionConfigurationIntent.Patch.ReasoningOptions(runner.reasoning.copy(effort = ReasoningEffort.XHigh)),
                    ExecutionConfigurationIntent.Patch.Tier(ServiceTier.Fast),
                ),
                fixture.switches.map { it.intent },
            )
            val otherModel = OpenAiModelId("other")
            runtime.updateModelConfiguration(provider.providerId, otherModel, provider.reasoningEffort, ServiceTier.Default)
            runtime.updateModelConfiguration("other-provider", provider.model, provider.reasoningEffort, ServiceTier.Default)
            val targets = fixture.switches.drop(2).map { assertIs<ExecutionConfigurationIntent.Target>(it.intent) }
            assertEquals(
                listOf(otherModel to provider.providerId, provider.model to "other-provider"),
                targets.map {
                    val r = assertIs<ExecutionRunnerTarget.Responses>(it.runner)
                    r.model to r.providerId
                },
            )

        }
    }

    test("A54 transport loss reconnects without replacing the agent or closing the composer") {
        runTest {
            val wire = TurnErrorWire()
            withExecutionFixture(responsesRunner, wire::observe) { app, agent, fixture ->
                val tab = app.viewModel.navigation.value.builtInTabs.single()
                val composer = agent.composer
                val revision = composer.update("draft before disconnect", 6)
                runCurrent()
                assertEquals(1, wire.opens)
                assertTrue(composer.state.value.submitEnabled)

                wire.firstRead.completeExceptionally(BusinessTransportUnavailable("A54 connection reset"))
                runCurrent()

                assertEquals(AgentCoreSyncState.Ready, agent.coreSync.value)
                assertSame(agent, tab.agent.value)
                assertEquals(ComposerLifecycle.Open, composer.state.value.lifecycle)
                assertEquals(revision, composer.state.value.revision)
                assertEquals("draft before disconnect", composer.state.value.text)
                assertEquals(6, composer.state.value.cursorOffset)
                assertTrue(composer.state.value.submitEnabled)
                val editedRevision = composer.update("edited while disconnected", 5)

                advanceTimeBy(1_000)
                runCurrent()
                assertEquals(2, wire.opens)
                assertEquals(AgentCoreSyncState.Ready, agent.coreSync.value)
                assertEquals(PersistedSessionLifecycleState.Open, tab.lifecycle.value)
                assertSame(agent, tab.agent.value)
                assertSame(composer, tab.agent.value?.composer)
                assertEquals(ComposerLifecycle.Open, composer.state.value.lifecycle)
                assertEquals(editedRevision, composer.state.value.revision)
                assertEquals("edited while disconnected", composer.state.value.text)
                assertEquals(5, composer.state.value.cursorOffset)
                assertTrue(composer.state.value.submitEnabled)
                assertTrue(fixture.submissions.isEmpty())
                assertNull(app.authenticationExpired.value)

                composer.submit(editedRevision)
                assertEquals(listOf(ContentItem.InputText("edited while disconnected")), fixture.submissions.single().content)
            }
        }
    }

    test("A54 malformed SSE stops the listener without invalidating the composer") {
        runTest {
            val wire = TurnErrorWire()
            withExecutionFixture(responsesRunner, wire::observe) { app, agent, _ ->
                val tab = app.viewModel.navigation.value.builtInTabs.single()
                val composer = agent.composer
                runCurrent()
                assertEquals(1, wire.opens)
                wire.firstRead.complete("event: invalid\ndata: null\n\n".encodeToByteArray())
                runCurrent()

                assertEquals(PersistedSessionLifecycleState.Open, tab.lifecycle.value)
                assertSame(agent, tab.agent.value)
                assertEquals(ComposerLifecycle.Open, composer.state.value.lifecycle)
                advanceTimeBy(1_000)
                runCurrent()
                assertEquals(1, wire.opens)
            }
        }
    }

    test("reported auth or missing agent or session failures still invalidate the composer") {
        runTest {
            for (code in listOf(
                BusinessErrorCode.UNAUTHENTICATED,
                BusinessErrorCode.AGENT_NOT_FOUND,
                BusinessErrorCode.SESSION_NOT_FOUND,
            )) {
                val end = CompletableDeferred<Unit>()
                var attempts = 0
                withExecutionFixture(responsesRunner, observeHead = {
                    flow {
                        attempts++
                        emit(TimelineHead(RevertClock(1L), 1))
                        end.await()
                        throw BusinessCallException(BusinessCallFailure.Reported(BusinessError(code, "fixture")), Stateless.headChanges.id)
                    }
                }) { app, agent, _ ->
                    val tab = app.viewModel.navigation.value.builtInTabs.single()
                    val composer = agent.composer
                    runCurrent()
                    assertEquals(1, attempts)
                    end.complete(Unit)
                    runCurrent()

                    val failed = assertIs<PersistedSessionLifecycleState.Failed>(tab.lifecycle.value)
                    assertNull(tab.agent.value)
                    assertEquals(ComposerLifecycle.Closed, composer.state.value.lifecycle)
                    if (code == BusinessErrorCode.UNAUTHENTICATED) {
                        assertContains(assertNotNull(app.authenticationExpired.value), code.name)
                    } else {
                        assertContains(failed.detail, "Session #${tab.agentId.value} no longer exists.")
                        assertContains(failed.detail, "requestId=fixture")
                        assertNull(app.authenticationExpired.value)
                    }
                    advanceTimeBy(1_000)
                    runCurrent()
                    assertEquals(1, attempts)
                }
            }
        }
    }
}

private val responsesRunner = AgentRunnerSettings.Responses(
    AgentProviderConfig.Responses("provider", OpenAiModelId("fixture")),
)

/** A54 uses the real finite-stream reader; other fixture routes remain in memory. */
private class TurnErrorWire : BusinessHttpTransport {
    private val client = businessHttpClient("9.8.7", this)
    val firstRead = CompletableDeferred<ByteArray>()
    var opens = 0
        private set

    fun observe(): Flow<AgentTurnError> = client.snapshots(Global.turnErrors, Unit, Unit)

    override suspend fun open(owner: CoroutineScope, request: BusinessHttpRequest): BusinessHttpReply {
        val attempt = ++opens
        return object : BusinessHttpReply {
            override val status = 200
            override val contentType = BusinessSseContentType
            override val requestId = request.requestId
            private var cursor = 0

            override suspend fun read(destination: ByteArray, offset: Int, length: Int): Int {
                if (attempt != 1) awaitCancellation()
                val bytes = firstRead.await()
                if (cursor == bytes.size) awaitCancellation()
                val count = minOf(length, bytes.size - cursor)
                bytes.copyInto(destination, offset, cursor, cursor + count)
                cursor += count
                return count
            }

            override fun close() = Unit
        }
    }
}

private fun testBackendSettings(): BackendSettings = BackendSettings(
    contextSources = AgentContextSourceSettings(),
    newSession = KodexNewSessionSettings(),
    sessionTitle = SessionTitleSettings(),
    mcpServers = emptyMap(),
)

private class ExecutionFixture {
    val renamedTo = mutableListOf<String>()
    val forkedAt = mutableListOf<Pair<Int, Long>>()
    val revertedAt = mutableListOf<Pair<Int, Long>>()
    val switches = mutableListOf<TurnControlRequests.SwitchLlm>()
    val head = MutableStateFlow(TimelineHead(RevertClock(1L), 1))
    val turnState = MutableStateFlow<TurnState>(TurnState.NotActive)
    val controls = MutableStateFlow(ControlsSnapshot(0L, emptyList()))
    val turnErrors = MutableSharedFlow<TurnError>(extraBufferCapacity = 16)
    var rejectImmediately = false
    val submissions = mutableListOf<TurnControlRequests.Submit>()

    suspend fun emitError(error: TurnError) {
        turnErrors.emit(error)
    }

    suspend fun rejectLatest() {
        val last = switches.last()
        controls.value = ControlsSnapshot(controls.value.version + 1, emptyList())
        turnErrors.emit(TurnError(last.commandId, "switchLlm", "AgentBusy", "Busy"))
    }
}

private suspend fun withExecutionFixture(
    runner: AgentRunnerSettings,
    observeTurnErrors: (() -> Flow<AgentTurnError>)? = null,
    observeHead: (() -> Flow<TimelineHead>)? = null,
    run: suspend CoroutineScope.(KodexApplication, RpcAgentViewModel, ExecutionFixture) -> Unit,
) {
    val agentId = AgentId(42)
    val ts = Instant.fromEpochMilliseconds(1_700_000_000_000L)
    val settings = KodexAgentSettings(name = "Session", cwd = AgentCwd("desktop", "/workspace"), runner = runner)
    val allCommits = listOf(
        IndexedAgentCommit(0, settings, ts),
        IndexedAgentCommit(1, StableUserMessage(listOf(ContentItem.InputText("hello acp"))), ts),
    )
    val profile = AcpClientConfig(
        id = "test-client", name = "Test client", environmentId = "desktop", environmentName = "desktop",
        command = "fixture-acp", defaults = emptyMap(), online = true,
        updatedAt = Instant.fromEpochMilliseconds(0),
    )
    val fixture = ExecutionFixture()
    val client = object : BusinessHttpClient {
        @Suppress("UNCHECKED_CAST")
        override suspend fun <P, B, R> unary(
            route: BusinessHttpRoute<P, B, R>, parameters: P, body: B, mayRetry: () -> Boolean,
        ): R = when (route.id) {
            Global.listDirectories.id -> DirectoryListResult.Failure(DirectoryQueryFailure.EnvironmentOffline)
            Global.listSessionGroupHeads.id -> emptyList<Nothing>()
            Global.listTaskSessions.id -> UnifiedTasksSnapshot(emptyList())
            Global.listAcpClientConfigs.id -> listOf(profile)
            Stateless.reopenAgent.id -> io.github.stream29.kodex.rpc.models.AgentReopenReceipt(
                (parameters as BusinessParameters.Agent).agentId, true,
            )
            Stateless.stateAt.id -> AgentStateSnapshot.AssistantFinal
            Stateless.submit.id -> {
                val request = body as TurnControlRequests.Submit
                fixture.submissions += request
                TurnControlAccepted(request.commandId)
            }
            Agent.getWorkspace.id -> AgentCwd("desktop", "/workspace")
            Agent.getSessionName.id -> BusinessRequests.SessionName(fixture.renamedTo.lastOrNull() ?: "Session")
            Agent.getAcpConfigOptions.id -> emptyList<Nothing>()
            Stateless.switchLlm.id -> {
                val req = body as TurnControlRequests.SwitchLlm
                fixture.switches += req
                val command = TurnControl.ReconfigureExecution(req.commandId, req.targetEpoch, req.intent)
                if (fixture.rejectImmediately) {
                    fixture.controls.value = ControlsSnapshot(fixture.controls.value.version + 2, emptyList())
                    fixture.turnErrors.tryEmit(TurnError(req.commandId, "switchLlm", "AgentBusy", "Busy"))
                } else {
                    fixture.controls.value = ControlsSnapshot(fixture.controls.value.version + 1, listOf(command))
                }
                TurnControlAccepted(req.commandId)
            }
            Stateless.revertTo.id -> {
                val req = body as TurnControlRequests.RevertTo
                fixture.revertedAt += req.untilExclusive to req.targetEpoch.value
                fixture.controls.value = ControlsSnapshot(fixture.controls.value.version + 2, emptyList())
                fixture.head.value = TimelineHead(RevertClock(fixture.head.value.revertClock.value + 1), req.untilExclusive - 1)
                TurnControlAccepted(req.commandId)
            }
            Agent.countCommitsIn.id -> {
                val req = body as BusinessRequests.HistoryCount
                allCommits.count { it.index in req.fromInclusive..req.toInclusive && it.commit.commitType in req.types }
            }
            Agent.getFirstCommitsIn.id -> {
                val req = body as BusinessRequests.HistoryPage
                allCommits
                    .filter { it.index in req.fromInclusive..req.toInclusive && it.commit.commitType in req.types }
                    .take(req.limit)
            }
            Agent.getLastCommitsIn.id -> {
                val req = body as BusinessRequests.HistoryPage
                allCommits
                    .filter { it.index in req.fromInclusive..req.toInclusive && it.commit.commitType in req.types }
                    .takeLast(req.limit)
            }
            Agent.summarizeWorkIntervals.id -> emptyList<WorkIntervalSummary>()
            Global.forkAgentHistory.id -> {
                val req = body as BusinessRequests.HistoryBoundary
                fixture.forkedAt += req.untilExclusive to req.expectedCacheNonce
                AgentId(99)
            }
            Agent.renameSession.id -> {
                val req = body as BusinessRequests.RenameSession
                fixture.renamedTo += req.name
                Unit
            }
            Agent.compareAndSetSettings.id -> error("Manual rename must never use compareAndSetSettings")
            else -> error("Unexpected call ${route.id}")
        } as R

        @Suppress("UNCHECKED_CAST")
        override fun <P, B, R> snapshots(route: BusinessHttpRoute<P, B, R>, parameters: P, body: B): Flow<R> = flow {
            when (route) {
                Global.getFrontendSettingsFlow -> emit(CliFrontendSettings() as R)
                Global.getSettingsFlow -> emit(testBackendSettings() as R)
                Global.getProvidersFlow, Global.getProviderCatalogsFlow,
                Global.getMcpServersFlow, Global.getEnvironmentsFlow -> emit(emptyList<Nothing>() as R)
                Stateless.headChanges -> emitAll((observeHead?.invoke() ?: fixture.head) as Flow<R>)
                Stateless.turnState -> emitAll(fixture.turnState as Flow<R>)
                Stateless.controlsSnapshot -> emitAll(fixture.controls as Flow<R>)
                Global.turnErrors -> emitAll((observeTurnErrors?.invoke() ?: fixture.turnErrors.map { AgentTurnError(agentId, it) }) as Flow<R>)
                Agent.getAcpConfigOptionsFlow -> emit(emptyList<Nothing>() as R)
                Global.listEnvironmentTerminalsFlow -> emit(emptyList<Nothing>() as R)
                else -> {}
            }
            awaitCancellation()
        }

        override fun oauthAttemptStates(ref: AttemptRef): Flow<OAuthAttemptState> = emptyFlow()
        override suspend fun followText(start: BusinessParameters.Output, isCurrent: () -> Boolean, apply: (UInt, String) -> Unit) =
            error("Unexpected output request")
    }

    withFrontendApplication(httpFrontendServices(client), workingDirectory = "/workspace") { app ->
        val session = app.viewModel.openSession(agentId)
        run(app, assertIs<RpcAgentViewModel>(session.rootAgent.value), fixture)
    }
}
