package io.github.stream29.kodex.app.application.contract

import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.app.workingdirectory.contract.WorkingDirectoryViewModel
import io.github.stream29.kodex.app.session.contract.PersistedSessionViewModel
import io.github.stream29.kodex.app.session.contract.AgentTabViewModel
import io.github.stream29.kodex.app.settings.contract.SettingsViewModel
import io.github.stream29.kodex.app.settings.contract.OpenAiLoginViewModel
import io.github.stream29.kodex.app.sessionrename.contract.SessionRenameViewModel
import io.github.stream29.kodex.app.sessiondelete.contract.SessionDeleteViewModel

/**
 * The one application-level popup surface.
 *
 * Each open variant is a distinct popup instance with reference identity and a
 * directly renderable child ViewModel. A new instance must be created for every
 * opening, including reopening the same kind of popup. Exact-handle checks use
 * referential identity rather than structural equality.
 *
 * Render only the current variant and consume its child state directly. Keep
 * anchor, geometry and focus in the renderer, and pass this exact open handle
 * to dismiss. The root must not add another child-close policy. Existing component
 * contracts still govern transient presentation disposal: Rename, Delete, Login and
 * Working Directory content close their short-lived child on unmount. Application
 * replacement, dismissal, target closure and shutdown also release children idempotently.
 * Login retains its Settings return handle while hiding that page.
 */
public sealed interface ApplicationPopupState {
    /** No application overlay; render the selected Session surface normally. */
    public data object Closed : ApplicationPopupState

    /** Exact open handle accepted by [ApplicationViewModel.dismissPopup]. */
    public sealed interface Open : ApplicationPopupState

    /** Captured persisted tab or no target; null never rebinds to later selection. */
    public class Settings(
        public val target: PersistedSessionViewModel?,
        public val viewModel: SettingsViewModel,
        public val owner: AgentTabViewModel? = target,
    ) : Open

    /** Render the Rename child's draft and confirmation for its captured target. */
    public class RenameSession(
        public val viewModel: RenameSessionPopupViewModel,
    ) : Open

    /** Render the Delete child for its captured persisted index. */
    public class DeleteSession(
        public val viewModel: SessionDeleteViewModel,
    ) : Open

    /** Deletes Kodex's ACP record and history, not files on the remote device. */
    public class DeleteAcpSession(public val viewModel: AcpSessionDeleteViewModel) : Open

    /** Render Login instead of Settings; dismissal restores the same Settings child. */
    public class Login(
        public val viewModel: OpenAiLoginViewModel,
        public val returnTo: Settings,
    ) : Open

    /** Render the directory picker child bound to the captured owner. */
    public class WorkingDirectory(
        public val viewModel: WorkingDirectoryViewModel,
    ) : Open
}

/** Application ownership adapter; interaction behavior is defined by [SessionRenameViewModel]. */
public interface RenameSessionPopupViewModel : SessionRenameViewModel {
    /** Optional exact tab owner; directory Rename need not open or select a tab. */
    public val target: PersistedSessionViewModel?
}

/** A deletion confirmation bound to one exact ACP tab opening. */
public interface AcpSessionDeleteViewModel : AutoCloseable {
    public val sessionId: AcpSessionId
    public val name: String?
    public val isActive: Boolean

    /** Returns false if deletion is rejected or the record no longer exists. Failures propagate. */
    public suspend fun delete(): Boolean
    override fun close()
}
