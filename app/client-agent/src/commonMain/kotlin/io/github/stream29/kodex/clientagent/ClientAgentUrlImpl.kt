package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.AgentConnectWebSocketPath
import io.github.stream29.kodex.env.protocol.parseNormalizedBackendEndpoint
import io.github.stream29.kodex.env.protocol.validateRemoteBackendUrl

public actual fun clientAgentWebSocketUrl(
    backendUrl: String,
    allowInsecureLoopback: Boolean,
): String {
    validateRemoteBackendUrl(backendUrl, allowInsecureLoopback)
    return parseNormalizedBackendEndpoint(
        rawUrl = backendUrl,
        stripAgentConnectSuffix = true,
    ).wsUrl(AgentConnectWebSocketPath)
}
