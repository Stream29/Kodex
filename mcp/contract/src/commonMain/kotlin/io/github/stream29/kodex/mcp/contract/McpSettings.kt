@file:kotlin.jvm.JvmName("McpSettingsImplKt")

package io.github.stream29.kodex.mcp.contract

public actual fun invalidatedMcpOAuthServerNames(
    before: Map<String, McpServerConfiguration>,
    after: Map<String, McpServerConfiguration>,
): Set<String> = buildSet {
    for ((name, previous) in before) {
        val previousHttp = previous as? McpServerConfiguration.StreamableHttp ?: continue
        val previousOAuth = previousHttp.oauth ?: continue
        val currentHttp = after[name] as? McpServerConfiguration.StreamableHttp
        val currentOAuth = currentHttp?.oauth
        if (currentHttp == null ||
            currentOAuth == null ||
            currentHttp.url != previousHttp.url ||
            currentOAuth.loginIdentity() != previousOAuth.loginIdentity()
        ) {
            add(name)
        }
    }
}
