@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.rpc.server

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.cli.auth.BackendOpenAiCredentialStore
import io.github.stream29.kodex.cli.auth.CredentialWritePayload
import io.github.stream29.kodex.cli.auth.InMemoryOpenAiCredentialRepository
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.cli.settings.UnifiedSettingsStore
import io.github.stream29.kodex.mcp.contract.McpAuthenticationState
import io.github.stream29.kodex.mcp.contract.McpClient
import io.github.stream29.kodex.mcp.contract.McpOAuthClient
import io.github.stream29.kodex.mcp.contract.McpOAuthConfiguration
import io.github.stream29.kodex.mcp.contract.McpSecret
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import io.github.stream29.kodex.mcp.contract.McpService
import io.github.stream29.kodex.mcp.impl.McpOAuthLoginPreparer
import io.github.stream29.kodex.mcp.impl.PreparedMcpOAuthLogin
import io.github.stream29.kodex.openai.OpenAiAuthState
import io.github.stream29.kodex.openai.OpenAiAuthorizationCodeExchange
import io.github.stream29.kodex.openai.OpenAiDeviceCodeAuthorization
import io.github.stream29.kodex.openai.OpenAiDeviceCodeChallenge
import io.github.stream29.kodex.openai.OpenAiDeviceCodePoll
import io.github.stream29.kodex.openai.OpenAiLoginAuthorization
import io.github.stream29.kodex.openai.OpenAiLoginError
import io.github.stream29.kodex.openai.OpenAiLoginResult
import io.github.stream29.kodex.openai.OpenAiResult
import io.github.stream29.kodex.openai.OpenAiSubscriptionTokenRefresh
import io.github.stream29.kodex.openai.OpenAiSubscriptionTokens
import io.github.stream29.kodex.openai.client.contract.OpenAiLoginClient
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.OAuthAttemptFailureReason
import io.github.stream29.kodex.rpc.models.OAuthAttemptState
import io.github.stream29.kodex.rpc.models.OAuthAuthorization
import io.github.stream29.kodex.rpc.models.OAuthChallenge
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.shellclient.Shell
import io.github.stream29.kodex.utils.shellclient.ShellType
import io.ktor.http.URLBuilder
import io.ktor.http.Url
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

val backendOAuthTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("backend-owned Device Code flow commits OpenAI credential without changing activeCredentialId") {
        withOAuth { f ->
            val listener = OwnedIntegrationListener(McpRedirect)
            val owned = f.ownedOAuth(this, listener)
            try {
                val polls = Channel<CompletableDeferred<OpenAiLoginResult<OpenAiDeviceCodePoll>>>(Channel.UNLIMITED)
                f.login.poll = {
                    val reply = CompletableDeferred<OpenAiLoginResult<OpenAiDeviceCodePoll>>()
                    polls.send(reply)
                    reply.await()
                }
                val target = OAuthTarget.OpenAi(OpenAiOAuthTarget.CreateNew("work"))
                val observation = observeOAuth(owned.start(target))
                val challenge = assertIs<OAuthChallenge.DeviceCode>(observation.authorization.challenge)
                assertEquals("https://auth.openai.com/codex/device", challenge.verificationUrl)
                assertEquals("WORK-CODE", challenge.userCode)
                assertNull(listener.armedState)

                polls.receive().complete(OpenAiResult.Success(OpenAiDeviceCodePoll.Pending))
                polls.receive().complete(
                    OpenAiResult.Success(
                        OpenAiDeviceCodePoll.Authorized(
                            OpenAiDeviceCodeAuthorization("auth-code", "chal", "verif"),
                        ),
                    ),
                )
                observation.awaitCommitted()

                assertEquals(1, f.login.exchanged.size)
                assertEquals("https://auth.openai.com/deviceauth/callback", f.login.exchanged.single().redirectUri)
                assertEquals(null, f.selected.value)
                assertEquals(OpenAiAuthState.Unavailable.NotSelected, f.credentials.state.value)

                val created = f.credentials.credentials.value.single()
                assertEquals("work", created.label)
                f.selected.value = created.id
                f.credentials.state.first { it is OpenAiAuthState.Authenticated }
            } finally {
                owned.closeAndJoin()
            }
        }
    }

    test("Device Code cancel stops polling immediately and rejects relogin to missing credential") {
        withOAuth { f ->
            val sink = RecordingProjectionSink()
            val owned = f.ownedOAuth(this, OwnedIntegrationListener(McpRedirect))
            try {
                val missingStarted = runCatching {
                    owned.start(OAuthTarget.OpenAi(OpenAiOAuthTarget.Relogin("missing-id")), sink)
                }
                assertTrue(missingStarted.isFailure)

                var pollCalls = 0
                val inPollWait = CompletableDeferred<Unit>()
                val pollGate = CompletableDeferred<Unit>()
                f.login.poll = {
                    pollCalls++
                    inPollWait.complete(Unit)
                    pollGate.await()
                    OpenAiResult.Success(OpenAiDeviceCodePoll.Pending)
                }
                val started = owned.start(OAuthTarget.OpenAi(OpenAiOAuthTarget.CreateNew("cancel-test")), sink)
                assertIs<OAuthChallenge.DeviceCode>(started.challenge)
                inPollWait.await()
                owned.cancel(started.ref, sink)
                val terminal = sink.waitTerminal(started.ref)
                assertEquals(OAuthAttemptState.Cancelled, terminal)
                assertEquals(1, pollCalls)
            } finally {
                owned.closeAndJoin()
            }
        }
    }

    test("Device Code timeout uses 15 minute deadline and emits Expired without polluting credentials") {
        withOAuth { f ->
            val deadlineStarted = CompletableDeferred<CompletableDeferred<Unit>>()
            val sink = RecordingProjectionSink()
            val owned = BackendOwnedOAuth(
                scope = this,
                candidates = { emptyList() },
                begin = f.oauth::begin,
                waitingState = f.oauth::waitingState,
                holdPendingDeadline = f.oauth::holdPendingDeadline,
                complete = f.oauth::complete,
                cancelInner = f.oauth::cancel,
                releaseInner = f.oauth::abandonPending,
                openListener = { _, _ -> OwnedIntegrationListener(McpRedirect) },
                prepareOpenAiDeviceCode = f.oauth::prepareOpenAiDeviceCode,
                pollOpenAiDeviceCode = f.oauth::pollOpenAiDeviceCode,
                completeOpenAiDeviceCode = f.oauth::completeOpenAiDeviceCode,
                timing = OAuthAttemptTiming(
                    awaitDeadline = { stage, duration ->
                        if (stage == OAuthDeadlineStage.PrepareAndWait) {
                            assertTrue(duration in 14.minutes..15.minutes, "Expected ~15m deadline, got $duration")
                            val gate = CompletableDeferred<Unit>()
                            deadlineStarted.complete(gate)
                            gate.await()
                        } else {
                            awaitCancellation()
                        }
                    },
                    deviceCodePollWait = { awaitCancellation() },
                ),
            )
            try {
                f.login.poll = { OpenAiResult.Success(OpenAiDeviceCodePoll.Pending) }
                val started = owned.start(OAuthTarget.OpenAi(OpenAiOAuthTarget.CreateNew("timeout-test")), sink)
                deadlineStarted.await().complete(Unit)
                assertEquals(OAuthAttemptState.Expired, sink.waitTerminal(started.ref))
                assertTrue(f.credentials.credentials.value.isEmpty())
            } finally {
                owned.closeAndJoin()
            }
        }
    }

    test("Device Code provider error terminates with ProviderDenied and does not exchange tokens") {
        withOAuth { f ->
            val sink = RecordingProjectionSink()
            val owned = f.ownedOAuth(this, OwnedIntegrationListener(McpRedirect))
            try {
                f.login.poll = {
                    OpenAiResult.Failure(OpenAiLoginError(400, "access_denied"))
                }
                val started = owned.start(OAuthTarget.OpenAi(OpenAiOAuthTarget.CreateNew("denied")), sink)
                assertEquals(
                    OAuthAttemptState.Failed(OAuthAttemptFailureReason.ProviderDenied),
                    sink.waitTerminal(started.ref),
                )
                assertTrue(f.login.exchanged.isEmpty())
            } finally {
                owned.closeAndJoin()
            }
        }
    }

    test("Relogin does not resurrect a credential deleted during Device Code login") {
        withOAuth { f ->
            val existing = f.repository.createNew(
                id = "cred-relogin",
                label = "primary",
                payload = CredentialWritePayload.fromTokens(oauthTokens(), Clock.System.now()),
                now = Clock.System.now(),
            )
            assertIs<io.github.stream29.kodex.cli.auth.CreateCredentialResult.Success>(existing)
            f.credentials.syncFromRepository()

            val pollGate = CompletableDeferred<Unit>()
            f.login.poll = {
                pollGate.await()
                OpenAiResult.Success(
                    OpenAiDeviceCodePoll.Authorized(OpenAiDeviceCodeAuthorization("c", "ch", "v")),
                )
            }
            val sink = RecordingProjectionSink()
            val owned = f.ownedOAuth(this, OwnedIntegrationListener(McpRedirect))
            try {
                val started = owned.start(OAuthTarget.OpenAi(OpenAiOAuthTarget.Relogin("cred-relogin")), sink)
                // Concurrent delete without cancel (simulates out-of-band deletion before commit)
                f.repository.delete("cred-relogin")
                pollGate.complete(Unit)
                val terminal = sink.waitTerminal(started.ref)
                assertIs<OAuthAttemptState.Failed>(terminal)
                assertNull(f.repository.findById("cred-relogin"))
            } finally {
                owned.closeAndJoin()
            }
        }
    }

    test("backend-owned MCP callback saves the prepared server credentials") {
        withOAuth { f ->
            val listener = OwnedIntegrationListener(McpRedirect)
            val owned = f.ownedOAuth(this, listener)
            try {
                val observation = observeOAuth(owned.start(McpTarget))
                val login = observation.authorization
                listener.deliver(login.callback(McpRedirect))
                observation.awaitCommitted()
                val config = f.global.settings.value.mcpServers.getValue("server") as McpServerConfiguration.StreamableHttp
                assertIs<McpOAuthConfiguration.Initialized>(config.oauth)
                assertEquals(1, f.mcpPreparations)
                assertTrue(f.global.mcpService.clients.value.isEmpty())
            } finally {
                owned.closeAndJoin()
            }
        }
    }

    test("MCP redirect is validated before discovery or registration") {
        withOAuth { f ->
            assertFailsWith<IllegalArgumentException> { f.oauth.start(McpTarget, "http://localhost:8766/callback") }
            assertEquals(0, f.mcpPreparations)
            val login = f.startAfterCleanup(McpTarget, McpRedirect)
            assertEquals(1, f.mcpPreparations)
            f.oauth.cancel(login.attemptId)
        }
    }

    test("a cancelled start waiter cannot strand a prepared MCP attempt beyond its deadline") {
        withOAuth { f ->
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            f.mcpPrepareGate = { entered.complete(Unit); release.await() }
            val waiter = async { f.oauth.start(McpTarget, McpRedirect) }
            entered.await()
            waiter.cancelAndJoin()
            release.complete(Unit)
            f.deadlines.receive().complete(Unit)
            f.mcpPrepareGate = {}
            val next = f.startAfterCleanup(McpTarget, McpRedirect)
            assertTrue(next.attemptId > 1)
            f.oauth.cancel(next.attemptId)
        }
    }

    test("MCP preparation persists registration and completion saves credentials not fake health") {
        withOAuth { f ->
            val login = f.oauth.start(McpTarget, McpRedirect)
            val prepared = (f.global.settings.value.mcpServers.getValue("server") as McpServerConfiguration.StreamableHttp).oauth
            assertEquals("registered", assertIs<McpOAuthConfiguration.Uninitialized>(prepared).client.clientId)
            assertFailsWith<IllegalArgumentException> { f.oauth.logoutMcpServer("server") }
            f.oauth.complete(login.attemptId, login.callback(McpRedirect))
            val saved = (f.global.settings.value.mcpServers.getValue("server") as McpServerConfiguration.StreamableHttp).oauth
            assertIs<McpOAuthConfiguration.Initialized>(saved)
            assertTrue(f.global.mcpService.clients.value.isEmpty())
            f.oauth.logoutMcpServer("server")
            assertIs<McpOAuthConfiguration.Uninitialized>(
                (f.global.settings.value.mcpServers.getValue("server") as McpServerConfiguration.StreamableHttp).oauth,
            )
        }
    }

    test("MCP changed server URL rejects the old callback commit") {
        withOAuth { f ->
            val login = f.oauth.start(McpTarget, McpRedirect)
            val current = f.global.settings.value
            val config = current.mcpServers.getValue("server") as McpServerConfiguration.StreamableHttp
            assertTrue(
                f.global.compareAndSetSettings(
                    current,
                    current.copy(mcpServers = mapOf("server" to config.copy(url = "https://changed.example.test/mcp"))),
                ),
            )
            assertFailsWith<IllegalArgumentException> { f.oauth.complete(login.attemptId, login.callback(McpRedirect)) }
            assertIs<McpOAuthConfiguration.Uninitialized>(
                (f.global.settings.value.mcpServers.getValue("server") as McpServerConfiguration.StreamableHttp).oauth,
            )
        }
    }

    test("deleting an MCP server cancels its exchange and cannot restore it after recreation") {
        withOAuth { f ->
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            f.mcpExchangeGate = {
                entered.complete(Unit)
                withContext(NonCancellable) { release.await() }
            }
            val login = f.oauth.start(McpTarget, McpRedirect)
            val waiter = async { runCatching { f.oauth.complete(login.attemptId, login.callback(McpRedirect)) } }
            entered.await()
            val original = f.global.settings.value
            val empty = original.copy(mcpServers = emptyMap())
            assertTrue(f.global.compareAndSetSettings(original, empty))
            assertTrue(f.global.compareAndSetSettings(empty, original))
            release.complete(Unit)
            assertTrue(waiter.await().isFailure)
            assertIs<McpOAuthConfiguration.Uninitialized>(
                (f.global.settings.value.mcpServers.getValue("server") as McpServerConfiguration.StreamableHttp).oauth,
            )
        }
    }
}

