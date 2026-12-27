package io.github.stream29.kodex.app.mcpsettings

import io.github.stream29.kodex.app.settings.contract.McpServerSettingsState
import io.github.stream29.kodex.app.settings.contract.settingsDiagnostic
import io.github.stream29.kodex.cli.settings.SettingsNavState
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.mcp.contract.McpServerDraft
import io.github.stream29.kodex.mcp.contract.McpTransportKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * A null draft denotes Add. Existing editors bind the original server name, ID and scope.
 * The draft uses Keep markers for HTTP credentials; only the server resolves them.
 */
public interface McpEditHandle {
    public val originalName: String?
    public val initialDraft: McpServerDraft?
    /** Await the configuration write; failures propagate to the editor. */
    public suspend fun save(draft: McpServerDraft): Unit
    /** Idempotent/nonthrowing; does not invalidate a submitted write. */
    public fun release(): Unit
}

/** Binds a scoped server identity before queuing delete/enable. */
public interface McpServerHandle {
    /** Await deletion of the captured configuration. */
    public suspend fun delete(): Unit
    /** Await the update for the captured configuration. */
    public suspend fun setEnabled(enabled: Boolean): Unit
    /** Idempotent/nonthrowing; submitted writes retain their own captured values. */
    public fun release(): Unit
}

/**
 * Adapter-owned OAuth attempt, bound to an exact name and exact RPC attempt ID. Listener,
 * redirect, state/PKCE, callback, ten-minute wait and bounded cleanup remain adapter responsibilities.
 * release stops local waiting and abandons pending state only; accepted backend commit survives.
 * Explicit cancel retains its existing semantics. Both are idempotent/nonthrowing and never
 * affect a newer name-bound attempt.
 */
public interface McpSettingsLogin {
    public val serverName: String
    public val authorizationUrl: String
    /**
     * Complete only after existing protocol completion; do not infer backend Healthy.
     * @throws kotlinx.coroutines.CancellationException Interaction wait was cancelled.
     * @throws Exception Existing protocol failed; credential material must not be exposed.
     */
    public suspend fun awaitCompletion(): Unit
    public fun release(): Unit
    public fun cancel(): Unit
}

/** One destination for a failed write. Inline returns true only after publishing to the original UI. */
public sealed interface McpWriteFailureTarget {
    public class Inline(public val publish: (String) -> Boolean) : McpWriteFailureTarget
    public data object Banner : McpWriteFailureTarget
    public data object Application : McpWriteFailureTarget
}

/**
 * Typed frontend ports, without GlobalRpc/store/BackendSettings/raw credentials. Sanitized server
 * source is not configuration authority. Commands are dispatcher-confined to the component owner.
 * Reporting outside a dialog is nonthrowing and application-local; cancellation is never reported.
 */
public interface McpSettingsDependencies {
    public val servers: StateFlow<List<McpServerSettingsState>>
    /** Stable identity shared by Settings instances able to cancel this client's login attempts. */
    public val loginOwner: Any get() = this
    /**
     * Capture Add (null name) or exact editor target. Missing target returns null.
     * @throws Exception Unexpected capture failure.
     */
    public fun captureEditor(server: McpServerSettingsState?, scope: ResourceScope): McpEditHandle?
    /** @throws Exception Unexpected capture failure; missing target returns null. */
    public fun captureServer(server: McpServerSettingsState, scope: ResourceScope): McpServerHandle?
    /** Optional backend-provided default redirect URI for newly added or previously non-OAuth drafts. */
    public suspend fun defaultOAuthRedirectUri(): String? = null
    /**
     * Start existing protocol for exact name. Null means absent/non-OAuth target. Cancellation
     * before return MUST clean listener/known attempt. No browser is opened inside the adapter.
     * @throws kotlinx.coroutines.CancellationException Preparation was cancelled.
     * @throws Exception Existing protocol preparation failed.
     */
    public suspend fun startLogin(server: McpServerSettingsState, interactionScope: CoroutineScope, scope: ResourceScope): McpSettingsLogin?
    /** Exact existing server only; no implicit create/enable or shared-client ownership.
     * @throws kotlinx.coroutines.CancellationException Command wait was cancelled.
     * @throws Exception Existing backend command failed.
     */
    public suspend fun reconnect(server: McpServerSettingsState, scope: ResourceScope): Unit
    /** Existing logout semantics, not remote revoke or cancellation of a different attempt.
     * @throws kotlinx.coroutines.CancellationException Command wait was cancelled.
     * @throws Exception Existing backend command failed.
     */
    public suspend fun logout(server: McpServerSettingsState, scope: ResourceScope): Unit
    public fun reportFailure(failure: Throwable): Unit
    /**
     * Capture before submitting one write. Report its non-cancellation failure synchronously,
     * without throwing or retaining the inline action. An unavailable target falls back once.
     */
    public fun captureWriteFailure(operation: String): (Throwable, McpWriteFailureTarget) -> Unit =
        { failure, target ->
            if (target !is McpWriteFailureTarget.Inline || !target.publish(failure.settingsDiagnostic(operation))) {
                reportFailure(failure)
            }
        }
}

