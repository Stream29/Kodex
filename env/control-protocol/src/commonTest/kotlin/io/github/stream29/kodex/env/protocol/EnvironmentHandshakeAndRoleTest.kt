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
        capabilities = EnvironmentCapabilities(setOf(EnvironmentCapability.Shell, EnvironmentCapability.Filesystem)),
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
    fun frontendRoleValidationSeparatesFrontendAgentAndAgentCliTokens() {
        val frontendToken = AuthenticatedTokenContext(
            tokenId = "tok-fe",
            role = TokenRole.FrontendClient,
            boundEnvironmentId = null,
        )
        val agentToken = AuthenticatedTokenContext(
            tokenId = "tok-agent",
            role = TokenRole.EnvironmentAgent,
            boundEnvironmentId = envId,
        )
        val agentCliToken = AuthenticatedTokenContext(
            tokenId = "tok-cli",
            role = TokenRole.AgentCli,
            boundEnvironmentId = envId,
        )

        assertTrue(validateFrontendRole(frontendToken, allowAgentSql = false))
        assertTrue(validateFrontendRole(frontendToken, allowAgentSql = true))

        assertFalse(validateFrontendRole(agentToken, allowAgentSql = false))
        assertFalse(validateFrontendRole(agentToken, allowAgentSql = true))

        assertFalse(validateFrontendRole(agentCliToken, allowAgentSql = false))
        assertTrue(validateFrontendRole(agentCliToken, allowAgentSql = true))

        assertFalse(validateFrontendRole(frontendToken.copy(revoked = true), allowAgentSql = false))
        assertFalse(validateFrontendRole(agentCliToken.copy(revoked = true), allowAgentSql = true))
    }
}
