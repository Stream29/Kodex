package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.*
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.app.agent.contract.AgentHistoryActionState
import io.github.stream29.kodex.app.agent.contract.AgentLifecycleState
import io.github.stream29.kodex.app.agent.contract.AgentViewModel
import io.github.stream29.kodex.app.agent.contract.ComposerLifecycle
import io.github.stream29.kodex.app.agent.contract.ComposerSubmissionState
import io.github.stream29.kodex.app.agent.contract.RequestUserInputState
import io.github.stream29.kodex.app.history.contract.item.MessageHistoryItemState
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
    completionStatus: AgentCompletionOutcome?,
    createdAt: String?,
    updatedAt: String?,
    deleteEnabled: Boolean,
    onCopyText: ((text: String, toast: String) -> Unit)?,
    onRename: () -> Unit,
    onClose: () -> Unit,
    onComplete: (AgentCompletionOutcome) -> Unit,
    onReopen: () -> Unit,
    onDelete: () -> Unit,
    sessionLifecycle: SessionLifecycle?,
    onSetArchived: (Boolean) -> Unit,
    onArchiveAndClose: () -> Unit,
    statusLabels: List<String>,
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
                is AgentTabRole.Subagent -> add(
                    when (completionStatus) {
                        AgentCompletionOutcome.Success -> "Completed"
                        AgentCompletionOutcome.Failure -> "Failed"
                        null -> "Open"
                    },
                )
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
        onCopyText?.invoke(agentId.value.toString(), "$kind ID copied")
    })
    if (role == AgentTabRole.Root && openReady) add(ApplicationMenuEntry.Action("rename", "Rename", onClick = onRename))
    add(ApplicationMenuEntry.Action("close", "Close tab", onClick = onClose))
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
    } else {
        if (completionStatus == null) {
            add(ApplicationMenuEntry.Action("complete-success", "Complete as successful") {
                onComplete(AgentCompletionOutcome.Success)
            })
            add(ApplicationMenuEntry.Action("complete-failure", "Complete as failed", destructive = true) {
                onComplete(AgentCompletionOutcome.Failure)
            })
        } else {
            add(ApplicationMenuEntry.Action("reopen", "Reopen", onClick = onReopen))
        }
    }
}

