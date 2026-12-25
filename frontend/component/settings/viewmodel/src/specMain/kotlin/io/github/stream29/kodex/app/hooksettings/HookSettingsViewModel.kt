package io.github.stream29.kodex.app.hooksettings

import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.rpc.models.NotificationHook
import io.github.stream29.kodex.rpc.models.NotificationHookType
import kotlinx.coroutines.flow.StateFlow

/**
 * Bound capability captured at editor opening. [original] is null for Add, otherwise the EXACT
 * original Hook, not a later same-name value. save preserves replacement position; Add appends.
 * A stale original or duplicate name leaves settings unchanged, never silently rebases.
 * Release is idempotent and does not invalidate a write already submitted.
 */
public interface HookEditHandle {
    public val original: NotificationHook?
    /** Await the settings write; failures propagate to the editor. */
    public suspend fun save(updated: NotificationHook): Unit
    public fun release(): Unit
}

/**
 * Typed frontend ports; no full settings, store, executor or private application queue escapes.
 * hooks preserves persisted order.
 * All methods run on the owner/UI dispatcher. No method executes the configured shell command.
 */
public interface HookSettingsDependencies {
    public val supportedTypes: Set<NotificationHookType> get() = NotificationHookType.entries.toSet()
    public val hooks: StateFlow<List<NotificationHook>>
    public val environments: StateFlow<List<EnvironmentDescriptor>>
    /**
     * Null name captures an Add capability; a missing exact named target returns null.
     * @throws Exception Unexpected capture failure.
     */
    public fun captureEditor(name: String?): HookEditHandle?
    /**
     * Await deletion of [original]; never delete a newer same-name entry.
     * Closing the component does not revoke a submitted write.
     */
    public suspend fun delete(original: NotificationHook): Unit
    /** Nonthrowing application-local reporting for failures outside a dialog. */
    public fun reportFailure(failure: Throwable): Unit
}

/** Identity token for one open interaction. Forged/late tokens are ignored, never retargeted. */
public class HookDialogToken

/** Business editor text is allowed to be invalid until Save; renderer buffers are not authority. */
public data class HookEditorDraft(
    public val name: String = "",
    public val command: String = "",
    public val types: Set<NotificationHookType> = NotificationHookType.entries.toSet(),
    public val environmentId: String = "",
)

/**
 * Renderer branches: Hidden draws no dialog; Details displays the latest named value and its
 * configured command; Editing draws the draft and [Editing.error].
 * Deleting draws a cancel-first confirmation of its captured original. Every callback carries
 * the token. There is exactly one active dialog, independent of the application's global popup.
 */
public sealed interface HookSettingsDialog {
    public data object Hidden : HookSettingsDialog
    public data class Details(
        public val token: HookDialogToken,
        public val hook: NotificationHook,
        public val error: String? = null,
    ) : HookSettingsDialog
    public data class Editing(
        public val token: HookDialogToken,
        public val originalName: String?,
        public val draft: HookEditorDraft,
        public val error: String? = null,
        public val saving: Boolean = false,
    ) : HookSettingsDialog
    public data class Deleting(
        public val token: HookDialogToken,
        public val original: NotificationHook,
        public val error: String? = null,
        public val deleting: Boolean = false,
    ) : HookSettingsDialog
}

/**
 * Render ordered name/type rows and Add; empty hooks renders "None configured".
 * Closed freezes the final list, hides the dialog and disables actions.
 */
public data class HookSettingsState(
    public val hooks: List<NotificationHook>,
    public val dialog: HookSettingsDialog = HookSettingsDialog.Hidden,
    public val closed: Boolean = false,
    public val supportedTypes: Set<NotificationHookType> = NotificationHookType.entries.toSet(),
    public val environments: List<EnvironmentDescriptor> = emptyList(),
)

/**
 * Complete Hook list/detail/editor/delete owner, dispatcher-confined to the supplied owner scope.
 * Writes await completion in the owner scope and keep failures in the matching dialog.
 * Cancellation is never reported as failure. Closing stops local observation and waits,
 * not submitted application writes or shared stores.
 */
public interface HookSettingsViewModel : AutoCloseable {
    public val state: StateFlow<HookSettingsState>
    /** Capture Add immediately; replaced unaccepted handles are released.
     * @throws kotlinx.coroutines.CancellationException Dependency capture was cancelled.
     */
    public fun add(): Unit
    /** Show latest exact-name detail; missing name is a no-op. */
    public fun details(name: String): Unit
    /** From exact Details token, capture editor baseline before accepting any input.
     * @throws kotlinx.coroutines.CancellationException Dependency capture was cancelled.
     */
    public fun edit(token: HookDialogToken): Unit
    /** From exact Details token, capture original for delete confirmation. */
    public fun requestDelete(token: HookDialogToken): Unit
    /**
     * Applies [update] synchronously to this token's latest VM-owned draft and clears validation.
     * A late/noneditor token is ignored without invoking [update]. The pure, non-reentrant
     * update is invoked once; it must not capture a prior whole draft, perform I/O or call commands.
     * Consequently multiple field callbacks before recomposition preserve each other's edits.
     *
     * @throws Exception when [update] fails; the draft and validation remain unchanged.
     */
    public fun updateDraft(token: HookDialogToken, update: (HookEditorDraft) -> HookEditorDraft): Unit
    /**
     * Trim name only (baseline renderer behavior); preserve command. Validate nonblank name,
     * command and nonempty supported types. Validation or write failure retains the draft;
     * only a successful write closes the current dialog.
     */
    public fun save(token: HookDialogToken): Unit
    /** Await deletion of the captured original, never a newer same-name entry. */
    public fun confirmDelete(token: HookDialogToken): Unit
    /** Dismiss only the matching active token, discarding unaccepted drafts. */
    public fun dismiss(token: HookDialogToken): Unit
    /** Settings page switch: discard the dialog and its handle. */
    public fun hidePage(): Unit
    public override fun close(): Unit
}
