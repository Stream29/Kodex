@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.rpc.server

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.openai.ModelsResponse
import io.github.stream29.kodex.openai.ImageData
import io.github.stream29.kodex.openai.ImageResponse
import io.github.stream29.kodex.openai.OpenAiAuthorizationCodeExchange
import io.github.stream29.kodex.openai.OpenAiDeviceCodeAuthorization
import io.github.stream29.kodex.openai.OpenAiDeviceCodeChallenge
import io.github.stream29.kodex.openai.OpenAiDeviceCodePoll
import io.github.stream29.kodex.openai.OpenAiLoginAuthorization
import io.github.stream29.kodex.openai.OpenAiLoginResult
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResult
import io.github.stream29.kodex.openai.OpenAiSubscriptionTokenRefresh
import io.github.stream29.kodex.openai.OpenAiSubscriptionTokens
import io.github.stream29.kodex.openai.SearchCommands
import io.github.stream29.kodex.openai.SearchResponse
import io.github.stream29.kodex.openai.client.contract.OpenAiLoginClient
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.rpc.client.RestoringRpcClient
import io.github.stream29.kodex.rpc.contract.AgentRuntimeRpc
import io.github.stream29.kodex.rpc.contract.GlobalRpc
import io.github.stream29.kodex.rpc.inmemory.withInMemoryRpc
import io.github.stream29.kodex.rpc.models.ImageGenToolArguments
import io.github.stream29.kodex.rpc.models.OAuthChallenge
import io.github.stream29.kodex.rpc.models.OAuthLoginEvent
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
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
    test("global provider tools use the default or explicit search model without a session") {
        val root = Path(SystemTemporaryDirectory, "kodex-global-tools-jvm-${Random.nextLong()}")
        try {
            withBackendServicesWithPersistence(
                home = Path(root, "home"),
                codexHome = Path(root, "codex"),
                agentsHome = Path(root, "agents"),
                defaults = defaultBackendSettings().copy(newSession = KodexNewSessionSettings(providerConfig = FixtureProvider.toSelection().copy(providerId = null, model = OpenAiModelId("test-default")))),
                createLoginClient = { JvmTestLoginClient },
                createClient = {
                    mockOpenAiClient {
                        listModels { OpenAiResult.Success(ModelsResponse(emptyList())) }
                        search { request ->
                            assertEquals("global", request.id)
                            OpenAiResult.Success(SearchResponse(encryptedOutput = "opaque", output = request.model.value))
                        }
                        generateImage { OpenAiResult.Success(ImageResponse(1, listOf(ImageData("AQID")))) }
                    }
                },
                openOAuthListener = { _, _, _ -> error("OAuth is not used") },
                createPersistence = { owner, dependencies, admission ->
                    InMemoryBackendPersistence(owner, dependencies, admission)
                },
            ) { services ->
                services.providerStore.commitOAuthLogin(
                    OpenAiOAuthTarget.CreateNew("global-tools-oauth"),
                    OpenAiSubscriptionTokens("id-tok", "access-tok", "refresh-tok", "acct-1"),
                )
                assertEquals(SearchResponse(output = DefaultWebSearchModel.value), services.providerTools.runGlobalWebSearch(SearchCommands()))
                assertEquals("AQID", services.providerTools.generateGlobalImage(ImageGenToolArguments(prompt = "landscape")).base64)
                assertEquals(emptyList(), services.global.getSessionCatalog(includeArchived = true))
            }
        } finally {
            withContext(NonCancellable) { removeJvmTestTree(root) }
        }
    }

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
                        newSession = KodexNewSessionSettings(providerConfig = FixtureProvider.toSelection().copy(providerId = null)),
                    ),
                    providerRepository = testLlmProviderRepository(),
                    createLoginClient = { JvmTestLoginClient },
                    createClient = {
                        mockOpenAiClient {
                            listModels { OpenAiResult.Success(ModelsResponse(emptyList())) }
                        }
                    },
                    openOAuthListener = { _, _, _ -> error("OAuth listener not configured in test.") },
                    createPersistence = { owner, dependencies, checkAdmission ->
                        InMemoryBackendPersistence(owner, dependencies, checkAdmission)
                    },
                ) { services ->
                    withInMemoryRpc(services::register) { raw ->
                        val client = RestoringRpcClient(raw)
                        val global = client.withService<GlobalRpc>()
                        val runtime = client.withService<AgentRuntimeRpc>()

                        assertEquals(emptyList(), global.getSessionCatalog(includeArchived = true))

                        val sessionId = global.spawnTestSession(workspace.toString())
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

    test("withBackendServicesWithPersistence completes OpenAI Device Code Flow and persists via repository") {
        withTimeout(30.seconds) {
            val root = Path(SystemTemporaryDirectory, "kodex-rpc-server-jvm-oauth-${Random.nextLong()}")
            val loginClient = object : OpenAiLoginClient {
                override fun authorizationUrl(request: OpenAiLoginAuthorization): String = error("Unused")
                override suspend fun requestDeviceCode(): OpenAiLoginResult<OpenAiDeviceCodeChallenge> =
                    OpenAiResult.Success(
                        OpenAiDeviceCodeChallenge(
                            deviceAuthId = "dev-jvm",
                            userCode = "JVM-9999",
                            verificationUrl = "https://auth.openai.com/codex/device",
                            callbackRedirectUri = "https://auth.openai.com/deviceauth/callback",
                            intervalSeconds = 1L,
                        ),
                    )
                override suspend fun pollDeviceCodeAuthorization(
                    challenge: OpenAiDeviceCodeChallenge,
                ): OpenAiLoginResult<OpenAiDeviceCodePoll> =
                    OpenAiResult.Success(
                        OpenAiDeviceCodePoll.Authorized(
                            OpenAiDeviceCodeAuthorization("jvm-cloud-auth-code", "chal", "ver"),
                        ),
                    )
                override suspend fun exchangeAuthorizationCode(
                    request: OpenAiAuthorizationCodeExchange,
                ): OpenAiLoginResult<OpenAiSubscriptionTokens> {
                    assertEquals("https://auth.openai.com/deviceauth/callback", request.redirectUri)
                    return OpenAiResult.Success(
                        OpenAiSubscriptionTokens(
                            idToken = "id-token",
                            accessToken = "access-token",
                            refreshToken = "refresh-token",
                            accountId = "acct-jvm",
                        ),
                    )
                }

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
                    openOAuthListener = { _, _, _ -> error("Device code flow does not open HTTP callback listeners") },
                    createPersistence = { owner, dependencies, checkAdmission ->
                        InMemoryBackendPersistence(owner, dependencies, checkAdmission)
                    },
                ) { services ->
                    val target = OAuthTarget.OpenAi(OpenAiOAuthTarget.CreateNew("jvm-label"))
                    val events = services.global.startOAuthLogin(target).toList()
                    assertEquals(2, events.size)
                    val authEvent = assertIs<OAuthLoginEvent.Authorization>(events[0])
                    val challenge = assertIs<OAuthChallenge.DeviceCode>(authEvent.authorization.challenge)
                    assertEquals("https://auth.openai.com/codex/device", challenge.verificationUrl)
                    assertEquals("JVM-9999", challenge.userCode)
                    assertEquals(OAuthLoginEvent.Committed, events[1])
                    assertEquals("jvm-label", services.global.listProviders().single().label)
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
