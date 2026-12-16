package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.AgentConnectWebSocketPath
import io.github.stream29.kodex.env.protocol.validateBackendEndpoint

public actual fun clientAgentWebSocketUrl(
    backendUrl: String,
    allowInsecureLoopback: Boolean,
): String = validateBackendEndpoint(backendUrl, allowInsecureLoopback, stripAgentConnectSuffix = true)
    .wsUrl(AgentConnectWebSocketPath)
