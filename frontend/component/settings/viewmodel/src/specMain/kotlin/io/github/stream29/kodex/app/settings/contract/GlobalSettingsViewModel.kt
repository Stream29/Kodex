package io.github.stream29.kodex.app.settings.contract

import io.github.stream29.kodex.app.applicationpreferences.ApplicationPreferencesViewModel
import io.github.stream29.kodex.app.environmentsettings.EnvironmentSettingsViewModel
import io.github.stream29.kodex.app.mcpsettings.McpSettingsViewModel
import io.github.stream29.kodex.app.providerssettings.ProvidersSettingsViewModel
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/** Identifies a resource eligible for ownership transfer between user private and tenant shared scopes. */
public sealed interface SettingsTransferTarget {
    public data class Provider(public val providerId: String) : SettingsTransferTarget
    public data class Environment(public val environmentId: EnvironmentId) : SettingsTransferTarget
    public data class McpServer(public val serverName: String) : SettingsTransferTarget
    public data class AcpClient(public val clientId: String) : SettingsTransferTarget
}

/** Host overlay intent, not an OAuth URL or credential secret. */
public sealed interface GlobalSettingsEffect {
    /** The host creates the Login child for [target]. */
    public data class OpenLogin(
        public val target: OpenAiOAuthTarget,
        public val scope: ResourceScope,
    ) : GlobalSettingsEffect
}

/**
 * Composition owner for Settings' stable global children.
 *
 * Each child owns its state and commands according to its component spec. This parent does not
 * mirror those states, expose mutable stores, or forward a second set of editing/reset commands.
 * Backend observations, frontend persistence and accepted application writes are host-owned;
 * disposing the popup is not backend shutdown or cancellation of an accepted settings write.
 */
public interface GlobalSettingsViewModel : AutoCloseable {
    /** Client-local sidebar widths, not sidebar navigation. */
    public val applicationPreferences: ApplicationPreferencesViewModel
    /** Provider and ACP inventories, catalogs and usage. */
    public val providersSettings: ProvidersSettingsViewModel
    /** MCP management dialogs/drafts; shared backend clients are not child-owned. */
    public val mcpSettings: McpSettingsViewModel
    /** Execution environment inventory and non-local revocation commands. */
    public val environmentSettings: EnvironmentSettingsViewModel

    /**
     * Single Settings-host consumer for buffered overlay intents; never broadcasts credentials
     * or URLs. The host creates Login on intent and retains the Settings owner behind it.
     */
    public val effects: Flow<GlobalSettingsEffect>
    /** The current Settings page's single non-dialog operation failure. */
    public val operationFailure: StateFlow<SettingsOperationFailure?>
    /** Acknowledge the shared flag without rolling back commands or closing a child. */
    public fun dismissOperationFailure(): Unit

    /** Transfers a resource between the caller's private scope and tenant shared scope. */
    public suspend fun transferResourceScope(
        target: SettingsTransferTarget,
        targetScope: ResourceScope,
    ): ResourceOwner

    override fun close(): Unit
}
