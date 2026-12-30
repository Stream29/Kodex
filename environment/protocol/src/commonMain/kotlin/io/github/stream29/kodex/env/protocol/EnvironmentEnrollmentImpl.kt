package io.github.stream29.kodex.env.protocol

public actual fun selectDaemonRunTarget(
    saved: DaemonLaunchTarget.Run?,
    explicitEnvironmentId: String?,
    explicitBackendInstanceId: String?,
    agentBackendUrl: String?,
    agentEnvironmentId: String?,
    allowInsecureLoopback: Boolean,
): DaemonLaunchTarget.Run {
    val base = saved?.takeIf { explicitEnvironmentId == null || it.environmentId.value == explicitEnvironmentId }
    val httpBaseUrl = base?.httpBaseUrl ?: daemonHttpBaseUrl(
        requireNotNull(agentBackendUrl?.trim()?.takeIf(String::isNotEmpty)) {
            "Missing KODEX_AGENT_BACKEND_URL or matching daemon configuration."
        },
        allowInsecureLoopback,
    )
    val environmentId = explicitEnvironmentId ?: base?.environmentId?.value
        ?: requireNotNull(agentEnvironmentId?.trim()?.takeIf(String::isNotEmpty)) {
            "Missing --env-id, KODEX_AGENT_ENV_ID or matching daemon configuration."
        }
    return DaemonLaunchTarget.Run(
        httpBaseUrl,
        EnvironmentId(environmentId),
        explicitBackendInstanceId?.let(::BackendInstanceId) ?: base?.expectedBackendInstanceId,
    )
}

public actual fun selectDaemonEnrollTarget(
    backendUrl: String,
    allowInsecureLoopback: Boolean,
): DaemonLaunchTarget.Enroll {
    val base = daemonHttpBaseUrl(backendUrl, allowInsecureLoopback)
    require(!base.endsWith(AgentConnectWebSocketPath)) {
        "Cannot enroll: rereading the saved backend URL would remove another connection suffix."
    }
    return DaemonLaunchTarget.Enroll(base)
}

private fun daemonHttpBaseUrl(raw: String, allowInsecureLoopback: Boolean): String = try {
    validateBackendEndpoint(raw, allowInsecureLoopback, stripAgentConnectSuffix = true).httpBaseUrl
} catch (_: IllegalArgumentException) {
    throw IllegalArgumentException("Invalid daemon backend URL. Use HTTPS or WSS, or explicitly allow local loopback.")
}
