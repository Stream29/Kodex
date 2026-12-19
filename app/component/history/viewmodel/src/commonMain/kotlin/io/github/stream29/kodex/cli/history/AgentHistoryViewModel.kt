package io.github.stream29.kodex.cli.history

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatch
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReadMediaResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReasoning
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.WorkCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryQuery
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryResult
import io.github.stream29.kodex.agentstorage.contract.ChildKind
import io.github.stream29.kodex.agentstorage.contract.CreationLookup
import io.github.stream29.kodex.agentstorage.contract.HistoryPaging
import io.github.stream29.kodex.agentstorage.contract.InitialWindow
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.Row
import io.github.stream29.kodex.agentstorage.contract.Span
import io.github.stream29.kodex.agentstorage.contract.Target
import io.github.stream29.kodex.agentstorage.contract.TargetResolution
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.UnitRow
import io.github.stream29.kodex.agentstorage.contract.WindowQuery
import io.github.stream29.kodex.agentstorage.contract.elapsedBetween
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.app.history.contract.AgentHistoryLoadState
import io.github.stream29.kodex.app.history.contract.AgentHistoryViewModel
import io.github.stream29.kodex.app.history.contract.HistoryItemWindow
import io.github.stream29.kodex.app.history.contract.HistoryPresentation
import io.github.stream29.kodex.app.history.contract.HistoryReadFailure
import io.github.stream29.kodex.app.history.contract.HistoryRowKey
import io.github.stream29.kodex.app.history.contract.HistoryScrollEffect
import io.github.stream29.kodex.app.history.contract.HistoryScrollTarget
import io.github.stream29.kodex.app.history.contract.HistoryStreamingItem
import io.github.stream29.kodex.app.history.contract.HistoryStreamingOutput
import io.github.stream29.kodex.app.history.contract.item.ContextCompactionHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.HistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.MessageHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.MessageHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.NoticeHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.WorkEventHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.PatchHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.PlanUpdateHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.ReasoningHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.RequestUserInputHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.ToolHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.TurnStatusHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.WorkGroupChildHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.WorkGroupHistoryItemViewModel
import io.github.stream29.kodex.openai.ReasoningItemContent
import io.github.stream29.kodex.openai.ReasoningItemReasoningSummary
import io.github.stream29.kodex.utils.coroutines.observeReadRecovery
import kotlin.time.Clock
import kotlin.time.Duration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.selectUnbiased

