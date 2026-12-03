package io.github.stream29.kodex.env.protocol

public actual fun daemonRegistrationCommand(backendUrl: String?): String {
    val endpoint = backendUrl?.takeIf { it.isNotBlank() }?.let { candidate ->
        runCatching {
            validateRemoteBackendUrl(candidate, allowInsecureLoopback = true)
            parseNormalizedBackendEndpoint(candidate)
        }.getOrNull()
    }
    // Only interpolate public URLs that cannot introduce shell quoting or expansions.
    val argument = endpoint?.httpBaseUrl?.takeIf { it.matches(Regex("[A-Za-z0-9:/._~\\[\\]-]+")) }?.let { "\"$it\"" }
        ?: "<url>"
    val loopbackOption = if (endpoint?.isSecure == false && argument != "<url>") " --allow-insecure-local" else ""
    return "kodex daemon register --backend-url $argument --env-id my-workstation$loopbackOption"
}