/** Identity of one dialog; late callbacks are ignored and never target a replacement dialog. */
public class McpDialogToken

/** One HTTP header as entered. Even the name may contain a pasted credential. */
public data class McpHeaderDraft(
    public val name: String = "",
    public val value: String = "",
) {
    override fun toString(): String = "McpHeaderDraft(<redacted>)"
}

/**
 * VM business draft, including temporarily invalid text and transport-specific inactive fields.
 * Header rows retain their positions. Clear both fields to omit a row; a named header with an
 * empty value sets an empty string. Only header names are trimmed. The exact value `<keep>`
 * retains a header or OAuth client secret. An empty client secret removes it.
 * Only writable rows expose commands.
 * Renderer only buffers cursor/undo/widget input and synchronizes every text edit into this value.
 */
public data class McpEditorDraft(
    public val name: String = "",
    public val enabled: Boolean = true,
    public val transport: McpTransportKind = McpTransportKind.StreamableHttp,
    public val httpUrl: String = "",
    public val command: String = "",
    public val headers: List<McpHeaderDraft> = listOf(McpHeaderDraft()),
    public val oauthEnabled: Boolean = false,
    public val oauthClientId: String = "",
    public val oauthClientSecret: String = "",
    public val oauthRedirect: String = "",
    public val oauthAuthorizationEndpoint: String = "",
    public val oauthTokenEndpoint: String = "",
    public val oauthResource: String = "",
    public val oauthScopes: String = "",
    public val stdioEnvironmentId: String? = null,
    public val description: String = "",
) {
    override fun toString(): String = "McpEditorDraft(name=$name, transport=$transport, fields=<redacted>)"
}

/** Primary in-page route axis for `Settings > MCP` (L1 Overview vs L2 Server Detail). */
public sealed interface McpSettingsRoute {
    public data object Overview : McpSettingsRoute
    public data class Detail(
        public val serverName: String,
        public val error: String? = null,
        public val serverId: String? = null,
    ) : McpSettingsRoute
}

/**
 * Renderer: Hidden draws nothing; Editing shows VM text, transport dropdown, stdio environment
 * selector, OAuth checkbox and error; Deleting uses captured row and cancel-first focus.
 * None implies persisted success.
 */
public sealed interface McpSettingsDialog {
    public data object Hidden : McpSettingsDialog
    public data class Editing(
        public val token: McpDialogToken,
        public val originalName: String?,
        public val draft: McpEditorDraft,
        public val error: String? = null,
        public val saving: Boolean = false,
        public val defaultOAuthRedirectUri: String? = null,
    ) : McpSettingsDialog
    public data class Deleting(
        public val token: McpDialogToken,
        public val server: McpServerSettingsState,
        public val error: String? = null,
        public val deleting: Boolean = false,
    ) : McpSettingsDialog
}

/**
 * Ordered runtime rows / None configured and Add.
 * [pendingServers] gates concurrent Edit/Delete/SetEnabled on the same server to avoid stale baseline capture.
 * [reconnectingServers] tracks independent runtime reconnect commands outside the write queue.
 * Closed freezes rows, hides dialog and disables commands; hosts stop rendering it.
 */
public data class McpSettingsState(
    public val servers: List<McpServerSettingsState>,
    public val canWrite: Boolean = false,
    public val route: McpSettingsRoute = McpSettingsRoute.Overview,
    public val returnFocusServerName: String? = null,
    public val pendingServers: Set<String> = emptySet(),
    public val reconnectingServers: Set<String> = emptySet(),
    public val dialog: McpSettingsDialog = McpSettingsDialog.Hidden,
    public val closed: Boolean = false,
    /** Invalidates only transient manual authorization projections, not persistent settings. */
    public val authorizationRevision: Long = 0,
)

/**
 * Component-local, single-consumer effect. A Settings-lifetime handler (not just the MCP page)
 * opens the URL once. The handler is retained with the exact Settings owner across a temporary
 * Login popup and return; removing a renderer composition alone does not close the operation.
 * A failed launcher may display this active attempt's URL for manual opening. Cancellation
 * releases only this effect's captured operation. URL is ephemeral, never logged, persisted
 * or broadcast globally. Opening is not protocol completion.
 */
public sealed interface McpSettingsEffect {
    public class OpenAuthorizationUrl(
        public val serverName: String,
        public val url: String,
        public val cancel: () -> Unit,
        public val isActive: () -> Boolean,
        public val onLaunchFailed: (diagnostic: String) -> Unit,
    ) : McpSettingsEffect {
        override fun toString(): String = "OpenAuthorizationUrl(serverName=$serverName, url=<redacted>)"
    }
}

