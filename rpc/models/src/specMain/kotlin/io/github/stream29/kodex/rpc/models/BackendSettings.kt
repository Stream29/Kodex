package io.github.stream29.kodex.rpc.models

import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.app.settings.contract.ToolRoutingSettings
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import io.github.stream29.kodex.mcp.contract.McpSettings
import kotlinx.serialization.Serializable

/**
 * Unified cloud settings model for `cloud_settings.backend_json` and the GlobalRpc settings projection.
 *
 * The complete value crosses RPC, including credentials embedded in MCP configurations.
 * This is not a sanitized projection. Business notification Hooks ([hooks]) and frontend
 * local-error Hooks ([frontendErrorHooks]) are kept as independent lists with independent
 * hook-name uniqueness checks.
 * Nested values reuse their existing domain types.
 *
 * @property toolRouting Global routing for cloud tools (`webSearchProviderId`, `imageProviderId`).
 * @property contextSources Request-context sources resolved in the backend environment.
 * @property newSession Shared defaults for new Sessions, not a frontend draft or an existing
 * Session's versioned settings.
 * @property sessionTitle Backend automatic-title request controls, not title display preferences.
 * @property mcpServers Backend MCP configurations, including their embedded credentials.
 * @property hooks Ordered backend notification Hooks with distinct names; empty disables Hooks.
 * @property newLineKey Cross-client input preference; the matching submit key is derived from it.
 * @property frontendErrorHooks Ordered frontend local-error Hooks with distinct names; empty disables Hooks.
 */
@Serializable
public data class BackendSettings(
    public val toolRouting: ToolRoutingSettings = ToolRoutingSettings(),
    public val contextSources: AgentContextSourceSettings,
    public val newSession: KodexNewSessionSettings,
    public val sessionTitle: SessionTitleSettings,
    public override val mcpServers: Map<String, McpServerConfiguration>,
    public val hooks: List<NotificationHook> = emptyList(),
    public val newLineKey: NewLineKey = NewLineKey.ShiftEnter,
    public val frontendErrorHooks: List<NotificationHook> = emptyList(),
) : McpSettings {
    init {
        require(hooks.map { it.name }.distinct().size == hooks.size) { "Backend Hook names must be unique." }
        require(frontendErrorHooks.map { it.name }.distinct().size == frontendErrorHooks.size) {
            "Frontend error Hook names must be unique."
        }
    }
}
