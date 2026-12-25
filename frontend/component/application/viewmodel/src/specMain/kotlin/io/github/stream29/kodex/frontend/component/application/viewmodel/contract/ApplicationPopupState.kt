package io.github.stream29.kodex.frontend.component.application.viewmodel.contract

import io.github.stream29.kodex.app.workingdirectory.contract.WorkingDirectoryViewModel
import io.github.stream29.kodex.frontend.component.session.contract.AgentTabViewModel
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
    public sealed interface Open : ApplicationPopupState {
        public val owner: AgentTabViewModel?
    }

    /** Captured persisted tab or no target; null never rebinds to later selection. */
    public class Settings(
        public val target: AgentTabViewModel?,
        public val viewModel: SettingsViewModel,
        override val owner: AgentTabViewModel? = target,
    ) : Open

    /** Render the Rename child's draft and confirmation for its captured target. */
    public class RenameSession(
        public val viewModel: SessionRenameViewModel,
        override val owner: AgentTabViewModel? = null,
    ) : Open

    /** Render the Delete child for its captured persisted index. */
    public class DeleteSession(
        public val viewModel: SessionDeleteViewModel,
        override val owner: AgentTabViewModel? = null,
    ) : Open

    /** Render Login instead of Settings; dismissal restores the same Settings child. */
    public class Login(
        public val viewModel: OpenAiLoginViewModel,
        public val returnTo: Settings,
    ) : Open {
        override val owner: AgentTabViewModel? get() = returnTo.owner
    }

    /** Render the directory picker child bound to the captured owner. */
    public class WorkingDirectory(
        public val viewModel: WorkingDirectoryViewModel,
        override val owner: AgentTabViewModel? = null,
    ) : Open
}
