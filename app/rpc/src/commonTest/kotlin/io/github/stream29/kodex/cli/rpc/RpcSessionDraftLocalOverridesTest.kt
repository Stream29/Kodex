package io.github.stream29.kodex.cli.rpc

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.app.session.contract.DraftProviderSelection
import io.github.stream29.kodex.app.session.contract.NewSessionLocalOverrides
import io.github.stream29.kodex.app.sessioncatalog.contract.TabsQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.TabsSnapshot
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderSummary
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.mcp.contract.McpManagedServerState
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import io.github.stream29.kodex.rpc.client.http.httpGlobalBusiness
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.models.OAuthAttemptState
import io.github.stream29.kodex.rpc.models.SessionArchiveReceipt
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnResult
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runCurrent
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
val rpcSessionDraftLocalOverridesTest by testSuite {
    test("only explicit location and provider overrides emit locally, while non-overridden fields follow cloud settings") {
        val env1 = EnvironmentDescriptor(EnvironmentId("env-1"), "Alpha", OsPlatform.Linux, "alpha", EnvironmentStatus.Online)
        val env2 = EnvironmentDescriptor(EnvironmentId("env-2"), "Beta", OsPlatform.Macos, "beta", EnvironmentStatus.Online)
        val settingsFlow = MutableStateFlow(
            BackendSettings(
                contextSources = AgentContextSourceSettings(),
                newSession = KodexNewSessionSettings(
                    defaultEnvironmentId = "env-1",
                    providerConfig = AgentProviderSelection.Responses(
                        model = OpenAiModelId("gpt-5"),
                        reasoningEffort = ReasoningEffort.Medium,
                        serviceTier = ServiceTier.Default,
                    ),
                ),
                sessionTitle = SessionTitleSettings(),
                mcpServers = emptyMap(),
                hooks = emptyList(),
                newLineKey = NewLineKey.ShiftEnter,
                frontendErrorHooks = emptyList(),
            ),
        )
        val environmentsFlow = MutableStateFlow(listOf(env1, env2))
        var cloudCasWrites = 0
        val global = openTestGlobalSettings(testScope.backgroundScope, settingsFlow, environmentsFlow) {
            cloudCasWrites++
        }
        val views = createTestSessionViews(testScope.backgroundScope, environmentsFlow)
        val draft = RpcSessionDraft("", views, global, testScope.backgroundScope, "")
        try {
            testScope.runCurrent()
            // Untouched draft emits null localOverrides and inherits cloud defaults.
            assertNull(draft.localOverrides.value)
            assertEquals(AgentCwd("env-1", "/home/env-1"), draft.settings.value.cwd)

            // Cloud default update propagates live without emitting a local override.
            settingsFlow.value = settingsFlow.value.copy(
                newSession = settingsFlow.value.newSession.copy(
                    providerConfig = AgentProviderSelection.Responses(
                        model = OpenAiModelId("gpt-5.4"),
                        reasoningEffort = ReasoningEffort.High,
                        serviceTier = ServiceTier.Default,
                    ),
                ),
            )
            testScope.runCurrent()
            assertNull(draft.localOverrides.value)
            assertEquals(
                OpenAiModelId("gpt-5.4"),
                (draft.settings.value.providerConfig as AgentProviderSelection.Responses).model,
            )

            // Editing Responses with providerOverride == null still writes back to cloud BackendSettings.newSession.
            draft.editResponses({ it.reasoningEffort }) { it.copy(reasoningEffort = ReasoningEffort.Low) }
            testScope.runCurrent()
            assertEquals(1, cloudCasWrites)
            assertEquals(
                ReasoningEffort.Low,
                (settingsFlow.value.newSession.providerConfig as AgentProviderSelection.Responses).reasoningEffort,
            )
            assertNull(draft.localOverrides.value)

            // Explicit directory override emits explicitLocation only; providerOverride stays null and follows cloud!
            draft.updateEnvironmentAndDirectory("env-2", "/repo/project")
            testScope.runCurrent()
            assertEquals(
                NewSessionLocalOverrides(
                    explicitLocation = AgentCwd("env-2", "/repo/project"),
                    providerOverride = null,
                ),
                draft.localOverrides.value,
            )

            // Cloud provider change still propagates live to the location-overridden draft!
            settingsFlow.value = settingsFlow.value.copy(
                newSession = settingsFlow.value.newSession.copy(
                    defaultEnvironmentId = "env-1",
                    providerConfig = AgentProviderSelection.Responses(
                        model = OpenAiModelId("gpt-6"),
                        reasoningEffort = ReasoningEffort.High,
                        serviceTier = ServiceTier.Flex,
                    ),
                ),
            )
            testScope.runCurrent()
            assertEquals(AgentCwd("env-2", "/repo/project"), draft.settings.value.cwd)
            assertEquals(
                OpenAiModelId("gpt-6"),
                (draft.settings.value.providerConfig as AgentProviderSelection.Responses).model,
            )

            // Explicit provider choice emits both explicitLocation and providerOverride.
            val gemini = AgentProviderConfig.Gemini("gem-prod", OpenAiModelId("gemini-2.5-pro"))
            draft.selectProvider(AgentCwd("env-2", "/repo/project"), gemini)
            testScope.runCurrent()
            assertEquals(
                NewSessionLocalOverrides(
                    explicitLocation = AgentCwd("env-2", "/repo/project"),
                    providerOverride = gemini,
                ),
                draft.localOverrides.value,
            )
        } finally {
            draft.close()
            views.close()
            global.close()
            testScope.runCurrent()
        }
    }

    test("restoreLocalOverrides applies only overridden fields, preserves cloud propagation, and respects onlyIfUntouched") {
        val env1 = EnvironmentDescriptor(EnvironmentId("env-1"), "Alpha", OsPlatform.Linux, "alpha", EnvironmentStatus.Online)
        val envOffline = EnvironmentDescriptor(EnvironmentId("env-offline"), "Offline", OsPlatform.Linux, "off", EnvironmentStatus.Offline)
        val settingsFlow = MutableStateFlow(
            BackendSettings(
                contextSources = AgentContextSourceSettings(),
                newSession = KodexNewSessionSettings(
                    defaultEnvironmentId = "env-1",
                    providerConfig = AgentProviderSelection.Responses(
                        model = OpenAiModelId("gpt-5"),
                        reasoningEffort = ReasoningEffort.Medium,
                        serviceTier = ServiceTier.Default,
                    ),
                ),
                sessionTitle = SessionTitleSettings(),
                mcpServers = emptyMap(),
                hooks = emptyList(),
                newLineKey = NewLineKey.ShiftEnter,
                frontendErrorHooks = emptyList(),
            ),
        )
        val environmentsFlow = MutableStateFlow(listOf(env1, envOffline))
        var cloudCasWrites = 0
        val global = openTestGlobalSettings(testScope.backgroundScope, settingsFlow, environmentsFlow) {
            cloudCasWrites++
        }
        val views = createTestSessionViews(testScope.backgroundScope, environmentsFlow)
        val draft = RpcSessionDraft("", views, global, testScope.backgroundScope, "")
        try {
            testScope.runCurrent()
            // Restore explicit offline location without provider override -> keeps offline target (never silently replaces),
            // does NOT emit a redundant write-back, and still inherits cloud provider updates!
            draft.restoreLocalOverrides(
                NewSessionLocalOverrides(
                    explicitLocation = AgentCwd("env-offline", "/pinned/dir"),
                    providerOverride = null,
                ),
                onlyIfUntouched = true,
            )
            testScope.runCurrent()
            assertNull(draft.localOverrides.value)
            assertEquals(AgentCwd("env-offline", "/pinned/dir"), draft.settings.value.cwd)
            assertEquals(
                DraftProviderSelection.Selected(settingsFlow.value.newSession.providerConfig),
                draft.settings.value.providerSelection,
            )

            // Cloud Responses update propagates live, and editResponses still writes back to cloud!
            settingsFlow.value = settingsFlow.value.copy(
                newSession = settingsFlow.value.newSession.copy(
                    providerConfig = AgentProviderSelection.Responses(
                        model = OpenAiModelId("gpt-5.5"),
                        reasoningEffort = ReasoningEffort.Medium,
                        serviceTier = ServiceTier.Default,
                    ),
                ),
            )
            testScope.runCurrent()
            assertEquals(
                OpenAiModelId("gpt-5.5"),
                (draft.settings.value.providerConfig as AgentProviderSelection.Responses).model,
            )

            draft.editResponses({ it.serviceTier }) { it.copy(serviceTier = ServiceTier.Fast) }
            testScope.runCurrent()
            assertEquals(1, cloudCasWrites)
            assertEquals(
                ServiceTier.Fast,
                (settingsFlow.value.newSession.providerConfig as AgentProviderSelection.Responses).serviceTier,
            )

            // Late onlyIfUntouched restore is ignored because the user already interacted via editResponses.
            draft.restoreLocalOverrides(
                NewSessionLocalOverrides(
                    explicitLocation = AgentCwd("env-1", "/stale"),
                    providerOverride = AgentProviderConfig.Gemini("late", OpenAiModelId("gemini-stale")),
                ),
                onlyIfUntouched = true,
            )
            testScope.runCurrent()
            assertEquals(AgentCwd("env-offline", "/pinned/dir"), draft.settings.value.cwd)
            assertTrue(draft.settings.value.providerConfig is AgentProviderSelection.Responses)
        } finally {
            draft.close()
            views.close()
            global.close()
            testScope.runCurrent()
        }
    }
}