/** Newest-first History state backed by a bounded, index-driven local window. */
internal class AgentHistoryViewModelImpl(
    private val agentState: AgentHistorySource,
    private val scope: CoroutineScope,
    private val runningTurn: StateFlow<Boolean>,
    override val canRevertAndFork: StateFlow<Boolean>,
) : AgentHistoryViewModel {
    private val commands = Channel<HistoryCommand>(capacity = Channel.BUFFERED)
    // Only complete, materialized previews can supersede each other, never wire deltas or structural commands.
    private val previews = Channel<HistoryCommand.StreamOutput>(Channel.CONFLATED)
    private val olderDemandPending = MutableStateFlow(false)
    private val newerDemandPending = MutableStateFlow(false)
    private val accessedItem = MutableStateFlow<HistoryItemViewModel?>(null)
    private val projection = agentState.projection
    private val sourceGeneration: Long get() = projection.currentHead().revertClock.value
    private var activeGeneration = sourceGeneration
    private val refreshes = Channel<HistoryCommand.Refresh>(Channel.CONFLATED)
    // A Latest read may itself advance the binding's generation before the actor is replaced.
    private var replacementWindow: AgentHistoryResult.Window? = null
    private val closedState = MutableStateFlow(false)
    private val closed: Boolean get() = closedState.value

    private suspend fun sendCommand(command: HistoryCommand) {
        if (closed) return
        try {
            commands.send(command)
        } catch (closedChannel: ClosedSendChannelException) {
            if (!closed) throw closedChannel
        }
    }

    private val itemCache = mutableMapOf<HistoryRowKey, HistoryItemViewModel>()
    private val groupCache = mutableMapOf<GroupKey, WorkGroupHistoryItemViewModelImpl>()
    private val mutableHistoryItems = MutableStateFlow(
        HistoryItemWindowImpl(
            generation = activeGeneration,
            items = emptyList(),
            hasOlder = false,
            hasNewer = false,
            onAccess = ::registerAccess,
        ),
    )
    private val mutableLoadState =
        MutableStateFlow<AgentHistoryLoadState>(AgentHistoryLoadState.Initializing)
    private val mutablePendingTools = MutableStateFlow<List<PendingRecord>>(emptyList())
    private val mutablePendingAcpExpansion = MutableStateFlow<Set<String>>(emptySet())
    override val pendingAcpExpansion: StateFlow<Set<String>> = mutablePendingAcpExpansion.asStateFlow()

    override fun setPendingAcpExpanded(generation: Long, toolCallId: String, expanded: Boolean) {
        if (closed || activeGeneration != generation || sourceGeneration != generation) return
        if (mutablePendingTools.value.none { it is PendingAcpToolCall && it.toolCallId == toolCallId }) return
        mutablePendingAcpExpansion.update { ids -> if (expanded) ids + toolCallId else ids - toolCallId }
        itemCache.values.forEach { item ->
            when (item) {
                is ToolHistoryItemViewModelImpl -> if (item.historyCallId == toolCallId) {
                    if (expanded) item.expand() else item.collapse()
                }
                is PatchHistoryItemViewModelImpl -> if (item.historyCallId == toolCallId) {
                    if (expanded) item.expand() else item.collapse()
                }
                else -> Unit
            }
        }
    }
    private val mutableStreamingItem = MutableStateFlow<HistoryStreamingItem?>(null)
    private val mutablePresentation = MutableStateFlow(HistoryPresentation(mutableHistoryItems.value, null))
    override val presentation: StateFlow<HistoryPresentation> = mutablePresentation.asStateFlow()
    private val mutableActiveTurnDuration = MutableStateFlow<Duration?>(null)

    override val historyItems: StateFlow<HistoryItemWindow> =
        mutableHistoryItems.asStateFlow()
    override val loadState: StateFlow<AgentHistoryLoadState> = mutableLoadState.asStateFlow()
    override val pendingTools: StateFlow<List<PendingRecord>> =
        mutablePendingTools.asStateFlow()
    override val streamingItem: StateFlow<HistoryStreamingItem?> =
        mutableStreamingItem.asStateFlow()
    override val activeTurnDuration: StateFlow<Duration?> =
        mutableActiveTurnDuration.asStateFlow()

    private val mutableFollowsLatest = MutableStateFlow(true)
    override val followsLatest: StateFlow<Boolean> = mutableFollowsLatest.asStateFlow()
    private val mutablePendingScrollEffect = MutableStateFlow<HistoryScrollEffect?>(null)
    override val pendingScrollEffect: StateFlow<HistoryScrollEffect?> =
        mutablePendingScrollEffect.asStateFlow()
    private var navigationIntent: HistoryNavigationIntent? = null
    private val pendingNavigation = MutableStateFlow<PendingNavigation?>(null)
    private val mutableVisibleItems = MutableStateFlow<List<HistoryItemViewModel>>(emptyList())

    private fun showReadProgress(progress: AgentHistoryLoadState) {
        val failure = loadState.value as? AgentHistoryLoadState.Failed
        if (failure?.cause?.let(agentState.isRetryableFailure) != true) mutableLoadState.value = progress
    }

    init {
        scope.launch {
            projection.head.map { it.revertClock.value }.distinctUntilChanged().collectLatest { generation ->
                runHistoryLoop(generation)
            }
        }
        scope.launch { projection.head.collect { refreshes.trySend(HistoryCommand.Refresh) } }
        scope.launch { projection.publishedCore.collect { sendCommand(HistoryCommand.CoreChanged) } }
        scope.launch {
            observeReadRecovery(
                loadState.map { it as? AgentHistoryLoadState.Failed }, agentState.recoverySignal, agentState.coreReady,
                { it.cause?.let(agentState.isRetryableFailure) == true },
            ) { failed ->
                if (!closed && loadState.value === failed) sendCommand(HistoryCommand.Retry)
            }
        }
        val typedSource = agentState.streaming
        if (typedSource != null) {
            scope.launch {
                typedSource.turnState.collect { sendCommand(HistoryCommand.TurnChanged) }
            }
            scope.launch {
                combine(mutablePresentation.subscriptionCount, mutableStreamingItem.subscriptionCount) { frames, items ->
                    frames > 0 || items > 0
                }.distinctUntilChanged().collectLatest { visible ->
                    if (visible) {
                        typedSource.collectOutput(agentState.isRetryableFailure, onExpired = {
                            previews.trySend(HistoryCommand.StreamOutput(null))
                            sendCommand(HistoryCommand.RefreshAfterExpiry)
                        }) { output ->
                            previews.trySend(HistoryCommand.StreamOutput(output))
                        }
                    } else {
                        previews.trySend(HistoryCommand.StreamOutput(null))
                    }
                }
            }
        }
        scope.launch {
            runningTurn.collectLatest { active ->
                sendCommand(HistoryCommand.TickActiveTurnDuration)
                if (active) while (true) {
                    delay(1_000)
                    commands.trySend(HistoryCommand.TickActiveTurnDuration)
                }
            }
        }
    }

    private fun registerOlderDemand(window: HistoryItemWindowImpl) {
        if (
            !closed && mutableHistoryItems.value === window &&
            window.hasOlder &&
            mutableLoadState.value == AgentHistoryLoadState.Ready &&
            olderDemandPending.compareAndSet(expect = false, update = true)
        ) {
            if (commands.trySend(HistoryCommand.LoadOlder(window)).isFailure) {
                olderDemandPending.value = false
            }
        }
    }

    private fun registerNewerDemand(window: HistoryItemWindowImpl) {
        if (
            !closed && mutableHistoryItems.value === window &&
            window.hasNewer &&
            mutableLoadState.value == AgentHistoryLoadState.Ready &&
            newerDemandPending.compareAndSet(expect = false, update = true)
        ) {
            if (commands.trySend(HistoryCommand.LoadNewer(window)).isFailure) {
                newerDemandPending.value = false
            }
        }
    }

    private fun registerAccess(window: HistoryItemWindowImpl, index: Int) {
        if (!isCurrent(window)) return
        accessedItem.value = window.items[index]
        scheduleAccessDemand()
    }

    private fun accessRange(items: List<HistoryItemViewModel>): IntRange? {
        val accessed = accessedItem.value
        val visible = mutableVisibleItems.value
        val positions = items.indices.filter { position ->
            items[position] === accessed || visible.any { it === items[position] }
        }
        return if (positions.isEmpty()) null else positions.first()..positions.last()
    }

    private fun needsOlder(window: HistoryItemWindowImpl): Boolean =
        window.size == 0 || accessRange(window.items)?.let { window.size - 1 - it.last < HistoryPaging.PrefetchDistance } == true

    private fun needsNewer(window: HistoryItemWindowImpl): Boolean =
        (window.size == 0 && !window.hasOlder) ||
            accessRange(window.items)?.let { it.first < HistoryPaging.PrefetchDistance } == true

    private fun scheduleAccessDemand() {
        val window = mutableHistoryItems.value
        if (needsOlder(window)) registerOlderDemand(window)
        if (needsNewer(window)) registerNewerDemand(window)
    }

    override fun contains(generation: Long, storageIndex: Long): Boolean {
        val window = mutableHistoryItems.value
        return !closed && generation == window.generation &&
            sourceGeneration == generation &&
            window.containsStableIndex(storageIndex)
    }

    override fun containsSubagent(generation: Long, rowKey: HistoryRowKey, childAgentId: AgentId): Boolean {
        val window = mutableHistoryItems.value
        return !closed && generation == window.generation &&
            sourceGeneration == generation &&
            window.containsSubagent(rowKey, childAgentId)
    }

    override suspend fun readTurnPatches(generation: Long, patchIndex: Long): List<StablePatch> {
        check(contains(generation, patchIndex)) { "The recorded patch is no longer current." }
        val head = projection.currentHead()
        check(head.revertClock.value == generation) { "The recorded turn is no longer current." }
        val result = projection.readAt(AgentHistoryQuery.TurnPatches(head, patchIndex)) as AgentHistoryResult.TurnPatches
        check(contains(generation, patchIndex)) { "The recorded patch is no longer current." }
        return result.patches
    }

    override suspend fun readRecordedImage(generation: Long, commitIndex: Long, attachmentIndex: Int?): String? {
        fun isCurrent() = !closed && sourceGeneration == generation && mutableHistoryItems.value.generation == generation
        if (!isCurrent() || commitIndex <= 0) return null
        val head = projection.currentHead()
        if (!isCurrent() || head.revertClock.value != generation || commitIndex > head.headIndex) return null
        val range = Span(commitIndex, commitIndex)
        val image = if (attachmentIndex == null) {
            val result = projection.readAt(AgentHistoryQuery.Group(head, range)) as AgentHistoryResult.Group
            val record = result.items.singleOrNull()?.row?.commit as? StableReadMedia
            (record?.result as? StableReadMediaResult.Success)?.output?.imageUrl
        } else {
            val result = projection.readAt(AgentHistoryQuery.IndexPage(head, range, limit = 1)) as AgentHistoryResult.IndexPage
            val record = result.commits.singleOrNull()?.commit as? StableUserMessage
            (record?.content?.getOrNull(attachmentIndex) as? ContentItem.InputImage)?.imageUrl
        }
        return image.takeIf { isCurrent() }
    }

    private fun isCurrent(window: HistoryItemWindow): Boolean =
        !closed && mutableHistoryItems.value === window &&
            sourceGeneration == window.generation

    override fun reportViewport(
        window: HistoryItemWindow,
        visibleItems: List<HistoryItemViewModel>,
    ) {
        if (!isCurrent(window)) return
        val current = mutableHistoryItems.value.items
        if (visibleItems.any { visible -> current.none { it === visible } }) return
        mutableVisibleItems.value = visibleItems.toList()
        // A measured viewport supersedes speculative composition/prefetch accesses.
        accessedItem.value = visibleItems.lastOrNull()
        scheduleAccessDemand()
    }

    override fun setFollowsLatest(window: HistoryItemWindow, followsLatest: Boolean) {
        if (!isCurrent(window) || (followsLatest && window.hasNewer)) return
        mutableFollowsLatest.value = followsLatest
    }

    override fun acknowledgeScrollEffect(effect: HistoryScrollEffect) {
        mutablePendingScrollEffect.compareAndSet(effect, null)
    }

    private fun withdrawNavigation(preserveGeneration: Long? = null) {
        if (preserveGeneration == null || navigationIntent?.generation != preserveGeneration) {
            navigationIntent = null
            pendingNavigation.value = null
        }
        mutablePendingScrollEffect.value?.let { effect ->
            if (effect.generation != preserveGeneration) mutablePendingScrollEffect.compareAndSet(effect, null)
        }
    }

    private fun isCurrent(intent: HistoryNavigationIntent): Boolean =
        !closed && navigationIntent === intent && intent.isTargetCurrent() &&
            activeGeneration == intent.generation &&
            intent.generation == sourceGeneration

    private fun publishScrollEffect(intent: HistoryNavigationIntent, target: HistoryScrollTarget) {
        val window = mutableHistoryItems.value
        if (isCurrent(intent) && intent.generation == window.generation && isCurrent(window)) {
            mutablePendingScrollEffect.value = HistoryScrollEffect(window.generation, target, intent.isTargetCurrent)
        }
    }

    override fun requestScrollToLatest() {
        if (closed) return
        mutableFollowsLatest.value = true
        val intent = HistoryNavigationIntent(sourceGeneration)
        navigationIntent = intent
        mutablePendingScrollEffect.value = null
        pendingNavigation.value = PendingNavigation.JumpToLatest(intent)
        commands.trySend(HistoryCommand.Navigate)
    }

    override fun requestScrollToStorageIndex(storageIndex: Long) =
        seek(storageIndex, HistoryNavigationIntent(sourceGeneration))

    override fun requestScrollToRow(key: HistoryRowKey) =
        seek(key.commitIndex, HistoryNavigationIntent(sourceGeneration, partIndex = key.partIndex))

    override fun requestScrollToAnchor(storageIndex: Long, generation: Long, isCurrent: () -> Boolean) {
        if (sourceGeneration != generation) return
        seek(storageIndex, HistoryNavigationIntent(generation, exactAnchor = true, isTargetCurrent = isCurrent))
    }

    override fun requestScrollToChild(childId: AgentId, event: ChildKind, generation: Long, isCurrent: () -> Boolean) {
        if (sourceGeneration != generation) return
        seek(Target.ByChild(childId, event, null, exactAnchor = true),
            HistoryNavigationIntent(generation, exactAnchor = true, isTargetCurrent = isCurrent))
    }

    private fun seek(storageIndex: Long, intent: HistoryNavigationIntent) =
        seek(Target.ByRow(storageIndex, intent.partIndex, intent.exactAnchor), intent)

    private fun seek(target: Target, intent: HistoryNavigationIntent) {
        if (closed || !intent.isTargetCurrent()) return
        navigationIntent = intent
        mutablePendingScrollEffect.value = null
        pendingNavigation.value = PendingNavigation.Seek(target, intent)
        commands.trySend(HistoryCommand.Navigate)
    }

    override fun retry() {
        if (closed) return
        if (mutableLoadState.value is AgentHistoryLoadState.Failed) {
            commands.trySend(HistoryCommand.Retry)
        }
    }

    override fun close() {
        closedState.value = true
        withdrawNavigation()
        mutableVisibleItems.value = emptyList()
        accessedItem.value = null
        scope.cancel()
        commands.close()
        previews.close()
        refreshes.close()
        replacementWindow = null
        releaseAllCachedItems()
    }

    private fun itemContext(
        generation: Long,
        head: TimelineHead = projection.currentHead(),
        creation: CreationLookup? = null,
    ): HistoryItemLoadContext =
        HistoryItemLoadContext(
            agentState = agentState,
            head = head,
            creation = creation,
            scope = scope,
            isGenerationCurrent = {
                !closed && activeGeneration == generation &&
                    sourceGeneration == generation
            },
            isAcpExpanded = { it in mutablePendingAcpExpansion.value },
            clearAcpExpansion = { callId -> mutablePendingAcpExpansion.update { it - callId } },
        )

    private fun createItem(
        descriptor: HistoryItemDescriptor,
        generation: Long,
        context: HistoryItemLoadContext = itemContext(generation),
    ): HistoryItemViewModel {
        return when (descriptor.kind) {
            HistoryItemKind.Message ->
                MessageHistoryItemViewModelImpl(descriptor.index, descriptor, context)

            HistoryItemKind.Reasoning -> {
                val reasoning = descriptor.event as StableReasoning
                val summaries = reasoning.item.summary.orEmpty()
                    .filterIsInstance<ReasoningItemReasoningSummary.SummaryText>()
                    .map { it.text }
                val summary = (if (summaries.any(String::isNotBlank)) summaries else reasoning.item.content.orEmpty()
                    .filterIsInstance<ReasoningItemContent.ReasoningText>().map { it.text }).joinToString("\n\n")
                ReasoningHistoryItemViewModel(descriptor.index, descriptor.elapsed, summary)
            }

            HistoryItemKind.Tool ->
                ToolHistoryItemViewModelImpl(descriptor.index, descriptor, context)

            HistoryItemKind.Patch ->
                PatchHistoryItemViewModelImpl(descriptor.index, descriptor, context)

            HistoryItemKind.RequestUserInput ->
                RequestUserInputHistoryItemViewModelImpl(descriptor.index, descriptor, context)

            HistoryItemKind.PlanUpdate ->
                PlanUpdateHistoryItemViewModelImpl(descriptor.index, descriptor, context)

            HistoryItemKind.ContextCompaction -> {
                val summary = (descriptor.event as? CompactionPoint.Summary)
                    ?.summary
                    ?.takeIf(String::isNotBlank)
                ContextCompactionHistoryItemViewModel(descriptor.index, descriptor.elapsed, summary)
            }

            HistoryItemKind.TurnStatus ->
                TurnStatusHistoryItemViewModel(
                    index = descriptor.index,
                    event = descriptor.event as IndexEvent.Steer.TurnAborted,
                    elapsed = descriptor.elapsed,
                )
            HistoryItemKind.Notice -> NoticeHistoryItemViewModel(
                descriptor.index, descriptor.event as IndexEvent.NoSteer, descriptor.elapsed,
            )
            HistoryItemKind.WorkEvent -> WorkEventHistoryItemViewModel(
                descriptor.index, descriptor.event as WorkCommit, descriptor.elapsed,
            )
        }
    }

    private fun materializeProjection(
        item: UnitRow,
        head: TimelineHead,
        creations: Map<HistoryRowKey, CreationLookup>,
    ): HistoryItemViewModel {
        val generation = head.revertClock.value
        return when (item) {
            is UnitRow.Stable -> itemCache.getOrPut(item.rowKey) {
                createItem(item.descriptor(), generation, itemContext(generation, head, creations[item.rowKey]))
            }
            is UnitRow.WorkGroup -> groupCache.getOrPut(item.cacheKey()) {
                WorkGroupHistoryItemViewModelImpl(
                    indexRange = item.indexRange.toLongRange(),
                    itemCount = item.itemCount,
                    groupElapsed = item.elapsed,
                    context = itemContext(generation),
                    recoverySource = agentState,
                    recoveryScope = scope,
                    childFactory = {
                        val result = projection.readAt(AgentHistoryQuery.Group(head, item.indexRange))
                        materializeGroupChildren(result as AgentHistoryResult.Group)
                    },
                )
            }
        }
    }

    private fun materializeGroupChildren(
        group: AgentHistoryResult.Group,
    ): List<Pair<HistoryRowKey, WorkGroupChildHistoryItemViewModel>> =
        group.items.asReversed().map { (row, elapsed) ->
            val descriptor = (row.commit as WorkCommit).toHistoryItemDescriptor(
                row.commitIndex, HistoryItemSource.Work, elapsed, row.createdAt, partIndex = row.partIndex,
            )
            descriptor.key to (createItem(descriptor, group.head.revertClock.value) as WorkGroupChildHistoryItemViewModel)
        }

    private fun pruneCaches(items: List<UnitRow>) {
        val retainedIndexes = items.mapNotNullTo(mutableSetOf()) { item ->
            (item as? UnitRow.Stable)?.rowKey
        }
        itemCache.keys
            .filterNot(retainedIndexes::contains)
            .forEach { index -> itemCache.remove(index)?.release() }

        val retainedGroups = items.mapNotNullTo(mutableSetOf()) { (it as? UnitRow.WorkGroup)?.cacheKey() }
        groupCache.keys
            .filterNot(retainedGroups::contains)
            .forEach { key -> groupCache.remove(key)?.collapse() }
    }

    // The window returns unsealed work as individual rows. Even before the next index
    // anchor, an event must never be presented as an independent message. Keep all
    // parts of an affected commit together, just as Group reads do.
    private fun List<UnitRow>.foldOpenEvents(): List<UnitRow> {
        val open = takeWhile { it.isWork }.filterIsInstance<UnitRow.Stable>()
        if (open.none { it.row.commit.commitType == CommitType.WorkEvent }) return this
        val range = Span(open.last().row.commitIndex, open.first().row.commitIndex)
        val group = UnitRow.WorkGroup(range, open.size, open.fold(Duration.ZERO) { time, item -> time + item.elapsed }, range.lastInclusive)
        return listOf(group) + drop(open.size)
    }

    private fun materializePages(result: AgentHistoryResult.Window): List<HistoryWindowChunk> {
        val page = result.window
        val creations = page.subagentCreations.associate { it.completion.toHistoryRowKey() to it.lookup }
        val expanded = page.expandedGroups.associate { it.anchorIndex to it.group }
        return page.items.distinctBy { it.rowKey }.foldOpenEvents().groupBy { it.rowKey.commitIndex }.values.toList().chunked(HistoryPaging.PageSize).map { groups ->
            val rows = groups.flatten()
            val items = rows.map { row ->
                val item = materializeProjection(row, result.head, creations)
                if (row is UnitRow.WorkGroup && item is WorkGroupHistoryItemViewModelImpl) {
                    expanded[row.anchorIndex]?.let { group ->
                        check(group.head == result.head)
                        item.expandWith { materializeGroupChildren(group) }
                    }
                }
                item
            }
            HistoryWindowChunk(rows, items)
        }
    }

    /** The actor owns one generation. Replace only matching parts and newly sealed open work. */
    private fun List<HistoryWindowChunk>.excluding(
        pages: List<HistoryWindowChunk>, sealedThrough: Long = 0L, previousSeal: Long = 0L,
    ): List<HistoryWindowChunk> {
        val replaced = pages.flatMap { it.projections }.mapTo(mutableSetOf()) { it.rowKey }
        return mapNotNull { chunk ->
            val retained = chunk.projections.indices.filter { position ->
                val row = chunk.projections[position]
                val sealed = row.rowKey.commitIndex > previousSeal && row.rowKey.commitIndex <= sealedThrough
                row.rowKey !in replaced && !(sealed && (row.isWork || row is UnitRow.WorkGroup))
            }
            if (retained.isEmpty()) null else if (retained.size == chunk.items.size) chunk else HistoryWindowChunk(
                retained.map(chunk.projections::get), retained.map(chunk.items::get),
            )
        }
    }

    /** Best-effort budget: never drop the viewport or its two-sided prefetch window. */
    private fun trimPages(
        pages: List<HistoryWindowChunk>,
        dropNewer: Boolean,
    ): List<HistoryWindowChunk> {
        var retained = pages
        while (retained.size > 2 && retained.sumOf { it.items.size } > HistoryPaging.MaxSize) {
            val items = retained.flatMap { it.items }
            val access = accessRange(items)
            val protected = access?.let {
                (it.first - HistoryPaging.PrefetchDistance).coerceAtLeast(0)..
                    (it.last + HistoryPaging.PrefetchDistance).coerceAtMost(items.lastIndex)
            }
            val edge = if (dropNewer) retained.first() else retained.last()
            val edgeRange = if (dropNewer) 0 until edge.items.size
                else items.size - edge.items.size until items.size
            if (protected != null && edgeRange.any { it in protected }) break
            retained = if (dropNewer) retained.drop(1) else retained.dropLast(1)
        }
        return retained
    }

    private fun releaseAllCachedItems() {
        itemCache.values.forEach(HistoryItemViewModel::release)
        itemCache.clear()
        groupCache.values.forEach(WorkGroupHistoryItemViewModelImpl::collapse)
        groupCache.clear()
    }

    /** A single actor owns one revert generation. Only a generation change cancels an in-flight page. */
    private suspend fun runHistoryLoop(generation: Long) {
        if (closed || generation != sourceGeneration) return
        var publishedWindowHead: TimelineHead? = null
        var previousSeal = 0L
        var olderCursor: Long? = null
        var newerCursor: Long? = null
        var chunks: List<HistoryWindowChunk> = emptyList()
        var typedOutput: HistoryStreamingOutput? = null
        var lastInvalidatingIndex = 0L
        var lastFailedAction: FailedHistoryAction? = null
        var publishedStructure: HistoryWindowStructure? = null

        fun currentCore() = projection.publishedCore.value?.takeIf { it.head.revertClock.value == generation }?.core

        fun publishActiveTurnDuration() {
            val start = currentCore()?.activeTurnStart
            mutableActiveTurnDuration.value = if (runningTurn.value && start != null) {
                (Clock.System.now() - start).takeIf { it >= Duration.ZERO && it.isFinite() }
            } else null
        }

        fun visibleStream(): HistoryStreamingItem? {
            val source = agentState.streaming ?: return mutableStreamingItem.value
            val phase = (source.turnState.value as? TurnState.Active)?.phase
            val current = typedOutput
            if (current != null && current.stream.revertClock.value == generation &&
                current.stream.mainTrackIndex >= lastInvalidatingIndex
            ) {
                return HistoryStreamingItem.Output(
                    typedStreamingKind(current), noLegacyStreamEvents, current,
                )
            }
            return when (phase) {
                is TurnPhase.RequestLlm -> {
                    val stream = phase.stream
                    if (stream == null || (stream.revertClock.value == generation &&
                            stream.mainTrackIndex >= lastInvalidatingIndex)
                    ) HistoryStreamingItem.Started else null
                }
                TurnPhase.Compacting -> HistoryStreamingItem.Compacting
                else -> null
            }
        }

        fun publish() {
            if (closed || generation != sourceGeneration) return
            val core = currentCore()
            lastInvalidatingIndex = maxOf(lastInvalidatingIndex, core?.lastStreamInvalidatingIndex ?: 0L)
            mutablePendingTools.value = core?.pending.orEmpty()
            val streaming = visibleStream()
            val hasOlder = olderCursor != null
            val hasNewer = newerCursor != null
            val structure = HistoryWindowStructure(chunks, generation, hasOlder, hasNewer)
            if (structure == publishedStructure) {
                publishStreamingItem(streaming)
            } else {
                publishHistoryItems(structure, streaming)
                publishedStructure = structure
            }
        }

        fun ready() {
            lastFailedAction = null
            mutableLoadState.value = AgentHistoryLoadState.Ready
        }

        fun accept(result: AgentHistoryResult.Window) {
            publishedWindowHead = result.head
            previousSeal = result.window.openBoundary.sealedThrough
            lastInvalidatingIndex = maxOf(lastInvalidatingIndex, result.lastStreamInvalidatingIndex ?: 0L)
            pruneCaches(chunks.flatMap { it.projections })
            publish()
            ready()
        }

        suspend fun read(query: WindowQuery): AgentHistoryResult.Window? {
            if (closed || generation != sourceGeneration) return null
            val request = AgentHistoryQuery.Window(query)
            val result = (if (query.atHead == null) projection.read(request) else projection.readAt(request))
                as AgentHistoryResult.Window
            if (closed) return null
            if (generation != sourceGeneration) {
                if (query is InitialWindow.Latest && result.head.revertClock.value == sourceGeneration) {
                    replacementWindow = result
                }
                return null
            }
            check(result.head.revertClock.value == generation) { "History window returned a different generation." }
            return result
        }

        fun install(result: AgentHistoryResult.Window, intent: HistoryNavigationIntent? = null) {
            val page = result.window
            val target = when (val resolution = page.targetResolution) {
                is TargetResolution.Found -> resolution.row.toHistoryRowKey()
                is TargetResolution.ScanBudgetReached -> error("History target search requires continuation at ${resolution.resumeCursor}.")
                TargetResolution.NotFound, null -> null
            }
            if (intent?.exactAnchor == true && target == null) {
                ready()
                return
            }
            val loaded = materializePages(result)
            val position = target?.let { key ->
                loaded.flatMap { it.projections }.indexOfFirst { it.rowKey == key }.also { check(it >= 0) { "Missing resolved history row $key." } }
            }
            accessedItem.value = null
            mutableVisibleItems.value = emptyList()
            chunks = loaded
            olderCursor = page.older.cursorOrNull
            newerCursor = page.newer.cursorOrNull
            // A generation refresh replaces data, not the user's follow intent. Around can
            // include newer rows (even later parts) in the same page.
            if (intent != null || position != null) {
                mutableFollowsLatest.value = newerCursor == null && (position == null || position == 0)
            }
            accept(result)
            val destination = position?.let { HistoryScrollTarget.Item(chunks.flatMap { it.items }[it]) }
                ?: HistoryScrollTarget.Latest
            if (intent != null) publishScrollEffect(intent, destination)
            else if (position != null && navigationIntent == null) {
                mutablePendingScrollEffect.value = HistoryScrollEffect(generation, destination)
            }
        }

        suspend fun loadOlder() {
            val cursor = olderCursor ?: return
            val head = publishedWindowHead ?: return
            showReadProgress(AgentHistoryLoadState.LoadingOlder)
            val result = read(WindowQuery.Older(head, cursor, HistoryPaging.PageSize)) ?: return
            val next = result.window.older.cursorOrNull
            check(next == null || next < cursor) { "Older history cursor did not advance." }
            val all = chunks + materializePages(result).excluding(chunks)
            chunks = trimPages(all, dropNewer = true)
            if (chunks.size < all.size) newerCursor = chunks.first().newestStorageIndex
            olderCursor = next
            accept(result)
        }

        suspend fun append(head: TimelineHead, cursor: Long, tail: Boolean) {
            val expand = mutablePendingAcpExpansion.value.toList()
            val query = if (tail) {
                WindowQuery.Tail(head, cursor, HistoryPaging.InitialLoadSize, expand)
            } else {
                WindowQuery.Newer(head, cursor, HistoryPaging.PageSize, expand)
            }
            val result = read(query) ?: return
            val page = result.window
            val next = page.newer.cursorOrNull
            check(next == null || next > cursor) { "Newer history cursor did not advance." }
            val loaded = materializePages(result)
            // A long tail burst or a truncated rewind must not bridge an unscanned interval.
            val gap = page.older.cursorOrNull
            val retained = if (gap != null) emptyList() else chunks.excluding(loaded, page.openBoundary.sealedThrough, previousSeal)
            val all = loaded + retained
            chunks = trimPages(all, dropNewer = false)
            val firstDropped = all.getOrNull(chunks.size)
            olderCursor = when {
                firstDropped != null -> firstDropped.newestStorageIndex
                gap != null -> gap
                retained.isEmpty() && loaded.isNotEmpty() -> olderCursor?.let {
                    minOf(it, loaded.last().projections.last().rowKey.commitIndex - 1).takeIf { index -> index > 0 }
                }
                else -> olderCursor
            }
            // Even a completely silent scan can advance the exclusive cursor without adding a row.
            newerCursor = next
            accept(result)
        }

        suspend fun loadNewer() {
            val cursor = newerCursor ?: return
            showReadProgress(AgentHistoryLoadState.LoadingNewer)
            append(projection.currentHead(), cursor, tail = false)
        }

        suspend fun refresh() {
            val head = projection.currentHead()
            val previous = publishedWindowHead
            if (previous == null) {
                val seed = replacementWindow?.takeIf { it.head.revertClock.value == generation }
                    ?: projection.initialWindow?.takeIf { it.head.revertClock.value == generation }
                replacementWindow = null
                val result = seed ?: read(InitialWindow.Latest(HistoryPaging.InitialLoadSize)) ?: return
                install(result)
                if (result.head.headIndex < projection.currentHead().headIndex) refreshes.trySend(HistoryCommand.Refresh)
                return
            }
            if (head.headIndex <= previous.headIndex) return
            if (!mutableFollowsLatest.value || newerCursor != null) {
                if (newerCursor == null) newerCursor = previous.headIndex
                publish()
                return
            }
            append(head, previous.headIndex, tail = true)
            if (projection.currentHead().headIndex > head.headIndex) delay(120)
        }

        suspend fun navigate(navigation: PendingNavigation) {
            val intent = navigation.intent
            if (!isCurrent(intent)) return
            var query: InitialWindow = when (navigation) {
                is PendingNavigation.JumpToLatest -> InitialWindow.Latest(HistoryPaging.InitialLoadSize)
                is PendingNavigation.Seek -> InitialWindow.Around(
                    RevertClock(generation), navigation.target, HistoryPaging.InitialLoadSize / 2, HistoryPaging.InitialLoadSize / 2,
                )
            }
            while (isCurrent(intent)) {
                val result = read(query) ?: return
                // Intent identity is the request sequence, including repeated seeks to the same key.
                if (!isCurrent(intent)) return
                val resolution = result.window.targetResolution
                if (resolution !is TargetResolution.ScanBudgetReached) {
                    install(result, intent)
                    return
                }
                val around = query as InitialWindow.Around
                val target = around.target as Target.ByChild
                val previous = target.beforeRowExclusive
                check(previous == null || resolution.resumeCursor < previous.commitIndex) { "Child cursor did not advance." }
                query = around.copy(target = target.copy(beforeRowExclusive = Row(resolution.resumeCursor, 0)))
            }
        }

        fun fail(action: FailedHistoryAction, failure: Throwable) {
            if (failure is CancellationException) throw failure
            if (closed || generation != sourceGeneration) return
            if (action is FailedHistoryAction.Navigate && !isCurrent(action.navigation.intent)) return
            lastFailedAction = action
            mutableLoadState.value = AgentHistoryLoadState.Failed(HistoryReadFailure(failure).message, failure)
        }

        if (activeGeneration != generation) {
            activeGeneration = generation
            withdrawNavigation(preserveGeneration = generation)
            mutableVisibleItems.value = emptyList()
            accessedItem.value = null
            mutablePendingAcpExpansion.value = emptySet()
            releaseAllCachedItems()
            mutableLoadState.value = AgentHistoryLoadState.Initializing
            publish()
        }
        olderDemandPending.value = false
        newerDemandPending.value = false
        publishActiveTurnDuration()
        try {
            refresh()
        } catch (failure: Throwable) {
            fail(FailedHistoryAction.Refresh, failure)
        }
        scheduleAccessDemand()
        while (!closed && generation == sourceGeneration) {
            val command = selectUnbiased<HistoryCommand?> {
                refreshes.onReceiveCatching { it.getOrNull() }
                commands.onReceiveCatching { it.getOrNull() }
                previews.onReceiveCatching { it.getOrNull() }
            } ?: break
            if (closed || generation != sourceGeneration) return
            var action: FailedHistoryAction = FailedHistoryAction.Refresh
            try {
                when (command) {
                    HistoryCommand.Refresh -> if (lastFailedAction == null) refresh()
                    HistoryCommand.CoreChanged -> {
                        publishActiveTurnDuration()
                        publish()
                    }
                    is HistoryCommand.LoadOlder -> {
                        action = FailedHistoryAction.LoadOlder
                        if (lastFailedAction == null && isCurrent(command.window) && needsOlder(command.window)) loadOlder()
                    }
                    is HistoryCommand.LoadNewer -> {
                        action = FailedHistoryAction.LoadNewer
                        if (lastFailedAction == null && isCurrent(command.window) && needsNewer(command.window)) loadNewer()
                    }
                    HistoryCommand.Navigate -> Unit
                    HistoryCommand.Retry -> {
                        val failed = lastFailedAction ?: continue
                        action = failed
                        when (failed) {
                            FailedHistoryAction.Refresh -> refresh()
                            FailedHistoryAction.LoadOlder -> loadOlder()
                            FailedHistoryAction.LoadNewer -> loadNewer()
                            is FailedHistoryAction.Navigate -> navigate(failed.navigation)
                        }
                        if (lastFailedAction === failed) ready()
                        refreshes.trySend(HistoryCommand.Refresh)
                    }
                    HistoryCommand.RefreshAfterExpiry -> {
                        typedOutput = null
                        if (lastFailedAction == null && mutableFollowsLatest.value && newerCursor == null) {
                            read(InitialWindow.Latest(HistoryPaging.InitialLoadSize))?.let { install(it) }
                        }
                        publish()
                    }
                    HistoryCommand.TurnChanged -> {
                        val phase = (agentState.streaming?.turnState?.value as? TurnState.Active)?.phase
                        val stream = (phase as? TurnPhase.RequestLlm)?.stream
                        if (stream == null && typedOutput != null && lastFailedAction == null) refresh()
                        if (stream != typedOutput?.stream) typedOutput = null
                        publish()
                    }
                    is HistoryCommand.StreamOutput -> {
                        val stream = command.output?.stream
                        val phase = (agentState.streaming?.turnState?.value as? TurnState.Active)?.phase
                        if (stream == null || ((phase as? TurnPhase.RequestLlm)?.stream == stream &&
                            stream.revertClock.value == generation && stream.mainTrackIndex >= lastInvalidatingIndex)
                        ) {
                            typedOutput = command.output
                            publish()
                        }
                    }
                    HistoryCommand.TickActiveTurnDuration -> publishActiveTurnDuration()
                }
            } catch (failure: Throwable) {
                fail(action, failure)
            } finally {
                if (command is HistoryCommand.LoadOlder) olderDemandPending.value = false
                if (command is HistoryCommand.LoadNewer) newerDemandPending.value = false
            }
            if (generation != sourceGeneration || closed) return
            pendingNavigation.getAndUpdate { null }?.let { navigation ->
                try {
                    navigate(navigation)
                } catch (failure: Throwable) {
                    fail(FailedHistoryAction.Navigate(navigation), failure)
                }
            }
            scheduleAccessDemand()
        }
    }

    private fun publishHistoryItems(
        structure: HistoryWindowStructure,
        streaming: HistoryStreamingItem?,
    ) {
        val (chunks, generation, hasOlder, hasNewer) = structure
        if (closed || sourceGeneration != generation) return
        val items = mutableListOf<HistoryItemViewModel>()
        val keys = mutableListOf<HistoryRowKey>()
        for (chunk in chunks) for ((position, row) in chunk.projections.withIndex()) {
            items += chunk.items[position]
            keys += row.rowKey
        }
        val current = mutableHistoryItems.value
        if (
            current.generation == generation &&
            current.items.sameIdentities(items) &&
            current.hasOlder == hasOlder &&
            current.hasNewer == hasNewer && current.keys == keys
        ) {
            publishStreamingItem(streaming)
            return
        }
        activeGeneration = generation
        mutableHistoryItems.value = HistoryItemWindowImpl(
            generation = generation,
            items = items,
            keys = keys,
            hasOlder = hasOlder,
            hasNewer = hasNewer,
            onAccess = ::registerAccess,
        )
        mutablePresentation.value = HistoryPresentation(mutableHistoryItems.value, streaming)
        mutableStreamingItem.value = streaming
        mutableVisibleItems.update { currentVisible ->
            currentVisible.filter { visible -> items.any { it === visible } }
        }
        accessedItem.value?.let { accessed ->
            if (items.none { it === accessed }) accessedItem.compareAndSet(accessed, null)
        }
        mutablePendingScrollEffect.value?.let { effect ->
            val target = effect.target
            if (effect.generation != generation ||
                (target is HistoryScrollTarget.Item && items.none { it === target.item })
            ) {
                mutablePendingScrollEffect.compareAndSet(effect, null)
            }
        }
    }

    private fun publishStreamingItem(item: HistoryStreamingItem?) {
        if (closed) return
        mutablePresentation.update { it.copy(streaming = item) }
        if (mutableStreamingItem.value == item) return
        mutableStreamingItem.value = item
    }
}

