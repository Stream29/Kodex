package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.AgentConnectWebSocketPath
import io.github.stream29.kodex.env.protocol.validateRemoteBackendUrl

public actual fun clientAgentWebSocketUrl(
    backendUrl: String,
    allowInsecureLoopback: Boolean,
): String {
    validateRemoteBackendUrl(backendUrl, allowInsecureLoopback)
    val schemeIndex = backendUrl.indexOf("://")
    val scheme = backendUrl.substring(0, schemeIndex).lowercase()
    val wsScheme = when (scheme) {
        "https", "wss" -> "wss"
        "http", "ws" -> "ws"
        else -> throw IllegalArgumentException("Unsupported remote backend URL scheme '$scheme'")
    }
    val remainder = backendUrl.substring(schemeIndex + 3)
    val queryIndex = remainder.indexOfAny(charArrayOf('?', '#'))
    val authorityAndPath = if (queryIndex == -1) remainder else remainder.substring(0, queryIndex)
    val trimmed = authorityAndPath.trimEnd('/')
    val fullPath = if (trimmed.endsWith(AgentConnectWebSocketPath)) {
        trimmed
    } else {
        "$trimmed$AgentConnectWebSocketPath"
    }
    return "$wsScheme://$fullPath"
}
