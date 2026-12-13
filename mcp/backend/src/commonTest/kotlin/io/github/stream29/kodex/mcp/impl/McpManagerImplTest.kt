package io.github.stream29.kodex.mcp.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.mcp.contract.McpAuthenticationState
import io.github.stream29.kodex.mcp.contract.McpClient
import io.github.stream29.kodex.mcp.contract.McpClientState
import io.github.stream29.kodex.mcp.contract.McpConfigurationStore
import io.github.stream29.kodex.mcp.contract.McpOAuthClient
import io.github.stream29.kodex.mcp.contract.McpOAuthConfiguration
import io.github.stream29.kodex.mcp.contract.McpOAuthSummary
import io.github.stream29.kodex.mcp.contract.McpSecret
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import io.github.stream29.kodex.mcp.contract.McpService
import io.github.stream29.kodex.mcp.contract.McpTool
import io.github.stream29.kodex.mcp.contract.projectMcpServers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runCurrent
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
val mcpManagerImplTest by testSuite {
    test("servers state omits HTTP secrets and exposes stdio command, sorted HTTP header names, and OAuth summary") {
        val initialized = initializedOAuth()
        val store = TestMcpConfigurationStore(
            mapOf(
                "alpha" to McpServerConfiguration.StreamableHttp(
                    url = "https://alpha.example.test/mcp",
                    headers = mapOf(
                        "X-Trace" to McpSecret("trace-secret"),
                        "Authorization" to McpSecret("header-secret"),
                    ),
                    oauth = initialized,
                ),
                "beta" to McpServerConfiguration.Stdio(
                    command = "A_TOKEN=fixture-inline-secret stdio-mcp",
                    environmentId = "dev",
                ),
            ),
        )
        val manager = testScope.backgroundScope.McpManagerImpl(
            store = store,
            service = TestMcpService(),
            loginPreparer = { error("Login is not expected.") },
        )
        testScope.runCurrent()

        val snapshotText = manager.servers.value.toString()
        assertFalse("header-secret" in snapshotText)
        assertFalse("trace-secret" in snapshotText)
        assertFalse("access-token" in snapshotText)
        assertFalse("client-secret" in snapshotText)
        assertFalse("fixture-inline-secret" in snapshotText)
        assertTrue("stdio-mcp" in snapshotText)

        val alpha = manager.servers.value.single { it.serverName == "alpha" }
        assertEquals(listOf("Authorization", "X-Trace"), alpha.headerNames)
        assertEquals(McpAuthenticationState.Authorized, alpha.authentication)
        assertEquals(true, alpha.oauth?.hasClientSecret)

        val beta = manager.servers.value.single { it.serverName == "beta" }
        assertEquals("dev", beta.stdioEnvironmentId)
        assertEquals("A_TOKEN=fixture-inline-secret stdio-mcp", beta.stdioCommand)
        assertEquals(McpAuthenticationState.NotConfigured, beta.authentication)
        manager.close()
    }

    test("login preparation publishes the safe underlying failure in runtime authentication state") {
        val configuration = McpServerConfiguration.StreamableHttp(
            url = "https://example.test/mcp",
            headers = mapOf("X-Custom" to McpSecret("fixture-header-value")),
            oauth = McpOAuthConfiguration.Uninitialized(McpOAuthClient(clientId = "fixture")),
        )
        val manager = testScope.backgroundScope.McpManagerImpl(
            store = TestMcpConfigurationStore(mapOf("oauth" to configuration)),
            service = TestMcpService(),
            loginPreparer = {
                throw IllegalStateException("discovery failed", IllegalArgumentException("TLS failure: fixture-header-value"))
            },
        )
        try {
            val failure = assertFailsWith<IllegalStateException> {
                manager.loginWithPreparedCallback("oauth") { error("No callback should be installed") }
            }
            testScope.runCurrent()
            val authentication = assertIs<McpAuthenticationState.Failed>(manager.servers.value.single().authentication)
            assertEquals(failure.message, authentication.message)
            assertTrue("TLS failure" in authentication.message)
            assertFalse("fixture-header-value" in authentication.message)
        } finally {
            manager.close()
        }
    }

    test("loginWithPreparedCallback persists dynamic registration commits credentials and logs out") {
        val uninitialized = McpOAuthConfiguration.Uninitialized(
            client = McpOAuthClient(),
        )
        val registered = uninitialized.copy(
            client = uninitialized.client.copy(clientId = "registered-client"),
            resource = "https://oauth.example.test/mcp",
            scopes = listOf("tools.read"),
        )
        val store = TestMcpConfigurationStore(
            mapOf(
                "oauth" to McpServerConfiguration.StreamableHttp(
                    url = "https://oauth.example.test/mcp",
                    oauth = uninitialized,
                ),
            ),
        )
        val codeGate = CompletableDeferred<String>()
        var exchangedCode: String? = null
        val manager = testScope.backgroundScope.McpManagerImpl(
            store = store,
            service = TestMcpService(),
            loginPreparer = {
                PreparedMcpOAuthLogin(
                    preparedConfiguration = registered,
                    state = "test-state",
                    authorizationUrl = "https://issuer.example.test/authorize?state=test-state",
                    exchange = { code ->
                        exchangedCode = code
                        initializedOAuth().copy(
                            client = registered.client,
                            resource = registered.resource,
                            scopes = registered.scopes,
                        )
                    },
                )
            },
        )
        testScope.runCurrent()

        var observedPrepared: PreparedMcpOAuthLogin? = null
        val loginJob = launch {
            manager.loginWithPreparedCallback(
                serverName = "oauth",
                expectedRedirectUri = uninitialized.client.redirectUri,
            ) { prepared ->
                observedPrepared = prepared
                codeGate.await()
            }
        }
        testScope.runCurrent()

        assertEquals(registered, observedPrepared?.preparedConfiguration)
        assertEquals(
            registered,
            assertIs<McpServerConfiguration.StreamableHttp>(
                store.configurations.value.getValue("oauth"),
            ).oauth,
        )
        assertEquals(
            McpAuthenticationState.Authorizing,
            manager.servers.value.single().authentication,
        )

        codeGate.complete("accepted-code")
        loginJob.join()
        testScope.runCurrent()

        assertEquals("accepted-code", exchangedCode)
        assertIs<McpOAuthConfiguration.Initialized>(
            assertIs<McpServerConfiguration.StreamableHttp>(
                store.configurations.value.getValue("oauth"),
            ).oauth,
        )
        assertEquals(
            McpAuthenticationState.Authorized,
            manager.servers.value.single().authentication,
        )

        manager.logout("oauth")
        testScope.runCurrent()
        assertIs<McpOAuthConfiguration.Uninitialized>(
            assertIs<McpServerConfiguration.StreamableHttp>(
                store.configurations.value.getValue("oauth"),
            ).oauth,
        )
        assertEquals(
            McpAuthenticationState.LoginRequired,
            manager.servers.value.single().authentication,
        )
        manager.close()
    }

    test("commitConfigurationChange rejects stale login commit after server is removed and recreated") {
        val uninitialized = initializedOAuth().toUninitialized()
        val initial = mapOf(
            "oauth" to McpServerConfiguration.StreamableHttp(
                url = "https://oauth.example.test/mcp",
                oauth = uninitialized,
            ),
        )
        val store = TestMcpConfigurationStore(initial)
        val waiting = CompletableDeferred<String>()
        val manager = testScope.backgroundScope.McpManagerImpl(
            store = store,
            service = TestMcpService(),
            loginPreparer = {
                PreparedMcpOAuthLogin(
                    preparedConfiguration = uninitialized,
                    state = "state",
                    authorizationUrl = "https://issuer.example.test/authorize?state=state",
                    exchange = { initializedOAuth() },
                )
            },
        )
        testScope.runCurrent()

        var loginFailure: Throwable? = null
        val loginJob = launch {
            try {
                manager.loginWithPreparedCallback("oauth") { waiting.await() }
            } catch (failure: Throwable) {
                loginFailure = failure
            }
        }
        testScope.runCurrent()
        assertTrue(loginJob.isActive)

        assertTrue(
            manager.commitConfigurationChange(initial, emptyMap()) {
                store.configurations.value = emptyMap()
                true
            },
        )
        testScope.runCurrent()
        assertEquals(emptyList(), manager.servers.value)

        // Recreate with identical config; the stale login must still be rejected.
        assertTrue(
            manager.commitConfigurationChange(emptyMap(), initial) {
                store.configurations.value = initial
                true
            },
        )
        waiting.complete("accepted-code")
        loginJob.join()
        testScope.runCurrent()

        assertIs<IllegalStateException>(loginFailure)
        assertIs<McpOAuthConfiguration.Uninitialized>(
            assertIs<McpServerConfiguration.StreamableHttp>(
                store.configurations.value.getValue("oauth"),
            ).oauth,
        )
        manager.close()
    }

    test("projectMcpServers preserves complete oauth summary and masks disabled client runtime state") {
        val oauth = initializedOAuth()
        val configs = mapOf(
            "disabled-oauth" to McpServerConfiguration.StreamableHttp(
                url = "https://oauth.example.test/mcp",
                oauth = oauth,
                enabled = false,
            ),
        )
        val projected = projectMcpServers(
            configs = configs,
            clients = mapOf("disabled-oauth" to TestMcpClient("disabled-oauth")),
            authStates = emptyMap(),
        ).single()

        assertFalse(projected.enabled)
        assertNull(projected.connection)
        assertEquals(0, projected.toolCount)
        assertEquals(McpAuthenticationState.Authorized, projected.authentication)
        assertEquals(
            McpOAuthSummary(
                clientId = "client-id",
                hasClientSecret = true,
                redirectUri = oauth.client.redirectUri,
                authorizationEndpoint = "https://issuer.example.test/authorize",
                tokenEndpoint = "https://issuer.example.test/token",
                resource = "https://resource.example.test",
                scopes = listOf("tools.read"),
            ),
            projected.oauth,
        )
    }

    test("reconnectDelegatesOnlyToPublishedServiceClient") {
        val client = TestMcpClient("server")
        val manager = testScope.backgroundScope.McpManagerImpl(
            store = TestMcpConfigurationStore(
                mapOf("server" to McpServerConfiguration.Stdio("server", "dev")),
            ),
            service = TestMcpService(mapOf("server" to client)),
            loginPreparer = { error("Login is not expected.") },
        )

        manager.reconnect("server")
        assertEquals(1, client.reconnectCount)
        assertFailsWith<IllegalArgumentException> { manager.reconnect("missing") }
        manager.close()
    }
}

