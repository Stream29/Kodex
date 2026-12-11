package io.github.stream29.kodex.app.settings.contract

import io.github.stream29.kodex.app.applicationpreferences.ApplicationPreferencesViewModel
import io.github.stream29.kodex.app.contextsourcesettings.ContextSourceSettingsViewModel
import io.github.stream29.kodex.app.environmentsettings.EnvironmentSettingsViewModel
import io.github.stream29.kodex.app.hooksettings.HookSettingsViewModel
import io.github.stream29.kodex.app.mcpsettings.McpSettingsViewModel
import io.github.stream29.kodex.app.providerssettings.ProvidersSettingsViewModel
import io.github.stream29.kodex.app.sessiontitlesettings.SessionTitleSettingsViewModel
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/** Host overlay intent, not an OAuth URL or credential secret. */
public sealed interface GlobalSettingsEffect {
    /** The host creates the Login child for [target]. */
    public data class OpenLogin(
        public val target: OpenAiOAuthTarget = OpenAiOAuthTarget.CreateNew(),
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
    /** Global context roots, custom-source drafts and exact add-dialog interaction. */
    public val contextSourceSettings: ContextSourceSettingsViewModel
    /** Automatic-title configuration, not the generator or Session rename operation. */
    public val sessionTitleSettings: SessionTitleSettingsViewModel
    /** Runtime sidebar widths and persisted paired input keys, not sidebar navigation. */
    public val applicationPreferences: ApplicationPreferencesViewModel
    /** Unified Cloud Providers (OAuth & Codex API), ACP clients, per-provider catalogs/usage, and tool routing. */
    public val providersSettings: ProvidersSettingsViewModel
    /** MCP management dialogs/drafts; shared backend clients are not child-owned. */
    public val mcpSettings: McpSettingsViewModel
    /** Local notification configuration; does not execute Hook commands. */
    public val hookSettings: HookSettingsViewModel
    public val frontendErrorHooks: HookSettingsViewModel
    /** Execution environment inventory and non-local revocation commands. */
    public val environmentSettings: EnvironmentSettingsViewModel

    /**
     * Single Settings-host consumer for buffered overlay intents; never broadcasts credentials
     * or URLs. The host creates Login on intent and retains the Settings owner behind it.
     */
    public val effects: Flow<GlobalSettingsEffect>
    /** Shared application failure authority; render once and retain across popup reopening. */
    public val operationFailure: StateFlow<SettingsOperationFailure?>
    /** Acknowledge the shared flag without rolling back commands or closing a child. */
    public fun dismissOperationFailure(): Unit

    override fun close(): Unit
}