public actual fun createAgentHistoryViewModel(
    source: AgentHistorySource,
    ownerScope: CoroutineScope,
    running: StateFlow<Boolean>,
    canRevertAndFork: StateFlow<Boolean>,
): AgentHistoryViewModel = AgentHistoryViewModelImpl(source, ownerScope, running, canRevertAndFork)

private val HistoryItemViewModel.storageIndex: Long
    get() = when (this) {
        is MessageHistoryItemViewModel -> index
        is ReasoningHistoryItemViewModel -> index
        is ToolHistoryItemViewModel -> index
        is RequestUserInputHistoryItemViewModel -> index
        is PatchHistoryItemViewModel -> index
        is PlanUpdateHistoryItemViewModel -> index
        is ContextCompactionHistoryItemViewModel -> index
        is TurnStatusHistoryItemViewModel -> index
        is NoticeHistoryItemViewModel -> index
        is WorkEventHistoryItemViewModel -> index
        is WorkGroupHistoryItemViewModel -> indexRange.last
    }

private data class GroupKey(
    val anchorIndex: Long,
    val range: Span,
)

private fun UnitRow.WorkGroup.cacheKey() = GroupKey(anchorIndex, indexRange)

private sealed interface HistoryCommand {
    data object Refresh : HistoryCommand
    data object CoreChanged : HistoryCommand
    data class LoadOlder(val window: HistoryItemWindowImpl) : HistoryCommand
    data class LoadNewer(val window: HistoryItemWindowImpl) : HistoryCommand
    data object Navigate : HistoryCommand
    data object Retry : HistoryCommand
    data object TurnChanged : HistoryCommand
    data object RefreshAfterExpiry : HistoryCommand
    data class StreamOutput(val output: HistoryStreamingOutput?) : HistoryCommand
    data object TickActiveTurnDuration : HistoryCommand
}