private suspend fun withOAuth(block: suspend CoroutineScope.(OAuthFixture) -> Unit) = coroutineScope {
    val root = Path(SystemTemporaryDirectory, "kodex-rpc-oauth-${Random.nextLong()}")
    val login = OAuthTestLoginClient()
    val selected = MutableStateFlow<String?>(null)
    val repository = InMemoryOpenAiCredentialRepository()
    val deadlines = Channel<CompletableDeferred<Unit>>(Channel.UNLIMITED)
    try {
        coroutineScope {
            val credentials = BackendOpenAiCredentialStore(
                owner = this,
                repository = repository,
                selectedCredentialId = selected,
                loginClient = login,
                clock = Clock.System,
                waitMaintenance = { awaitCancellation() },
            )
            credentials.start()
            try {
                val unified = UnifiedSettingsStore.open(
                    root,
                    BackendSettings(
                        activeCredentialId = null,
                        shell = Shell(ShellType.Sh, Path("/bin/sh")),
                        contextSources = AgentContextSourceSettings(),
                        newSession = KodexNewSessionSettings(),
                        sessionTitle = SessionTitleSettings(),
                        mcpServers = mapOf(
                            "server" to McpServerConfiguration.StreamableHttp(
                                "https://mcp.example.test",
                                oauth = McpOAuthConfiguration.Uninitialized(McpOAuthClient(redirectUri = McpRedirect)),
                                enabled = false,
                            ),
                        ),
                    ),
                )
                lateinit var fixture: OAuthFixture
                val preparer = McpOAuthLoginPreparer { config ->
                    fixture.mcpPreparations++
                    fixture.mcpPrepareGate()
                    val oauth = config.oauth as McpOAuthConfiguration.Uninitialized
                    val prepared = oauth.copy(client = oauth.client.copy(clientId = "registered"))
                    val authorizationUrl = URLBuilder("https://auth.example.test").apply {
                        parameters.append("state", "mcp-state")
                        parameters.append("redirect_uri", prepared.client.redirectUri)
                    }.buildString()
                    PreparedMcpOAuthLogin(prepared, "mcp-state", authorizationUrl) {
                        fixture.mcpExchangeGate()
                        McpOAuthConfiguration.Initialized(
                            prepared.client,
                            resolvedAuthorizationEndpoint = "https://auth.example.test",
                            resolvedTokenEndpoint = "https://token.example.test",
                            accessToken = McpSecret("mcp-token"),
                        )
                    }
                }
                withBackendGlobalState(
                    unified,
                    root,
                    root,
                    Path(root, "codex"),
                    mockOpenAiClient { listModels { awaitCancellation() } },
                    credentials,
                    preparer,
                    serviceFactory = { _, _ -> OAuthTestMcpService() },
                ) { global ->
                    val oauth = BackendOAuth(this, credentials, login, global.mcpManager) { duration ->
                        assertEquals(10.minutes, duration)
                        val gate = CompletableDeferred<Unit>()
                        deadlines.send(gate)
                        gate.await()
                    }
                    fixture = OAuthFixture(root, oauth, credentials, repository, global, selected, login, deadlines)
                    try {
                        block(fixture)
                    } finally {
                        oauth.close()
                    }
                }
            } finally {
                credentials.close()
            }
        }
    } finally {
        deadlines.close()
        removeOAuthTree(root)
    }
}

