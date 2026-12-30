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
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.CancellationException
import kotlinx.datetime.TimeZone
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

/**
 * Synchronously resolves this target's entry against the live window revision and VM authority.
 *
 * When [window] is provided, its revision must also match [revision]; if it is the same instance
 * as the live window, the live entry is reused, otherwise the live check must still succeed before
 * reading the display entry from [window].
 *
 * @param window Collected display window snapshot to read the returned entry from; `null` returns
 *   the entry from the live window directly.
 * @return The resolved entry when the live target is current and present in [window] (if supplied);
 *   `null` if the revision mismatches, the live target is invalid/stale, or the entry is absent.
 */
private fun HistoryIndexTarget.currentEntryOrNull(window: HistoryIndexWindow? = null): HistoryIndexEntry? {
    val liveWindow = viewModel.display.value.window
    if (liveWindow.revision != revision) return null
    if (window != null && window.revision != revision) return null
    val liveEntry = viewModel.currentEntryOrNull(generation, index, partIndex) ?: return null
    return if (window == null || window === liveWindow) liveEntry else window.entryAtOrNull(index, partIndex)
}

public actual fun HistoryIndexTarget.isCurrent(): Boolean =
    currentEntryOrNull() != null

public actual fun HistoryIndexTarget.checkOut(): Boolean {
    if (viewModel.display.value.window.revision != revision) return false
    val rowPart = partIndex
    return if (rowPart == null) viewModel.checkOut(generation, index)
    else viewModel.checkOut(generation, index, rowPart)
}

public actual fun HistoryIndexInteraction.goTo() {
    if (target.checkOut()) onGoToAccepted()
}

