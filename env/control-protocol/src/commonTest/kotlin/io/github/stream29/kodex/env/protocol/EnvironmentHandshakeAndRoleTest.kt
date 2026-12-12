package io.github.stream29.kodex.env.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EnvironmentHandshakeAndRoleTest {

    private val backendId = BackendInstanceId("backend-primary-01")
    private val envId = EnvironmentId("env-macbook-pro")

    private fun sampleHello(
        protocolVersion: Int = EnvironmentControlProtocolVersion,
        expectedBackendInstanceId: BackendInstanceId? = backendId,
        environmentId: EnvironmentId = envId,
        displayName: String = "MacBook Pro",
        hostname: String = "macbook.local",
    ): EnvironmentControlFrame.AgentHello = EnvironmentControlFrame.AgentHello(
        protocolVersion = protocolVersion,
        expectedBackendInstanceId = expectedBackendInstanceId,
        environmentId = environmentId,
        displayName = displayName,
        osPlatform = OsPlatform.Macos,
        hostname = hostname,
        capabilities = EnvironmentCapabilities(),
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

    @Test
    fun validAgentHandshakeIsAdmittedWithMatchingOrNullExpectedBackendId() {
        assertNull(
            validateAgentHandshake(
                hello = sampleHello(expectedBackendInstanceId = backendId),
                token = sampleAgentToken(),
                backendInstanceId = backendId,
                isEnvironmentRevoked = false,
            ),
        )
        assertNull(
            validateAgentHandshake(
                hello = sampleHello(expectedBackendInstanceId = null),
                token = sampleAgentToken(),
                backendInstanceId = backendId,
                isEnvironmentRevoked = false,
            ),
        )
    }

    @Test
    fun agentHandshakeRejectsAllUnauthorizedAndMismatchedCases() {
        assertEquals(
            HandshakeErrorCode.UNSUPPORTED_PROTOCOL,
            validateAgentHandshake(
                hello = sampleHello(protocolVersion = EnvironmentControlProtocolVersion + 1),
                token = sampleAgentToken(),
                backendInstanceId = backendId,
                isEnvironmentRevoked = false,
            ),
        )
        assertEquals(
            HandshakeErrorCode.UNSUPPORTED_PROTOCOL,
            validateAgentHandshake(
                hello = sampleHello(protocolVersion = EnvironmentControlProtocolVersion - 1),
                token = sampleAgentToken(),
                backendInstanceId = backendId,
                isEnvironmentRevoked = false,
            ),
        )
        assertEquals(
            HandshakeErrorCode.UNAUTHORIZED,
            validateAgentHandshake(
                hello = sampleHello(),
                token = sampleAgentToken(revoked = true),
                backendInstanceId = backendId,
                isEnvironmentRevoked = false,
            ),
        )
        assertEquals(
            HandshakeErrorCode.ROLE_FORBIDDEN,
            validateAgentHandshake(
                hello = sampleHello(),
                token = sampleAgentToken(role = TokenRole.FrontendClient, boundEnvironmentId = null),
                backendInstanceId = backendId,
                isEnvironmentRevoked = false,
            ),
        )
        assertEquals(
            HandshakeErrorCode.ROLE_FORBIDDEN,
            validateAgentHandshake(
                hello = sampleHello(),
                token = sampleAgentToken(role = TokenRole.AgentCli),
                backendInstanceId = backendId,
                isEnvironmentRevoked = false,
            ),
        )
        assertEquals(
            HandshakeErrorCode.ENVIRONMENT_MISMATCH,
            validateAgentHandshake(
                hello = sampleHello(environmentId = EnvironmentId("env-other")),
                token = sampleAgentToken(boundEnvironmentId = envId),
                backendInstanceId = backendId,
                isEnvironmentRevoked = false,
            ),
        )
        assertEquals(
            HandshakeErrorCode.ENVIRONMENT_MISMATCH,
            validateAgentHandshake(
                hello = sampleHello(),
                token = sampleAgentToken(boundEnvironmentId = null),
                backendInstanceId = backendId,
                isEnvironmentRevoked = false,
            ),
        )
        assertEquals(
            HandshakeErrorCode.ENVIRONMENT_REVOKED,
            validateAgentHandshake(
                hello = sampleHello(),
                token = sampleAgentToken(),
                backendInstanceId = backendId,
                isEnvironmentRevoked = true,
            ),
        )
        assertEquals(
            HandshakeErrorCode.BACKEND_INSTANCE_MISMATCH,
            validateAgentHandshake(
                hello = sampleHello(expectedBackendInstanceId = BackendInstanceId("backend-other")),
                token = sampleAgentToken(),
                backendInstanceId = backendId,
                isEnvironmentRevoked = false,
            ),
        )
        assertEquals(
            HandshakeErrorCode.INVALID_HELLO,
            validateAgentHandshake(
                hello = sampleHello(displayName = "   "),
                token = sampleAgentToken(),
                backendInstanceId = backendId,
                isEnvironmentRevoked = false,
            ),
        )
        assertEquals(
            HandshakeErrorCode.INVALID_HELLO,
            validateAgentHandshake(
                hello = sampleHello(hostname = ""),
                token = sampleAgentToken(),
                backendInstanceId = backendId,
                isEnvironmentRevoked = false,
            ),
        )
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
