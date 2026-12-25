package io.github.stream29.kodex.app.contextsourcesettings

import io.github.stream29.kodex.agentcontext.contract.AgentContextCustomSource
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.app.settings.contract.BuiltInContextSource
import io.github.stream29.kodex.app.settings.contract.SettingsWriteAdmission
import kotlinx.coroutines.flow.StateFlow

/**
 * Typed field ports, invoked synchronously on the owner/UI dispatcher. sources is ordered and
 * read-only. The adapter admits into the SAME application queue as other global edits; it captures
 * arguments immediately, never re-reads child state in a queued closure. Field baselines are checked
 * by existing queue/store rules and unrelated backend fields are merged, never replaced wholesale.
 *
 * operationFailure/reportFailure/dismissFailure bind the existing shared application reporting port
 * and source. No new error flag/store is created. Report/ack are nonthrowing, sanitized, local, and
 * exclude cancellation; eventual successful writes may clear the flag according to host policy.
 */
public interface ContextSourceSettingsDependencies {
    public val sources: StateFlow<AgentContextSourceSettings>
    /** @throws Exception Unexpected queue admission failure. */
    public fun setBuiltInEnabled(
        source: BuiltInContextSource, expected: Boolean, enabled: Boolean,
    ): SettingsWriteAdmission
    /** Add appends or enables the first matching spelling in place, using this frozen list.
     * @throws Exception Unexpected queue admission failure.
     */
    public suspend fun replaceCustomSources(
        expected: List<AgentContextCustomSource>, updated: List<AgentContextCustomSource>,
    )
    /** Match the exact stored path and original value, preserving order and unrelated entries.
     * @throws Exception Unexpected queue admission failure.
     */
    public fun setCustomEnabled(
        original: AgentContextCustomSource, enabled: Boolean,
    ): SettingsWriteAdmission
    /** Match the exact stored path/original; no normalized retargeting.
     * @throws Exception Unexpected queue admission failure.
     */
    public fun removeCustom(original: AgentContextCustomSource): SettingsWriteAdmission
    public fun reportFailure(failure: Throwable): Unit
    public fun dismissFailure(): Unit
}

/** Reference identity of one dialog; forged, replaced, hidden and consumed tokens are ignored. */
public class ContextSourceDialogToken

/**
 * Hidden draws no overlay. Adding renders its VM-owned draft, safe validation/error, autofocus
 * path input and Cancel/Add actions. All callbacks use token identity, never "the latest dialog".
 */
public sealed interface ContextSourceSettingsDialog {
    public data object Hidden : ContextSourceSettingsDialog
    public data class Adding(
        public val token: ContextSourceDialogToken,
        public val draft: String = "",
        public val error: String? = null,
        public val submitting: Boolean = false,
    ) : ContextSourceSettingsDialog
}

/**
 * Render five built-in toggles in enum order with fixed path explanations, then Add and custom
 * rows in persisted order (Enabled/Remove). Empty custom list displays None configured. Failure
 * is a projection of the shared source: generic acknowledgement, rendered here OR at the host.
 * Closed freezes the last sources, hides the dialog and renders nothing; never implies save success.
 */
public data class ContextSourceSettingsState(
    public val sources: AgentContextSourceSettings,
    public val dialog: ContextSourceSettingsDialog = ContextSourceSettingsDialog.Hidden,
    public val closed: Boolean = false,
)

/**
 * Commands are dispatcher-confined. Save submits a frozen list to the application queue. Errors
 * retain their diagnostic; rejection retains Add's draft/error and reports the specific rejection.
 * Cancellation propagates
 * unchanged, never reports failure or automatically retries. No optimistic sources publication.
 * Close is idempotent/nonthrowing: stop child observations, discard draft, reject future commands;
 * owner completion has identical cleanup. Neither cancels/owns admitted application writes.
 * Creation starts only child observation jobs under the supplied owner scope; it creates no
 * stores or write queue and does not look up environment values.
 */
public interface ContextSourceSettingsViewModel : AutoCloseable {
    public val state: StateFlow<ContextSourceSettingsState>
    /** Replace any unaccepted dialog with a fresh identity/empty draft. */
    public fun add(): Unit
    /** Update matching dialog only; clears validation. */
    public fun updateDraft(token: ContextSourceDialogToken, path: String): Unit
    /**
     * Append the trimmed spelling or enable its first match. Only the daemon resolves paths.
     * Rejection keeps the matching draft; a late result cannot close a replacement dialog.
     */
    public fun save(token: ContextSourceDialogToken): Unit
    /** @throws kotlinx.coroutines.CancellationException Queue admission was cancelled. */
    public fun setBuiltInEnabled(source: BuiltInContextSource, enabled: Boolean): Unit
    /** Missing exact stored path is a no-op.
     * @throws kotlinx.coroutines.CancellationException Queue admission was cancelled.
     */
    public fun setCustomEnabled(path: String, enabled: Boolean): Unit
    /** Missing exact stored path is a no-op.
     * @throws kotlinx.coroutines.CancellationException Queue admission was cancelled.
     */
    public fun removeCustom(path: String): Unit
    /** Cancel/Escape only the exact dialog; discard its unaccepted draft. */
    public fun dismiss(token: ContextSourceDialogToken): Unit
    /** Page navigation discards the dialog but keeps observations and shared failure. */
    public fun hidePage(): Unit
    /** Acknowledge the shared failure source, no-op after close. */
    public fun dismissFailure(): Unit
    public override fun close(): Unit
}