private class OAuthFixture(
    val root: Path,
    val oauth: BackendOAuth,
    val credentials: BackendOpenAiCredentialStore,
    val repository: InMemoryOpenAiCredentialRepository,
    val global: BackendGlobalState,
    val selected: MutableStateFlow<String?>,
    val login: OAuthTestLoginClient,
    val deadlines: Channel<CompletableDeferred<Unit>>,
) {
    var mcpPreparations = 0
    var mcpPrepareGate: suspend () -> Unit = {}
    var mcpExchangeGate: suspend () -> Unit = {}

    fun ownedOAuth(scope: CoroutineScope, listener: OwnedIntegrationListener): BackendOwnedOAuth = BackendOwnedOAuth(
        scope = scope,
        candidates = { listOf(listener.redirectUri) },
        begin = oauth::begin,
        waitingState = oauth::waitingState,
        holdPendingDeadline = oauth::holdPendingDeadline,
        complete = oauth::complete,
        cancelInner = oauth::cancel,
        releaseInner = oauth::abandonPending,
        openListener = { _, _ -> listener },
        prepareOpenAiDeviceCode = oauth::prepareOpenAiDeviceCode,
        pollOpenAiDeviceCode = oauth::pollOpenAiDeviceCode,
        completeOpenAiDeviceCode = oauth::completeOpenAiDeviceCode,
        timing = OAuthAttemptTiming(deviceCodePollWait = {}),
    )

    suspend fun startAfterCleanup(target: OAuthTarget, redirect: String): OAuthAuthorization = withTimeout(5.seconds) {
        while (true) {
            try {
                return@withTimeout oauth.start(target, redirect)
            } catch (notCleaned: IllegalArgumentException) {
                if (notCleaned.message != "This target is already authorizing.") throw notCleaned
                yield()
            }
        }
        error("unreachable")
    }
}

