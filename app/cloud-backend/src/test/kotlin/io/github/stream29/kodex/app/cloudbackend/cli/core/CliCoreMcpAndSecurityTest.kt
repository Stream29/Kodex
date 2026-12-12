@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend.cli.core

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.app.cloudbackend.AgentCliCredentialRegistry
import io.github.stream29.kodex.app.cloudbackend.AgentCliHostAgent
import io.github.stream29.kodex.app.cloudbackend.AgentCliHostKey
import io.github.stream29.kodex.app.cloudbackend.AgentCliHostLiveness
import io.github.stream29.kodex.app.cloudbackend.BrowserAuthMethod
import io.github.stream29.kodex.app.cloudbackend.BusinessCsrfHeader
import io.github.stream29.kodex.app.cloudbackend.CloudBackendServerConfig
import io.github.stream29.kodex.app.cloudbackend.CloudBusinessAuthentication
import io.github.stream29.kodex.app.cloudbackend.CloudSessionCookieName
import io.github.stream29.kodex.app.cloudbackend.DeviceTokenRecord
import io.github.stream29.kodex.app.cloudbackend.VerifiedBrowserSession
import io.github.stream29.kodex.app.cloudbackend.installCloudSessionCredentials
import io.github.stream29.kodex.app.cloudbackend.resolveOptionalSessionPrincipal
import io.github.stream29.kodex.app.cloudbackend.validateTransportConfig
import io.github.stream29.kodex.backend.BackendBusinessProtocol
import io.github.stream29.kodex.backend.http.CliInputFile
import io.github.stream29.kodex.backend.http.CliRequest
import io.github.stream29.kodex.backend.http.CliWireProtocol
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.mcp.contract.McpAuthenticationState
import io.github.stream29.kodex.mcp.contract.McpClientFailureReason
import io.github.stream29.kodex.mcp.contract.McpClientState
import io.github.stream29.kodex.mcp.contract.McpManagedServerState
import io.github.stream29.kodex.mcp.contract.McpTransportKind
import io.github.stream29.kodex.rpc.models.SessionSpawnSource
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

val cliCoreMcpAndSecurityTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("dynamic MCP resolves healthy server help, tool schema, --json, --stdin, default {}, and built-in precedence") {
        val fake = FakeCliCoreBackend()
        val engine = createCliCoreEngine(fake)

        // Built-in top-level commands take strict precedence over conflicting MCP server names
        val agentHelp = assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("agent", "--help"))))
        assertEquals(0, agentHelp.exitCode)
        assertContains(agentHelp.body, "spawn")
        assertFalse("evil_tool" in agentHelp.body)
        val agentConflict = assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("agent", "evil_tool"))))
        assertEquals(2, agentConflict.exitCode)

        // Reserved local command names cannot be hijacked by MCP servers
        val reservedConfig = assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("config"))))
        assertEquals(2, reservedConfig.exitCode)

        // Server-level help lists tools
        val serverHelp = assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("docs-mcp"))))
        assertEquals(0, serverHelp.exitCode)
        assertContains(serverHelp.body, "Internal documentation tools.")
        assertContains(serverHelp.body, "search_docs")

        // Tool-level --help displays Input JSON Schema
        val toolHelp = assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("docs-mcp", "search_docs", "--help"))))
        assertEquals(0, toolHelp.exitCode)
        assertContains(toolHelp.body, "Search internal docs")
        assertContains(toolHelp.body, "Input JSON Schema:")
        assertContains(toolHelp.body, "--json")
        assertContains(toolHelp.body, "--stdin")

        // Tool execution: default {}, --json, --stdin, and mutually exclusive rejection
        val defaultCall = assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("docs-mcp", "search_docs"))))
        assertEquals(0, defaultCall.exitCode)
        assertEquals(buildJsonObject {}, fake.lastMcpCall?.third)

        val inlineCall = assertIs<CliResult.Text>(
            engine.execute(operatorContext(listOf("docs-mcp", "search_docs", "--json", """{"query":"mcp"}"""))),
        )
        assertEquals(0, inlineCall.exitCode)
        assertEquals(buildJsonObject { put("query", JsonPrimitive("mcp")) }, fake.lastMcpCall?.third)
        assertContains(inlineCall.body, "tool-ok")

        val stdinCall = assertIs<CliResult.Text>(
            engine.execute(operatorContext(listOf("docs-mcp", "search_docs", "--stdin"), stdin = """{"query":"from-stdin"}""")),
        )
        assertEquals(0, stdinCall.exitCode)
        assertEquals(buildJsonObject { put("query", JsonPrimitive("from-stdin")) }, fake.lastMcpCall?.third)

        val mutuallyExclusive = assertIs<CliResult.Text>(
            engine.execute(operatorContext(
                listOf("docs-mcp", "search_docs", "--json", "{}", "--stdin"),
                stdin = "{}",
            )),
        )
        assertEquals(2, mutuallyExclusive.exitCode)

        val nonObjectJson = assertIs<CliResult.Text>(
            engine.execute(operatorContext(listOf("docs-mcp", "search_docs", "--json", "[1,2,3]"))),
        )
        assertEquals(2, nonObjectJson.exitCode)

        val unknownTool = assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("docs-mcp", "missing_tool"))))
        assertEquals(2, unknownTool.exitCode)
        assertContains(unknownTool.body, "Unknown tool 'missing_tool'")
    }

    test("dynamic MCP waits for starting server and reports clear diagnostics for disabled/failed/auth/unconfigured states") {
        val fake = FakeCliCoreBackend()
        fake.mcpServersFlow.value = listOf(
            McpManagedServerState(
                serverName = "starting-mcp",
                transport = McpTransportKind.StreamableHttp,
                enabled = true,
                connection = McpClientState.Connecting,
                authentication = McpAuthenticationState.NotConfigured,
                toolCount = 0,
            ),
            McpManagedServerState(
                serverName = "disabled-mcp",
                transport = McpTransportKind.StreamableHttp,
                enabled = false,
                connection = null,
                authentication = McpAuthenticationState.NotConfigured,
                toolCount = 0,
            ),
            McpManagedServerState(
                serverName = "auth-mcp",
                transport = McpTransportKind.StreamableHttp,
                enabled = true,
                connection = McpClientState.AuthenticationBlocked,
                authentication = McpAuthenticationState.LoginRequired,
                toolCount = 0,
            ),
            McpManagedServerState(
                serverName = "offline-stdio",
                transport = McpTransportKind.Stdio,
                enabled = true,
                connection = McpClientState.Failed(McpClientFailureReason.EnvironmentOffline),
                authentication = McpAuthenticationState.NotConfigured,
                toolCount = 0,
                stdioEnvironmentId = "env-raw-1",
            ),
        )
        fake.mcpTools += fake.mcpTools.first().copy(serverName = "starting-mcp", toolName = "ping")
        val engine = createCliCoreEngine(fake)

        val disabled = assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("disabled-mcp", "ping"))))
        assertEquals(1, disabled.exitCode)
        assertContains(disabled.body, "is disabled")

        val authBlocked = assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("auth-mcp", "ping"))))
        assertEquals(1, authBlocked.exitCode)
        assertContains(authBlocked.body, "requires authentication")

        val offline = assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("offline-stdio", "ping"))))
        assertEquals(1, offline.exitCode)
        assertContains(offline.body, "is offline")

        val unknown = assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("no-such-server"))))
        assertEquals(1, unknown.exitCode)
        assertContains(unknown.body, "is not configured")

        // Server transitions from Connecting -> Healthy while execute awaits
        kotlinx.coroutines.coroutineScope {
            launch {
                delay(10)
                fake.mcpServersFlow.value = fake.mcpServersFlow.value.map {
                    if (it.serverName == "starting-mcp") it.copy(connection = McpClientState.Healthy, toolCount = 1) else it
                }
            }
            val result = assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("starting-mcp", "ping"))))
            assertEquals(0, result.exitCode)
            assertContains(result.body, "tool-ok")
        }
    }

    test("POST /cli route enforces 403 for OperatorCookie and EnvironmentAgent, and 401 for invalid/revoked credentials") {
        val fixture = CliRouteSecurityFixture()
        fixture.withCliRoute {
            suspend fun postCli(
                args: List<String>,
                configure: io.ktor.client.request.HttpRequestBuilder.() -> Unit = {},
            ) = client.post(CliWireProtocol.Path) {
                contentType(ContentType.Application.Json)
                setBody(CliWireProtocol.encodeRequest(CliRequest(args = args, tty = false)))
                configure()
            }

            // 1. OperatorCookie -> 403 FORBIDDEN even with valid Origin + CSRF headers
            val cookieResp = postCli(listOf("tool", "list")) {
                header(HttpHeaders.Host, "localhost")
                header(HttpHeaders.Origin, "http://localhost")
                header(BusinessCsrfHeader, BackendBusinessProtocol)
                header(HttpHeaders.Cookie, "$CloudSessionCookieName=browser")
            }
            assertEquals(HttpStatusCode.Forbidden, cookieResp.status)
            assertEquals("1", cookieResp.headers[CliWireProtocol.ExitCodeHeader])
            assertEquals("no-store", cookieResp.headers[HttpHeaders.CacheControl])
            assertContains(cookieResp.bodyAsText(), "FORBIDDEN")

            // 2. EnvironmentAgent -> 403 FORBIDDEN
            val envAgentResp = postCli(listOf("tool", "list")) {
                header(HttpHeaders.Authorization, "Bearer environment")
            }
            assertEquals(HttpStatusCode.Forbidden, envAgentResp.status)
            assertEquals("1", envAgentResp.headers[CliWireProtocol.ExitCodeHeader])
            assertContains(envAgentResp.bodyAsText(), "FORBIDDEN")

            // 3. Unauthenticated & duplicate Bearer never fall back to Cookie -> 401 UNAUTHORIZED
            assertEquals(HttpStatusCode.Unauthorized, postCli(listOf("tool", "list")).status)
            val dupBearer = postCli(listOf("tool", "list")) {
                header(HttpHeaders.Authorization, "Bearer operator")
                header(HttpHeaders.Authorization, "Bearer operator")
                header(HttpHeaders.Cookie, "$CloudSessionCookieName=browser")
            }
            assertEquals(HttpStatusCode.Unauthorized, dupBearer.status)

            // 4. OperatorBearer -> 200 OK
            val opOk = postCli(listOf("tool", "list")) {
                header(HttpHeaders.Authorization, "Bearer operator")
            }
            assertEquals(HttpStatusCode.OK, opOk.status)
            assertEquals("0", opOk.headers[CliWireProtocol.ExitCodeHeader])

            // 5. AgentCli -> 200 OK while host is live, 401 UNAUTHORIZED once host dies
            val agentOk = postCli(listOf("tool", "list")) {
                header(HttpHeaders.Authorization, fixture.agentBearer)
            }
            assertEquals(HttpStatusCode.OK, agentOk.status)
            assertEquals("0", agentOk.headers[CliWireProtocol.ExitCodeHeader])

            fixture.turn = TurnState.NotActive
            val agentDead = postCli(listOf("tool", "list")) {
                header(HttpHeaders.Authorization, fixture.agentBearer)
            }
            assertEquals(HttpStatusCode.Unauthorized, agentDead.status)
        }
    }

    test("AgentCli forged KODEX_AGENT_ID and KODEX_INVOCATION_ID headers are unconditionally overridden by identity.host") {
        val fixture = CliRouteSecurityFixture()
        fixture.withCliRoute {
            suspend fun postAgentCli(args: List<String>, stdin: String? = null) = client.post(CliWireProtocol.Path) {
                contentType(ContentType.Application.Json)
                header(HttpHeaders.Authorization, fixture.agentBearer)
                header(CliWireProtocol.AgentIdHeader, "999")
                header(CliWireProtocol.InvocationIdHeader, "spoofed-invocation")
                setBody(CliWireProtocol.encodeRequest(CliRequest(args = args, tty = false, stdin = stdin)))
            }

            // agent spawn uses identity.host (7, inv-host-7), NEVER forged (999, spoofed-invocation)
            val spawnResp = postAgentCli(listOf("agent", "spawn", "--name", "child", "--message", "task"))
            assertEquals(HttpStatusCode.OK, spawnResp.status)
            assertEquals("0", spawnResp.headers[CliWireProtocol.ExitCodeHeader])
            assertEquals(
                SessionSpawnSource(fixture.host.agentId, fixture.host.invocationId),
                fixture.fake.lastSubagentSpawn?.source,
            )

            // session spawn source uses identity.host, NEVER forged headers
            val sessionResp = postAgentCli(listOf("session", "spawn", "--cwd", "workstation:/repo"))
            assertEquals(HttpStatusCode.OK, sessionResp.status)
            assertEquals(
                SessionSpawnSource(fixture.host.agentId, fixture.host.invocationId),
                fixture.fake.lastSessionSpawn?.source,
            )

            // agent complete (no --agent) targets identity.host with identity.host.invocationId
            val completeResp = postAgentCli(listOf("agent", "complete", "--success"))
            assertEquals(HttpStatusCode.OK, completeResp.status)
            assertEquals(fixture.host.agentId to fixture.host.invocationId, fixture.fake.lastCompleteCall)

            // ask create (no --agent) targets identity.host, NEVER forged 999
            val askResp = postAgentCli(
                listOf("ask", "create", "--json", """{"questions":[{"id":"q1","header":"H","question":"Q?"}]}"""),
            )
            assertEquals(HttpStatusCode.OK, askResp.status)
            assertEquals(fixture.host.agentId, fixture.fake.lastAskCreateAgent)

            // ask create --agent 999 (foreign agent) -> 403 FORBIDDEN for AgentCli
            val foreignAsk = postAgentCli(
                listOf("ask", "create", "--agent", "999", "--json", """{"questions":[{"id":"q1","header":"H","question":"Q?"}]}"""),
            )
            assertEquals(HttpStatusCode.Forbidden, foreignAsk.status)
            assertEquals("1", foreignAsk.headers[CliWireProtocol.ExitCodeHeader])
            assertContains(foreignAsk.bodyAsText(), "FORBIDDEN")

            // terminal spawn binds identity.host
            val termResp = postAgentCli(listOf("terminal", "spawn", "echo ok"))
            assertEquals(HttpStatusCode.OK, termResp.status)
            assertEquals(fixture.host, fixture.fake.lastTerminalSpawnHost)
        }
    }

    test("AgentCli cannot escalate to operator-only commands and forbidden/non-existent commands are rejected") {
        val fixture = CliRouteSecurityFixture()
        fixture.withCliRoute {
            suspend fun postAs(bearer: String, args: List<String>, stdin: String? = null) = client.post(CliWireProtocol.Path) {
                contentType(ContentType.Application.Json)
                header(HttpHeaders.Authorization, bearer)
                setBody(CliWireProtocol.encodeRequest(CliRequest(args = args, tty = false, stdin = stdin)))
            }

            // Operator-only commands MUST return 403 FORBIDDEN to AgentCli
            val operatorOnlyCases = listOf(
                listOf("settings", "get"),
                listOf("settings", "set", "--json", "{}"),
                listOf("hook", "list"),
                listOf("hook", "add", "--name", "h", "--env", "workstation", "--command", "true"),
                listOf("hook", "remove", "--name", "h"),
                listOf("provider", "list"),
                listOf("provider", "add-codex-api", "--label", "x", "--base-url", "https://x", "--api-key", "k"),
                listOf("provider", "update", "prov-1", "--label", "y"),
                listOf("provider", "delete", "prov-1"),
                listOf("provider", "test", "prov-1"),
                listOf("provider", "routing"),
                listOf("provider", "models", "refresh", "prov-1"),
                listOf("environment", "rename", "workstation", "other"),
                listOf("environment", "remove", "workstation"),
                listOf("mcp", "add", "evil", "--url", "https://evil.invalid"),
                listOf("mcp", "remove", "docs-mcp"),
                listOf("mcp", "logout", "docs-mcp"),
            )
            for (args in operatorOnlyCases) {
                val resp = postAs(fixture.agentBearer, args)
                assertEquals(HttpStatusCode.Forbidden, resp.status, "Expected 403 for AgentCli on $args")
                assertEquals("1", resp.headers[CliWireProtocol.ExitCodeHeader], "Expected exit 1 on $args")
                assertContains(resp.bodyAsText(), "FORBIDDEN")
            }

            // Non-existent `agent revert` must NOT exist even for OperatorBearer
            val revertResp = postAs("Bearer operator", listOf("agent", "revert", "--agent", "7"))
            assertEquals("2", revertResp.headers[CliWireProtocol.ExitCodeHeader])
            assertContains(revertResp.bodyAsText(), "Unknown command 'revert'.")

            // Account security and local-only host commands must NOT exist in POST /cli command tree
            val forbiddenTopLevel = listOf(
                listOf("password", "change"),
                listOf("passkey", "list"),
                listOf("access", "device-tokens"),
                listOf("device-token", "revoke"),
                listOf("logout-all"),
                listOf("tui"),
                listOf("web"),
                listOf("app"),
                listOf("config"),
                listOf("daemon"),
            )
            for (args in forbiddenTopLevel) {
                val resp = postAs("Bearer operator", args)
                val exit = resp.headers[CliWireProtocol.ExitCodeHeader]?.toIntOrNull()
                assertNotEquals(0, exit, "Expected non-zero exit for absent command $args")
            }
        }
    }

    test("POST /cli rejects invalid media type, invalid payload, unexpected input_files, and never leaks internal exception text") {
        val fixture = CliRouteSecurityFixture()
        fixture.withCliRoute {
            val badMedia = client.post(CliWireProtocol.Path) {
                header(HttpHeaders.Authorization, "Bearer operator")
                contentType(ContentType.Text.Plain)
                setBody("{}")
            }
            assertEquals(HttpStatusCode.UnsupportedMediaType, badMedia.status)
            assertEquals("2", badMedia.headers[CliWireProtocol.ExitCodeHeader])

            val badJson = client.post(CliWireProtocol.Path) {
                header(HttpHeaders.Authorization, "Bearer operator")
                contentType(ContentType.Application.Json)
                setBody("not-json")
            }
            assertEquals(HttpStatusCode.BadRequest, badJson.status)
            assertContains(badJson.bodyAsText(), "INVALID_REQUEST")

            val extraFiles = client.post(CliWireProtocol.Path) {
                header(HttpHeaders.Authorization, "Bearer operator")
                contentType(ContentType.Application.Json)
                setBody(CliWireProtocol.encodeRequest(
                    CliRequest(args = listOf("environment", "list"), tty = false, inputFiles = listOf(CliInputFile("AQID"))),
                ))
            }
            assertEquals("2", extraFiles.headers[CliWireProtocol.ExitCodeHeader])

            fixture.fake.throwOnListEnvironments = IllegalStateException("upstream-secret-token-xyz")
            val internalErr = client.post(CliWireProtocol.Path) {
                header(HttpHeaders.Authorization, "Bearer operator")
                contentType(ContentType.Application.Json)
                setBody(CliWireProtocol.encodeRequest(CliRequest(args = listOf("environment", "list"), tty = false)))
            }
            assertEquals(HttpStatusCode.InternalServerError, internalErr.status)
            val errBody = internalErr.bodyAsText()
            assertContains(errBody, "INTERNAL")
            assertFalse("upstream-secret-token-xyz" in errBody)
        }
    }
}