private suspend fun openTestGlobalSettings(
    scope: CoroutineScope,
    settingsFlow: MutableStateFlow<BackendSettings>,
    environmentsFlow: MutableStateFlow<List<EnvironmentDescriptor>>,
    onCasWrite: () -> Unit,
): RpcGlobalSettings {
    val providersFlow = MutableStateFlow(emptyList<ProviderSummary>())
    val catalogsFlow = MutableStateFlow(emptyList<ProviderCatalogEntry>())
    val mcpFlow = MutableStateFlow(emptyList<McpManagedServerState>())
    val client = object : BusinessHttpClient {
        @Suppress("UNCHECKED_CAST")
        override suspend fun <P, B, R> unary(
            route: BusinessHttpRoute<P, B, R>,
            parameters: P,
            body: B,
            mayRetry: () -> Boolean,
        ): R {
            val result: Any = when (route.id) {
                GlobalBusinessRoutes.compareAndSetSettings.id -> {
                    val cas = body as BusinessRequests.CompareAndSet<BackendSettings>
                    if (settingsFlow.value == cas.expect) {
                        settingsFlow.value = cas.update
                        onCasWrite()
                        true
                    } else {
                        false
                    }
                }
                GlobalBusinessRoutes.listAcpClientConfigs.id -> emptyList<AcpClientConfig>()
                else -> error("Unexpected unary route: ${route.id}")
            }
            return result as R
        }

        @Suppress("UNCHECKED_CAST")
        override fun <P, B, R> snapshots(
            route: BusinessHttpRoute<P, B, R>,
            parameters: P,
            body: B,
        ): Flow<R> {
            val stream: Flow<*> = when (route.id) {
                GlobalBusinessRoutes.getSettingsFlow.id -> settingsFlow
                GlobalBusinessRoutes.getProvidersFlow.id -> providersFlow
                GlobalBusinessRoutes.getProviderCatalogsFlow.id -> catalogsFlow
                GlobalBusinessRoutes.getMcpServersFlow.id -> mcpFlow
                GlobalBusinessRoutes.getEnvironmentsFlow.id -> environmentsFlow
                else -> error("Unexpected stream route: ${route.id}")
            }
            return stream as Flow<R>
        }

        override fun oauthAttemptStates(ref: AttemptRef): Flow<OAuthAttemptState> = emptyFlow()
    }
    return RpcGlobalSettings.open(httpGlobalBusiness(client), scope, applicationWidth = 120)
}

