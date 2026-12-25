package io.github.stream29.kodex.frontend.component.historyindex.view.historyindex

import androidx.compose.runtime.*
import io.github.stream29.kodex.frontend.component.agent.contract.*
import io.github.stream29.kodex.frontend.component.composer.viewmodel.contract.*
import io.github.stream29.kodex.frontend.component.historyindex.viewmodel.contract.*
import io.github.stream29.kodex.frontend.component.requestuserinput.viewmodel.contract.*
import io.github.stream29.kodex.frontend.component.widgets.ui.UiColumn
import io.github.stream29.kodex.frontend.component.history.view.requestUserInputHistoryRows
import io.github.stream29.kodex.frontend.component.widgets.components.formatPopupTimestamp
import kotlinx.coroutines.delay
import kotlinx.coroutines.CancellationException
import kotlinx.datetime.TimeZone
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

public actual fun HistoryIndexTarget.isCurrent(): Boolean =
    viewModel.window.value.revision == revision && viewModel.contains(generation, index) &&
        viewModel.window.value.entryAtOrNull(index, partIndex) != null

public actual fun HistoryIndexTarget.checkOut(): Boolean {
    if (!isCurrent()) return false
    val rowPart = partIndex
    return if (rowPart == null) viewModel.checkOut(generation, index)
    else viewModel.checkOut(generation, index, rowPart)
}

@Composable
public actual fun HistoryIndexContent(
    viewModel: HistoryIndexViewModel, side: HistoryIndexSide, renderer: HistoryIndexRenderer,
    navigation: HistoryIndexNavigation?,
) {
    val window = key(viewModel) { viewModel.window.collectAsState().value }
    val loadFailure = key(viewModel) { viewModel.loadFailure.collectAsState().value }
    val currentViewModel = rememberUpdatedState(viewModel)
    val supplied = navigation ?: LocalHistoryIndexNavigation.current
    val currentNavigation = rememberUpdatedState(supplied)
    val owned = supplied?.takeIf { it.owner === viewModel }
    val hasParent = owned?.returnToParent != null
    val completion = owned?.takeIf { it.returnToParent != null }?.completion
    val completionAvailable = if (completion != null) {
        key(owned) { completion.available.collectAsState(initial = false) }
    } else null
    fun canShowCompletion(): Boolean =
        completion != null && completionAvailable?.value == true && completion.isCurrent()
    val hasCompletion = canShowCompletion()
    var mounted by remember(viewModel, owned) { mutableStateOf(false) }
    DisposableEffect(viewModel, owned) {
        mounted = true
        onDispose { mounted = false }
    }
    val retry: () -> Unit = {
        if (mounted && currentViewModel.value === viewModel && viewModel.isActive &&
            viewModel.window.value.generation == window.generation &&
            loadFailure != null && viewModel.loadFailure.value == loadFailure
        ) viewModel.retry()
    }
    renderer.List(
        viewModel, window,
        parentRowCount = if (hasCompletion) 2 else if (hasParent) 1 else 0,
        loadFailure = loadFailure,
    ) { list ->
        fun addParentAction(anchor: HistoryIndexParentAnchor) {
            if (owned == null) return
            list.ParentRow(anchor) {
                renderer.ParentAction(anchor) {
                    if (mounted && currentNavigation.value === owned && viewModel.isActive &&
                        (anchor != HistoryIndexParentAnchor.Completion || canShowCompletion())
                    ) {
                        owned.returnToParent?.invoke(anchor)
                    }
                }
            }
        }
        if (hasParent) addParentAction(HistoryIndexParentAnchor.Creation)
        if (loadFailure != null && loadFailure.isOlderPage) {
            list.FailureRow {
                renderer.Failure("History index error: ${loadFailure.message}", retry)
            }
        }
        // Existing hosts allocate one lazy slot per entry. Give them a single slot per group;
        // interactions still resolve against the full snapshot below.
        list.Rows(window) { index ->
            UiColumn {
                for (entry in window.entriesAt(index)) key(index, entry.partIndex) {
                    val target = remember(viewModel, window.generation, window.revision, index, entry.partIndex) {
                        HistoryIndexTarget(viewModel, window.generation, index, window.revision, entry.partIndex)
                    }
                    val interaction = renderer.rememberInteraction(target, side)
                    LaunchedEffect(target) { viewModel.onRowVisible(target.generation, target.index) }
                    DisposableEffect(interaction) { onDispose { interaction.emitHover(false) } }
                    val position = checkNotNull(window.positionOf(index, entry.partIndex))
                    val row = historyIndexRowPresentation(entry, historyIndexRowPosition(position, window.entries.size))
                    val childId = entry.createdChildAgentId
                    renderer.Row(
                        interaction, row,
                        onHoverChanged = { hovered -> if (!hovered || target.isCurrent()) interaction.emitHover(hovered) },
                        onOpenMenu = { if (target.isCurrent()) interaction.emitMenu() },
                        onEnterChild = if (owned != null && childId != null) {
                            {
                                if (mounted && currentNavigation.value === owned && interaction.isPlaced &&
                                    target.isCurrent() &&
                                    viewModel.window.value.entryAtOrNull(index, entry.partIndex)?.createdChildAgentId == childId
                                ) {
                                    owned.enterChild(target, childId)
                                }
                            }
                        } else null,
                    )
                }
            }
        }
        if (loadFailure != null && !loadFailure.isOlderPage) {
            list.FailureRow {
                renderer.Failure("History index error: ${loadFailure.message}", retry)
            }
        }
        if (hasCompletion) addParentAction(HistoryIndexParentAnchor.Completion)
    }
}