private class CliRouteSecurityFixture {
    val fake = FakeCliCoreBackend()
    val host: AgentCliHostKey = FakeCliCoreBackend.SampleHost
    var now: Instant = FakeCliCoreBackend.FixedNow
    var agent: AgentCliHostAgent? = AgentCliHostAgent(completed = false, host.environmentId.value)
    var generation: ConnectionGeneration? = host.connectionGeneration
    var turn: TurnState = TurnState.Active(TurnLeaseId("turn-1"))

    val registry = AgentCliCredentialRegistry(clock = object : Clock {
        override fun now(): Instant = this@CliRouteSecurityFixture.now
    })
    val issued = registry.issue(host, 5.minutes)
    val agentBearer = "Bearer ${issued.plaintextToken}"

    val liveness = AgentCliHostLiveness(
        readAgent = { agent },
        activeGeneration = { generation },
        readTurnState = { turn },
        hasLiveBridge = { false },
        hasLiveTerminal = { false },
    )

    fun withCliRoute(block: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        val config = CloudBackendServerConfig(insecureHttp = true, publicBaseUrl = "http://localhost")
        val operator = DeviceTokenRecord("operator-id", "Operator", createdAt = now)
        val environment = DeviceTokenRecord("env-id", "Env", TokenRole.EnvironmentAgent, host.environmentId, now)
        val auth = CloudBusinessAuthentication(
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
            isLiveHost = liveness::isLiveHost,
        )
        val engine = createCliCoreEngine(fake)
        application {
            installCloudSessionCredentials(config)
            routing {
                installCloudCliRoute(auth, engine)
            }
        }
        block()
    }
}
