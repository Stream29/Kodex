package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.*
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.app.agent.contract.AgentHistoryActionState
import io.github.stream29.kodex.app.agent.contract.AgentLifecycleState
import io.github.stream29.kodex.app.agent.contract.AgentViewModel
import io.github.stream29.kodex.app.agent.contract.ComposerLifecycle
import io.github.stream29.kodex.app.agent.contract.ComposerSubmissionState
import io.github.stream29.kodex.app.history.contract.item.MessageHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.MessageHistoryItemViewModel
import io.github.stream29.kodex.app.session.contract.PersistedSessionViewModel
import io.github.stream29.kodex.app.session.contract.AgentTabViewModel
import io.github.stream29.kodex.app.session.contract.PersistedSessionLifecycleState
import io.github.stream29.kodex.cli.components.formatPopupTimestamp
import io.github.stream29.kodex.app.agent.contract.editableHistoryText
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.app.sessioncatalog.contract.canDeleteSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.datetime.TimeZone
import kotlin.coroutines.coroutineContext
import kotlin.time.Instant

public actual fun applicationTabMenuEntries(
    rootAgentId: AgentId, createdAt: String?, updatedAt: String?,
    onRename: () -> Unit, onClose: () -> Unit, onCloseAndArchive: () -> Unit, onDelete: () -> Unit,
    sessionName: String?, canDelete: Boolean,
): List<ApplicationMenuEntry> = listOf(
    ApplicationMenuEntry.Information("session-index-information", buildList {
        sessionName?.let(::add)
        add("Session #$rootAgentId")
        createdAt?.let { add("Created at: $it") }
        updatedAt?.let { add("Updated at: $it") }
    }),
    ApplicationMenuEntry.Action("rename", "Rename", onClick = onRename),
    ApplicationMenuEntry.Action("close", "Close tab", onClick = onClose),
    ApplicationMenuEntry.Action("close-and-archive", "Archive", onClick = onCloseAndArchive),
    ApplicationMenuEntry.Action("delete", "Delete", enabled = canDelete, destructive = true, onClick = onDelete),
)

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
    onCloseAndArchive: (ApplicationTabMenuTarget) -> Unit,
    onRename: (ApplicationTabMenuTarget) -> Unit,
    onDelete: (ApplicationTabMenuTarget) -> Unit,
) {
    val current = opening ?: return
    val lifecycle = current.target.lifecycle.collectAsState().value
    val binding = current.target.agent.collectAsState().value
    // Bind a popup to its original Agent generation; failed/loading tabs expose only Close tab, never stale Agent actions.
    val openedOn = remember(current) { binding }
    val openedLifecycle = remember(current) { lifecycle }
    val openReady = lifecycle == PersistedSessionLifecycleState.Open && binding != null
    val valid = targetIsOpen && renderer.isTabPlaced(current.placement) &&
        if (openedOn != null) openReady && binding === openedOn else lifecycle == openedLifecycle && binding == null
    LaunchedEffect(current, valid) { if (!valid) onDismiss(current) }
    if (!valid) return
    fun isCurrent() = renderer.isTabPlaced(current.placement) &&
        if (openedOn != null) {
            current.target.lifecycle.value == PersistedSessionLifecycleState.Open && current.target.agent.value === openedOn
        } else {
            current.target.lifecycle.value == openedLifecycle && current.target.agent.value == null
        }
    val name = current.target.name.collectAsState().value
    val root = current.target as? PersistedSessionViewModel
    val entries = if (root == null || !openReady) listOf(
        ApplicationMenuEntry.Information(
            "agent-name-information",
            listOf(name, if (root != null) "Session #${root.rootAgentId}" else "Agent #${current.target.agentId}"),
        ),
        ApplicationMenuEntry.Action("close", "Close tab") { if (isCurrent()) onClose(current) },
    )
        else {
            val turn = key(ApplicationChildKey(binding)) { binding.turnState.collectAsState().value }
            val created = rememberApplicationMenuTimestamp(current) { root.readCreatedAt() }
            val updated = rememberApplicationMenuTimestamp(current) { root.readUpdatedAt() }
            applicationTabMenuEntries(
                root.rootAgentId, created, updated,
                onRename = { if (isCurrent()) onRename(current) }, onClose = { if (isCurrent()) onClose(current) },
                onCloseAndArchive = { if (isCurrent()) onCloseAndArchive(current) },
                onDelete = {
                    val liveTurn = root.agent.value?.turnState?.value
                    if (isCurrent() && canDeleteSession(liveTurn != null && liveTurn != TurnState.NotActive)) onDelete(current)
                },
                sessionName = name,
                canDelete = canDeleteSession(turn != TurnState.NotActive),
            )
        }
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
