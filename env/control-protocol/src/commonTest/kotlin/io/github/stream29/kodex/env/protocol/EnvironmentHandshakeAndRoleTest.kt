package io.github.stream29.kodex.env.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class EnvironmentHandshakeAndRoleTest {

    private val backendId = BackendInstanceId("backend-primary-01")
    private val envId = EnvironmentId("env-macbook-pro")
    private val version = "0.17.0"

    private fun sampleHello(
        protocolVersion: String = version,
        expectedBackendInstanceId: BackendInstanceId? = backendId,
        environmentId: EnvironmentId = envId,
        displayName: String = "MacBook Pro",
        hostname: String = "macbook.local",
        kodexHome: String = "/Users/operator/.kodex",
    ): EnvironmentControlFrame.AgentHello = EnvironmentControlFrame.AgentHello(
        protocolVersion = protocolVersion,
        expectedBackendInstanceId = expectedBackendInstanceId,
        environmentId = environmentId,
        displayName = displayName,
        osPlatform = OsPlatform.Macos,
        hostname = hostname,
        capabilities = EnvironmentCapabilities(),
        kodexHome = kodexHome,
    )

    private fun sampleAgentToken(
        role: TokenRole = TokenRole.EnvironmentAgent,
        boundEnvironmentId: EnvironmentId? = envId,
        revoked: Boolean = false,
    ): AuthenticatedTokenContext = AuthenticatedTokenContext(
        tokenId = "tok-01",
        role = role,
        boundEnvironmentId = boundEnvironmentId,
        revoked = revoked,
    )

    private fun validate(
        hello: EnvironmentControlFrame.AgentHello = sampleHello(),
        token: AuthenticatedTokenContext = sampleAgentToken(),
        isEnvironmentRevoked: Boolean = false,
        expectedProtocolVersion: String = version,
    ): HandshakeErrorCode? =
        validateAgentHandshake(hello, token, backendId, isEnvironmentRevoked, expectedProtocolVersion)

    @Test
    fun validAgentHandshakeIsAdmittedWithMatchingOrNullExpectedBackendId() {
        assertNull(validate())
        assertNull(validate(hello = sampleHello(expectedBackendInstanceId = null)))
        assertNull(validate(hello = sampleHello(protocolVersion = "0.18.0"), expectedProtocolVersion = "0.18.0"))
    }

    @Test
    fun agentHandshakeRejectsAllUnauthorizedAndMismatchedCases() {
        assertEquals(
            HandshakeErrorCode.UNSUPPORTED_PROTOCOL,
            validate(hello = sampleHello(protocolVersion = "0.18.0")),
        )
        assertEquals(
            HandshakeErrorCode.UNSUPPORTED_PROTOCOL,
            validate(hello = sampleHello(protocolVersion = "5")),
        )
        assertEquals(
            HandshakeErrorCode.UNAUTHORIZED,
            validate(token = sampleAgentToken(revoked = true)),
        )
        assertEquals(
            HandshakeErrorCode.ROLE_FORBIDDEN,
            validate(token = sampleAgentToken(role = TokenRole.FrontendClient, boundEnvironmentId = null)),
        )
        assertEquals(
            HandshakeErrorCode.ROLE_FORBIDDEN,
            validate(token = sampleAgentToken(role = TokenRole.AgentCli)),
        )
        assertEquals(
            HandshakeErrorCode.ENVIRONMENT_MISMATCH,
            validate(hello = sampleHello(environmentId = EnvironmentId("env-other"))),
        )
        assertEquals(
            HandshakeErrorCode.ENVIRONMENT_MISMATCH,
            validate(token = sampleAgentToken(boundEnvironmentId = null)),
        )
        assertEquals(
            HandshakeErrorCode.ENVIRONMENT_REVOKED,
            validate(isEnvironmentRevoked = true),
        )
        assertEquals(
            HandshakeErrorCode.BACKEND_INSTANCE_MISMATCH,
            validate(hello = sampleHello(expectedBackendInstanceId = BackendInstanceId("backend-other"))),
        )
        assertEquals(
            HandshakeErrorCode.INVALID_HELLO,
            validate(hello = sampleHello(displayName = "   ")),
        )
        assertEquals(
            HandshakeErrorCode.INVALID_HELLO,
            validate(hello = sampleHello(hostname = "")),
        )
        for (path in listOf(" ", "/home/\u0000bad")) {
            assertEquals(HandshakeErrorCode.INVALID_HELLO, validate(hello = sampleHello(kodexHome = path)))
        }
    }

    @Test
    fun normalizedBackendEndpointAndUpgradeClassifierHandlePrefixesAndStatuses() {
        val publicEndpoint = parseNormalizedBackendEndpoint("HTTPS://Example.COM:443/kodex/")
        val agentEndpoint = parseNormalizedBackendEndpoint(
            "wss://example.com/kodex/agent/v1/connect",
            stripAgentConnectSuffix = true,
        )
        assertEquals(publicEndpoint, agentEndpoint)
        assertEquals("https://example.com", publicEndpoint.origin)
        assertEquals("/kodex", publicEndpoint.basePath)
        assertEquals("https://example.com/kodex", publicEndpoint.httpBaseUrl)
        assertEquals("wss://example.com/kodex/rpc/v1", publicEndpoint.wsUrl("/rpc/v1"))

        assertEquals(HttpUpgradeRejection.Unauthorized, classifyHttpUpgradeStatus(401))
        assertEquals(HttpUpgradeRejection.Forbidden, classifyHttpUpgradeStatus(403))
        assertEquals(HttpUpgradeRejection.UpgradeRequired, classifyHttpUpgradeStatus(426))
        assertEquals(null, classifyHttpUpgradeStatus(503))

        assertEquals(
            HttpUpgradeRejection.UpgradeRequired,
            classifyHttpUpgradeFailure(IllegalStateException("Handshake failed: received 426 Upgrade Required")),
        )
        assertEquals(
            HttpUpgradeRejection.Unauthorized,
            classifyHttpUpgradeFailure(RuntimeException("outer", IllegalStateException("HTTP status 401"))),
        )
    }
}
