package io.github.stream29.kodex.rpc.server

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.app.settings.contract.ToolRoutingSettings
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.cli.settings.UnifiedSettingsStore
import io.github.stream29.kodex.mcp.contract.*
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.ModelsResponse
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.contract.OpenAiModelCatalogFetchResult
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.openai.modelcatalog.ProviderCatalogConfig
import io.github.stream29.kodex.openai.modelcatalog.ownedProviderModelCatalog
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.NotificationHook
import io.github.stream29.kodex.rpc.models.NotificationHookType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.test.*

val backendGlobalStateTest by testSuite(testConfig = TestConfig.testScope(isEnabled = false)) {
    test("stdio environment admission checks only added or rebound settings entries") {
        val checked = mutableListOf<String>()
        val allowed = mutableSetOf("old", "new")
        withGlobalFixture(isStdioEnvironmentAvailable = { id -> checked += id; id in allowed }) { global, _, persistence ->
            val initial = global.settings.value
            val old = McpServerConfiguration.Stdio("never-run", "old", enabled = false)
            val added = initial.copy(mcpServers = initial.mcpServers + ("stdio" to old))
            assertTrue(global.compareAndSetSettings(initial, added))
            assertEquals(listOf("old"), checked)
            allowed.remove("old") // The environment was subsequently revoked.

            val edited = added.copy(mcpServers = added.mcpServers + ("stdio" to old.copy(
                command = "edited-command", enabled = true, description = "Other settings may still change",
            )))
            assertTrue(global.compareAndSetSettings(added, edited))
            assertEquals(listOf("old"), checked)
            val invalid = edited.copy(mcpServers = edited.mcpServers + ("stdio" to old.copy(environmentId = "unknown")))
            assertFalse(global.compareAndSetSettings(added, invalid))
            assertEquals(listOf("old"), checked)
            val beforeReject = persistence.revision
            assertFailsWith<IllegalArgumentException> { global.compareAndSetSettings(edited, invalid) }
            val renamed = edited.copy(mcpServers = edited.mcpServers - "stdio" + ("renamed" to old))
            assertFailsWith<IllegalArgumentException> { global.compareAndSetSettings(edited, renamed) }
            assertEquals(beforeReject, persistence.revision)
            assertEquals(edited, global.settings.value)

            val rebound = edited.copy(mcpServers = edited.mcpServers + ("stdio" to old.copy(environmentId = "new")))
            assertTrue(global.compareAndSetSettings(edited, rebound))
            assertEquals(listOf("old", "unknown", "old", "new"), checked)
        }
    }

    test("backend and frontend proposals reject ABA during environment admission without replaying it") {
        lateinit var store: UnifiedSettingsStore
        val hook = NotificationHook("err", setOf(NotificationHookType.StopUnhandledError), "echo err", "frontend")
        val checked = mutableListOf<String>()
        withGlobalFixture(isStdioEnvironmentAvailable = { id ->
            checked += id
            val before = store.current
            when (id) {
                "backend" -> {
                    val other = before.backend.copy(toolRouting = ToolRoutingSettings(webSearchProviderId = "other"))
                    assertTrue(store.backendStore.compareAndSet(before.backend, other))
                    assertTrue(store.backendStore.compareAndSet(other, before.backend))
                }
                "frontend" -> {
                    val other = before.frontend.copy(hooks = listOf(hook))
                    assertTrue(store.compareAndSetFrontend(before.frontend, other))
                    assertTrue(store.compareAndSetFrontend(other, before.frontend))
                }
                else -> error("Unexpected environment: $id")
            }
            true
        }) { global, _, persistence ->
            store = global.unified
            val initial = store.current
            val stdio = McpServerConfiguration.Stdio("never-run", "backend", enabled = false)
            val update = initial.backend.copy(mcpServers = initial.backend.mcpServers + ("stdio" to stdio))
            assertFalse(global.compareAndSetSettings(initial.backend, update))
            assertEquals(initial.copy(revision = 2L), persistence.current)
            assertFalse(global.compareAndSetFrontendSettings(initial.frontend, initial.frontend.copy(hooks = listOf(hook))))
            assertEquals(initial.copy(revision = 4L), persistence.current)
            assertEquals(persistence.current, store.current)
            assertEquals(listOf("backend", "frontend"), checked)
        }
    }

    test("complete snapshot preserves secrets and a same-value CAS never writes") {
        withGlobalFixture { global, _, persistence ->
            val initial = global.settings.value
            assertTrue(global.compareAndSetSettings(initial, initial))
            assertNull(persistence.current)
            assertEquals(0L, global.unified.current.revision)
            val config = assertIs<McpServerConfiguration.StreamableHttp>(initial.mcpServers["alpha"])
            assertEquals(McpSecret("header-secret"), config.headers["Authorization"])
            val oauth = assertIs<McpOAuthConfiguration.Initialized>(config.oauth)
            assertEquals(McpSecret("access-token"), oauth.accessToken)
            global.mcpServers.first { it.size == 1 }.single().let {
                assertFalse(it.enabled)
                assertEquals(listOf("Authorization"), it.headerNames)
                assertFalse("header-secret" in it.toString())
                assertFalse("access-token" in it.toString())
            }
        }
    }
    test("background credential refresh makes the complete stale CAS fail") {
        withGlobalFixture { global, _, persistence ->
            val old = global.settings.value
            global.mcpConfigurations.update { current ->
                val config = current.getValue("alpha") as McpServerConfiguration.StreamableHttp
                val oauth = config.oauth as McpOAuthConfiguration.Initialized
                current + ("alpha" to config.copy(oauth = oauth.copy(accessToken = McpSecret("new-token"))))
            }
            assertFalse(global.compareAndSetSettings(old, old.copy(toolRouting = ToolRoutingSettings(webSearchProviderId = "cred-1"))))
            assertEquals(1L, persistence.revision)
            assertEquals(null, global.settings.value.toolRouting.webSearchProviderId)
            val current = global.settings.value
            assertTrue(global.compareAndSetSettings(current, current.copy(toolRouting = ToolRoutingSettings(webSearchProviderId = "cred-1"))))
            val saved = UnifiedSettingsStore.open(persistence, old).current.backend
            assertEquals(global.settings.value, saved)
        }
    }
    test("invalid configuration fails before persistence and does not become CAS false") {
        withGlobalFixture { global, _, persistence ->
            val initial = global.settings.value
            assertFailsWith<IllegalArgumentException> {
                global.compareAndSetSettings(initial, initial.copy(mcpServers = mapOf(
                    " " to McpServerConfiguration.Stdio("never-run", "dev", enabled = false),
                )))
            }
            assertNull(persistence.current)
            assertEquals(initial, global.settings.value)
            // A stale proposal is rejected by comparison, not validated against a different snapshot.
            assertFalse(global.compareAndSetSettings(initial.copy(mcpServers = emptyMap()),
                initial.copy(mcpServers = mapOf("" to McpServerConfiguration.Stdio("never-run", "dev")))))
        }
    }
    test("rename requires OAuth reset while nonidentity edits preserve complete credentials") {
        withGlobalFixture { global, _, _ ->
            val initial = global.settings.value
            val config = initial.mcpServers.getValue("alpha") as McpServerConfiguration.StreamableHttp
            assertFailsWith<IllegalArgumentException> {
                global.compareAndSetSettings(initial, initial.copy(mcpServers = mapOf("renamed" to config)))
            }
            assertFailsWith<IllegalArgumentException> {
                global.compareAndSetSettings(initial, initial.copy(mcpServers =
                    mapOf("alpha" to config.copy(url = "https://other.example.test/mcp"))))
            }
            val changed = initial.copy(mcpServers = mapOf("alpha" to config.copy(
                headers = config.headers + ("X-Custom" to McpSecret("another-secret")),
            )))
            assertTrue(global.compareAndSetSettings(initial, changed))
            val oauth = config.oauth as McpOAuthConfiguration.Initialized
            val renamed = changed.copy(mcpServers = mapOf("renamed" to config.copy(
                oauth = McpOAuthConfiguration.Uninitialized(oauth.client, oauth.resource, oauth.scopes),
            )))
            assertTrue(global.compareAndSetSettings(changed, renamed))
            global.mcpServers.first { it.singleOrNull()?.serverName == "renamed" }
        }
    }
    test("failed persistence leaves the previous settings unchanged") {
        withGlobalFixture { global, _, persistence ->
            val initial = global.settings.value
            persistence.beforeSave = { error("Synthetic persistence failure.") }
            assertFailsWith<IllegalStateException> {
                global.compareAndSetSettings(initial, initial.copy(toolRouting = ToolRoutingSettings(webSearchProviderId = "cred-1")))
            }
            assertEquals(initial, global.settings.value)
            assertNull(persistence.current)
            persistence.beforeSave = {}
            assertTrue(global.compareAndSetSettings(initial, initial.copy(toolRouting = ToolRoutingSettings(webSearchProviderId = "cred-1"))))
        }
    }
    test("CAS publication and a queued token write share the actual store lock") {
        kotlinx.coroutines.coroutineScope {
            withGlobalFixture { global, _, persistence ->
                val initial = global.settings.value
                val entered = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                persistence.beforeSave = { entered.complete(Unit); release.await() }
                val cas = async {
                    global.compareAndSetSettings(initial, initial.copy(toolRouting = ToolRoutingSettings(webSearchProviderId = "cred-1")))
                }
                entered.await()
                val refresh = async(start = CoroutineStart.UNDISPATCHED) {
                    global.mcpConfigurations.update { current -> current - "alpha" }
                }
                assertFalse(refresh.isCompleted)
                persistence.beforeSave = {}
                release.complete(Unit)
                assertTrue(cas.await())
                refresh.await()
                assertEquals("cred-1", global.settings.value.toolRouting.webSearchProviderId)
                assertEquals(emptyMap(), global.settings.value.mcpServers)
                assertEquals(2L, persistence.revision)
            }
        }
    }
    test("observing and cancelling one frontend does not close shared resources") {
        withGlobalFixture { global, service, _ ->
            kotlinx.coroutines.coroutineScope {
                val observer = launch(start = CoroutineStart.UNDISPATCHED) { global.mcpServers.collect() }
                observer.cancelAndJoin()
                assertFalse(service.closed)
                assertTrue(global.compareAndSetSettings(global.settings.value, global.settings.value))
            }
            assertFailsWith<IllegalArgumentException> { global.reconnectMcpServer("missing") }
        }
    }
    test("context projection follows source settings") {
        withGlobalFixture { global, _, _ ->
            val initial = global.settings.value
            val source = initial.contextSources.copy(agentsHomeEnabled = false)
            assertTrue(global.compareAndSetSettings(initial, initial.copy(contextSources = source)))
            val context = global.contextSettings.first { it.sources == source }
            assertFalse(context.sources.agentsHomeEnabled)
        }
    }
    test("model bootstrap preserves source order under the backend owner") {
        val expected = listOf("z-model", "a-model").map { ModelInfo(OpenAiModelId(it), it) }
        val client = mockOpenAiClient { fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(ModelsResponse(expected)) } }
        withGlobalFixture(client) { global, _, _ ->
            assertEquals(expected, global.models.first { it == expected })
        }
    }
    test("backend exit cancels and joins model refresh without relying on explicit frontend close") {
        val entered = CompletableDeferred<Unit>()
        val cleaned = CompletableDeferred<Unit>()
        val client = mockOpenAiClient {
            fetchModelCatalog {
                try { entered.complete(Unit); awaitCancellation() }
                finally { cleaned.complete(Unit) }
            }
        }
        withGlobalFixture(client) { _, _, _ -> entered.await() }
        assertTrue(cleaned.isCompleted)
    }
    test("real MCP service reconciles CAS enable disable and rename without frontend reconnect") {
        val initial = globalDefaults().copy(mcpServers = mapOf(
            "alpha" to McpServerConfiguration.StreamableHttp(
                "https://never-contacted.example.test/mcp",
                oauth = McpOAuthConfiguration.Uninitialized(McpOAuthClient(clientId = "test-client")),
                enabled = false,
            ),
        ))
        val unified = UnifiedSettingsStore.open(InMemoryUnifiedSettingsPersistence(), initial)
        kotlinx.coroutines.coroutineScope {
            val catalog = ownedProviderModelCatalog(
                client = mockOpenAiClient { fetchModelCatalog { awaitCancellation() } },
                config = testCatalogConfig,
            )
            try {
                withBackendGlobalState(
                    unified, catalog,
                    tokenRefresher = { error("No initialized credentials in this test.") },
                    loginPreparer = { error("No login in this test.") },
                ) { global ->
                    global.mcpServers.first { it.singleOrNull()?.enabled == false }
                    assertTrue(global.mcpService.clients.value.isEmpty())
                    val config = initial.mcpServers.getValue("alpha") as McpServerConfiguration.StreamableHttp
                    val enabled = initial.copy(mcpServers = mapOf("alpha" to config.copy(enabled = true)))
                    assertTrue(global.compareAndSetSettings(initial, enabled))
                    val first = global.mcpService.clients.first { "alpha" in it }.getValue("alpha")
                    first.state.first { it == McpClientState.AuthenticationBlocked }
                    assertTrue(global.compareAndSetSettings(enabled, enabled))
                    assertSame(first, global.mcpService.clients.value["alpha"])
                    val renamed = enabled.copy(mcpServers = mapOf("beta" to config.copy(enabled = true)))
                    assertTrue(global.compareAndSetSettings(enabled, renamed))
                    val next = global.mcpService.clients.first { "beta" in it && "alpha" !in it }.getValue("beta")
                    assertNotSame(first, next)
                    assertTrue(global.compareAndSetSettings(renamed, initial))
                    global.mcpService.clients.first { it.isEmpty() }
                    global.mcpServers.first { it.singleOrNull()?.serverName == "alpha" && !it.single().enabled }
                }
            } finally {
                catalog.close()
            }
        }
    }
    test("backend and frontend hook CAS validate added or changed environment ids while keeping unchanged bindings") {
        val available = mutableSetOf("env-live")
        withGlobalFixture(isStdioEnvironmentAvailable = { it in available }) { global, _, _ ->
            val backendInitial = global.settings.value
            val validBackendHook = io.github.stream29.kodex.rpc.models.NotificationHook(
                "notify", setOf(io.github.stream29.kodex.rpc.models.NotificationHookType.StopAssistantMessage),
                "echo ok", "env-live",
            )
            assertTrue(global.compareAndSetSettings(backendInitial, backendInitial.copy(hooks = listOf(validBackendHook))))

            // Reject adding a hook targeting a missing/revoked environment.
            val currentBackend = global.settings.value
            val invalidBackendHook = validBackendHook.copy(name = "bad", environmentId = "env-revoked")
            val backendFailure = assertFailsWith<IllegalArgumentException> {
                global.compareAndSetSettings(currentBackend, currentBackend.copy(hooks = currentBackend.hooks + invalidBackendHook))
            }
            assertTrue(backendFailure.cause is GlobalOperationRejected)

            // Revoking env-live later does not block unrelated edits when the existing hook binding is unchanged.
            available.remove("env-live")
            assertTrue(global.compareAndSetSettings(currentBackend, currentBackend.copy(toolRouting = ToolRoutingSettings(webSearchProviderId = "cred-2"))))

            // Frontend hooks enforce the same environment validation.
            val frontendInitial = global.unified.current.frontend
            val invalidFrontendHook = io.github.stream29.kodex.rpc.models.NotificationHook(
                "err", setOf(io.github.stream29.kodex.rpc.models.NotificationHookType.StopUnhandledError),
                "echo err", "env-revoked",
            )
            val frontendFailure = assertFailsWith<IllegalArgumentException> {
                global.compareAndSetFrontendSettings(frontendInitial, frontendInitial.copy(hooks = listOf(invalidFrontendHook)))
            }
            assertTrue(frontendFailure.cause is GlobalOperationRejected)
            available.add("env-live")
            val validFrontendHook = invalidFrontendHook.copy(environmentId = "env-live")
            assertTrue(global.compareAndSetFrontendSettings(frontendInitial, frontendInitial.copy(hooks = listOf(validFrontendHook))))
        }
    }
    test("projectedMcpServers preserves oauth summary and persisted authentication immediately after settings mutations") {
        withGlobalFixture { global, _, _ ->
            val toggled = global.setMcpServerEnabled("alpha", enabled = true)
            assertTrue(toggled.enabled)
            assertEquals(McpAuthenticationState.Authorized, toggled.authentication)
            val oauthSummary = assertNotNull(toggled.oauth)
            assertEquals("client-id", oauthSummary.clientId)
            assertFalse(oauthSummary.hasClientSecret)

            val current = global.settings.value
            val uninitialized = McpServerConfiguration.StreamableHttp(
                url = "https://oauth2.example.test/mcp",
                oauth = McpOAuthConfiguration.Uninitialized(
                    client = McpOAuthClient(
                        clientId = "oauth2-client",
                        clientSecret = McpSecret("oauth2-secret"),
                        authorizationEndpoint = "https://oauth2.example.test/auth",
                        tokenEndpoint = "https://oauth2.example.test/token",
                    ),
                    resource = "https://oauth2.example.test/mcp",
                    scopes = listOf("tools.read"),
                ),
            )
            assertTrue(global.compareAndSetSettings(current, current.copy(mcpServers = current.mcpServers + ("beta" to uninitialized))))
            val beta = global.projectedMcpServers().single { it.serverName == "beta" }
            assertEquals(McpAuthenticationState.LoginRequired, beta.authentication)
            assertEquals(
                McpOAuthSummary(
                    clientId = "oauth2-client",
                    hasClientSecret = true,
                    redirectUri = uninitialized.oauth!!.client.redirectUri,
                    authorizationEndpoint = "https://oauth2.example.test/auth",
                    tokenEndpoint = "https://oauth2.example.test/token",
                    resource = "https://oauth2.example.test/mcp",
                    scopes = listOf("tools.read"),
                ),
                beta.oauth,
            )
            assertFalse("oauth2-secret" in beta.toString())
        }
    }
}

