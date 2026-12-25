package io.github.stream29.kodex.mcp.contract

/** Known rejections from the existing MCP manager command, not decisions from a stale UI view. */
public class McpOperationRejected internal constructor(
    public val reason: Reason,
) : Exception() {
    public enum class Reason { MissingServer, DisabledServer, ClientUnavailable, OAuthBusy }

    public companion object {
        public fun clientUnavailable(): McpOperationRejected = McpOperationRejected(Reason.ClientUnavailable)
        public fun oauthBusy(): McpOperationRejected = McpOperationRejected(Reason.OAuthBusy)
    }
}
