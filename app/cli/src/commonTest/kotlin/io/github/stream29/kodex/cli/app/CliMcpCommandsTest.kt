package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.faketest.fakeDefaultBackendSettings
import io.github.stream29.kodex.app.faketest.fakeDeleteTestDirectory
import io.github.stream29.kodex.app.faketest.withFakeBackendServices
import io.github.stream29.kodex.cli.rpc.RpcServices
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.mcp.contract.McpOAuthConfiguration
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.rpc.client.RestoringRpcClient
import io.github.stream29.kodex.rpc.contract.GlobalRpc
import io.github.stream29.kodex.rpc.contract.http.FrontendBusiness
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.inmemory.withInMemoryRpc
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.OAuthAttemptFailureReason
import io.github.stream29.kodex.rpc.models.OAuthAttemptStarted
import io.github.stream29.kodex.rpc.models.OAuthAttemptState
import io.github.stream29.kodex.rpc.models.OAuthChallenge
import io.github.stream29.kodex.rpc.models.OAuthTarget
import kotlin.random.Random
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import kotlinx.rpc.registerService

val cliMcpCommandsTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("mcp add and remove configure HTTP/OAuth and Stdio servers cleanly without exposing env_id or secrets") {
        withMcpCliBackend { backend, runMcp ->
            val httpAdd = runMcp(
                "add", "notion",
                "--url", "https://mcp.notion.com/mcp",
                "--header", "Authorization=Bearer top-secret-token",
                "--oauth",
                "--client-id", "cli-id",
                "--client-secret", "super-client-secret",
                "--scope", "read,write",
                "--scope", "read",
                "--description", "Notion MCP",
            )
            assertEquals(0, httpAdd.code, httpAdd.stderr.joinToString("\n"))
            val addedJson = CliToolJson.decodeFromString(CliMcpAddOutput.serializer(), httpAdd.stdout.single())
            assertEquals("notion", addedJson.name)
            assertEquals("streamable_http", addedJson.transport)
            assertTrue(addedJson.enabled)
            assertEquals(true, addedJson.oauthEnabled)
            assertFalse("top-secret-token" in httpAdd.stdout.single())
            assertFalse("super-client-secret" in httpAdd.stdout.single())

            val storedHttp = assertIs<McpServerConfiguration.StreamableHttp>(backend.settings.mcpServers.getValue("notion"))
            assertEquals("https://mcp.notion.com/mcp", storedHttp.url)
            assertEquals("Bearer top-secret-token", storedHttp.headers.getValue("Authorization").value)
            assertEquals("Notion MCP", storedHttp.description)
            val oauth = assertIs<McpOAuthConfiguration.Uninitialized>(storedHttp.oauth)
            assertEquals("cli-id", oauth.client.clientId)
            assertEquals("super-client-secret", oauth.client.clientSecret?.value)
            assertEquals("https://kodex.example.test/oauth/mcp/callback", oauth.client.redirectUri)
            assertEquals(listOf("read", "write"), oauth.scopes)

            val stdioAdd = runMcp(
                "add", "filesystem",
                "--env", "MacBook Pro",
                "--command", "npx -y @modelcontextprotocol/server-filesystem /tmp",
                "--disabled",
            )
            assertEquals(0, stdioAdd.code, stdioAdd.stderr.joinToString("\n"))
            assertFalse("env-mac-001" in stdioAdd.stdout.single(), "CLI output must not leak raw env_id")
            val addedStdio = CliToolJson.decodeFromString(CliMcpAddOutput.serializer(), stdioAdd.stdout.single())
            assertEquals("filesystem", addedStdio.name)
            assertEquals("stdio", addedStdio.transport)
            assertFalse(addedStdio.enabled)
            assertEquals("MacBook Pro", addedStdio.envName)
            assertNull(addedStdio.oauthEnabled)

            val storedStdio = assertIs<McpServerConfiguration.Stdio>(backend.settings.mcpServers.getValue("filesystem"))
            assertEquals("env-mac-001", storedStdio.environmentId)
            assertEquals("npx -y @modelcontextprotocol/server-filesystem /tmp", storedStdio.command)
            assertFalse(storedStdio.enabled)

            val removed = runMcp("remove", "notion")
            assertEquals(0, removed.code, removed.stderr.joinToString("\n"))
            val removedJson = CliToolJson.decodeFromString(CliMcpRemoveOutput.serializer(), removed.stdout.single())
            assertEquals("notion", removedJson.name)
            assertTrue(removedJson.removed)
            assertFalse("notion" in backend.settings.mcpServers)
            assertTrue("filesystem" in backend.settings.mcpServers)
        }
    }

    test("mcp add and remove reject invalid transport, reserved names, unknown env, duplicates, and conflicts") {
        withMcpCliBackend { backend, runMcp ->
            val reserved = runMcp("add", "terminal", "--url", "https://example.test/mcp")
            assertTrue(reserved.code != 0)
            assertContains(reserved.stderr.single(), "reserved")

            val mixed = runMcp("add", "bad", "--url", "https://example.test/mcp", "--env", "MacBook Pro")
            assertTrue(mixed.code != 0)
            assertContains(mixed.stderr.single(), "not both")

            val missingTransport = runMcp("add", "bad")
            assertTrue(missingTransport.code != 0)
            assertContains(missingTransport.stderr.single(), "--url")

            val httpFlagsOnStdio = runMcp(
                "add", "bad",
                "--env", "MacBook Pro",
                "--command", "echo ok",
                "--oauth",
            )
            assertTrue(httpFlagsOnStdio.code != 0)
            assertContains(httpFlagsOnStdio.stderr.single(), "Stdio")

            val unknownEnv = runMcp("add", "bad", "--env", "env-mac-001", "--command", "echo ok")
            assertTrue(unknownEnv.code != 0)
            assertContains(unknownEnv.stderr.single(), "env-mac-001")

            val badHeader = runMcp("add", "bad", "--url", "https://example.test/mcp", "--header", "NoEqualsSecret")
            assertTrue(badHeader.code != 0)
            assertFalse("NoEqualsSecret" in badHeader.stderr.single())

            assertEquals(0, runMcp("add", "dup", "--url", "https://example.test/mcp").code)
            val duplicate = runMcp("add", "dup", "--url", "https://example.test/other")
            assertTrue(duplicate.code != 0)
            assertContains(duplicate.stderr.single(), "already exists")

            backend.forceCasConflict = true
            val addConflict = runMcp("add", "conflict-srv", "--url", "https://example.test/mcp")
            assertTrue(addConflict.code != 0)
            assertContains(addConflict.stderr.single(), "Settings conflict")

            val removeConflict = runMcp("remove", "dup")
            assertTrue(removeConflict.code != 0)
            assertContains(removeConflict.stderr.single(), "Settings conflict")
            backend.forceCasConflict = false

            val missingRemove = runMcp("remove", "missing-srv")
            assertTrue(missingRemove.code != 0)
            assertContains(missingRemove.stderr.single(), "not configured")
        }
    }

    test("mcp login and logout invoke OAuthAttempt and logoutMcpServer with cancellation cleanup and diagnostics") {
        withMcpCliBackend { backend, runMcp ->
            val login = runMcp("login", "notion")
            assertEquals(0, login.code, login.stderr.joinToString("\n"))
            assertEquals(listOf<OAuthTarget>(OAuthTarget.Mcp("notion")), backend.startedTargets)
            assertContains(login.stderr.single(), "https://auth.notion.test/authorize?state=abc")
            val loginJson = CliToolJson.decodeFromString(CliMcpLoginOutput.serializer(), login.stdout.single())
            assertEquals("notion", loginJson.name)
            assertEquals("committed", loginJson.status)

            val logout = runMcp("logout", "notion")
            assertEquals(0, logout.code, logout.stderr.joinToString("\n"))
            assertEquals(listOf("notion"), backend.loggedOutServers)
            val logoutJson = CliToolJson.decodeFromString(CliMcpLogoutOutput.serializer(), logout.stdout.single())
            assertEquals("notion", logoutJson.name)
            assertTrue(logoutJson.loggedOut)

            backend.nextTerminalState = OAuthAttemptState.Failed(OAuthAttemptFailureReason.ProviderDenied)
            val failed = runMcp("login", "notion")
            assertTrue(failed.code != 0)
            assertEquals(2, failed.stderr.size)
            assertContains(failed.stderr.last(), "ProviderDenied")

            backend.nextTerminalState = null
            backend.rejectStartWith = BusinessErrorCode.INVALID_OAUTH_TARGET
            val noOAuth = runMcp("login", "plain-http")
            assertTrue(noOAuth.code != 0)
            assertContains(noOAuth.stderr.single(), "does not support OAuth login")
            backend.rejectStartWith = null

            backend.rejectLogoutWith = BusinessErrorCode.MCP_SERVER_NOT_FOUND
            val missingLogout = runMcp("logout", "missing-srv")
            assertTrue(missingLogout.code != 0)
            assertContains(missingLogout.stderr.single(), "not configured")
        }
    }

    test("cancelling mcp login releases the pending OAuth attempt") {
        withMcpCliBackend { backend, runMcp ->
            val observing = CompletableDeferred<Unit>()
            backend.customObserveFlow = {
                flow {
                    observing.complete(Unit)
                    CompletableDeferred<OAuthAttemptState>().await()
                }
            }
            val job = launch { runMcp("login", "notion") }
            observing.await()
            job.cancelAndJoin()
            assertEquals(listOf(AttemptRef("AAAAAAAAAAAAAAAAAAAAAA")), backend.releasedAttempts)
        }
    }
}