@Composable
public actual fun HistoryIndexHoverContent(
    interaction: HistoryIndexInteraction?, renderer: HistoryIndexRenderer,
    onHoverChanged: (Boolean) -> Unit, onDismiss: () -> Unit,
) {
    val current = interaction ?: return
    val target = current.target
    val window = target.viewModel.window.collectAsState().value
    val entry = window.entryAtOrNull(target.index, target.partIndex)
    val valid = window.revision == target.revision && target.isCurrent() && current.isPlaced && entry != null
    LaunchedEffect(current, valid) { if (!valid) onDismiss() }
    if (!valid || !renderer.canShowHover) return
    var delayed by remember(current) { mutableStateOf(false) }
    LaunchedEffect(current) {
        delay(300.milliseconds)
        delayed = true
    }
    if (!delayed) return
    renderer.Hover(current, historyIndexDetailPresentation(entry.detail), popupTimestamp(entry.timestamp), onHoverChanged)
}

@Composable
public actual fun HistoryIndexMenuContent(
    opening: HistoryIndexMenuOpening?, renderer: HistoryIndexRenderer,
    canEdit: Boolean, admit: () -> Boolean, edit: (HistoryIndexCommand, HistoryIndexTarget, String?) -> Unit,
    onDismiss: () -> Unit,
) {
    val current = opening ?: return
    val origin = current.interaction
    val target = origin.target
    val window = target.viewModel.window.collectAsState().value
    val entry = window.entryAtOrNull(target.index, target.partIndex)
    val valid = window.revision == target.revision && target.isCurrent() && origin.isPlaced && entry != null
    LaunchedEffect(current, valid) { if (!valid) onDismiss() }
    if (!valid) return
    val currentAdmission by rememberUpdatedState(admit)
    val currentEdit by rememberUpdatedState(edit)
    val canRevertAndFork = target.viewModel.canRevertAndFork.collectAsState().value
    val effectiveCanEdit = canEdit && canRevertAndFork
    val editable by rememberUpdatedState(effectiveCanEdit)
    var mounted by remember(current) { mutableStateOf(false) }
    DisposableEffect(current) {
        mounted = true
        onDispose { mounted = false }
    }
    fun action(command: HistoryIndexCommand, label: String, text: String? = null) =
        HistoryIndexMenuAction(command.name, label) callback@{
            if (!mounted || !origin.isPlaced || !target.isCurrent() || !currentAdmission()) return@callback
            if (command != HistoryIndexCommand.GoTo && (!editable || !target.viewModel.canRevertAndFork.value)) return@callback
            if (command == HistoryIndexCommand.RevertAndEdit &&
                target.viewModel.window.value.entryAtOrNull(target.index, target.partIndex)?.editableUserText != text
            ) return@callback
            if (command == HistoryIndexCommand.GoTo) {
                onDismiss()
                target.checkOut()
            } else currentEdit(command, target, text)
        }
    val actions = buildList {
        add(action(HistoryIndexCommand.GoTo, "Go to"))
        if (effectiveCanEdit && target.index < Long.MAX_VALUE) {
            add(action(HistoryIndexCommand.Revert, "Revert to here"))
            add(action(HistoryIndexCommand.Fork, "Fork from here"))
            entry.editableUserText?.takeIf { target.index > 1 }?.let {
                add(action(HistoryIndexCommand.RevertAndEdit, "Revert and edit", it))
            }
        }
    }
    renderer.Menu(current, popupTimestamp(entry.timestamp), actions, onDismiss)
}

@Composable
private fun popupTimestamp(value: Instant?): String? = remember(value) {
    value?.let {
        try { formatPopupTimestamp(it, TimeZone.currentSystemDefault()) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { null }
    }
}

public actual fun historyIndexRowPresentation(
    entry: HistoryIndexEntry, position: HistoryIndexRowPosition,
): HistoryIndexRowPresentation =
    HistoryIndexRowPresentation(entry.summary, position)

public actual fun historyIndexDetailPresentation(
    detail: HistoryIndexEntryDetail,
): HistoryIndexDetailPresentation {
    val questions = detail.requestUserInput?.requestUserInputHistoryRows()
    return HistoryIndexDetailPresentation(
        detail.titleOverride ?: detail.kind.displayName, if (questions == null) detail.content else "", questions,
    )
}

private val HistoryIndexEntryKind.displayName: String
    get() = when (this) {
        HistoryIndexEntryKind.CompactionPoint -> "Compaction point"
        HistoryIndexEntryKind.UserMessage -> "User message"
        HistoryIndexEntryKind.AssistantCommentary -> "Assistant commentary"
        HistoryIndexEntryKind.AssistantFinal -> "Assistant final"
        HistoryIndexEntryKind.DeveloperMessage -> "Developer message"
        HistoryIndexEntryKind.AgentMessage -> "Agent message"
        HistoryIndexEntryKind.RequestUserInput -> "Request user input"
        HistoryIndexEntryKind.TurnAborted -> "Turn aborted"
        HistoryIndexEntryKind.ProgressNote -> "Progress"
        HistoryIndexEntryKind.FailureNotice -> "Execution error"
        HistoryIndexEntryKind.CompactionRejected -> "Compaction rejected"
        HistoryIndexEntryKind.ScheduleEvent -> "Schedule"
    }

internal fun historyIndexRowPosition(position: Int, size: Int): HistoryIndexRowPosition = when {
    size <= 1 -> HistoryIndexRowPosition.Single
    position == 0 -> HistoryIndexRowPosition.First
    position == size - 1 -> HistoryIndexRowPosition.Last
    else -> HistoryIndexRowPosition.Middle
}