private fun createTestSessionViews(
    scope: CoroutineScope,
    environmentsFlow: MutableStateFlow<List<EnvironmentDescriptor>>,
): RpcSessionViews {
    val backend = object : SessionViewsBackend {
        override suspend fun validateEnvironmentDirectory(
            environmentId: String,
            query: DirectoryQuery,
        ): DirectoryValidationResult = DirectoryValidationResult.Directory("/home/$environmentId")

        override suspend fun spawnSession(request: SessionSpawnRequest): SessionSpawnResult =
            SessionSpawnResult.Created(AgentId(100), "inv-1", RevertClock(0L))

        override suspend fun admitFirstSubmit(
            agentId: AgentId,
            request: TurnControlRequests.Submit,
        ): TurnControlAccepted = TurnControlAccepted(request.commandId)

        override suspend fun archiveSession(rootAgentId: AgentId): SessionArchiveReceipt =
            error("Unused in draft test")

        override suspend fun unarchiveSession(rootAgentId: AgentId): SessionArchiveReceipt =
            error("Unused in draft test")

        override suspend fun resumeAgent(agentId: AgentId) = Unit
        override suspend fun renameAgent(agentId: AgentId, name: String) = Unit
        override suspend fun readTabs(query: TabsQuery): TabsSnapshot = TabsSnapshot(emptyList())
        override suspend fun deleteSession(rootAgentId: AgentId): Boolean = false
        override suspend fun openBinding(
            agentId: AgentId,
            scope: CoroutineScope,
            onAgentRenamed: (String) -> Unit,
            invalidate: (Throwable) -> Unit,
        ): RpcSessionBinding = error("Unused in draft test")
    }
    return RpcSessionViews.createForTest(
        scope = scope,
        backend = backend,
        catalogChanges = MutableSharedFlow(),
        environments = environmentsFlow,
    )
}
