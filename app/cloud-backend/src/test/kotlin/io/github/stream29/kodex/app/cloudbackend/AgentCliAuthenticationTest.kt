@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** Uses the test Redis service, borrowing only the namespace already held by the parent process. */
internal object AgentCliPeerProcess {
    @JvmStatic
    fun main(args: Array<String>) {
        runBlocking {
            val peer = openCloudSharedRedis()
            try {
                peer.withBorrowedRedis { redis ->
                    val b = AgentCliCredentialRegistry(redis, args.single(), "b")
                    val host = CliAuthFixture().host
                    val terminal = CliAuthFixture(terminalHost = true).host
                    val token = System.`in`.bufferedReader().use { checkNotNull(it.readLine()) }
                    assertEquals(host, b.verify(token)?.hostKey)
                    assertTrue(b.hasLiveInvocation(host.agentId, host.invocationId) { it == host })
                    val bToken = b.issue(host)
                    val remote = b.issue(terminal)
                    assertEquals(setOf(bToken.credentialId), b.revokeOwnedEphemeral("b"))
                    assertNull(b.verify(bToken.plaintextToken))
                    assertEquals(terminal, b.verify(remote.plaintextToken)?.hostKey)
                }
            } finally {
                peer.closeAsync()
            }
        }
    }
}

val agentCliAuthenticationTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("Separate JVMs share bearer state and invocation liveness, but shutdown only retires owned processes") {
        withIsolatedRedisNamespaces(prefix = "cli-shared") { redis, ns ->
            val a = AgentCliCredentialRegistry(redis, ns.turnKeyPrefix, "a")
            val host = CliAuthFixture().host
            val terminal = CliAuthFixture(terminalHost = true).host
            val aToken = a.issue(host)
            assertTrue(aToken.plaintextToken.startsWith("kdx_cli_"))
            assertFalse(aToken.toString().contains(aToken.plaintextToken))
            val record = redis.connectStrings().async().hgetall(
                "${ns.turnKeyPrefix.trimEnd(':')}:agent-cli:token:${sha256Hex(aToken.plaintextToken)}",
            ).awaitRedisCancellable()
            assertEquals(aToken.credentialId, record["id"])
            assertFalse(record.toString().contains(aToken.plaintextToken))
            withContext(Dispatchers.IO) {
                val child = ProcessBuilder(
                    File(System.getProperty("java.home"), "bin/java").absolutePath,
                    "-XX:ActiveProcessorCount=2", "-Xmx192m",
                    "-cp", checkNotNull(System.getProperty("kodex.test.backend-classpath")),
                    AgentCliPeerProcess::class.java.name, ns.turnKeyPrefix,
                ).redirectOutput(ProcessBuilder.Redirect.INHERIT).redirectError(ProcessBuilder.Redirect.INHERIT).start()
                try {
                    child.outputStream.bufferedWriter().use { it.write(aToken.plaintextToken) }
                    assertTrue(child.waitFor(30, TimeUnit.SECONDS), "AgentCli peer did not exit")
                    assertEquals(0, child.exitValue())
                } finally {
                    if (child.isAlive) {
                        child.destroyForcibly()
                        check(child.waitFor(5, TimeUnit.SECONDS)) { "AgentCli peer did not terminate" }
                    }
                }
            }
            assertEquals(host, a.verify(aToken.plaintextToken)?.hostKey)
            assertEquals(2, a.activeCount())
            assertTrue(a.hasLiveInvocation(host.agentId, host.invocationId) { it == terminal })
            assertFalse(a.hasLiveInvocation(host.agentId, "other") { error("Wrong invocation") })
            assertFalse(a.hasLiveInvocation(AgentId(18), host.invocationId) { error("Wrong agent") })
            assertEquals(setOf(aToken.credentialId), a.revokeByEnvironment(host.environmentId, host.connectionGeneration))
            assertFalse(a.hasLiveInvocation(host.agentId, host.invocationId) {
                assertEquals(terminal, it)
                assertEquals(1, a.revokeByTerminal(checkNotNull(it.terminalId)).size)
                true
            })
            assertEquals(0, a.activeCount())
        }
    }

    test("Rotation and generation revocation preserve distinct invocations and exact 64-bit generations") {
        withIsolatedRedisNamespaces(prefix = "cli-rotate") { redis, ns ->
            val a = AgentCliCredentialRegistry(redis, ns.turnKeyPrefix, "a")
            val b = AgentCliCredentialRegistry(redis, ns.turnKeyPrefix, "b")
            val revoked = mutableSetOf<String>()
            b.setRevocationListener { revoked.addAll(it) }
            val host = CliAuthFixture().host.copy(connectionGeneration = ConnectionGeneration(Long.MAX_VALUE - 1))
            val first = a.issue(host)
            val other = a.issue(host.copy(invocationId = "other"))
            val newer = a.issue(host.copy(connectionGeneration = ConnectionGeneration(Long.MAX_VALUE)))
            val rotated = b.rotate(host)
            assertEquals(setOf(first.credentialId), revoked)
            assertNull(a.verify(first.plaintextToken))
            assertEquals(host, a.verify(rotated.plaintextToken)?.hostKey)
            assertEquals(
                setOf(other.credentialId, rotated.credentialId),
                a.revokeByEnvironment(host.environmentId, host.connectionGeneration),
            )
            assertNotNull(b.verify(newer.plaintextToken))
            assertEquals(setOf(newer.credentialId), b.revokeByAgent(host.agentId, host.invocationId))
            assertFalse(a.hasLiveInvocation(host.agentId, host.invocationId) { error("Retired invocation") })
        }
    }

    test("Redis turn lease admits a process without a bridge or terminal and release denies the next request") {
        val fixture = CliAuthFixture().apply {
            agent = checkNotNull(agent).copy(acp = false)
            turn = TurnState.Active(TurnLeaseId("turn"))
        }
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
        val fixture = CliAuthFixture().apply {
            bridge = host.copy(invocationId = "other")
            turn = TurnState.Active(TurnLeaseId("other"))
        }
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
            fixture.agent = checkNotNull(fixture.agent).copy(completed = true)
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
        val fixture = CliAuthFixture(terminalHost = true).apply { terminal = true }
        fixture.withRegistry(ttl = 1.seconds) {
            val active = checkNotNull(registry.verify(issued.plaintextToken))
            var checked = false
            onTerminalRead = {
                checked = true
                withTimeout(5.seconds) { while (registry.isActive(issued.credentialId)) delay(25) }
            }
            assertFalse(registry.isAuthorized(active, liveness::isLiveHost))
            assertTrue(checked)
            assertNull(registry.verify(issued.plaintextToken))
            assertFalse(registry.hasLiveInvocation(host.agentId, host.invocationId) { error("Expired invocation") })
            onTerminalRead = { error("Expired credentials must not query host liveness") }
            assertFalse(registry.isAuthorized(active, liveness::isLiveHost))
        }
    }

    test("Captured AgentCli credential rechecks live host for long-lived work") {
        val fixture = CliAuthFixture(terminalHost = true).apply { terminal = true }
        fixture.withRegistry {
            val active = checkNotNull(registry.verify(issued.plaintextToken))
            assertTrue(registry.isAuthorized(active, liveness::isLiveHost))
            terminal = false
            assertFalse(registry.isAuthorized(active, liveness::isLiveHost))
        }
    }

    test("Revoked AgentCli bearer never falls back to device authentication") {
        val fixture = CliAuthFixture().apply { bridge = host }
        fixture.withAuth {
            assertTrue(fixture.registry.revokeByCredentialId(fixture.issued.credentialId))
            assertEquals(HttpStatusCode.Unauthorized, client.post("/cli") { header(HttpHeaders.Authorization, fixture.bearer) }.status)
        }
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
                header(BusinessCsrfHeader, TestBusinessProtocolVersion)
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

    test("A durable legacy AgentCli row cannot authenticate as a live host credential") {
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
    val now = Clock.System.now()
    var agent: AgentCliHostAgent? = AgentCliHostAgent(completed = false, host.environmentId.value, acp = true)
    var generation: ConnectionGeneration? = ConnectionGeneration(1)
    var turn: TurnState = TurnState.NotActive
    var bridge: AgentCliHostKey? = null
    var terminal = false
    var onBridgeRead: () -> Unit = {}
    var onTerminalRead: suspend () -> Unit = {}

    lateinit var registry: AgentCliCredentialRegistry
    lateinit var issued: IssuedAgentCliCredential
    val bearer get() = "Bearer ${issued.plaintextToken}"

    suspend fun withRegistry(ttl: Duration = 1.minutes, block: suspend CliAuthFixture.() -> Unit) {
        withIsolatedRedisNamespaces(prefix = "cli-auth") { redis, ns ->
            registry = AgentCliCredentialRegistry(redis, ns.turnKeyPrefix, "receiver")
            issued = AgentCliCredentialRegistry(redis, ns.turnKeyPrefix, "issuer").issue(host, ttl)
            block()
        }
    }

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

    suspend fun withAuth(block: suspend ApplicationTestBuilder.() -> Unit) = withRegistry { serve(block) }

    private fun serve(block: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        val config = CloudBackendServerConfig(insecureHttp = true, publicBaseUrl = "http://localhost")
        val operator = DeviceTokenRecord("operator-id", "Operator", createdAt = now)
        val environment = DeviceTokenRecord("environment-id", "Environment", TokenRole.EnvironmentAgent, host.environmentId, now)
        val legacy = DeviceTokenRecord("legacy-id", "Legacy", TokenRole.AgentCli, host.environmentId, now)
        val auth = CloudBusinessAuthentication(
            TestBusinessProtocolVersion, config, validateTransportConfig(config), registry,
            resolvePrincipal = { call ->
                call.resolveOptionalSessionPrincipal(
                    registry,
                    verifyDevice = { token ->
                        when (token) {
                            issued.plaintextToken -> operator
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