private sealed interface FailedHistoryAction {
    data object Refresh : FailedHistoryAction
    data object LoadOlder : FailedHistoryAction
    data object LoadNewer : FailedHistoryAction
    data class Navigate(val navigation: PendingNavigation) : FailedHistoryAction
}

private sealed interface PendingNavigation {
    val intent: HistoryNavigationIntent
    data class JumpToLatest(override val intent: HistoryNavigationIntent) : PendingNavigation
    data class Seek(val target: Target, override val intent: HistoryNavigationIntent) : PendingNavigation
}

private class HistoryNavigationIntent(
    val generation: Long,
    val exactAnchor: Boolean = false,
    val isTargetCurrent: () -> Boolean = { true },
    val partIndex: Int? = null,
)

private class HistoryItemWindowImpl(
    override val generation: Long,
    val items: List<HistoryItemViewModel>,
    override val hasOlder: Boolean,
    override val hasNewer: Boolean,
    private val onAccess: (HistoryItemWindowImpl, Int) -> Unit,
    val keys: List<HistoryRowKey> = emptyList(),
) : HistoryItemWindow {
    override val size: Int = items.size

    override fun peek(index: Int): HistoryItemViewModel = items[index]
    override fun keyAt(index: Int): HistoryRowKey = keys[index]
    override fun get(index: Int): HistoryItemViewModel {
        val item = items[index]
        onAccess(this, index)
        return item
    }

    fun containsStableIndex(index: Long): Boolean =
        items.any { item ->
            when (item) {
                is WorkGroupHistoryItemViewModel -> index in item.indexRange
                else -> item.storageIndex == index
            }
        }

    fun containsSubagent(rowKey: HistoryRowKey, childAgentId: AgentId): Boolean =
        items.indices.any { position ->
            val keyMatches = if (position < keys.size) keys[position] == rowKey else false
            val item = items[position] as? MessageHistoryItemViewModel ?: return@any false
            if (!keyMatches && item.rowKey != rowKey) return@any false
            val event = (item.state.value as? MessageHistoryItemState.Ready)?.event ?: return@any false
            when (event) {
                is IndexEvent.NoSteer.SubagentCreated -> event.childAgentId == childAgentId
                is StableSubagentCompletedEvent -> event.childAgentId == childAgentId
                else -> false
            }
        }
}

private data class HistoryWindowChunk(
    val projections: List<UnitRow>,
    val items: List<HistoryItemViewModel>,
) {
    init {
        require(projections.isNotEmpty())
        require(projections.size == items.size)
    }

    val newestStorageIndex: Long = projections.first().rowKey.commitIndex
}

private data class HistoryWindowStructure(
    val chunks: List<HistoryWindowChunk>,
    val generation: Long,
    val hasOlder: Boolean,
    val hasNewer: Boolean,
)

private fun List<HistoryItemViewModel>.sameIdentities(
    other: List<HistoryItemViewModel>,
): Boolean =
    size == other.size && indices.all { index -> this[index] === other[index] }
