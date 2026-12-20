package io.github.stream29.kodex.cli.rpc

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.app.hooksettings.HookSettingsDialog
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
import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import io.github.stream29.kodex.rpc.client.http.httpGlobalBusiness
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.NotificationHook
import io.github.stream29.kodex.rpc.models.NotificationHookType
import io.github.stream29.kodex.rpc.models.OAuthAttemptState
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runCurrent

@OptIn(ExperimentalCoroutinesApi::class)
val rpcSettingsConvergenceTest by testSuite {
    test("RpcGlobalEditor routes newLineKey and frontendErrorHooks through BackendSettings CAS without G12/G13") {
        val env = EnvironmentDescriptor(
            EnvironmentId("env-1"),
            "Local",
            OsPlatform.Linux,
            "host",
            EnvironmentStatus.Online,
        )
        val initialBackendHook = NotificationHook(
            name = "be-hook",
            types = setOf(NotificationHookType.StopAssistantMessage),
            command = "echo be",
            environmentId = "env-1",
        )
        val settingsFlow = MutableStateFlow(
            BackendSettings(
                contextSources = AgentContextSourceSettings(),
                newSession = KodexNewSessionSettings(),
                sessionTitle = SessionTitleSettings(),
                mcpServers = emptyMap(),
                hooks = listOf(initialBackendHook),
                newLineKey = NewLineKey.ShiftEnter,
                frontendErrorHooks = emptyList(),
            ),
        )
        val providersFlow = MutableStateFlow(emptyList<ProviderSummary>())
        val catalogsFlow = MutableStateFlow(emptyList<ProviderCatalogEntry>())
        val mcpFlow = MutableStateFlow(emptyList<McpManagedServerState>())
        val environmentsFlow = MutableStateFlow(listOf(env))
        val calledRoutes = mutableListOf<String>()
        val subscribedRoutes = mutableListOf<String>()

        val client = object : BusinessHttpClient {
            @Suppress("UNCHECKED_CAST")
            override suspend fun <P, B, R> unary(
                route: BusinessHttpRoute<P, B, R>,
                parameters: P,
                body: B,
                mayRetry: () -> Boolean,
            ): R {
                calledRoutes += route.id
                val result: Any = when (route.id) {
                    GlobalBusinessRoutes.compareAndSetSettings.id -> {
                        val cas = body as BusinessRequests.CompareAndSet<BackendSettings>
                        if (settingsFlow.value == cas.expect) {
                            settingsFlow.value = cas.update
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
                subscribedRoutes += route.id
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

        val rpc = httpGlobalBusiness(client)
        val global = RpcGlobalSettings.open(rpc, testScope.backgroundScope, applicationWidth = 120)
        val editor = RpcGlobalEditor(global, rpc, testScope.backgroundScope)
        try {
            testScope.runCurrent()
            assertTrue("G15" in subscribedRoutes)
            assertTrue("G12" !in subscribedRoutes)
            assertTrue("G13" !in calledRoutes)

            // Update newLineKey via ApplicationPreferences -> BackendSettings CAS (G16).
            editor.applicationPreferences.setNewLineKey(NewLineKey.Enter)
            testScope.runCurrent()
            assertEquals(NewLineKey.Enter, settingsFlow.value.newLineKey)
            assertEquals(NewLineKey.Enter, editor.applicationPreferences.state.value.newLineKey)
            assertEquals(listOf(initialBackendHook), settingsFlow.value.hooks)

            // Add frontend error hook via HookSettingsViewModel -> BackendSettings.frontendErrorHooks CAS (G16).
            assertEquals(
                setOf(NotificationHookType.StopUnhandledError),
                editor.frontendErrorHooks.state.value.supportedTypes,
            )
            editor.frontendErrorHooks.add()
            testScope.runCurrent()
            val editing = assertIs<HookSettingsDialog.Editing>(editor.frontendErrorHooks.state.value.dialog)
            editor.frontendErrorHooks.updateDraft(editing.token) {
                it.copy(name = "fe-alert", command = "echo fe", environmentId = "env-1")
            }
            editor.frontendErrorHooks.save(editing.token)
            testScope.runCurrent()
            assertEquals(HookSettingsDialog.Hidden, editor.frontendErrorHooks.state.value.dialog)
            assertEquals(
                listOf(
                    NotificationHook("fe-alert", setOf(NotificationHookType.StopUnhandledError), "echo fe", "env-1"),
                ),
                settingsFlow.value.frontendErrorHooks,
            )
            assertEquals(listOf(initialBackendHook), settingsFlow.value.hooks)

            // Delete frontend error hook without touching backend hooks.
            editor.frontendErrorHooks.details("fe-alert")
            testScope.runCurrent()
            val details = assertIs<HookSettingsDialog.Details>(editor.frontendErrorHooks.state.value.dialog)
            editor.frontendErrorHooks.requestDelete(details.token)
            testScope.runCurrent()
            val deleting = assertIs<HookSettingsDialog.Deleting>(editor.frontendErrorHooks.state.value.dialog)
            editor.frontendErrorHooks.confirmDelete(deleting.token)
            testScope.runCurrent()
            assertTrue(settingsFlow.value.frontendErrorHooks.isEmpty())
            assertEquals(listOf(initialBackendHook), settingsFlow.value.hooks)
            assertTrue(calledRoutes.count { it == "G16" } >= 3)
        } finally {
            editor.close()
            global.close()
            testScope.runCurrent()
        }
    }
}
