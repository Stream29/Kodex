@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.rpc.server

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.agentschedule.contract.ScheduleTarget
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.mcp.contract.McpAuthenticationState
import io.github.stream29.kodex.mcp.contract.McpClientFailureReason
import io.github.stream29.kodex.mcp.contract.McpClientState
import io.github.stream29.kodex.mcp.contract.McpManagedServerState
import io.github.stream29.kodex.mcp.contract.McpOAuthSummary
import io.github.stream29.kodex.mcp.contract.McpTransportKind
import io.github.stream29.kodex.rpc.contract.AgentRuntimeRpc
import io.github.stream29.kodex.rpc.contract.GlobalRpc
import io.github.stream29.kodex.rpc.models.ImageGenToolArguments
import io.github.stream29.kodex.rpc.models.AccessDeviceRole
import io.github.stream29.kodex.rpc.models.AccessDeviceToken
import io.github.stream29.kodex.rpc.models.AccessPasskey
import io.github.stream29.kodex.rpc.models.AccessPasswordChangeResult
import io.github.stream29.kodex.rpc.models.ChangeAccessPassword
import io.github.stream29.kodex.rpc.models.CreateAccessDeviceToken
import io.github.stream29.kodex.rpc.models.EnvironmentConnectCommand
import io.github.stream29.kodex.rpc.models.EnvironmentConnectRequest
import io.github.stream29.kodex.rpc.models.IssuedAccessDeviceToken
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnSource
import io.github.stream29.kodex.rpc.models.SubagentSpawnRequest
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.rpcexception.BackendLocalCredentialRequired
import kotlinx.coroutines.flow.first
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

private fun declaredRpcMethodNames(clazz: Class<*>): Set<String> =
    clazz.declaredMethods
        .asSequence()
        .filter { !it.isSynthetic && !it.isBridge && !it.name.contains('$') }
        .map { it.name.substringBefore('-') }
        .toSet()

val rpcAuthorizationMatrixTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("GlobalRpcAuthorizationMatrix exhaustively covers every declared GlobalRpc method") {
        val actual = declaredRpcMethodNames(GlobalRpc::class.java)
        val classified = GlobalRpcAuthorizationMatrix.keys
        val missing = actual - classified
        val extra = classified - actual
        assertTrue(missing.isEmpty(), "Unclassified GlobalRpc methods (default-deny violation): $missing")
        assertTrue(extra.isEmpty(), "Stale entries in GlobalRpcAuthorizationMatrix: $extra")
        assertEquals(RpcMethodPolicy.OperatorOnly, GlobalRpcAuthorizationMatrix["listAllSchedules"])
        assertEquals(RpcMethodPolicy.OperatorOnly, GlobalRpcAuthorizationMatrix["getSchedulesFlow"])
        assertEquals(RpcMethodPolicy.CliOwnScheduleTargetScoped, GlobalRpcAuthorizationMatrix["updateSchedule"])
        assertEquals(RpcMethodPolicy.CliOwnScheduleTargetScoped, GlobalRpcAuthorizationMatrix["deleteSchedule"])
    }

    test("AgentRuntimeRpcAuthorizationMatrix exhaustively covers every declared AgentRuntimeRpc method") {
        val actual = declaredRpcMethodNames(AgentRuntimeRpc::class.java)
        val classified = AgentRuntimeRpcAuthorizationMatrix.keys
        val missing = actual - classified
        val extra = classified - actual
        assertTrue(missing.isEmpty(), "Unclassified AgentRuntimeRpc methods (default-deny violation): $missing")
        assertTrue(extra.isEmpty(), "Stale entries in AgentRuntimeRpcAuthorizationMatrix: $extra")
    }

    test("Schedule update and delete require the exact stored target for either CLI identity") {
        withServices { services, _ ->
            val trigger = Instant.parse("2100-01-01T00:00:00Z")
            val agentId = AgentId(10)
            val acpSessionId = AcpSessionId(10)
            val builtIn = services.schedules.create(agentId, trigger, description = "built-in")
            val acp = services.schedules.create(ScheduleTarget.AcpSession(acpSessionId), trigger, description = "ACP")
            val otherAcp = services.schedules.create(ScheduleTarget.AcpSession(AcpSessionId(11)), trigger, description = "other ACP")
            val agentGlobal = services.authorizedGlobal(RpcCallerIdentity.AgentCli(agentId, "inv-10", FixtureDaemonId))
            val acpGlobal = services.authorizedGlobal(RpcCallerIdentity.AcpCli(acpSessionId, FixtureDaemonId))
            val operator = services.authorizedGlobal(RpcCallerIdentity.Operator(allowAgentSql = true))

            assertFailsWith<RpcAuthorizationDeniedException> { acpGlobal.listAllSchedules() }
            assertFailsWith<RpcAuthorizationDeniedException> { acpGlobal.getSchedulesFlow().first() }
            for ((caller, ids) in listOf(
                agentGlobal to listOf(acp.scheduleId, otherAcp.scheduleId, Long.MAX_VALUE),
                acpGlobal to listOf(builtIn.scheduleId, otherAcp.scheduleId, Long.MAX_VALUE),
            )) {
                for (id in ids) {
                    assertFailsWith<RpcAuthorizationDeniedException> { caller.updateSchedule(id, description = "denied") }
                    assertFailsWith<RpcAuthorizationDeniedException> { caller.deleteSchedule(id) }
                }
            }
            assertEquals(listOf(builtIn, acp, otherAcp), services.schedules.listAll())
            assertEquals(acp.copy(description = "ACP edit"), acpGlobal.updateSchedule(acp.scheduleId, description = "ACP edit"))
            assertEquals(otherAcp.copy(description = "operator edit"), operator.updateSchedule(otherAcp.scheduleId, description = "operator edit"))
            assertTrue(acpGlobal.deleteSchedule(acp.scheduleId))
            assertTrue(operator.deleteSchedule(otherAcp.scheduleId))
            assertEquals(listOf(builtIn), services.schedules.listAll())
        }
    }

    test("AgentCli is denied operator-only and cross-agent operations and receives redacted MCP states") {
        val redacted = McpManagedServerState(
            serverName = "demo",
            transport = McpTransportKind.StreamableHttp,
            enabled = true,
            authentication = McpAuthenticationState.Failed("secret token error"),
            connection = McpClientState.Failed(McpClientFailureReason.Transport),
            toolCount = 2,
            headerNames = listOf("Authorization"),
            oauth = McpOAuthSummary(
                clientId = "cid",
                hasClientSecret = true,
                redirectUri = "https://example.com/oauth/mcp/callback",
                authorizationEndpoint = "https://idp.example/auth",
                tokenEndpoint = "https://idp.example/token",
                resource = "https://internal.secret/mcp",
                scopes = listOf("read"),
            ),
            streamableHttpUrl = "https://internal.secret/mcp",
        ).redactForAgentCli()

        assertEquals("demo", redacted.serverName)
        assertEquals(2, redacted.toolCount)
        assertEquals(McpAuthenticationState.Failed("Authentication failed"), redacted.authentication)
        assertEquals(McpClientState.Failed(McpClientFailureReason.Transport), redacted.connection)
        assertTrue(redacted.headerNames.isEmpty())
        assertNull(redacted.oauth)
        assertNull(redacted.streamableHttpUrl)

        withServices { services, _ ->
            val caller = RpcCallerIdentity.AgentCli(
                boundAgentId = AgentId(10),
                boundInvocationId = "inv-10",
                boundEnvironmentId = FixtureDaemonId,
            )
            val stubCloudAccess = object : CloudAccessOperations {
                override suspend fun listDeviceTokens(): List<AccessDeviceToken> = error("operator only")
                override suspend fun createDeviceToken(request: CreateAccessDeviceToken): IssuedAccessDeviceToken = error("operator only")
                override suspend fun revokeDeviceToken(id: String): Boolean = error("operator only")
                override suspend fun createEnvironmentConnectCommand(request: EnvironmentConnectRequest): EnvironmentConnectCommand =
                    EnvironmentConnectCommand(
                        unixCommand = "curl -fsSL https://kodex.test/connect.sh | sh -s -- --token tok",
                        windowsCommand = "irm https://kodex.test/connect.ps1",
                        expiresAt = Instant.parse("2030-01-01T00:00:00Z"),
                        displayName = request.displayName,
                        foreground = request.foreground,
                    )
                override suspend fun listPasskeys(): List<AccessPasskey> = error("operator only")
                override suspend fun deletePasskey(id: String): Boolean = error("operator only")
                override suspend fun changeAccessPassword(request: ChangeAccessPassword): AccessPasswordChangeResult = error("operator only")
                override suspend fun logoutAllBrowserSessions() = error("operator only")
            }
            val agentGlobal = services.authorizedGlobal(caller, stubCloudAccess)
            val agentRuntime = services.authorizedRuntime(caller)
            val cookieGlobal = services.authorizedGlobal(RpcCallerIdentity.Operator(allowAgentSql = false))

            // AgentCli is permitted to list environments and issue connect onboarding commands
            assertTrue(agentGlobal.getEnvironments().any { it.environmentId.value == FixtureDaemonId })
            assertTrue(agentGlobal.getEnvironmentsFlow().first().any { it.environmentId.value == FixtureDaemonId })
            val agentIssuedConnect = agentGlobal.createEnvironmentConnectCommand(EnvironmentConnectRequest("paired-box"))
            assertEquals("paired-box", agentIssuedConnect.displayName)

            // Operator-only GlobalRpc methods denied for AgentCli
            assertFailsWith<RpcAuthorizationDeniedException> { agentGlobal.listDeviceTokens() }
            assertFailsWith<RpcAuthorizationDeniedException> {
                agentGlobal.createDeviceToken(CreateAccessDeviceToken("denied", AccessDeviceRole.Frontend))
            }
            assertFailsWith<RpcAuthorizationDeniedException> { agentGlobal.revokeDeviceToken("token") }
            assertFailsWith<RpcAuthorizationDeniedException> { agentGlobal.listPasskeys() }
            assertFailsWith<RpcAuthorizationDeniedException> { agentGlobal.deletePasskey("passkey") }
            assertFailsWith<RpcAuthorizationDeniedException> {
                agentGlobal.changeAccessPassword(ChangeAccessPassword("old fixture password", "new fixture password"))
            }
            assertFailsWith<RpcAuthorizationDeniedException> { agentGlobal.logoutAllBrowserSessions() }
            assertFailsWith<RpcAuthorizationDeniedException> { agentGlobal.getSettings() }
            assertFailsWith<RpcAuthorizationDeniedException> { agentGlobal.getSettingsFlow().first() }
            assertFailsWith<RpcAuthorizationDeniedException> { agentGlobal.getFrontendSettings() }
            assertFailsWith<RpcAuthorizationDeniedException> { agentGlobal.reportFrontendError("boom") }
            assertFailsWith<RpcAuthorizationDeniedException> { agentGlobal.revokeEnvironment(EnvironmentId("remote-1")) }
            assertFailsWith<RpcAuthorizationDeniedException> { agentGlobal.renameEnvironment(EnvironmentId("remote-1"), "renamed") }
            assertFailsWith<RpcAuthorizationDeniedException> { agentGlobal.startOAuthLogin(OAuthTarget.OpenAi()).first() }
            assertFailsWith<RpcAuthorizationDeniedException> { agentGlobal.listOpenAiCredentials() }
            assertFailsWith<RpcAuthorizationDeniedException> { agentGlobal.getOpenAiCredentialsFlow().first() }
            assertFailsWith<RpcAuthorizationDeniedException> { agentGlobal.renameOpenAiCredential("cred-1", "work") }
            assertFailsWith<RpcAuthorizationDeniedException> { agentGlobal.removeAuthentication("cred-1") }
            assertFailsWith<RpcAuthorizationDeniedException> { agentGlobal.deleteSession(AgentId(10)) }
            assertFailsWith<RpcAuthorizationDeniedException> { agentGlobal.archiveSession(AgentId(10)) }
            assertFailsWith<RpcAuthorizationDeniedException> { agentGlobal.forkAgent(AgentId(10)) }
            assertFailsWith<RpcAuthorizationDeniedException> { agentGlobal.createSession(".", FixtureDaemonId) }
            assertFailsWith<RpcAuthorizationDeniedException> { agentGlobal.spawnSession(SessionSpawnRequest(launchDirectory = ".")) }
            assertFailsWith<RpcAuthorizationDeniedException> { agentGlobal.setMcpServerEnabled("demo", true) }
            assertFailsWith<RpcAuthorizationDeniedException> { agentGlobal.queryAgentSql("SELECT 1") }
            assertFailsWith<RpcAuthorizationDeniedException> { agentGlobal.getAgentSqlSchema() }

            // Cookie operator denied SQL with BackendLocalCredentialRequired
            assertFailsWith<BackendLocalCredentialRequired> { cookieGlobal.queryAgentSql("SELECT 1") }
            assertFailsWith<BackendLocalCredentialRequired> { cookieGlobal.getAgentSqlSchema() }

            // Operator-only AgentRuntimeRpc methods denied for AgentCli
            assertFailsWith<RpcAuthorizationDeniedException> {
                agentRuntime.submitAskUserAnswer(AgentId(10), AskId(1), RequestUserInputResponse(emptyMap()))
            }
            assertFailsWith<RpcAuthorizationDeniedException> { agentRuntime.submit(AgentId(10), emptyList()) }
            assertFailsWith<RpcAuthorizationDeniedException> { agentRuntime.resume(AgentId(10)) }
            assertFailsWith<RpcAuthorizationDeniedException> { agentRuntime.requestResume(AgentId(10)) }
            assertFailsWith<RpcAuthorizationDeniedException> { agentRuntime.forcedCompact(AgentId(10)) }
            assertFailsWith<RpcAuthorizationDeniedException> { agentRuntime.clearPending(AgentId(10)) }
            assertFailsWith<RpcAuthorizationDeniedException> { agentRuntime.revertHistory(AgentId(10), 1, 1L) }
            assertFailsWith<RpcAuthorizationDeniedException> { agentRuntime.cancelRunningTurn(AgentId(10)) }

            // Cross-agent calls denied for AgentCli
            assertFailsWith<RpcAuthorizationDeniedException> {
                agentGlobal.createSchedule(AgentId(99), ScheduleTriggerSpec.At(Instant.parse("2031-01-01T00:00:00Z")), "x")
            }
            assertFailsWith<RpcAuthorizationDeniedException> { agentGlobal.listSchedules(AgentId(99)) }
            val trigger = Instant.parse("2100-01-01T00:00:00Z")
            val own = services.schedules.create(AgentId(10), trigger, description = "own")
            val other = services.schedules.create(AgentId(99), trigger, description = "other")
            assertFailsWith<RpcAuthorizationDeniedException> { agentGlobal.listAllSchedules() }
            assertFailsWith<RpcAuthorizationDeniedException> { agentGlobal.getSchedulesFlow().first() }
            assertEquals(listOf(own, other), cookieGlobal.listAllSchedules().map { it.record })
            assertEquals(cookieGlobal.listAllSchedules(), cookieGlobal.getSchedulesFlow().first())
            assertFailsWith<RpcAuthorizationDeniedException> {
                agentGlobal.updateSchedule(other.scheduleId, description = "not authorized")
            }
            assertEquals(own.copy(description = "edited"), agentGlobal.updateSchedule(own.scheduleId, description = "edited"))
            assertEquals(other, cookieGlobal.updateSchedule(other.scheduleId, description = other.description))
            assertFailsWith<RpcAuthorizationDeniedException> { agentGlobal.deleteSchedule(other.scheduleId) }
            assertTrue(agentGlobal.deleteSchedule(own.scheduleId))
            assertFailsWith<RpcAuthorizationDeniedException> { agentGlobal.deleteSchedule(own.scheduleId) }
            assertEquals(listOf(other), services.schedules.list(AgentId(99)))
            assertFailsWith<RpcAuthorizationDeniedException> { agentRuntime.getState(AgentId(99)) }
            assertFailsWith<RpcAuthorizationDeniedException> { agentRuntime.getRunningTurn(AgentId(99)) }
            assertFailsWith<RpcAuthorizationDeniedException> {
                agentRuntime.createAskUser(
                    AgentId(99),
                    RequestUserInputArgs(listOf(RequestUserInputQuestion(id = "q", header = "h", question = "q?"))),
                )
            }
            assertFailsWith<RpcAuthorizationDeniedException> {
                agentRuntime.generateImage(AgentId(99), ImageGenToolArguments(prompt = "cat"))
            }
            assertFailsWith<RpcAuthorizationDeniedException> {
                agentRuntime.spawnSubagent(
                    SubagentSpawnRequest(
                        source = SessionSpawnSource(agentId = AgentId(99), invocationId = "inv-99"),
                        message = "hi",
                        name = "child",
                    ),
                )
            }
            assertFailsWith<RpcAuthorizationDeniedException> {
                agentRuntime.completeAgent(AgentId(10), expectedInvocationId = "wrong-inv")
            }
        }
    }
}
