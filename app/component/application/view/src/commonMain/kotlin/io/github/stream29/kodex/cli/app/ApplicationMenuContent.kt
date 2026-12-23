package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.app.ui.LocalAgentSummaryReader
import io.github.stream29.kodex.app.ui.formatCopiedId
import io.github.stream29.kodex.app.ui.formatCopiedIdToast
import io.github.stream29.kodex.app.sessioncatalog.contract.role
import io.github.stream29.kodex.app.sessioncatalog.contract.displayTitle
import io.github.stream29.kodex.app.sessioncatalog.contract.isIdleForDeletion
import androidx.compose.runtime.*
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.app.agent.contract.AgentHistoryActionState
import io.github.stream29.kodex.app.agent.contract.AgentLifecycleState
import io.github.stream29.kodex.app.agent.contract.AgentViewModel
import io.github.stream29.kodex.app.agent.contract.ComposerLifecycle
import io.github.stream29.kodex.app.agent.contract.ComposerSubmissionState
import io.github.stream29.kodex.app.history.contract.item.HistoryMessageEvent
import io.github.stream29.kodex.app.history.contract.item.MessageHistoryItemViewModel
import io.github.stream29.kodex.app.session.contract.AgentTabRole
import io.github.stream29.kodex.app.session.contract.AgentTabViewModel
import io.github.stream29.kodex.app.session.contract.PersistedSessionLifecycleState
import io.github.stream29.kodex.cli.agent.isCancelling
import io.github.stream29.kodex.cli.components.formatPopupTimestamp
import io.github.stream29.kodex.app.agent.contract.editableHistoryText
import io.github.stream29.kodex.rpc.models.AgentStateValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.datetime.TimeZone
import kotlin.coroutines.coroutineContext
import kotlin.time.Instant

public actual fun applicationTabMenuEntries(
    agentId: AgentId,
    title: String,
    role: AgentTabRole,
    openReady: Boolean,
    completion: AgentStateValue.Completed?,
    createdAt: String?,
    updatedAt: String?,
    deleteEnabled: Boolean,
    onCopyText: ((text: String, toast: String) -> Unit)?,
    onRename: () -> Unit,
    onClose: () -> Unit,
    onResume: () -> Unit,
    onDelete: () -> Unit,
    sessionLifecycle: SessionLifecycle?,
    onSetArchived: (Boolean) -> Unit,
    onArchiveAndClose: () -> Unit,
    statusLabels: List<String>,
    running: Boolean,
    closeOthersEnabled: Boolean,
    closeToRightEnabled: Boolean,
    onCloseOthers: () -> Unit,
    onCloseToRight: () -> Unit,
    onCloseAll: () -> Unit,
): List<ApplicationMenuEntry> = buildList {
    val kind = when (role) {
        AgentTabRole.Resolving -> "Tab"
        AgentTabRole.Root -> "Session"
        is AgentTabRole.Subagent -> "Agent"
    }
    add(ApplicationMenuEntry.Information("tab-information", buildList {
        add(title)
        add("$kind #${agentId.value}")
        val status = buildList {
            when (role) {
                AgentTabRole.Resolving -> add("Resolving")
                AgentTabRole.Root -> when (sessionLifecycle) {
                    SessionLifecycle.Active -> add("Active")
                    SessionLifecycle.Scheduled -> add("Scheduled")
                    is SessionLifecycle.Archived -> add("Archived")
                    null -> Unit
                }
                is AgentTabRole.Subagent -> if (completion == null) add("Open")
            }
            when (completion) {
                AgentStateValue.Completed.Success -> add("Completed")
                is AgentStateValue.Completed.Failure -> add("Failed")
                null -> Unit
            }
            statusLabels.forEach { token -> if (token.isNotBlank() && token !in this) add(token) }
        }
        if (status.isNotEmpty()) add("Status: ${status.joinToString(", ")}")
        if (openReady && role != AgentTabRole.Resolving) {
            createdAt?.let { add("Created at: $it") }
            updatedAt?.let { add("Updated at: $it") }
        }
    }))
    add(ApplicationMenuEntry.Action("copy-id", "Copy ${kind.lowercase()} ID", enabled = onCopyText != null) {
        val text = formatCopiedId(agentId, role)
        onCopyText?.invoke(text, formatCopiedIdToast(text))
    })
    if (role == AgentTabRole.Root && openReady) add(ApplicationMenuEntry.Action("rename", "Rename", onClick = onRename))
    add(ApplicationMenuEntry.Action("close", "Close tab", onClick = onClose))
    add(ApplicationMenuEntry.Action("close-others", "Close other tabs", enabled = closeOthersEnabled) {
        if (closeOthersEnabled) onCloseOthers()
    })
    add(ApplicationMenuEntry.Action("close-right", "Close tabs to the right", enabled = closeToRightEnabled) {
        if (closeToRightEnabled) onCloseToRight()
    })
    add(ApplicationMenuEntry.Action("close-all", "Close all tabs", onClick = onCloseAll))
    if (!openReady || role == AgentTabRole.Resolving) return@buildList
    if (role == AgentTabRole.Root) {
        when (sessionLifecycle) {
            SessionLifecycle.Active -> {
                add(ApplicationMenuEntry.Action("archive", "Archive") { onSetArchived(true) })
                add(ApplicationMenuEntry.Action("archive-and-close", "Archive and close", onClick = onArchiveAndClose))
            }
            is SessionLifecycle.Archived -> {
                add(ApplicationMenuEntry.Action("unarchive", "Unarchive") { onSetArchived(false) })
            }
            SessionLifecycle.Scheduled, null -> Unit
        }
        add(ApplicationMenuEntry.Action("delete", "Delete", enabled = deleteEnabled, destructive = true) {
            if (deleteEnabled) onDelete()
        })
    } else if (completion != null) {
        add(ApplicationMenuEntry.Action("resume", "Resume", enabled = !running, onClick = onResume))
    }
}