@Composable
public actual fun HistoryIndexContent(
    viewModel: HistoryIndexViewModel, side: HistoryIndexSide, renderer: HistoryIndexRenderer,
    navigation: HistoryIndexNavigation?,
) {
    val (window, loadFailure) = key(viewModel) {
        val displayFlow = remember(viewModel) {
            viewModel.display.map { it.window to it.loadFailure }.distinctUntilChanged()
        }
        val initial = remember(viewModel) {
            viewModel.display.value.let { it.window to it.loadFailure }
        }
        displayFlow.collectAsState(initial = initial).value
    }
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
        if (mounted && currentViewModel.value === viewModel && viewModel.isActive) {
            val latest = viewModel.display.value
            if (latest.window.generation == window.generation &&
                loadFailure != null && latest.loadFailure == loadFailure
            ) viewModel.retry()
        }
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
                val group = window.entriesAt(index)
                for ((offset, entry) in group.withIndex()) key(index, entry.partIndex) {
                    val target = remember(viewModel, window.generation, window.revision, index, entry.partIndex) {
                        HistoryIndexTarget(viewModel, window.generation, index, window.revision, entry.partIndex)
                    }
                    val interaction = renderer.rememberInteraction(target, side)
                    DisposableEffect(interaction) { onDispose { interaction.emitHover(false) } }
                    val row = historyIndexRowPresentation(
                        entry,
                        historyIndexRowPosition(
                            isFirst = offset == 0 && index == window.indexes.first(),
                            isLast = offset == group.lastIndex && index == window.indexes.last(),
                        ),
                    )
                    val childId = entry.createdChildAgentId
                    renderer.Row(
                        interaction, row,
                        onHoverChanged = { hovered -> if (!hovered || target.isCurrent()) interaction.emitHover(hovered) },
                        onOpenMenu = { if (target.isCurrent()) interaction.emitMenu() },
                        onEnterChild = if (owned != null && childId != null) {
                            {
                                if (mounted && currentNavigation.value === owned && interaction.isPlaced &&
                                    target.isCurrent() &&
                                    viewModel.display.value.window.entryAtOrNull(index, entry.partIndex)?.createdChildAgentId == childId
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
    popupMount: @Composable () -> Unit,
) {
    val current = interaction ?: return
    val target = current.target
    val window = key(target.viewModel) {
        val windowFlow = remember(target.viewModel) {
            target.viewModel.display.map { it.window }.distinctUntilChanged()
        }
        val initial = remember(target.viewModel) { target.viewModel.display.value.window }
        windowFlow.collectAsState(initial = initial).value
    }
    val entry = if (current.isPlaced) target.currentEntryOrNull(window) else null
    val valid = entry != null
    LaunchedEffect(current, valid) { if (!valid) onDismiss() }
    if (entry == null || !renderer.canShowHover) return
    var delayed by remember(current) { mutableStateOf(false) }
    LaunchedEffect(current) {
        delay(300.milliseconds)
        delayed = true
    }
    if (!delayed) return
    renderer.Hover(
        current,
        historyIndexDetailPresentation(entry.detail),
        popupTimestamp(entry.timestamp),
        onHoverChanged,
        popupMount = popupMount,
    )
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
    val window = key(target.viewModel) {
        val windowFlow = remember(target.viewModel) {
            target.viewModel.display.map { it.window }.distinctUntilChanged()
        }
        val initial = remember(target.viewModel) { target.viewModel.display.value.window }
        windowFlow.collectAsState(initial = initial).value
    }
    val entry = if (origin.isPlaced) target.currentEntryOrNull(window) else null
    val valid = entry != null
    LaunchedEffect(current, valid) { if (!valid) onDismiss() }
    if (entry == null) return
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
                target.viewModel.display.value.window.entryAtOrNull(target.index, target.partIndex)?.editableUserText != text
            ) return@callback
            if (command == HistoryIndexCommand.GoTo) {
                onDismiss()
                origin.goTo()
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
        detail.kind,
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

private fun historyIndexRowPosition(isFirst: Boolean, isLast: Boolean): HistoryIndexRowPosition = when {
    isFirst && isLast -> HistoryIndexRowPosition.Single
    isFirst -> HistoryIndexRowPosition.First
    isLast -> HistoryIndexRowPosition.Last
    else -> HistoryIndexRowPosition.Middle
}

private class HistoryIndexPrependTracker {
    var firstKey: HistoryIndexRowKey? = null
    var olderFailureMessage: String? = null
}

@Composable
public actual fun HistoryIndexPrependEffect(
    viewModel: HistoryIndexViewModel,
    window: HistoryIndexWindow,
    parentRowCount: Int,
    olderFailureMessage: String?,
    followsLatest: () -> Boolean,
    readViewport: () -> HistoryIndexViewport?,
    scrollToItem: (Int, Int) -> Unit,
) {
    val tracker = remember(viewModel) { HistoryIndexPrependTracker() }
    SideEffect {
        val previousFirstKey = tracker.firstKey
        val previousOlderFailure = tracker.olderFailureMessage
        if (!followsLatest() &&
            previousFirstKey != null &&
            previousFirstKey.generation == window.generation &&
            previousFirstKey.revision == window.revision
        ) {
            val previousFirstPos = window.indexes.binarySearch(previousFirstKey.index)
            if (previousFirstPos >= 0) {
                val hasPrepend = previousFirstPos > 0
                val olderFailureChanged = previousOlderFailure != null && previousOlderFailure != olderFailureMessage
                if (hasPrepend || olderFailureChanged) {
                    val viewport = readViewport()
                    if (viewport != null &&
                        viewport.layoutFirstIndex == viewport.currentFirstIndex &&
                        viewport.layoutFirstOffset == -viewport.currentFirstOffset
                    ) {
                        val olderFailureRemovedOrMoved = previousOlderFailure != null && olderFailureMessage == null
                        val olderFailureMessageChangedWithOffset =
                            previousOlderFailure != null &&
                                olderFailureMessage != null &&
                                olderFailureMessage != previousOlderFailure &&
                                viewport.currentFirstOffset > 0
                        if (hasPrepend ||
                            (viewport.firstIsOlderFailure &&
                                (olderFailureRemovedOrMoved || olderFailureMessageChangedWithOffset))
                        ) {
                            val prefix = (if (parentRowCount > 0) 1 else 0) +
                                (if (olderFailureMessage != null) 1 else 0)
                            var anchorSlot = -1
                            var anchorPos = -1
                            for ((slot, rowKey) in viewport.visibleRowKeys.withIndex()) {
                                if (rowKey == null ||
                                    rowKey.generation != window.generation ||
                                    rowKey.revision != window.revision
                                ) {
                                    continue
                                }
                                val newPos = window.indexes.binarySearch(rowKey.index)
                                if (newPos >= 0) {
                                    anchorSlot = slot
                                    anchorPos = newPos
                                    break
                                }
                            }
                            if (anchorPos >= 0) {
                                val targetOffset = if (anchorSlot == 0) viewport.currentFirstOffset else 0
                                scrollToItem(prefix + anchorPos, targetOffset)
                            } else if (viewport.firstIsOlderFailure) {
                                when {
                                    olderFailureRemovedOrMoved -> scrollToItem(prefix + previousFirstPos, 0)
                                    olderFailureMessageChangedWithOffset ->
                                        scrollToItem(if (parentRowCount > 0) 1 else 0, 0)
                                }
                            }
                        }
                    }
                }
            }
        }
        tracker.firstKey = window.indexes.firstOrNull()?.let {
            HistoryIndexRowKey(window.generation, window.revision, it)
        }
        tracker.olderFailureMessage = olderFailureMessage
    }
}
