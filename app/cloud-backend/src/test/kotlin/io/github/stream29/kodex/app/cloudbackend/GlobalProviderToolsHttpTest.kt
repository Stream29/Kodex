package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliCoreBackend
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliMediaGateway
import io.github.stream29.kodex.app.cloudbackend.cli.core.FakeCliCoreBackend
import io.github.stream29.kodex.app.cloudbackend.cli.core.RecordingCliMediaFiles
import io.github.stream29.kodex.app.cloudbackend.cli.core.createCliCoreEngine
import io.github.stream29.kodex.app.cloudbackend.cli.core.installCloudCliRoute
import io.github.stream29.kodex.app.cloudbackend.cli.streaming.registerCliImageCommand
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessHttpPrefix
import io.github.stream29.kodex.backend.http.BusinessProtocolHeader
import io.github.stream29.kodex.backend.http.CliInvocation
import io.github.stream29.kodex.backend.http.CliWireProtocol
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.openai.SearchCommands
import io.github.stream29.kodex.openai.SearchResponse
import io.github.stream29.kodex.rpc.models.GeneratedImagePayload
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.engine.embeddedServer
import io.ktor.server.jetty.jakarta.Jetty
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes

val globalProviderToolsHttpTest by testSuite(compartment = { TestCompartment.RealTime }) {
    suspend fun verifyProviderTools(registry: AgentCliCredentialRegistry) {
        val calls = ConcurrentLinkedQueue<Pair<AgentId?, String>>()
        val backend = object : CliCoreBackend by FakeCliCoreBackend() {
            override suspend fun runWebSearch(agentId: AgentId?, commands: SearchCommands): SearchResponse {
                calls += agentId to "search:${commands.searchQuery?.single()?.q}"
                return SearchResponse(output = "search result")
            }
        }
        val files = RecordingCliMediaFiles()
        val media = CliMediaGateway(backend, files)
        val engine = createCliCoreEngine(backend, media = media) {
            registerCliImageCommand(media) { agentId, arguments ->
                calls += agentId to "image:${arguments.prompt}"
                GeneratedImagePayload(base64 = "AQID")
            }
        }
        val cliHost = AgentCliHostKey(AgentId(42), "current", EnvironmentId("dev"), ConnectionGeneration(1L))
        val cliToken = registry.issue(cliHost).plaintextToken
        val now = Clock.System.now()
        val operator = DeviceTokenRecord("operator-id", "Operator", createdAt = now)
        val environment = DeviceTokenRecord("env-id", "Env", TokenRole.EnvironmentAgent, cliHost.environmentId, now)
        val config = CloudBackendServerConfig(insecureHttp = true)
        val auth = CloudBusinessAuthentication(
            protocolVersion = TestBusinessProtocolVersion,
            config = config,
            proxies = validateTransportConfig(config),
            agentCli = registry,
            resolvePrincipal = { call ->
                call.resolveOptionalSessionPrincipal(
                    registry,
                    verifyDevice = { token ->
                        when (token) {
                            "operator" -> operator
                            "environment" -> environment
                            else -> null
                        }
                    },
                    verifyBrowser = { id ->
                        if (id == "browser") VerifiedBrowserSession(BrowserAuthMethod.DeviceToken, operator, now + 5.minutes) else null
                    },
                )
            },
            isBrowserActive = { it == "browser" },
            isTokenActive = { it == operator.tokenId },
            isLiveHost = { it == cliHost },
        )
        val server = embeddedServer(Jetty, host = "127.0.0.1", port = 0) {
            installCloudSessionCredentials(config)
            routing { route(BusinessHttpPrefix) { installCloudCliRoute(auth, engine, protocolVersion = TestBusinessProtocolVersion) } }
        }
        try {
            server.start(wait = false)
            val baseUrl = "http://127.0.0.1:${server.engine.resolvedConnectors().single().port}"
            HttpClient(CIO).use { client ->
                suspend fun postCli(args: List<String>, configure: HttpRequestBuilder.() -> Unit = {}) =
                    client.post("$baseUrl$BusinessHttpPrefix${CliWireProtocol.Path}") {
                        header(BusinessProtocolHeader, TestBusinessProtocolVersion)
                        contentType(ContentType.Application.Json)
                        setBody(CliWireProtocol.encodeRequest(CliInvocation.Command(args, tty = false)))
                        configure()
                    }

                val search = listOf("search", "-q", "Kotlin")
                val image = listOf("image", "-p", "landscape")
                for (token in listOf("operator", cliToken)) {
                    val commands = TestCloudCliCommands(client, baseUrl, token)
                    assertEquals("search result\n", commands.run(*search.toTypedArray()).requireSuccess())

                    val imageResponse = postCli(image) { header(HttpHeaders.Authorization, "Bearer $token") }
                    assertEquals(ContentType.Text.Plain, imageResponse.contentType()?.withoutParameters())
                    val path = TestCloudCliReply(
                        imageResponse.status, imageResponse.headers[CliWireProtocol.ExitCodeHeader]?.toInt(), imageResponse.bodyAsText(),
                    ).requireSuccess()
                    assertEquals("/daemon-kodex-home/${files.writes.last().path}\n", path)
                }
                for (args in listOf(search, image)) {
                    val deniedDaemon = postCli(args) { header(HttpHeaders.Authorization, "Bearer environment") }
                    assertEquals(HttpStatusCode.Forbidden, deniedDaemon.status)
                    assertContains(deniedDaemon.bodyAsText(), BusinessErrorCode.FORBIDDEN.name)

                    val deniedBrowser = postCli(args) {
                        header(HttpHeaders.Origin, baseUrl)
                        header(HttpHeaders.Cookie, "$CloudSessionCookieName=browser")
                    }
                    assertEquals(HttpStatusCode.Forbidden, deniedBrowser.status)
                    assertContains(deniedBrowser.bodyAsText(), BusinessErrorCode.FORBIDDEN.name)
                    assertEquals(HttpStatusCode.Unauthorized, postCli(args).status)
                }
                assertEquals(
                    listOf<Pair<AgentId?, String>>(
                        null to "search:Kotlin", null to "image:landscape",
                        cliHost.agentId to "search:Kotlin", cliHost.agentId to "image:landscape",
                    ),
                    calls.toList(),
                )
            }
        } finally {
            server.stop(100, 1_000)
        }
    }

    test("CLI search and image use global routing for operators and verified Agent context for live Agent CLI callers") {
        withIsolatedRedisNamespaces(prefix = "provider-tools") { redis, ns ->
            verifyProviderTools(AgentCliCredentialRegistry(redis, ns.turnKeyPrefix, ns.leaseId))
        }
    }
}