private class McpCliBackend(delegate: GlobalRpc) : GlobalRpc by delegate {
    var settings: BackendSettings = fakeDefaultBackendSettings()
    var forceCasConflict: Boolean = false
    val startedTargets = mutableListOf<OAuthTarget>()
    val releasedAttempts = mutableListOf<AttemptRef>()
    val loggedOutServers = mutableListOf<String>()
    var nextTerminalState: OAuthAttemptState? = OAuthAttemptState.Committed
    var customObserveFlow: (() -> Flow<OAuthAttemptState>)? = null
    var rejectStartWith: BusinessErrorCode? = null
    var rejectLogoutWith: BusinessErrorCode? = null
    private val envList = listOf(
        EnvironmentDescriptor(
            environmentId = EnvironmentId("env-mac-001"),
            displayName = "MacBook Pro",
            osPlatform = OsPlatform.Macos,
            hostname = "macbook.local",
            capabilities = EnvironmentCapabilities(),
            status = EnvironmentStatus.Online,
        ),
    )

    override suspend fun getEnvironments(): List<EnvironmentDescriptor> = envList
    override suspend fun getSettings(): BackendSettings = settings
    override suspend fun compareAndSetSettings(expect: BackendSettings, update: BackendSettings): Boolean {
        if (forceCasConflict || settings != expect) return false
        settings = update
        return true
    }
}

