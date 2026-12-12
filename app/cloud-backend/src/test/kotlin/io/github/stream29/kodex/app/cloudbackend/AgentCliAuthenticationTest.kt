@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.backend.BackendBusinessProtocol
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

val agentCliAuthenticationTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("Redis turn lease admits a process without a bridge or terminal and release denies the next request") {
        val fixture = CliAuthFixture().apply { turn = TurnState.Active(TurnLeaseId("turn")) }
        fixture.withAuth {
            assertEquals(HttpStatusCode.OK, client.post("/cli") { header(HttpHeaders.Authorization, fixture.bearer) }.status)
            fixture.turn = TurnState.NotActive
            assertEquals(HttpStatusCode.Unauthorized, client.post("/cli") { header(HttpHeaders.Authorization, fixture.bearer) }.status)
        }
    }

    test("ACP process can authenticate while the Agent has no turn and is denied when the bridge exits") {
        val fixture = CliAuthFixture().apply { bridge = host }
        fixture.withAuth {
            val response = client.post("/cli") { header(HttpHeaders.Authorization, fixture.bearer) }
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("agent:17:invocation", response.bodyAsText())
            fixture.bridge = null
            assertEquals(HttpStatusCode.Unauthorized, client.post("/cli") { header(HttpHeaders.Authorization, fixture.bearer) }.status)
        }
    }

    test("ACP process from a different invocation is not a live host for the credential") {
        val fixture = CliAuthFixture().apply { bridge = host.copy(invocationId = "other") }
        fixture.withAuth {
            assertEquals(HttpStatusCode.Unauthorized, client.post("/cli") { header(HttpHeaders.Authorization, fixture.bearer) }.status)
        }
    }

    test("Background terminal can authenticate without a turn or bridge and destruction denies the next request") {
        val fixture = CliAuthFixture(terminalHost = true).apply { terminal = true }
        fixture.withAuth {
            assertEquals(HttpStatusCode.OK, client.post("/cli") { header(HttpHeaders.Authorization, fixture.bearer) }.status)
            fixture.terminal = false
            assertEquals(HttpStatusCode.Unauthorized, client.post("/cli") { header(HttpHeaders.Authorization, fixture.bearer) }.status)
        }
    }

    test("No active execution host denies an issued credential even when the Agent and device are live") {
        val fixture = CliAuthFixture()
        fixture.withAuth {
            assertEquals(HttpStatusCode.Unauthorized, client.post("/cli") { header(HttpHeaders.Authorization, fixture.bearer) }.status)
        }
    }

    test("Disconnect and generation replacement deny a generation-bound credential on the next request") {
        val fixture = CliAuthFixture().apply { bridge = host }
        fixture.withAuth {
            assertEquals(HttpStatusCode.OK, client.post("/cli") { header(HttpHeaders.Authorization, fixture.bearer) }.status)
            fixture.generation = null
            assertEquals(HttpStatusCode.Unauthorized, client.post("/cli") { header(HttpHeaders.Authorization, fixture.bearer) }.status)
            fixture.generation = ConnectionGeneration(2)
            assertEquals(HttpStatusCode.Unauthorized, client.post("/cli") { header(HttpHeaders.Authorization, fixture.bearer) }.status)
        }
    }

    test("Disconnect and generation replacement preserve a terminal-bound credential until exit or environment relocation") {
        val fixture = CliAuthFixture(terminalHost = true).apply { terminal = true }
        fixture.withAuth {
            assertEquals(HttpStatusCode.OK, client.post("/cli") { header(HttpHeaders.Authorization, fixture.bearer) }.status)
            fixture.generation = null
            assertEquals(HttpStatusCode.OK, client.post("/cli") { header(HttpHeaders.Authorization, fixture.bearer) }.status)
            fixture.generation = ConnectionGeneration(2)
            assertEquals(HttpStatusCode.OK, client.post("/cli") { header(HttpHeaders.Authorization, fixture.bearer) }.status)
            fixture.agent = AgentCliHostAgent(completed = false, "other-environment")
            assertEquals(HttpStatusCode.Unauthorized, client.post("/cli") { header(HttpHeaders.Authorization, fixture.bearer) }.status)
            fixture.agent = AgentCliHostAgent(completed = false, fixture.host.environmentId.value)
            fixture.terminal = false
            assertEquals(HttpStatusCode.Unauthorized, client.post("/cli") { header(HttpHeaders.Authorization, fixture.bearer) }.status)
        }
    }

    test("Completion preserves a live ACP credential while cwd relocation and deletion deny it") {
        val fixture = CliAuthFixture().apply { bridge = host }
        fixture.withAuth {
            assertEquals(HttpStatusCode.OK, client.post("/cli") { header(HttpHeaders.Authorization, fixture.bearer) }.status)
            fixture.agent = AgentCliHostAgent(completed = true, fixture.host.environmentId.value)
            assertEquals(HttpStatusCode.OK, client.post("/cli") { header(HttpHeaders.Authorization, fixture.bearer) }.status)
            fixture.agent = AgentCliHostAgent(completed = false, "other-environment")
            assertEquals(HttpStatusCode.Unauthorized, client.post("/cli") { header(HttpHeaders.Authorization, fixture.bearer) }.status)
            fixture.agent = null
            assertEquals(HttpStatusCode.Unauthorized, client.post("/cli") { header(HttpHeaders.Authorization, fixture.bearer) }.status)
        }
    }

    test("Generation replacement during a positive execution-host lookup fails closed") {
        val fixture = CliAuthFixture().apply {
            bridge = host
            onBridgeRead = { generation = ConnectionGeneration(2) }
        }
        fixture.withAuth {
            assertEquals(HttpStatusCode.Unauthorized, client.post("/cli") { header(HttpHeaders.Authorization, fixture.bearer) }.status)
        }
    }

    test("Revocation during a positive execution-host lookup fails closed") {
        val fixture = CliAuthFixture(terminalHost = true).apply {
            terminal = true
            onTerminalRead = { assertTrue(registry.revokeByCredentialId(issued.credentialId)) }
        }
        fixture.withAuth {
            assertEquals(HttpStatusCode.Unauthorized, client.post("/cli") { header(HttpHeaders.Authorization, fixture.bearer) }.status)
        }
    }

    test("Expiry during a positive execution-host lookup fails closed at the TTL boundary") {
        val fixture = CliAuthFixture(terminalHost = true).apply {
            terminal = true
            onTerminalRead = { now = issued.expiresAt }
        }
        fixture.withAuth {
            assertEquals(HttpStatusCode.Unauthorized, client.post("/cli") { header(HttpHeaders.Authorization, fixture.bearer) }.status)
        }
    }

    test("Captured AgentCli credential rechecks live host and expiry for long-lived work") {
        val fixture = CliAuthFixture(terminalHost = true).apply { terminal = true }
        val active = checkNotNull(fixture.registry.verify(fixture.issued.plaintextToken))
        assertTrue(fixture.registry.isAuthorized(active, fixture.liveness::isLiveHost))
        fixture.terminal = false
        assertFalse(fixture.registry.isAuthorized(active, fixture.liveness::isLiveHost))
        fixture.terminal = true
        fixture.now = fixture.issued.expiresAt
        fixture.onTerminalRead = { error("Expired credentials must not query host liveness") }
        assertFalse(fixture.registry.isAuthorized(active, fixture.liveness::isLiveHost))
    }

    test("Operator Bearer is typed as an operator and does not consult Agent liveness") {
        val fixture = CliAuthFixture().apply { onTerminalRead = { error("Unexpected Agent host lookup") } }
        fixture.withAuth {
            val response = client.post("/cli") { header(HttpHeaders.Authorization, "Bearer operator") }
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("operator", response.bodyAsText())
        }
    }

    test("Operator Cookie remains valid on the business route but is forbidden on CLI") {
        CliAuthFixture().withAuth {
            suspend fun postWithCookie(path: String) = client.post(path) {
                header(HttpHeaders.Host, "localhost")
                header(HttpHeaders.Origin, "http://localhost")
                header(BusinessCsrfHeader, BackendBusinessProtocol)
                header(HttpHeaders.Cookie, "$CloudSessionCookieName=browser")
            }
            assertEquals(HttpStatusCode.OK, postWithCookie("/business").status)
            assertEquals(HttpStatusCode.Forbidden, postWithCookie("/cli").status)
        }
    }

    test("Environment Agent credentials are forbidden on CLI") {
        CliAuthFixture().withAuth {
            val response = client.post("/cli") { header(HttpHeaders.Authorization, "Bearer environment") }
            assertEquals(HttpStatusCode.Forbidden, response.status)
        }
    }

    test("Absent, invalid, malformed, or duplicate Bearer credentials never fall back to cookies") {
        CliAuthFixture().withAuth {
            assertEquals(HttpStatusCode.Unauthorized, client.post("/cli").status)
            for (headers in listOf(listOf("Bearer invalid"), listOf("Basic x"), listOf("Bearer operator", "Bearer operator"))) {
                val response = client.post("/cli") {
                    headers.forEach { header(HttpHeaders.Authorization, it) }
                    header(HttpHeaders.Cookie, "$CloudSessionCookieName=browser")
                }
                assertEquals(HttpStatusCode.Unauthorized, response.status, headers.toString())
            }
        }
    }

    test("A durable legacy AgentCli row cannot authenticate as an in-memory host credential") {
        val fixture = CliAuthFixture(terminalHost = true).apply { terminal = true }
        fixture.withAuth {
            assertEquals(
                HttpStatusCode.Unauthorized,
                client.post("/cli") { header(HttpHeaders.Authorization, "Bearer legacy") }.status,
            )
        }
    }
}

