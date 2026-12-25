package io.github.stream29.kodex.app.settings.contract

import io.github.stream29.kodex.frontend.component.agent.contract.AgentViewModel
import io.github.stream29.kodex.frontend.component.session.contract.AgentTabViewModel
import kotlinx.coroutines.flow.StateFlow

/**
 * Stable Settings navigation destinations; render every entry in this order.
 *
 * General renders application preferences; Environments renders execution environments;
 * ContextSources renders built-in/custom sources;
 * Providers renders cloud providers (ChatGPT OAuth and Codex API), ACP clients, and tool routing;
 * Access renders backend credentials; Mcp and Hooks render their lists;
 * CurrentSession renders the captured Session's polymorphic settings (`Responses` | `Acp`) or unavailable state;
 * NewSession renders defaults plus the independent automatic-title configuration.
 */
public enum class SettingsPage {
    General,
    Environments,
    ContextSources,
    Providers,
    Access,
    Mcp,
    Hooks,
    CurrentSession,
    NewSession,
}

/**
 * Root owner for one Settings popup.
 *
 * Child handles are stable for this ViewModel's lifetime. The Session child remains
 * bound to the target captured when the popup opened, never to a later selected tab.
 */
public interface SettingsViewModel : AutoCloseable {
    /**
     * Stable flow of the current destination.
     *
     * If the factory requested [SettingsPage.CurrentSession] while [SessionSettingsViewModel.state]
     * does not expose the current-session page, the initial selection is normalized to
     * [SettingsPage.General]. If the captured target later becomes non-configurable or expires while
     * [SettingsPage.CurrentSession] is selected, selection falls back through [selectPage].
     */
    public val selectedPage: StateFlow<SettingsPage>
    /** Stable global composition; children and failure authority are consumed directly. */
    public val global: GlobalSettingsViewModel
    /** Stable editor for the exact opening target, or unavailable when no target was captured. */
    public val session: SessionSettingsViewModel
    /** Stable shared new-session defaults editor, independent of local composer/cwd drafts. */
    public val newSession: NewSessionSettingsViewModel
    /** Backend access editor when available in the host; never falls back to a different backend. */
    public val access: AccessSettingsViewModel? get() = null

    /**
     * Switches navigation once; same-page, hidden-[SettingsPage.CurrentSession], and closed-owner
     * requests are no-ops.
     *
     * Before publishing the new page, calls only the leaving page's hide operation:
     * CurrentSession -> session, Mcp -> MCP, Hooks -> Hooks, ContextSources -> context sources,
     * Providers -> providers, Access -> access. Then publishes [page] and activates Providers or Access.
     */
    public fun selectPage(page: SettingsPage): Unit

    /**
     * Mark closed before disposing children, then call Access, global, Session, defaults in that order.
     * Nested finally blocks attempt remaining disposal even if an earlier child throws.
     */
    override fun close(): Unit
}

/** Exact inputs for one independently owned Settings popup child; neither value is retargeted. */
public data class SettingsViewModelArguments(
    /** Captured tab; null means no target, never a lookup of the latest tab. */
    public val target: AgentTabViewModel?,
    /** Initial render destination. */
    public val initialPage: SettingsPage,
    /** Exact Agent settings owner for an Agent-page popup; absent for Session management and global settings. */
    public val agent: AgentViewModel? = null,
    public val isAgentPageCurrent: () -> Boolean = { true },
)

/** Creates one Settings hierarchy bound to the captured nullable persisted target. */
public fun interface SettingsViewModelFactory {
    public fun create(arguments: SettingsViewModelArguments): SettingsViewModel
}
