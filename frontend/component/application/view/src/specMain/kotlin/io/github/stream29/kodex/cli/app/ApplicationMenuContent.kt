package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.frontend.component.agent.contract.AgentViewModel
import io.github.stream29.kodex.app.history.contract.item.HistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.HistoryMessageEvent
import io.github.stream29.kodex.app.history.contract.HistoryStreamingItem
import io.github.stream29.kodex.app.session.contract.AgentTabRole
import io.github.stream29.kodex.frontend.component.session.contract.AgentTabViewModel
import io.github.stream29.kodex.app.sessiontabbar.contract.SessionTabMenuPlacement
import kotlin.time.Instant

/** View-owned origin, not a storage/RPC target or ViewModel field. */
public interface ApplicationHistoryMenuPlacement

/** Each instance is a fresh opening bound to the actual rendered child and storage boundary. */
public class ApplicationHistoryMenuOpening(
    public val tab: AgentTabViewModel,
    public val agent: AgentViewModel,
    public val generation: Long,
    public val storageIndex: Long,
    public val item: HistoryItemViewModel,
    public val placement: ApplicationHistoryMenuPlacement,
    public val displayOption: ApplicationHistoryDisplayOption? = null,
)

/** A frontend-only display action; its callback must admit the exact current opening. */
public class ApplicationHistoryDisplayOption(public val label: String, public val onToggle: () -> Unit)

/** Exact transient stream and placement; no stored-history edit target is implied. */
public class ApplicationStreamingHistoryMenuOpening(
    public val tab: AgentTabViewModel,
    public val agent: AgentViewModel,
    public val generation: Long,
    public val item: HistoryStreamingItem.Output,
    public val placement: ApplicationHistoryMenuPlacement,
)

/** Immutable frame projection; callbacks already retain their exact target. */
public sealed interface ApplicationMenuEntry {
    public val key: String
    public data class Information(override val key: String, public val lines: List<String>) : ApplicationMenuEntry
    public data class Action(
        override val key: String, public val label: String, public val enabled: Boolean = true,
        public val destructive: Boolean = false,
        public val onClick: () -> Unit,
    ) : ApplicationMenuEntry
}

/**
 * Menu DSL, focus, origin liveness and modal geometry; no command or optional-field authority.
 * Leaf callbacks admit and dismiss their exact opening before starting work, not after an automatic close.
 * Disabled actions are visible but cannot receive focus or be invoked.
 */
public interface ApplicationMenuRenderer {
    public fun isTabPlaced(placement: SessionTabMenuPlacement): Boolean
    public fun isHistoryPlaced(placement: ApplicationHistoryMenuPlacement): Boolean
    @Composable public fun Tab(
        placement: SessionTabMenuPlacement, entries: List<ApplicationMenuEntry>, onDismiss: () -> Unit,
    )
    @Composable public fun History(
        placement: ApplicationHistoryMenuPlacement, entries: List<ApplicationMenuEntry>, onDismiss: () -> Unit,
    )
    /** Destructive confirmation with initial focus on Cancel. */
    @Composable public fun RevertConfirmation(
        title: String, paragraphs: List<String>, cancelLabel: String, confirmLabel: String,
        onCancel: () -> Unit, onConfirm: (resume: Boolean) -> Unit,
    )
}

public expect fun applicationTabMenuEntries(
    agentId: AgentId,
    title: String,
    role: AgentTabRole,
    openReady: Boolean,
    completion: AgentStateValue.Completed?,
    createdAt: String?,
    updatedAt: String?,
    deleteEnabled: Boolean,
    onCopyText: ((text: String) -> Unit)?,
    onRename: () -> Unit,
    onClose: () -> Unit,
    onResume: () -> Unit,
    onDelete: () -> Unit,
    sessionLifecycle: SessionLifecycle? = null,
    onSetArchived: (Boolean) -> Unit = {},
    onArchiveAndClose: () -> Unit = {},
    statusLabels: List<String> = emptyList(),
    resumeEnabled: Boolean = false,
    closeOthersEnabled: Boolean = false,
    closeCompletedEnabled: Boolean = false,
    onCloseOthers: () -> Unit = {},
    onCloseCompleted: () -> Unit = {},
    onCloseAll: () -> Unit = {},
): List<ApplicationMenuEntry>

public expect fun applicationHistoryMenuEntries(
    messageIndex: Long?, timestamp: String?, onRevert: () -> Unit, onFork: (() -> Unit)?,
    onRevertAndEdit: (() -> Unit)?,
): List<ApplicationMenuEntry>

/** One optional formatted read per opening; late cancelled work cannot publish into a new opening. */
@Composable
public expect fun rememberApplicationMenuTimestamp(request: Any, read: suspend () -> Instant?): String?

@Composable
public expect fun ApplicationTabMenuContent(
    opening: ApplicationTabMenuTarget?,
    targetIsOpen: Boolean,
    renderer: ApplicationMenuRenderer,
    onDismiss: (ApplicationTabMenuTarget) -> Unit,
    onClose: (ApplicationTabMenuTarget) -> Unit,
    onResume: (ApplicationTabMenuTarget) -> Unit,
    onRename: (ApplicationTabMenuTarget) -> Unit,
    onDelete: (ApplicationTabMenuTarget) -> Unit,
    deleteEnabled: Boolean,
    onCopyText: ((ApplicationTabMenuTarget, text: String) -> Unit)? = null,
    onSetArchived: (ApplicationTabMenuTarget, Boolean) -> Unit = { _, _ -> },
    onArchiveAndClose: (ApplicationTabMenuTarget) -> Unit = {},
    closeOthersEnabled: Boolean = false,
    closeCompletedEnabled: Boolean = false,
    onCloseOthers: (ApplicationTabMenuTarget) -> Unit = {},
    onCloseCompleted: (ApplicationTabMenuTarget) -> Unit = {},
    onCloseAll: (ApplicationTabMenuTarget) -> Unit = {},
): Unit

@Composable
public expect fun ApplicationHistoryMenuContent(
    opening: ApplicationHistoryMenuOpening?,
    selectedTab: AgentTabViewModel?,
    selectedAgent: AgentViewModel?,
    renderer: ApplicationMenuRenderer,
    onDismiss: (ApplicationHistoryMenuOpening) -> Unit,
    onRevert: (ApplicationHistoryMenuOpening) -> Unit,
    onRevertAndEdit: (ApplicationHistoryMenuOpening, String) -> Unit,
    onFork: (ApplicationHistoryMenuOpening) -> Unit,
): Unit

/** Existing confirmation admission/disposal; accepted work remains owned by the Agent. */
@Composable
public expect fun AgentHistoryRevertContent(agent: AgentViewModel?, renderer: ApplicationMenuRenderer): Unit

/** Only original entirely textual User content can round-trip, retaining whitespace and newlines. */
public expect fun HistoryMessageEvent?.revertAndEditText(): String?

/**
 * Waits for the captured owner's revert to take effect before refilling its draft.
 * Never replaces a newer draft, automatically submits, or retries.
 */
public expect suspend fun revertAndEdit(agent: AgentViewModel, storageIndex: Long, generation: Long, text: String): Unit