public actual fun applicationHistoryMenuEntries(
    messageIndex: Long?, timestamp: String?, onRevert: () -> Unit, onFork: (() -> Unit)?,
    onRevertAndEdit: (() -> Unit)?,
): List<ApplicationMenuEntry> = buildList {
    if (messageIndex != null) add(ApplicationMenuEntry.Information("history-index-information", buildList {
        add("Index: $messageIndex")
        timestamp?.let { add("Timestamp: $it") }
    }))
    add(ApplicationMenuEntry.Action("revert-to-here", "Revert to here", onClick = onRevert))
    onFork?.let { add(ApplicationMenuEntry.Action("fork-from-here", "Fork from here", onClick = it)) }
    onRevertAndEdit?.let { add(ApplicationMenuEntry.Action("revert-and-edit", "Revert and edit", onClick = it)) }
}

@Composable
public actual fun rememberApplicationMenuTimestamp(request: Any, read: suspend () -> Instant?): String? {
    var value by remember(request) { mutableStateOf<String?>(null) }
    LaunchedEffect(request) {
        val loaded = try { read()?.let { formatPopupTimestamp(it, TimeZone.currentSystemDefault()) } }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Throwable) { null }
        coroutineContext.ensureActive()
        value = loaded
    }
    return value
}

@Composable
public actual fun ApplicationTabMenuContent(
    opening: ApplicationTabMenuTarget?,
    targetIsOpen: Boolean,
    renderer: ApplicationMenuRenderer,
    onDismiss: (ApplicationTabMenuTarget) -> Unit,
    onClose: (ApplicationTabMenuTarget) -> Unit,
    onResume: (ApplicationTabMenuTarget) -> Unit,
    onRename: (ApplicationTabMenuTarget) -> Unit,
    onDelete: (ApplicationTabMenuTarget) -> Unit,
    deleteEnabled: Boolean,
    onCopyText: ((ApplicationTabMenuTarget, text: String, toast: String) -> Unit)?,
    onSetArchived: (ApplicationTabMenuTarget, Boolean) -> Unit,
    onArchiveAndClose: (ApplicationTabMenuTarget) -> Unit,
    closeOthersEnabled: Boolean,
    closeToRightEnabled: Boolean,
    onCloseOthers: (ApplicationTabMenuTarget) -> Unit,
    onCloseToRight: (ApplicationTabMenuTarget) -> Unit,
    onCloseAll: (ApplicationTabMenuTarget) -> Unit,
): Unit {
    val current = opening ?: return
    val reader = LocalAgentSummaryReader.current
    val summary = reader.readSummary(current.target.agentId)
    val role = summary?.role ?: AgentTabRole.Resolving
    val running = summary?.running == true
    val displayRunning = summary?.displayRunning == true
    val lifecycle = current.target.lifecycle.collectAsState().value
    val binding = current.target.agent.collectAsState().value
    // Loading and failed tabs can still be copied/closed, without admitting binding-dependent actions.
    val openedOn = remember(current) { binding }
    val openedLifecycle = remember(current) { lifecycle }
    val openReady = lifecycle == PersistedSessionLifecycleState.Open && binding != null
    val valid = targetIsOpen && renderer.isTabPlaced(current.placement) &&
        if (openedOn != null) openReady && binding === openedOn else lifecycle == openedLifecycle && binding == null
    LaunchedEffect(current, valid) { if (!valid) onDismiss(current) }
    if (!valid) return
    fun liveSummary() = reader.readSummary(current.target.agentId)
    fun isCurrent() = renderer.isTabPlaced(current.placement) && (liveSummary()?.role ?: AgentTabRole.Resolving) == role &&
        if (openedOn != null) {
            current.target.lifecycle.value == PersistedSessionLifecycleState.Open && current.target.agent.value === openedOn
        } else {
            current.target.lifecycle.value == openedLifecycle && current.target.agent.value == null
        }
    val isRoot = role == AgentTabRole.Root
    val name = summary?.displayTitle() ?: "Agent #${current.target.agentId}"
    val sessionLifecycle = if (isRoot) summary?.lifecycle?.value else null
    val completion = summary?.durablePosition?.completion
    val turnState = binding?.turnState?.collectAsState()?.value
    val statusLabels = tabMenuStatusLabels(summary, turnState, displayRunning, completion)
    val canRead = openReady && role != AgentTabRole.Resolving
    val created = if (canRead) rememberApplicationMenuTimestamp(current) { current.target.readCreatedAt() } else null
    val updated = if (canRead) rememberApplicationMenuTimestamp(current) { current.target.readUpdatedAt() } else null
    val entries = applicationTabMenuEntries(
        agentId = current.target.agentId,
        title = name,
        role = role,
        openReady = openReady,
        completion = completion,
        createdAt = created,
        updatedAt = updated,
        deleteEnabled = deleteEnabled && summary.isIdleForDeletion,
        onCopyText = onCopyText?.let { copy -> { text, toast -> if (isCurrent()) copy(current, text, toast) } },
        onRename = { if (isCurrent() && isRoot) onRename(current) },
        onClose = { if (isCurrent()) onClose(current) },
        onResume = {
            if (isCurrent() && role is AgentTabRole.Subagent &&
                liveSummary()?.durablePosition?.completion != null && liveSummary()?.running == false
            ) {
                onResume(current)
            }
        },
        onDelete = { if (isCurrent() && isRoot && liveSummary().isIdleForDeletion) onDelete(current) },
        sessionLifecycle = sessionLifecycle,
        onSetArchived = { archived ->
            val live = liveSummary()?.lifecycle?.value
            if (isCurrent() && isRoot &&
                ((archived && live == SessionLifecycle.Active) || (!archived && live?.isArchived == true))
            ) {
                onSetArchived(current, archived)
            }
        },
        onArchiveAndClose = {
            if (isCurrent() && isRoot && liveSummary()?.lifecycle?.value == SessionLifecycle.Active) {
                onArchiveAndClose(current)
            }
        },
        statusLabels = statusLabels,
        running = running,
        closeOthersEnabled = closeOthersEnabled,
        closeToRightEnabled = closeToRightEnabled,
        onCloseOthers = { if (isCurrent()) onCloseOthers(current) },
        onCloseToRight = { if (isCurrent()) onCloseToRight(current) },
        onCloseAll = { if (isCurrent()) onCloseAll(current) },
    )
    key(current) { renderer.Tab(current.placement, entries) { onDismiss(current) } }
}