private class CliAuthFixture(
    terminalHost: Boolean = false,
) {
    val host = if (terminalHost) {
        AgentCliHostKey(
            agentId = AgentId(17),
            invocationId = "invocation",
            environmentId = EnvironmentId("environment"),
            connectionGeneration = null,
            terminalId = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA"),
        )
    } else {
        AgentCliHostKey(AgentId(17), "invocation", EnvironmentId("environment"), ConnectionGeneration(1))
    }
    var now = Instant.parse("2026-12-11T00:00:00Z")
    var agent: AgentCliHostAgent? = AgentCliHostAgent(completed = false, host.environmentId.value)
    var generation: ConnectionGeneration? = ConnectionGeneration(1)
    var turn: TurnState = TurnState.NotActive
    var bridge: AgentCliHostKey? = null
    var terminal = false
    var onBridgeRead: () -> Unit = {}
    var onTerminalRead: () -> Unit = {}

    val registry = AgentCliCredentialRegistry(clock = object : Clock {
        override fun now(): Instant = this@CliAuthFixture.now
    })
    val issued = registry.issue(host, 1.minutes)
    val bearer = "Bearer ${issued.plaintextToken}"

    val liveness = AgentCliHostLiveness(
        readAgent = { assertEquals(host.agentId, it); agent },
        activeGeneration = { assertEquals(host.environmentId, it); generation },
        readTurnState = { assertEquals(host.agentId, it); turn },
        hasLiveBridge = {
            onBridgeRead()
            it == bridge
        },
        hasLiveTerminal = {
            assertEquals(host, it)
            onTerminalRead()
            terminal
        },
    )

    fun withAuth(block: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        val config = CloudBackendServerConfig(insecureHttp = true, publicBaseUrl = "http://localhost")
        val operator = DeviceTokenRecord("operator-id", "Operator", createdAt = now)
        val environment = DeviceTokenRecord("environment-id", "Environment", TokenRole.EnvironmentAgent, host.environmentId, now)
        val legacy = DeviceTokenRecord("legacy-id", "Legacy", TokenRole.AgentCli, host.environmentId, now)
        val auth = CloudBusinessAuthentication(
            config, validateTransportConfig(config), registry,
            resolvePrincipal = { call ->
                call.resolveOptionalSessionPrincipal(
                    registry,
                    verifyDevice = { token ->
                        when (token) {
                            "operator" -> operator
                            "environment" -> environment
                            "legacy" -> legacy
                            else -> null
                        }
                    },
                    verifyBrowser = { id ->
                        if (id == "browser") VerifiedBrowserSession(BrowserAuthMethod.DeviceToken, operator, now + 1.minutes) else null
                    },
                )
            },
            isBrowserActive = { it == "browser" },
            isTokenActive = { it == operator.tokenId },
            isLiveHost = liveness::isLiveHost,
        )
        application {
            installCloudSessionCredentials(config)
            routing {
                post("/cli") {
                    val response = try {
                        val text = when (val identity = auth.authenticateCli(call)) {
                            is CallerIdentity.OperatorBearer -> {
                                assertEquals(BusinessCredentialKey.Device(operator.tokenId), identity.credential.key)
                                "operator"
                            }
                            is CallerIdentity.AgentCli -> {
                                assertEquals(host, identity.host)
                                assertEquals(BusinessCredentialKey.AgentCli(issued.credentialId), identity.credential.key)
                                "agent:${identity.host.agentId.value}:${identity.host.invocationId}"
                            }
                        }
                        HttpStatusCode.OK to text
                    } catch (e: BusinessRejected) {
                        val status = when (e.code) {
                            BusinessErrorCode.UNAUTHENTICATED -> HttpStatusCode.Unauthorized
                            BusinessErrorCode.FORBIDDEN -> HttpStatusCode.Forbidden
                            else -> error("Unexpected authentication error: ${e.code}")
                        }
                        status to e.code.name
                    }
                    call.respond(response.first, response.second)
                }
                post("/business") {
                    val identity = assertIs<CallerIdentity.OperatorCookie>(auth.authenticateCaller(call))
                    assertTrue(identity.credential.verify())
                    call.respond(HttpStatusCode.OK)
                }
            }
        }
        block()
    }
}
