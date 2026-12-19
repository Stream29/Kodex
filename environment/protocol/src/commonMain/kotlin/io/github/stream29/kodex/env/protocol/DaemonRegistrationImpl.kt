package io.github.stream29.kodex.env.protocol

public actual fun daemonRegistrationCommand(backendUrl: String?): String {
    val base = backendUrl?.let { runCatching { validateBackendEndpoint(it).httpBaseUrl }.getOrNull() }
        ?.takeIf { it.matches(Regex("[A-Za-z0-9:/._~\\[\\]-]+")) } ?: "<backend-url>"
    return "curl -fsS \"$base/connect.sh\" | sh -s -- --token '<enrollment-token>'"
}