@Composable
public actual fun ApplicationHistoryMenuContent(
    opening: ApplicationHistoryMenuOpening?,
    selectedTab: AgentTabViewModel?,
    selectedAgent: AgentViewModel?,
    renderer: ApplicationMenuRenderer,
    onDismiss: (ApplicationHistoryMenuOpening) -> Unit,
    onRevert: (ApplicationHistoryMenuOpening) -> Unit,
    onRevertAndEdit: (ApplicationHistoryMenuOpening, String) -> Unit,
    onFork: (ApplicationHistoryMenuOpening) -> Unit,
) {
    val current = opening ?: return
    val window = current.agent.history.historyItems.collectAsState().value
    val message = current.item as? MessageHistoryItemViewModel
    val display = current.displayOption.takeIf {
        message?.message is HistoryMessageEvent.Assistant
    }
    val canEdit = current.agent.collectCanEditBoundHistory()
    val targetMatches = current.tab === selectedTab && current.agent === selectedAgent &&
        (canEdit || display != null) && window.size > 0 && current.generation == window.generation &&
        current.agent.history.contains(current.generation, current.storageIndex)
    val placed = renderer.isHistoryPlaced(current.placement)
    LaunchedEffect(current, targetMatches, placed) { if (!targetMatches || !placed) onDismiss(current) }
    if (!targetMatches || !placed) return
    val text = message?.message.revertAndEditText()?.takeIf { current.storageIndex > 1 }
    val timestamp = if (canEdit) rememberApplicationMenuTimestamp(current) { message?.readTimestamp() } else null
    val entries = buildList {
        if (canEdit) {
            addAll(applicationHistoryMenuEntries(
                message?.index, timestamp, { onRevert(current) },
                { onFork(current) },
                text?.let { value -> { onRevertAndEdit(current, value) } },
            ))
        } else if (message != null) {
            add(ApplicationMenuEntry.Information("history-index-information", buildList {
                add("Index: ${message.index}")
                timestamp?.let { add("Timestamp: $it") }
            }))
        }
        display?.let { add(ApplicationMenuEntry.Action("history-display-mode", it.label, onClick = it.onToggle)) }
    }
    key(current) { renderer.History(current.placement, entries) { onDismiss(current) } }
}

