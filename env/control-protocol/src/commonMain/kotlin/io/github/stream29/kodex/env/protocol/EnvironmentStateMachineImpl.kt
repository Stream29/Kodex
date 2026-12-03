package io.github.stream29.kodex.env.protocol

public actual fun createBuiltInLocalEnvironmentDescriptor(
    osPlatform: OsPlatform,
    hostname: String,
): EnvironmentDescriptor {
    val resolvedHostname = hostname.trim().ifEmpty { "localhost" }
    return EnvironmentDescriptor(
        environmentId = BuiltInLocalEnvironmentId,
        displayName = "local ($resolvedHostname)",
        osPlatform = osPlatform,
        hostname = resolvedHostname,
        capabilities = EnvironmentCapabilities(),
        status = EnvironmentStatus.Online,
        connectionGeneration = null,
        lastHeartbeatEpochMillis = null,
    )
}

public actual fun validateAgentHandshake(
    hello: EnvironmentControlFrame.AgentHello,
    token: AuthenticatedTokenContext,
    backendInstanceId: BackendInstanceId,
    isEnvironmentRevoked: Boolean,
): HandshakeErrorCode? {
    if (hello.protocolVersion != EnvironmentControlProtocolVersion) {
        return HandshakeErrorCode.UNSUPPORTED_PROTOCOL
    }
    if (token.revoked) {
        return HandshakeErrorCode.UNAUTHORIZED
    }
    if (token.role != TokenRole.EnvironmentAgent) {
        return HandshakeErrorCode.ROLE_FORBIDDEN
    }
    if (token.boundEnvironmentId != hello.environmentId) {
        return HandshakeErrorCode.ENVIRONMENT_MISMATCH
    }
    if (isEnvironmentRevoked) {
        return HandshakeErrorCode.ENVIRONMENT_REVOKED
    }
    if (hello.expectedBackendInstanceId != null && hello.expectedBackendInstanceId != backendInstanceId) {
        return HandshakeErrorCode.BACKEND_INSTANCE_MISMATCH
    }
    if (hello.displayName.isBlank() || hello.hostname.isBlank()) {
        return HandshakeErrorCode.INVALID_HELLO
    }
    return null
}