/**
 * Complete MCP interaction owner. Commands run on owner dispatcher and reject post-close/late
 * tokens. Only the original live dialog may display a write failure; failures without a live
 * destination go to the application. Cancellation is not a failure.
 * Synchronous cancellation propagates; asynchronous cancellation terminates work without failure.
 * Hide clears dialogs and drafts. Context changes also release pending OAuth. Close stops observations and
 * short-lived login/read/command waits; login disposal uses release, not explicit cancel.
 * Disposal/cancellation of a local wait does not revoke admitted application writes or accepted
 * backend exchange/persistence, and never closes shared clients. Explicit cancel remains separate.
 * No automatic read/retry/login/reconnect is performed.
 * Creation receives dependency ports and an explicit owner scope; it creates no backend or
 * service locator and does not take ownership of shared clients.
 */
public interface McpSettingsViewModel : AutoCloseable {
    public fun setContext(nav: SettingsNavState, user: UserContext?)
    public fun bindingTargets(environments: List<EnvironmentDescriptor>): List<EnvironmentDescriptor>
    public val state: StateFlow<McpSettingsState>
    public val effects: Flow<McpSettingsEffect>
    /** Current exact owner's transient manual URLs, never settings or persistent data. */
    public fun manualAuthorizations(): List<McpManualAuthorization>
    /** Capture Add immediately, releasing any previous unaccepted editor.
     * @throws kotlinx.coroutines.CancellationException Dependency capture was cancelled.
     */
    public fun add(): Unit
    /** Navigate to L2 in-page detail for latest sanitized exact-name target. */
    public fun openDetail(serverName: String): Unit
    /** Navigate from L2 in-page detail back to L1 overview, restoring originating row focus. */
    public fun navigateToOverview(): Unit
    /** Layered Esc handler: closes active modal -> navigates back to Overview -> false. */
    public fun handleEscape(): Boolean
    /** Clear inline error banner on L2 detail. */
    public fun dismissDetailError(): Unit
    /** Capture exact server baseline before opening editor; gated by [McpSettingsState.pendingServers].
     * @throws kotlinx.coroutines.CancellationException Dependency capture was cancelled.
     */
    public fun edit(selected: McpServerSettingsState): Unit
    /** Capture server identity when requesting delete; gated by [McpSettingsState.pendingServers].
     * @throws kotlinx.coroutines.CancellationException Dependency capture was cancelled.
     */
    public fun requestDelete(selected: McpServerSettingsState): Unit
    /**
     * Applies [update] synchronously to this token's latest VM-owned draft and clears validation.
     * A late/noneditor token is ignored without invoking [update]. The pure, non-reentrant
     * update runs once and must not capture a prior whole draft, perform I/O or call commands.
     * Update only the intended fields, retaining inactive transport/OAuth fields and other edits.
     *
     * @throws Exception when [update] fails; the draft and validation remain unchanged.
     */
    public fun updateDraft(token: McpDialogToken, update: (McpEditorDraft) -> McpEditorDraft): Unit
    /** Validate the draft and require a stdio target in the latest [environments] inventory.
     * Offline targets are valid; revoked or missing targets cannot be saved. Invalid or
     * failed writes retain the draft. Only a successful write closes the matching dialog.
     * The Settings host supplies its current environment observation; HTTP does not use it.
     */
    public fun save(token: McpDialogToken, environments: List<EnvironmentDescriptor> = emptyList()): Unit
    /** Await deletion of the captured configuration. */
    public fun confirmDelete(token: McpDialogToken): Unit
    /** Capture server identity at click and await persistence update; gated by pendingServers. */
    public fun setEnabled(selected: McpServerSettingsState, enabled: Boolean): Unit
    /** Independent runtime reconnect command outside the write queue. */
    public fun reconnect(selected: McpServerSettingsState): Unit
    public fun logout(serverName: String): Unit
    /** One component-owned preparation/wait per exact name; duplicates ignored until cleanup. */
    public fun login(serverName: String): Unit
    /** Cancel the application's live interaction for the exact server target only. */
    public fun cancelLogin(serverName: String): Unit
    /** Discard only a matching active dialog and release unaccepted edits. */
    public fun dismiss(token: McpDialogToken): Unit
    /** Page leave cleanup; ongoing component-owned OAuth and admitted writes are unchanged. */
    public fun hidePage(): Unit
    /** Idempotently release local observations/interactions, never application queue/shared clients. */
    public override fun close(): Unit
}

/** A live, redacted interaction handle, not a persisted credential or a backend result. */
public class McpManualAuthorization(
    public val serverName: String,
    public val url: String,
    public val isActive: () -> Boolean,
    public val cancel: () -> Unit,
    public val launchDiagnostic: String? = null,
) {
    override fun toString(): String = "McpManualAuthorization(serverName=$serverName, url=<redacted>)"
}