private class RecordingProjectionSink : OAuthAttemptProjectionSink {
    private val settled = MutableStateFlow<Map<AttemptRef, OAuthAttemptState.Terminal>>(emptyMap())

    override suspend fun publish(projection: OAuthAttemptProjection): Boolean {
        val state = projection.state
        if (state is OAuthAttemptState.Terminal) {
            settled.value = settled.value + (projection.ref to state)
        }
        return true
    }

    suspend fun waitTerminal(ref: AttemptRef): OAuthAttemptState.Terminal =
        withTimeout(5.seconds) {
            settled.first { it[ref] != null }.getValue(ref)
        }
}

private class OAuthTestLoginClient : OpenAiLoginClient {
    val exchanged = mutableListOf<OpenAiAuthorizationCodeExchange>()
    var stateOverride: String? = null
    var poll: suspend () -> OpenAiLoginResult<OpenAiDeviceCodePoll> = {
        OpenAiResult.Success(
            OpenAiDeviceCodePoll.Authorized(OpenAiDeviceCodeAuthorization("dev-code", "chal", "verif")),
        )
    }
    var exchange: suspend () -> OpenAiLoginResult<OpenAiSubscriptionTokens> = {
        OpenAiResult.Success(oauthTokens())
    }

    override fun authorizationUrl(request: OpenAiLoginAuthorization): String =
        URLBuilder("https://auth.example.test/authorize").apply {
            parameters.append("state", stateOverride ?: request.state)
            parameters.append("redirect_uri", request.redirectUri)
        }.buildString()