public actual fun applicationHistoryMenuEntries(
    messageIndex: Int?, timestamp: String?, onRevert: () -> Unit, onFork: (() -> Unit)?,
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
    onComplete: (ApplicationTabMenuTarget, AgentCompletionOutcome) -> Unit,
    onReopen: (ApplicationTabMenuTarget) -> Unit,
    onRename: (ApplicationTabMenuTarget) -> Unit,
    onDelete: (ApplicationTabMenuTarget) -> Unit,
    deleteEnabled: Boolean,
    onCopyText: ((ApplicationTabMenuTarget, text: String, toast: String) -> Unit)?,
    onSetArchived: (ApplicationTabMenuTarget, Boolean) -> Unit,
    onArchiveAndClose: (ApplicationTabMenuTarget) -> Unit,
): Unit {
    val current = opening ?: return
    val role = current.target.role.collectAsState().value
    val running = current.target.running.collectAsState().value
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
    fun isCurrent() = renderer.isTabPlaced(current.placement) && current.target.role.value == role &&
        if (openedOn != null) {
            current.target.lifecycle.value == PersistedSessionLifecycleState.Open && current.target.agent.value === openedOn
        } else {
            current.target.lifecycle.value == openedLifecycle && current.target.agent.value == null
        }
    val isRoot = role == AgentTabRole.Root
    val name = current.target.name.collectAsState().value
    val sessionLifecycle = if (isRoot) current.target.sessionLifecycle.collectAsState().value else null
    val completion = if (role is AgentTabRole.Subagent) current.target.completionStatus.collectAsState().value else null
    val tabHasError = current.target.hasError.collectAsState().value
    val turnState = binding?.turnState?.collectAsState()?.value
    val agentState = binding?.state?.collectAsState()?.value
    val askState = binding?.requestUserInput?.state?.collectAsState()?.value
    val statusLabels = buildList {
        when {
            turnState?.isCancelling() == true -> add("Cancelling")
            running -> add("Running")
        }
        if (askState is RequestUserInputState.Pending) add("Awaiting reply")
        when (agentState?.value) {
            is AgentStateValue.AwaitPending -> add("Awaiting event")
            is AgentStateValue.ToolPending -> add("Pending tools")
            is AgentStateValue.Completed.Failure -> add("Error")
            else -> if (tabHasError) add("Error")
        }
    }
    val canRead = openReady && role != AgentTabRole.Resolving
    val created = if (canRead) rememberApplicationMenuTimestamp(current) { current.target.readCreatedAt() } else null
    val updated = if (canRead) rememberApplicationMenuTimestamp(current) { current.target.readUpdatedAt() } else null
    val entries = applicationTabMenuEntries(
        agentId = current.target.agentId,
        title = name,
        role = role,
        openReady = openReady,
        completionStatus = completion,
        createdAt = created,
        updatedAt = updated,
        deleteEnabled = deleteEnabled && !running,
        onCopyText = onCopyText?.let { copy -> { text, toast -> if (isCurrent()) copy(current, text, toast) } },
        onRename = { if (isCurrent() && isRoot) onRename(current) },
        onClose = { if (isCurrent()) onClose(current) },
        onComplete = { outcome ->
            if (isCurrent() && role is AgentTabRole.Subagent && current.target.completionStatus.value == null) {
                onComplete(current, outcome)
            }
        },
        onReopen = {
            if (isCurrent() && role is AgentTabRole.Subagent && current.target.completionStatus.value != null) {
                onReopen(current)
            }
        },
        onDelete = { if (isCurrent() && isRoot && !current.target.running.value) onDelete(current) },
        sessionLifecycle = sessionLifecycle,
        onSetArchived = { archived ->
            val live = current.target.sessionLifecycle.value
            if (isCurrent() && isRoot &&
                ((archived && live == SessionLifecycle.Active) || (!archived && live?.isArchived == true))
            ) {
                onSetArchived(current, archived)
            }
        },
        onArchiveAndClose = {
            if (isCurrent() && isRoot && current.target.sessionLifecycle.value == SessionLifecycle.Active) {
                onArchiveAndClose(current)
            }
        },
        statusLabels = statusLabels,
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
    val messageState = message?.state?.collectAsState()?.value
    val display = current.displayOption.takeIf {
        (messageState as? MessageHistoryItemState.Ready)?.event is StableAssistantMessage
    }
    val canEdit = current.agent.collectCanEditBoundHistory()
    val targetMatches = current.tab === selectedTab && current.agent === selectedAgent &&
        (canEdit || display != null) && window.size > 0 && current.generation == window.generation &&
        current.agent.history.contains(current.generation, current.storageIndex)
    val placed = renderer.isHistoryPlaced(current.placement)
    LaunchedEffect(current, targetMatches, placed) { if (!targetMatches || !placed) onDismiss(current) }
    if (!targetMatches || !placed) return
    val text = messageState.revertAndEditText()?.takeIf { current.storageIndex > 0 }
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
            onConfirm = {
                try {
                    if (mounted && agent.historyAction.value === confirm && agent.canEditBoundHistory() &&
                        agent.history.historyItems.value.generation == confirm.expectedGeneration
                    ) agent.confirmHistoryRevert(confirm.requestId)
                }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Throwable) { /* The Agent already reports rejected and failed reverts. */ }
            },
        )
    }
}

public actual fun MessageHistoryItemState?.revertAndEditText(): String? {
    val message = (this as? MessageHistoryItemState.Ready)?.event as? StableUserMessage ?: return null
    return message.editableHistoryText()
}

public actual suspend fun revertAndEdit(agent: AgentViewModel, storageIndex: Int, generation: Long, text: String) {
    agent.restoreDraftAfterRevert(storageIndex, generation, text)
}

internal suspend fun AgentViewModel.restoreDraftAfterRevert(storageIndex: Int, generation: Long, text: String): Boolean {
    val editor = composer
    val draft = editor.state.value
    val expectedRevision = draft.revision
    val wasSubmitting = draft.submission is ComposerSubmissionState.Submitting
    // The inherited operation returns after observing the durable revert, not on HTTP 202.
    revertHistory(storageIndex, generation)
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