private data class McpCliRunResult(val code: Int, val stdout: List<String>, val stderr: List<String>)

private fun interface McpCliRunner {
    suspend operator fun invoke(vararg args: String): McpCliRunResult
}

private suspend fun withMcpCliBackend(
    block: suspend kotlinx.coroutines.CoroutineScope.(McpCliBackend, McpCliRunner) -> Unit,
) {
    val root = Path(SystemTemporaryDirectory, "kodex-cli-mcp-${Random.nextLong()}")
    try {
        withFakeBackendServices(home = root) { backend ->
            val fake = McpCliBackend(backend.global)
            withInMemoryRpc(registerServices = { registerService<GlobalRpc> { fake } }) { client ->
                val base = RpcServices(RestoringRpcClient(client)).asFrontendBusiness()
                val global = object : GlobalBusiness by base.global {
                    override suspend fun startOAuthAttempt(target: OAuthTarget): OAuthAttemptStarted {
                        fake.rejectStartWith?.let { code ->
                            throw BusinessCallException(BusinessCallFailure.Reported(BusinessError(code, "req-oauth", BusinessEffect.NotApplied)))
                        }
                        fake.startedTargets += target
                        return OAuthAttemptStarted(
                            AttemptRef("AAAAAAAAAAAAAAAAAAAAAA"),
                            OAuthChallenge.BrowserRedirect("https://auth.notion.test/authorize?state=abc"),
                        )
                    }

                    override fun observeOAuthAttempt(ref: AttemptRef): Flow<OAuthAttemptState> =
                        fake.customObserveFlow?.invoke()
                            ?: flowOf(
                                OAuthAttemptState.WaitingForCallback,
                                fake.nextTerminalState ?: OAuthAttemptState.OutcomeUnknown,
                            )

                    override suspend fun releasePendingOAuthAttempt(ref: AttemptRef) {
                        fake.releasedAttempts += ref
                    }

                    override suspend fun logoutMcpServer(serverName: String) {
                        fake.rejectLogoutWith?.let { code ->
                            throw BusinessCallException(BusinessCallFailure.Reported(BusinessError(code, "req-logout", BusinessEffect.NotApplied)))
                        }
                        fake.loggedOutServers += serverName
                    }
                }
                val services = object : FrontendBusiness by base {
                    override val global: GlobalBusiness = global
                }
                suspend fun runMcp(vararg args: String): McpCliRunResult {
                    val stdout = mutableListOf<String>()
                    val stderr = mutableListOf<String>()
                    val code = dispatchCliWithToolRpc(
                        arguments = listOf("mcp") + args,
                        output = { message, isError -> (if (isError) stderr else stdout) += message },
                        resolveBackend = { CloudBackendConfig("https://kodex.example.test/", "operator-token") },
                        openServices = { _, use -> use(services) },
                    ) { leaf, invokeTool -> invokeTool(leaf as KodexToolLeafCommand) }
                    return McpCliRunResult(code, stdout, stderr)
                }
                kotlinx.coroutines.coroutineScope { block(fake, McpCliRunner { args -> runMcp(*args) }) }
            }
        }
    } finally {
        fakeDeleteTestDirectory(root)
    }
}
