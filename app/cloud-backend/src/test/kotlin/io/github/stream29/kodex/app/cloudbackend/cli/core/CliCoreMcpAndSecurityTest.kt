@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend.cli.core

import io.github.stream29.kodex.app.cloudbackend.TestBusinessProtocolVersion
import io.github.stream29.kodex.backend.http.BusinessProtocolHeader
import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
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
import io.github.stream29.kodex.app.cloudbackend.installCloudJsonAndStatusPages
import io.github.stream29.kodex.app.cloudbackend.resolveOptionalSessionPrincipal
import io.github.stream29.kodex.app.cloudbackend.validateTransportConfig
import io.github.stream29.kodex.app.cloudbackend.withIsolatedRedisNamespaces
import io.github.stream29.kodex.backend.http.CliInvocation
import io.github.stream29.kodex.backend.http.CliDynamicCommand
import io.github.stream29.kodex.backend.http.CliWireProtocol
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.mcp.contract.McpAuthenticationState
import io.github.stream29.kodex.mcp.contract.McpClientFailureReason
import io.github.stream29.kodex.mcp.contract.McpClientState
import io.github.stream29.kodex.mcp.contract.McpManagedServerState
import io.github.stream29.kodex.mcp.contract.McpTransportKind
import io.github.stream29.kodex.openai.CallToolResult
import io.github.stream29.kodex.rpc.models.BackendSettings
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
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

val cliCoreMcpAndSecurityTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("MCP text works offline, while inline images are saved to the selected daemon and never returned inline") {
        val fake = FakeCliCoreBackend()
        val workstation = fake.environments.first { it.displayName == "workstation" }
        fake.environments.clear()
        val files = RecordingCliMediaFiles()
        var image = false
        val backend = object : CliCoreBackend by fake {
            override suspend fun callMcpTool(serverName: String, toolName: String, arguments: JsonObject): CallToolResult =
                if (!image) fake.callMcpTool(serverName, toolName, arguments) else CallToolResult(listOf(buildJsonObject {
                    put("type", JsonPrimitive("image"))
                    put("mimeType", JsonPrimitive("image/png"))
                    put("data", JsonPrimitive("AQID"))
                }))
        }
        val engine = createCliCoreEngine(backend, media = CliMediaGateway(backend, files))
        suspend fun run(vararg args: String) = assertIs<CliResult.Text>(
            engine.execute(operatorContext(listOf("docs-mcp", "search_docs") + args)),
        )
        assertContains(run().body, "tool-ok")
        image = true
        val offline = run()
        assertEquals(HttpStatusCode.ServiceUnavailable, offline.status)
        assertFalse("AQID" in offline.body)
        assertEquals(0, files.writes.size)

        fake.environments += workstation
        val saved = run("--env", "workstation")
        assertEquals(0, saved.exitCode)
        assertFalse("AQID" in saved.body)
        val item = Json.decodeFromString(CallToolResult.serializer(), saved.body).content.single().jsonObject
        assertEquals(setOf("type", "mimeType", "path"), item.keys)
        assertEquals("image_file", item.getValue("type").jsonPrimitive.content)
        assertEquals("image/png", item.getValue("mimeType").jsonPrimitive.content)
        val write = files.writes.single()
        assertEquals(workstation.environmentId, write.target.environmentId)
        assertTrue(write.path.startsWith("media/mcp/docs-mcp/") && write.path.endsWith(".png"))
        assertEquals("/daemon-kodex-home/${write.path}", item.getValue("path").jsonPrimitive.content)
        assertContentEquals(byteArrayOf(1, 2, 3), write.bytes)
    }

    test("dynamic MCP resolves healthy server help, live tool schema, --json, --stdin, default {}, and built-in precedence") {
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
        assertEquals(0, reservedConfig.exitCode)

        // Server-level help lists tools
        val serverHelp = assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("docs-mcp"))))
        assertEquals(0, serverHelp.exitCode)
        assertContains(serverHelp.body, "Internal documentation tools.")
        assertContains(serverHelp.body, "search_docs")

        // Tool-level --help comes from the shared Clikt contract.
        val toolHelp = assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("docs-mcp", "search_docs", "--help"))))
        assertEquals(0, toolHelp.exitCode)
        assertContains(toolHelp.body, "Search internal docs")
        assertContains(toolHelp.body, "Input JSON Schema:")
        assertContains(toolHelp.body, "--env")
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
        assertEquals(2, unknown.exitCode)
        assertContains(unknown.body, "no-such-server")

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
}

val cliCoreSecurityStorageTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("POST /cli route enforces 403 for OperatorCookie and EnvironmentAgent, and 401 for invalid/revoked credentials") {
        withCliRoute { fixture ->
            suspend fun postCli(
                args: List<String>,
                configure: io.ktor.client.request.HttpRequestBuilder.() -> Unit = {},
            ) = client.post(CliWireProtocol.Path) {
                header(BusinessProtocolHeader, TestBusinessProtocolVersion)
                contentType(ContentType.Application.Json)
                setBody(CliWireProtocol.encodeRequest(CliInvocation.Command(args = args, tty = false)))
                configure()
            }

            // 1. OperatorCookie -> 403 FORBIDDEN even with valid Origin + CSRF header (postCli already sets BusinessProtocolHeader == BusinessCsrfHeader)
            val cookieResp = postCli(listOf("tool", "list")) {
                header(HttpHeaders.Host, "localhost")
                header(HttpHeaders.Origin, "http://localhost")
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
        withCliRoute { fixture ->
            suspend fun postAgentCli(args: List<String>) = client.post(CliWireProtocol.Path) {
                header(BusinessProtocolHeader, TestBusinessProtocolVersion)
                contentType(ContentType.Application.Json)
                header(HttpHeaders.Authorization, fixture.agentBearer)
                header(CliWireProtocol.AgentIdHeader, "999")
                header(CliWireProtocol.InvocationIdHeader, "spoofed-invocation")
                setBody(CliWireProtocol.encodeRequest(CliInvocation.Command(args = args, tty = false)))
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

            // agent complete (no --agent) targets identity.host (root #7, rejected as root — NEVER forged 999)
            val rootCompleteResp = postAgentCli(listOf("agent", "complete", "--success"))
            assertEquals(HttpStatusCode.OK, rootCompleteResp.status)
            assertEquals("1", rootCompleteResp.headers[CliWireProtocol.ExitCodeHeader])
            assertContains(rootCompleteResp.bodyAsText(), "kodex session archive")
            assertNull(fixture.fake.lastCompleteCall)

            // For a subagent host (#21), agent complete (no --agent) targets identity.host with identity.host.invocationId
            val childHost = fixture.host.copy(agentId = AgentId(21), invocationId = "inv-host-21")
            val childBearer = "Bearer ${fixture.registry.issue(childHost, 5.minutes).plaintextToken}"
            val completeResp = client.post(CliWireProtocol.Path) {
                header(BusinessProtocolHeader, TestBusinessProtocolVersion)
                contentType(ContentType.Application.Json)
                header(HttpHeaders.Authorization, childBearer)
                header(CliWireProtocol.AgentIdHeader, "999")
                header(CliWireProtocol.InvocationIdHeader, "spoofed-invocation")
                setBody(CliWireProtocol.encodeRequest(CliInvocation.Command(args = listOf("agent", "complete", "--success"), tty = false)))
            }
            assertEquals(HttpStatusCode.OK, completeResp.status)
            assertEquals("0", completeResp.headers[CliWireProtocol.ExitCodeHeader])
            assertEquals(childHost.agentId to childHost.invocationId, fixture.fake.lastCompleteCall)

            // ask create (no --agent) targets identity.host, NEVER forged 999
            val askResp = postAgentCli(
                listOf("ask", "create", "--json", """{"questions":[{"id":"q1","header":"H","question":"Q?"}]}"""),
            )
            assertEquals(HttpStatusCode.OK, askResp.status)
            assertEquals(fixture.host.agentId, fixture.fake.lastAskCreateAgent)

            // Distinguish the explicit target (8) from both the caller (7) and the spoofed header (999).
            val target = AgentId(8)
            val question = """{"questions":[{"id":"q2","header":"H","question":"Target?"}]}"""
            val created = postAgentCli(listOf("ask", "create", "--agent", "8", "--json", question))
            assertEquals(HttpStatusCode.OK, created.status)
            assertEquals(setOf(fixture.host.agentId, target), fixture.fake.asksByAgent.keys)
            val entry = fixture.fake.asksByAgent.getValue(target).single()
            assertEquals(AskUserDeliveryMode.SteerTurn, entry.deliveryMode)
            val receipt = created.bodyAsText()
            assertEquals(receipt, postAgentCli(listOf("ask", "get", "--agent", "8", "1")).bodyAsText())
            val listed = postAgentCli(listOf("ask", "list", "--agent", "8"))
            assertEquals(Json.parseToJsonElement("[$receipt]"), Json.parseToJsonElement(listed.bodyAsText()))

            val configured = postAgentCli(listOf("agent", "config", "set", "--agent", "8", "--model", "gpt-5"))
            assertEquals(HttpStatusCode.Accepted, configured.status)
            assertEquals("0", configured.headers[CliWireProtocol.ExitCodeHeader])
            assertEquals(target, fixture.fake.lastConfigChange?.first)
            val committed = postAgentCli(listOf("agent", "commit", "--agent", "8", "-m", "progress"))
            assertEquals(HttpStatusCode.OK, committed.status)
            assertEquals(target to "progress", fixture.fake.lastMessageCommit)

            // terminal spawn binds identity.host
            val termResp = postAgentCli(listOf("terminal", "spawn", "echo ok"))
            assertEquals(HttpStatusCode.OK, termResp.status)
            assertEquals(fixture.host, fixture.fake.lastTerminalSpawnHost)
        }
    }

    test("AgentCli and OperatorBearer have equal access to user CLI commands") {
        val operator = FakeCliCoreBackend()
        val agent = FakeCliCoreBackend()
        val initial = operator.settings
        val updatedRouting = initial.toolRouting.copy(webSearchProviderId = null)
        val settingsJson = CliJson.encodeToString(BackendSettings.serializer(), initial.copy(toolRouting = updatedRouting))
        val settingsSet = listOf("settings", "set", "--stdin")
        val commands = listOf(
            listOf("settings", "get"),
            settingsSet,
            listOf("hook", "add", "--name", "notify", "--env", "workstation", "--command", "true"),
            listOf("hook", "list"),
            listOf("hook", "remove", "--name", "notify"),
            listOf("provider", "list"),
            listOf("provider", "add-codex-api", "--label", "relay", "--base-url", "https://relay.example.test/v1", "--api-key", "test-key"),
            listOf("provider", "update", "prov-1", "--label", "updated"),
            listOf("provider", "test", "prov-1"),
            listOf("provider", "routing"),
            listOf("provider", "routing", "--image", "prov-1"),
            listOf("provider", "models", "refresh", "prov-1"),
            listOf("provider", "delete", "prov-1"),
            listOf("environment", "rename", "workstation", "renamed"),
            listOf("environment", "remove", "renamed"),
            listOf("mcp", "add", "parity-mcp", "--url", "https://mcp.example.test", "--disabled"),
            listOf("mcp", "logout", "parity-mcp"),
            listOf("mcp", "remove", "parity-mcp"),
            listOf("acp", "client", "usage", "agy-1", "--cached"),
        )

        // Use independent backend state so the first credential's writes cannot affect the second.
        suspend fun runCommands(fake: FakeCliCoreBackend, bearer: (CliRouteSecurityFixture) -> String): Map<List<String>, String> {
            val bodies = mutableMapOf<List<String>, String>()
            withCliRoute(fake) { fixture ->
                val authorization = bearer(fixture)
                for (args in commands) {
                    val response = client.post(CliWireProtocol.Path) {
                        header(BusinessProtocolHeader, TestBusinessProtocolVersion)
                        contentType(ContentType.Application.Json)
                        header(HttpHeaders.Authorization, authorization)
                        val stdin = settingsJson.takeIf { args == settingsSet }
                        setBody(CliWireProtocol.encodeRequest(CliInvocation.Command(args = args, tty = false, stdin = stdin)))
                    }
                    val body = response.bodyAsText()
                    assertEquals(HttpStatusCode.OK, response.status, "HTTP status for $args: $body")
                    assertEquals("0", response.headers[CliWireProtocol.ExitCodeHeader], "Exit code for $args: $body")
                    if (args == settingsSet) assertEquals(updatedRouting, fixture.fake.settings.toolRouting)
                    bodies[args] = body
                }
            }
            assertEquals(updatedRouting.copy(imageProviderId = "prov-1"), fake.settings.toolRouting)
            return bodies
        }

        val operatorBodies = runCommands(operator) { "Bearer operator" }
        val agentBodies = runCommands(agent) { it.agentBearer }
        for (args in commands) {
            assertEquals(operatorBodies.getValue(args), agentBodies.getValue(args), "Response body for $args")
        }
    }

    test("account security, local-only and nonexistent commands stay outside the CLI route") {
        withCliRoute { fixture ->
            suspend fun postAs(bearer: String, args: List<String>) = client.post(CliWireProtocol.Path) {
                header(BusinessProtocolHeader, TestBusinessProtocolVersion)
                contentType(ContentType.Application.Json)
                header(HttpHeaders.Authorization, bearer)
                setBody(CliWireProtocol.encodeRequest(CliInvocation.Command(args = args, tty = false)))
            }

            val absentAccountCommands = listOf(
                listOf("password", "change"),
                listOf("passkey", "list"),
                listOf("access", "device-tokens"),
                listOf("device-token", "revoke"),
                listOf("logout-all"),
            )
            val localCommands = listOf("tui", "config", "daemon")
            for (bearer in listOf("Bearer operator", fixture.agentBearer)) {
                val revert = postAs(bearer, listOf("agent", "revert", "--agent", "7"))
                assertEquals("2", revert.headers[CliWireProtocol.ExitCodeHeader])
                assertContains(revert.bodyAsText(), "revert")

                for (args in absentAccountCommands) {
                    val response = postAs(bearer, args)
                    assertEquals("2", response.headers[CliWireProtocol.ExitCodeHeader], "Exit code for $args")
                    assertContains(response.bodyAsText(), args.first())
                }
                for (command in localCommands) {
                    val response = postAs(bearer, listOf(command))
                    assertEquals(if (command == "config" || command == "daemon") "0" else "2", response.headers[CliWireProtocol.ExitCodeHeader], "Exit code for $command")
                    assertContains(response.bodyAsText(), if (command == "config" || command == "daemon") command else "runs locally")
                }
            }
        }
    }

    test("POST /cli rejects invalid media type, invalid payload, unexpected input_files, and never leaks internal exception text") {
        withCliRoute { fixture ->
            val badMedia = client.post(CliWireProtocol.Path) {
                header(BusinessProtocolHeader, TestBusinessProtocolVersion)
                header(HttpHeaders.Authorization, "Bearer operator")
                contentType(ContentType.Text.Plain)
                setBody("{}")
            }
            assertEquals(HttpStatusCode.UnsupportedMediaType, badMedia.status)
            assertEquals("2", badMedia.headers[CliWireProtocol.ExitCodeHeader])

            val badJson = client.post(CliWireProtocol.Path) {
                header(BusinessProtocolHeader, TestBusinessProtocolVersion)
                header(HttpHeaders.Authorization, "Bearer operator")
                contentType(ContentType.Application.Json)
                setBody("not-json")
            }
            assertEquals(HttpStatusCode.BadRequest, badJson.status)
            assertContains(badJson.bodyAsText(), "INVALID_REQUEST")

            val extraFiles = client.post(CliWireProtocol.Path) {
                header(BusinessProtocolHeader, TestBusinessProtocolVersion)
                header(HttpHeaders.Authorization, "Bearer operator")
                contentType(ContentType.Application.Json)
                setBody("""{"type":"command","args":["environment","list"],"tty":false,"input_files":[{"data_base64":"AQID"}]}""")
            }
            assertEquals(HttpStatusCode.BadRequest, extraFiles.status)
            assertEquals("1", extraFiles.headers[CliWireProtocol.ExitCodeHeader])

            fixture.fake.throwOnListEnvironments = IllegalStateException("upstream-secret-token-xyz")
            val internalErr = client.post(CliWireProtocol.Path) {
                header(BusinessProtocolHeader, TestBusinessProtocolVersion)
                header(HttpHeaders.Authorization, "Bearer operator")
                contentType(ContentType.Application.Json)
                setBody(CliWireProtocol.encodeRequest(CliInvocation.Command(args = listOf("environment", "list"), tty = false)))
            }
            assertEquals(HttpStatusCode.InternalServerError, internalErr.status)
            val errBody = internalErr.bodyAsText()
            assertContains(errBody, "INTERNAL")
            assertFalse("upstream-secret-token-xyz" in errBody)
        }
    }

    test("POST /cli checks the version before authentication or decoding and discovers only non-reserved MCP entries") {
        withCliRoute {
            for (version in listOf(null, "0.0.0")) {
                val rejected = client.post(CliWireProtocol.Path) {
                    if (version != null) header(BusinessProtocolHeader, version)
                    contentType(ContentType.Application.Json)
                    setBody("not-json")
                }
                assertEquals(HttpStatusCode.UpgradeRequired, rejected.status)
                assertContains(rejected.bodyAsText(), TestBusinessProtocolVersion)
            }
            val response = client.post(CliWireProtocol.Path) {
                header(BusinessProtocolHeader, TestBusinessProtocolVersion)
                header(HttpHeaders.Authorization, "Bearer operator")
                contentType(ContentType.Application.Json)
                setBody(CliWireProtocol.encodeRequest(CliInvocation.DiscoverDynamicCommands))
            }
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(listOf(CliDynamicCommand("docs-mcp", "Docs MCP server")), CliWireProtocol.decodeDynamicCommands(response.bodyAsText()))
        }
    }
}

private suspend fun withCliRoute(
    fake: FakeCliCoreBackend = FakeCliCoreBackend(),
    block: suspend ApplicationTestBuilder.(CliRouteSecurityFixture) -> Unit,
) {
    withIsolatedRedisNamespaces(prefix = "cli-security") { redis, ns ->
        val registry = AgentCliCredentialRegistry(redis, ns.turnKeyPrefix, ns.leaseId)
        val issued = registry.issue(FakeCliCoreBackend.SampleHost, 5.minutes)
        CliRouteSecurityFixture(fake, registry, issued.hostKey, "Bearer ${issued.plaintextToken}").serve(block)
    }
}

private class CliRouteSecurityFixture(
    val fake: FakeCliCoreBackend,
    val registry: AgentCliCredentialRegistry,
    val host: AgentCliHostKey,
    val agentBearer: String,
) {
    var agent: AgentCliHostAgent? = AgentCliHostAgent(completed = false, host.environmentId.value)
    var generation: ConnectionGeneration? = host.connectionGeneration
    var turn: TurnState = TurnState.Active(TurnLeaseId("turn-1"))

    val liveness = AgentCliHostLiveness(
        readAgent = { agent },
        activeGeneration = { generation },
        readTurnState = { turn },
        hasLiveBridge = { false },
        hasLiveTerminal = { false },
    )

    fun serve(block: suspend ApplicationTestBuilder.(CliRouteSecurityFixture) -> Unit) = testApplication {
        val now = FakeCliCoreBackend.FixedNow
        val config = CloudBackendServerConfig(insecureHttp = true, publicBaseUrl = "http://localhost")
        val operator = DeviceTokenRecord("operator-id", "Operator", createdAt = now)
        val environment = DeviceTokenRecord("env-id", "Env", TokenRole.EnvironmentAgent, host.environmentId, now)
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
            isLiveHost = liveness::isLiveHost,
        )
        val engine = createCliCoreEngine(fake)
        application {
            installCloudJsonAndStatusPages()
            installCloudSessionCredentials(config)
            routing {
                installCloudCliRoute(auth, engine, TestBusinessProtocolVersion)
            }
        }
        block(this@CliRouteSecurityFixture)
    }
}