internal fun tabMenuStatusLabels(
    summary: io.github.stream29.kodex.app.sessioncatalog.contract.AgentSummary?,
    turnState: io.github.stream29.kodex.agentturn.contract.TurnState?,
    displayRunning: Boolean,
    completion: AgentStateValue.Completed?,
): List<String> = buildList {
    when {
        turnState?.isCancelling() == true -> add("Cancelling")
        displayRunning -> add("Running")
    }
    if (summary?.hasPendingAsk == true) add("Awaiting reply")
    when {
        summary?.awaitingEvent == true -> add("Awaiting event")
        summary?.durablePosition is AgentStateValue.ToolPending -> if (summary.running != true) add("Pending tools")
        summary?.hasError == true && completion == null -> add("Error")
    }
}

@Composable
public actual fun AgentHistoryRevertContent(agent: AgentViewModel?, renderer: ApplicationMenuRenderer) {
    if (agent == null) return
    val action = agent.historyAction.collectAsState().value
    val confirm = action as? AgentHistoryActionState.ConfirmRevert ?: return
    val window = agent.history.historyItems.collectAsState().value
    val matches = agent.collectCanEditBoundHistory() && confirm.expectedGeneration == window.generation
    val ownerKey = ConfirmationKey(agent, confirm.requestId)
    LaunchedEffect(ownerKey, matches) { if (!matches) agent.dismissHistoryRevert(confirm.requestId) }
    if (!matches) return
    var mounted by remember(ownerKey) { mutableStateOf(false) }
    DisposableEffect(ownerKey) {
        mounted = true
        onDispose {
            mounted = false
            agent.dismissHistoryRevert(confirm.requestId)
        }
    }
    key(ownerKey) {
        renderer.RevertConfirmation(
            "Revert history to here?",
            listOf(
                "Keep the selected entry and rewind conversation history and continuation state to that point.",
                "This cannot be undone. Filesystem and terminal side effects are not rolled back.",
            ),
            "Cancel", "Revert",
            onCancel = { agent.dismissHistoryRevert(confirm.requestId) },
            onConfirm = { resume ->
                try {
                    if (mounted && agent.historyAction.value === confirm && agent.canEditBoundHistory() &&
                        agent.history.historyItems.value.generation == confirm.expectedGeneration
                    ) agent.confirmHistoryRevert(confirm.requestId, resume)
                }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Throwable) { /* The Agent already reports rejected and failed reverts. */ }
            },
        )
    }
}

public actual fun HistoryMessageEvent?.revertAndEditText(): String? {
    val message = (this as? HistoryMessageEvent.User)?.commit ?: return null
    return message.editableHistoryText()
}

public actual suspend fun revertAndEdit(agent: AgentViewModel, storageIndex: Long, generation: Long, text: String) {
    agent.restoreDraftAfterRevert(storageIndex, generation, text)
}

internal suspend fun AgentViewModel.restoreDraftAfterRevert(storageIndex: Long, generation: Long, text: String): Boolean {
    val editor = composer
    val draft = editor.state.value
    val expectedRevision = draft.revision
    val wasSubmitting = draft.submission is ComposerSubmissionState.Submitting
    // The inherited operation returns after observing the durable revert, not on HTTP 202.
    revertHistory(storageIndex, generation, resume = false)
    coroutineContext.ensureActive()
    val current = editor.state.value
    if (wasSubmitting || lifecycle.value != AgentLifecycleState.Open || current.lifecycle != ComposerLifecycle.Open ||
        current.revision != expectedRevision || current.submission is ComposerSubmissionState.Submitting
    ) return false
    editor.update(text)
    return true
}

private class ConfirmationKey(private val owner: AgentViewModel, private val requestId: Long) {
    override fun equals(other: Any?): Boolean = other is ConfirmationKey && other.owner === owner && other.requestId == requestId
    override fun hashCode(): Int = requestId.hashCode()
}