private val testCatalogConfig = ProviderCatalogConfig("test", ProviderTarget("https://example.invalid", "test-token"))

private suspend fun withGlobalFixture(
    client: OpenAiClient = mockOpenAiClient { fetchModelCatalog { awaitCancellation() } },
    isStdioEnvironmentAvailable: (suspend (String) -> Boolean)? = null,
    block: suspend (BackendGlobalState, GlobalTestMcpService, InMemoryUnifiedSettingsPersistence) -> Unit,
) {
    val persistence = InMemoryUnifiedSettingsPersistence()
    val service = GlobalTestMcpService()
    val unified = UnifiedSettingsStore.open(persistence, globalDefaults())
    kotlinx.coroutines.coroutineScope {
        val catalog = ownedProviderModelCatalog(client, testCatalogConfig)
        try {
            withBackendGlobalState(
                unified, catalog,
                loginPreparer = { error("No browser login in this fixture.") },
                serviceFactory = { _, _ -> service },
                isStdioEnvironmentAvailable = isStdioEnvironmentAvailable,
            ) { global -> block(global, service, persistence) }
        } finally {
            catalog.close()
        }
    }
    assertTrue(service.closed)
}

private class GlobalTestMcpService : McpService {
    override val clients = MutableStateFlow<Map<String, McpClient>>(emptyMap())
    override val authentication = MutableStateFlow<Map<String, McpAuthenticationState>>(emptyMap())
    var closed = false
    override fun close() { closed = true }
}

private fun globalDefaults(): BackendSettings = BackendSettings(
    contextSources = AgentContextSourceSettings(),
    newSession = KodexNewSessionSettings(),
    sessionTitle = SessionTitleSettings(),
    mcpServers = mapOf("alpha" to McpServerConfiguration.StreamableHttp(
        "https://example.test/mcp", headers = mapOf("Authorization" to McpSecret("header-secret")),
        oauth = McpOAuthConfiguration.Initialized(
            McpOAuthClient(clientId = "client-id"), resolvedAuthorizationEndpoint = "https://example.test/auth",
            resolvedTokenEndpoint = "https://example.test/token", accessToken = McpSecret("access-token"),
        ), enabled = false,
    )),
)