private class TestMcpConfigurationStore(
    initial: Map<String, McpServerConfiguration> = emptyMap(),
) : McpConfigurationStore {
    private val mutex = Mutex()
    override val configurations = MutableStateFlow(initial)

    override suspend fun update(
        transform: (Map<String, McpServerConfiguration>) -> Map<String, McpServerConfiguration>,
    ): Map<String, McpServerConfiguration> =
        mutex.withLock {
            val updated = transform(configurations.value)
            configurations.value = updated
            updated
        }
}

private class TestMcpService(
    initialClients: Map<String, McpClient> = emptyMap(),
) : McpService {
    override val clients: StateFlow<Map<String, McpClient>> = MutableStateFlow(initialClients)
    override val authentication: StateFlow<Map<String, McpAuthenticationState>> =
        MutableStateFlow(emptyMap())

    override fun close(): Unit = Unit
}

private class TestMcpClient(
    override val serverName: String,
) : McpClient {
    override val state: StateFlow<McpClientState> = MutableStateFlow(McpClientState.Healthy)
    var reconnectCount: Int = 0

    override fun listTools(): List<McpTool> = emptyList()

    override suspend fun reconnect() {
        reconnectCount += 1
    }
}

private fun initializedOAuth(): McpOAuthConfiguration.Initialized =
    McpOAuthConfiguration.Initialized(
        client = McpOAuthClient(
            clientId = "client-id",
            clientSecret = McpSecret("client-secret"),
            authorizationEndpoint = "https://issuer.example.test/authorize",
            tokenEndpoint = "https://issuer.example.test/token",
        ),
        resource = "https://resource.example.test",
        scopes = listOf("tools.read"),
        resolvedAuthorizationEndpoint = "https://issuer.example.test/authorize",
        resolvedTokenEndpoint = "https://issuer.example.test/token",
        accessToken = McpSecret("access-token"),
        refreshToken = McpSecret("refresh-token"),
        expiresAtEpochSeconds = 1_800_000_000,
    )

private fun McpOAuthConfiguration.Initialized.toUninitialized() =
    McpOAuthConfiguration.Uninitialized(
        client = client,
        resource = resource,
        scopes = scopes,
    )
