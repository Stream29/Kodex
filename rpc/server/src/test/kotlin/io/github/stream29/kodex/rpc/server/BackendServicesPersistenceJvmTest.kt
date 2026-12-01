@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.rpc.server

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.cli.settings.KodexAuthSource
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.openai.ModelsResponse
import io.github.stream29.kodex.openai.OpenAiAuthorizationCodeExchange
import io.github.stream29.kodex.openai.OpenAiLoginAuthorization
import io.github.stream29.kodex.openai.OpenAiLoginResult
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResult
import io.github.stream29.kodex.openai.OpenAiSubscriptionTokenRefresh
import io.github.stream29.kodex.openai.OpenAiSubscriptionTokens
import io.github.stream29.kodex.openai.client.contract.OpenAiLoginClient
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.rpc.client.RestoringRpcClient
import io.github.stream29.kodex.rpc.contract.AgentRuntimeRpc
import io.github.stream29.kodex.rpc.contract.GlobalRpc
import io.github.stream29.kodex.rpc.inmemory.withInMemoryRpc
import io.github.stream29.kodex.rpc.models.OAuthLoginEvent
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.mq.InMemoryMqBroker
import io.github.stream29.kodex.utils.oauthloopback.OAuthLoopbackListener
import io.github.stream29.kodex.utils.stream.InMemoryStreamService
import io.ktor.http.URLBuilder
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import kotlinx.rpc.withService
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

val backendServicesPersistenceJvmTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("withBackendServicesWithPersistence serves GlobalRpc and AgentRuntimeRpc round-trip on JVM") {
        withTimeout(30.seconds) {
            val root = Path(SystemTemporaryDirectory, "kodex-rpc-server-jvm-${Random.nextLong()}")
            val workspace = Path(root, "workspace")
            try {
                SystemCoroutineFileSystem.createDirectories(workspace)
                withBackendServicesWithPersistence(
                    home = Path(root, "home"),
                    codexHome = Path(root, "codex"),
                    agentsHome = Path(root, "agents"),
                    defaults = defaultBackendSettings().copy(
                        sessionTitle = SessionTitleSettings(enabled = false),
                        newSession = KodexNewSessionSettings(model = OpenAiModelId("test-model")),
                    ),
                    createLoginClient = { JvmTestLoginClient },
                    createClient = {
                        mockOpenAiClient {
                            listModels { OpenAiResult.Success(ModelsResponse(emptyList())) }
                        }
                    },
                    broker = InMemoryMqBroker(),
                    streamService = InMemoryStreamService(),
                    createPersistence = { owner, dependencies, broker, checkAdmission ->
                        InMemoryBackendPersistence(owner, dependencies, checkAdmission, broker)
                    },
                ) { services ->
                    withInMemoryRpc(services::register) { raw ->
                        val client = RestoringRpcClient(raw)
                        val global = client.withService<GlobalRpc>()
                        val runtime = client.withService<AgentRuntimeRpc>()

                        assertEquals(emptyList(), global.getSessionCatalog(includeArchived = true))

                        val sessionId = global.createSession(workspace)
                        assertTrue(global.isRootAgent(sessionId))

                        val catalog = global.getSessionCatalog(includeArchived = false)
                        assertEquals(listOf(sessionId), catalog.map { it.rootAgentId })

                        runtime.keepAgentAlive(sessionId)
                        assertEquals(0, runtime.getLatestIndex(sessionId))
                        assertTrue(runtime.getCacheNonce(sessionId) >= 0L)

                        assertTrue(global.deleteSession(sessionId))
                        assertFalse(global.isRootAgent(sessionId))
                        assertEquals(emptyList(), global.getSessionCatalog(includeArchived = true))
                    }
                }
            } finally {
                withContext(NonCancellable) { removeJvmTestTree(root) }
            }
        }
    }

    test("withBackendServicesWithPersistence delegates OAuth callback listener and candidates seam") {
        withTimeout(30.seconds) {
            val root = Path(SystemTemporaryDirectory, "kodex-rpc-server-jvm-oauth-${Random.nextLong()}")
            val cloudCallback = "https://kodex.example.test/oauth/openai/callback"
            var observedTarget: OAuthTarget? = null
            var observedCandidates: List<String>? = null
            val loginClient = object : OpenAiLoginClient {
                override fun authorizationUrl(request: OpenAiLoginAuthorization): String =
                    URLBuilder("https://auth.example.test/authorize").apply {
                        parameters.append("redirect_uri", request.redirectUri)
                        parameters.append("state", request.state)
                    }.buildString()

                override suspend fun exchangeAuthorizationCode(
                    request: OpenAiAuthorizationCodeExchange,
                ): OpenAiLoginResult<OpenAiSubscriptionTokens> = OpenAiResult.Success(
                    OpenAiSubscriptionTokens(
                        idToken = "id-token",
                        accessToken = "access-token",
                        refreshToken = "refresh-token",
                        accountId = "acct-jvm",
                    ),
                )

                override suspend fun refreshSubscriptionTokens(
                    refreshToken: String,
                ): OpenAiLoginResult<OpenAiSubscriptionTokenRefresh> = error("Not used in test")
            }
            try {
                SystemCoroutineFileSystem.createDirectories(root)
                withBackendServicesWithPersistence(
                    home = Path(root, "home"),
                    codexHome = Path(root, "codex"),
                    agentsHome = Path(root, "agents"),
                    createLoginClient = { loginClient },
                    createClient = {
                        mockOpenAiClient {
                            listModels { OpenAiResult.Success(ModelsResponse(emptyList())) }
                        }
                    },
                    broker = InMemoryMqBroker(),
                    streamService = InMemoryStreamService(),
                    oauthCandidates = { listOf(cloudCallback) },
                    openOAuthListener = { _, target, candidates ->
                        observedTarget = target
                        observedCandidates = candidates
                        object : OAuthLoopbackListener {
                            override val redirectUri: String = candidates.single()
                            private var armedState: String? = null
                            private var onAdmit: (suspend () -> Boolean)? = null

                            override suspend fun armStateWithAdmission(
                                state: String,
                                admit: suspend () -> Boolean,
                            ) {
                                armedState = state
                                onAdmit = admit
                            }

                            override suspend fun awaitCallback(): String {
                                val admitted = checkNotNull(onAdmit).invoke()
                                check(admitted) { "Callback admission rejected." }
                                return URLBuilder(redirectUri).apply {
                                    parameters.append("code", "jvm-cloud-auth-code")
                                    parameters.append("state", checkNotNull(armedState))
                                }.buildString()
                            }

                            override suspend fun closeAndJoin() {}
                        }
                    },
                    createPersistence = { owner, dependencies, broker, checkAdmission ->
                        InMemoryBackendPersistence(owner, dependencies, checkAdmission, broker)
                    },
                ) { services ->
                    val target = OAuthTarget.OpenAi(KodexAuthSource.Kodex)
                    val events = services.global.startOAuthLogin(target).toList()
                    assertEquals(target, observedTarget)
                    assertEquals(listOf(cloudCallback), observedCandidates)
                    assertEquals(2, events.size)
                    val authEvent = assertIs<OAuthLoginEvent.Authorization>(events[0])
                    assertTrue(authEvent.authorization.url.contains("https%3A%2F%2Fkodex.example.test%2Foauth%2Fopenai%2Fcallback"))
                    assertEquals(OAuthLoginEvent.Committed, events[1])
                }
            } finally {
                withContext(NonCancellable) { removeJvmTestTree(root) }
            }
        }
    }
}

private object JvmTestLoginClient : OpenAiLoginClient {
    override fun authorizationUrl(request: OpenAiLoginAuthorization): String = error("No login in fixture")
    override suspend fun exchangeAuthorizationCode(
        request: OpenAiAuthorizationCodeExchange,
    ): OpenAiLoginResult<OpenAiSubscriptionTokens> = error("No credentials in fixture")

    override suspend fun refreshSubscriptionTokens(
        refreshToken: String,
    ): OpenAiLoginResult<OpenAiSubscriptionTokenRefresh> = error("No credentials in fixture")
}

private suspend fun removeJvmTestTree(path: Path) {
    val metadata = SystemCoroutineFileSystem.metadataOrNull(path) ?: return
    if (metadata.isDirectory) SystemCoroutineFileSystem.list(path).forEach { removeJvmTestTree(it) }
    SystemCoroutineFileSystem.delete(path)
}