    override suspend fun requestDeviceCode(): OpenAiLoginResult<OpenAiDeviceCodeChallenge> =
        OpenAiResult.Success(
            OpenAiDeviceCodeChallenge(
                deviceAuthId = "dev-auth-1",
                userCode = "WORK-CODE",
                verificationUrl = "https://auth.openai.com/codex/device",
                callbackRedirectUri = "https://auth.openai.com/deviceauth/callback",
                intervalSeconds = 1L,
            ),
        )

    override suspend fun pollDeviceCodeAuthorization(
        challenge: OpenAiDeviceCodeChallenge,
    ): OpenAiLoginResult<OpenAiDeviceCodePoll> = poll()

    override suspend fun exchangeAuthorizationCode(
        request: OpenAiAuthorizationCodeExchange,
    ): OpenAiLoginResult<OpenAiSubscriptionTokens> {
        exchanged += request
        return exchange()
    }

    override suspend fun refreshSubscriptionTokens(
        refreshToken: String,
    ): OpenAiLoginResult<OpenAiSubscriptionTokenRefresh> =
        error("Fresh fake credentials must not refresh.")
}

private class OwnedIntegrationListener(override val redirectUri: String) : OAuthLoopbackListener {
    val callback = CompletableDeferred<String>()
    var armedState: String? = null
    private var admit: suspend () -> Boolean = { true }

    override suspend fun armStateWithAdmission(
        state: String,
        admit: suspend () -> Boolean,
    ) {
        require(state.isNotBlank())
        armedState = state
        this.admit = admit
    }

    suspend fun claim(value: String): () -> Unit {
        check(admit())
        return { callback.complete(value) }
    }

    suspend fun deliver(value: String) {
        claim(value)()
    }

    override suspend fun awaitCallback(): String = callback.await()

    override suspend fun closeAndJoin() {
        callback.cancel()
    }
}

private class OAuthTestMcpService : McpService {
    override val clients = MutableStateFlow<Map<String, McpClient>>(emptyMap())
    override val authentication = MutableStateFlow<Map<String, McpAuthenticationState>>(emptyMap())
    override fun close() = Unit
}

private fun OAuthAuthorization.callback(redirect: String): String {
    val browserUrl = (challenge as OAuthChallenge.BrowserRedirect).url
    return URLBuilder(redirect).apply {
        parameters.append("state", requireNotNull(Url(browserUrl).parameters["state"]))
        parameters.append("code", "one-code")
    }.buildString()
}

private fun oauthTokens() = OpenAiSubscriptionTokens("opaque-id", "access", "refresh", "account")
private const val McpRedirect = "http://localhost:8765/callback"
private val McpTarget = OAuthTarget.Mcp("server")

private suspend fun BackendOAuth.start(target: OAuthTarget, redirectUri: String): OAuthAuthorization =
    begin(target, redirectUri) {}.authorization.await()

private suspend fun removeOAuthTree(path: Path) {
    val metadata = SystemCoroutineFileSystem.metadataOrNull(path) ?: return
    if (metadata.isDirectory) SystemCoroutineFileSystem.list(path).forEach { removeOAuthTree(it) }
    SystemCoroutineFileSystem.delete(path)
}
