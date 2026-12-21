package io.github.stream29.kodex.cli.history

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatch
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReadMediaResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReasoning
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.WorkCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryQuery
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryResult
import io.github.stream29.kodex.agentstorage.contract.Boundary
import io.github.stream29.kodex.agentstorage.contract.ChildKind
import io.github.stream29.kodex.agentstorage.contract.CreationLookup
import io.github.stream29.kodex.agentstorage.contract.ExpandedProgressNote
import io.github.stream29.kodex.agentstorage.contract.HistoryPaging
import io.github.stream29.kodex.agentstorage.contract.InitialWindow
import io.github.stream29.kodex.agentstorage.contract.PositionSpan
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.Row
import io.github.stream29.kodex.agentstorage.contract.Span
import io.github.stream29.kodex.agentstorage.contract.Target
import io.github.stream29.kodex.agentstorage.contract.TargetResolution
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.UnitRow
import io.github.stream29.kodex.agentstorage.contract.WindowQuery
import io.github.stream29.kodex.agentstorage.contract.WorkItem
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.app.history.contract.AgentHistoryLoadState
import io.github.stream29.kodex.app.history.contract.AgentHistoryViewModel
import io.github.stream29.kodex.app.history.contract.HistoryItemWindow
import io.github.stream29.kodex.app.history.contract.HistoryLiveTailState
import io.github.stream29.kodex.app.history.contract.HistoryPresentation
import io.github.stream29.kodex.app.history.contract.HistoryReadFailure
import io.github.stream29.kodex.app.history.contract.HistoryRowKey
import io.github.stream29.kodex.app.history.contract.HistoryScrollEffect
import io.github.stream29.kodex.app.history.contract.HistoryScrollTarget
import io.github.stream29.kodex.app.history.contract.HistoryStreamingItem
import io.github.stream29.kodex.app.history.contract.HistoryStreamingOutput
import io.github.stream29.kodex.app.history.contract.HistoryStreamingSegment
import io.github.stream29.kodex.app.history.contract.HistoryStreamingWorkGroupKey
import io.github.stream29.kodex.app.history.contract.hasLeadingOpenWork
import io.github.stream29.kodex.app.history.contract.projectSegments
import io.github.stream29.kodex.app.history.contract.item.ContextCompactionHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.HistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.HistoryMessageEvent
import io.github.stream29.kodex.app.history.contract.item.MessageHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.NoticeHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.PatchHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.PlanUpdateHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.ProgressNoteHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.ProgressNoteHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.ReasoningHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.RequestUserInputHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.ToolHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.TurnStatusHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.WorkEventHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.WorkGroupChildHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.WorkGroupHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.WorkGroupHistoryItemViewModel
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.ReasoningItemContent
import io.github.stream29.kodex.openai.ReasoningItemReasoningSummary
import io.github.stream29.kodex.utils.coroutines.observeReadRecovery
import kotlin.time.Clock
import kotlin.time.Duration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.FlowCollector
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
    private val refreshes = Channel<HistoryCommand.Refresh>(Channel.CONFLATED)
    private val structureChanges = Channel<Unit>(Channel.CONFLATED)
    private val olderDemandPending = MutableStateFlow(false)
    private val newerDemandPending = MutableStateFlow(false)
    private val accessedItem = MutableStateFlow<HistoryItemViewModel?>(null)
    private val projection = agentState.projection
    private val sourceGeneration: Long get() = projection.currentHead().revertClock.value
    private var activeGeneration = sourceGeneration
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
    private val progressNoteGroupCache = mutableMapOf<ProgressNoteGroupKey, ProgressNoteHistoryItemViewModelImpl>()
    private val openWorkGroupCache = mutableMapOf<HistoryPosition?, OpenWorkGroupHistoryItemViewModelImpl>()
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

    private val mutableStreamingCollapseScope = MutableStateFlow(StreamingCollapseScope(generation = activeGeneration))

    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    override val collapsedStreamingWorkGroups: StateFlow<Set<HistoryStreamingWorkGroupKey>> =
        object : StateFlow<Set<HistoryStreamingWorkGroupKey>> {
            override val value: Set<HistoryStreamingWorkGroupKey>
                get() = mutableStreamingCollapseScope.value.collapsed
            override val replayCache: List<Set<HistoryStreamingWorkGroupKey>>
                get() = listOf(value)
            override suspend fun collect(collector: FlowCollector<Set<HistoryStreamingWorkGroupKey>>): Nothing {
                mutableStreamingCollapseScope.map { it.collapsed }.distinctUntilChanged().collect(collector)
                error("Streaming work group collapse state cannot complete")
            }
        }

    override fun setStreamingWorkGroupCollapsed(key: HistoryStreamingWorkGroupKey, collapsed: Boolean) {
        if (closed || sourceGeneration != key.generation) return
        mutableStreamingCollapseScope.update { current ->
            if (closed ||
                sourceGeneration != key.generation ||
                current.generation != key.generation ||
                current.streamIdentity == null ||
                current.streamIdentity != key.streamIdentity
            ) {
                current
            } else if (collapsed) {
                if (key.afterMessagePartIndex !in current.standaloneWorkSegments || key in current.collapsed) current
                else current.copy(collapsed = current.collapsed + key)
            } else {
                if (key !in current.collapsed) current
                else current.copy(collapsed = current.collapsed - key)
            }
        }
    }

    private fun syncStreamingCollapseScope(
        generation: Long,
        streaming: HistoryStreamingItem?,
        liveTailDepth: Int,
    ) {
        val output = streaming as? HistoryStreamingItem.Output
        val identity = output?.streamingScopeIdentity()
        val standaloneWorkSegments = buildSet<UInt?> {
            output?.projectSegments()?.forEach { segment ->
                if (segment is HistoryStreamingSegment.Work &&
                    (segment.afterMessagePartIndex != null || liveTailDepth == 0)
                ) {
                    add(segment.afterMessagePartIndex)
                }
            }
        }
        mutableStreamingCollapseScope.update { current ->
            if (identity == null || current.generation != generation || current.streamIdentity != identity) {
                StreamingCollapseScope(
                    generation = generation,
                    streamIdentity = identity,
                    standaloneWorkSegments = standaloneWorkSegments,
                    collapsed = emptySet(),
                )
            } else {
                val retained = if (current.collapsed.isEmpty()) {
                    current.collapsed
                } else {
                    current.collapsed.filterTo(mutableSetOf()) { it.afterMessagePartIndex in standaloneWorkSegments }
                }
                if (current.standaloneWorkSegments == standaloneWorkSegments && current.collapsed == retained) {
                    current
                } else {
                    current.copy(standaloneWorkSegments = standaloneWorkSegments, collapsed = retained)
                }
            }
        }
    }

    override fun setPendingAcpExpanded(generation: Long, toolCallId: String, expanded: Boolean) {
        if (closed || activeGeneration != generation || sourceGeneration != generation) return
        if (mutablePendingTools.value.none { it is PendingAcpToolCall && it.toolCallId == toolCallId }) return
        mutablePendingAcpExpansion.update { ids -> if (expanded) ids + toolCallId else ids - toolCallId }
        fun syncItem(item: HistoryItemViewModel) {
            when (item) {
                is ToolHistoryItemViewModelImpl -> if (item.historyCallId == toolCallId) {
                    if (expanded) item.expand() else item.collapse()
                }
                is PatchHistoryItemViewModelImpl -> if (item.historyCallId == toolCallId) {
                    if (expanded) item.expand() else item.collapse()
                }
                is ProgressNoteHistoryItemViewModelImpl -> {
                    (item.state.value as? ProgressNoteHistoryItemState.Expanded)?.children?.forEach(::syncItem)
                }
                is WorkGroupHistoryItemViewModelImpl -> {
                    (item.state.value as? WorkGroupHistoryItemState.Expanded)?.children?.forEach(::syncItem)
                }
                else -> Unit
            }
        }
        itemCache.values.forEach(::syncItem)
        progressNoteGroupCache.values.forEach(::syncItem)
        groupCache.values.forEach(::syncItem)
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

    private fun accessRangeInChunks(
        items: List<HistoryItemViewModel>,
        projections: List<UnitRow>,
        sealedThrough: HistoryPosition?,
        openWorkGroup: OpenWorkGroupHistoryItemViewModelImpl?,
    ): IntRange? {
        val accessed = accessedItem.value
        val visible = mutableVisibleItems.value
        if (accessed == null && visible.isEmpty()) return null
        fun matchesTarget(position: Int, target: HistoryItemViewModel): Boolean {
            val item = items[position]
            if (item === target) return true
            if (openWorkGroup != null && target === openWorkGroup && projections[position].isInOpenSpan(sealedThrough)) {
                return true
            }
            return when (item) {
                is WorkGroupHistoryItemViewModelImpl -> item.containsMaterializedChild(target)
                is ProgressNoteHistoryItemViewModelImpl -> item.containsMaterializedChild(target)
                else -> false
            }
        }
        val positions = items.indices.filter { position ->
            (accessed != null && matchesTarget(position, accessed)) ||
                visible.any { matchesTarget(position, it) }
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
        val image = if (attachmentIndex == null) {
            val result = projection.readAt(
                AgentHistoryQuery.Group(head, PositionSpan.ofCommit(commitIndex)),
            ) as AgentHistoryResult.Group
            val record = result.items.singleOrNull()?.row?.commit as? StableReadMedia
            (record?.result as? StableReadMediaResult.Success)?.output?.imageUrl
        } else {
            val result = projection.readAt(
                AgentHistoryQuery.IndexPage(head, Span(commitIndex, commitIndex), limit = 1),
            ) as AgentHistoryResult.IndexPage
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
        seek(
            Target.ByChild(childId, event, null, exactAnchor = true),
            HistoryNavigationIntent(generation, exactAnchor = true, isTargetCurrent = isCurrent),
        )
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
        mutableStreamingCollapseScope.update {
            it.copy(streamIdentity = null, standaloneWorkSegments = emptySet(), collapsed = emptySet())
        }
        scope.cancel()
        commands.close()
        previews.close()
        refreshes.close()
        structureChanges.close()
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
            HistoryItemKind.Message -> MessageHistoryItemViewModelImpl(
                index = descriptor.index,
                message = checkNotNull(HistoryMessageEvent.fromOrNull(descriptor.event as IndexCommit)) {
                    "History item ${descriptor.index} is not a conversation message: ${descriptor.event.commitType.wireName}"
                },
                descriptor = descriptor,
                context = context,
            )

            HistoryItemKind.ProgressNote -> {
                val commit = descriptor.event as IndexEvent.NoSteer.ProgressNote
                ProgressNoteHistoryItemViewModelImpl(
                    commitIndex = descriptor.index,
                    partIndex = descriptor.partIndex,
                    message = commit.message,
                    workItemCount = 0,
                    elapsed = descriptor.elapsed,
                    context = context,
                    onToggleOpen = { commands.trySend(HistoryCommand.ToggleOpenProgressNote(descriptor.key, generation)) },
                    onStructureChanged = { structureChanges.trySend(Unit) },
                    todo = commit.todo,
                    childFactory = { emptyList() },
                )
            }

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

            HistoryItemKind.RequestUserInput -> RequestUserInputHistoryItemViewModel(
                index = descriptor.index,
                event = descriptor.event as StableAskUserEvent,
                elapsed = descriptor.elapsed,
                agentId = context.agentId,
            )

            HistoryItemKind.PlanUpdate -> PlanUpdateHistoryItemViewModel(
                index = descriptor.index,
                event = descriptor.event as IndexEvent.NoSteer.PlanUpdate,
                elapsed = descriptor.elapsed,
            )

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

    private fun createProgressNoteGroup(
        note: UnitRow.ProgressNote,
        head: TimelineHead,
        preExpanded: ExpandedProgressNote? = null,
    ): ProgressNoteHistoryItemViewModelImpl {
        val commit = note.row.commit as IndexEvent.NoSteer.ProgressNote
        val generation = head.revertClock.value
        val vm = ProgressNoteHistoryItemViewModelImpl(
            commitIndex = note.row.commitIndex,
            partIndex = note.row.partIndex,
            message = commit.message,
            workItemCount = note.itemCount,
            elapsed = note.elapsed,
            context = itemContext(generation, head),
            workPositionRange = note.workPositionRange,
            onStructureChanged = { structureChanges.trySend(Unit) },
            todo = commit.todo,
            recoverySource = agentState,
            recoveryScope = scope,
            childFactory = {
                val range = checkNotNull(note.workPositionRange)
                val result = projection.readAt(AgentHistoryQuery.Group(head, range)) as AgentHistoryResult.Group
                materializeWorkItems(result.items, generation)
            },
        )
        if (preExpanded != null) {
            vm.expandImmediately(materializeWorkItems(preExpanded.items, generation), notifyStructure = false)
        }
        return vm
    }

    private fun materializeWorkItems(
        items: List<WorkItem>,
        generation: Long,
    ): List<Pair<HistoryRowKey, WorkGroupChildHistoryItemViewModel>> =
        items.asReversed().map { (row, elapsed) ->
            val descriptor = (row.commit as WorkCommit).toHistoryItemDescriptor(
                row.commitIndex, HistoryItemSource.Work, elapsed, row.createdAt, partIndex = row.partIndex,
            )
            descriptor.key to (createItem(descriptor, generation) as WorkGroupChildHistoryItemViewModel)
        }

    private fun materializeGroupChildren(
        group: AgentHistoryResult.Group,
        expandedNotes: List<ExpandedProgressNote> = emptyList(),
    ): List<Pair<HistoryRowKey, WorkGroupChildHistoryItemViewModel>> {
        val expandedByKey = expandedNotes.associateBy { it.row.toHistoryRowKey() }
        val noteChildren = group.progressNotes.asReversed().map { note ->
            note.rowKey to createProgressNoteGroup(note, group.head, expandedByKey[note.rowKey])
        }
        val leadingChildren = materializeWorkItems(group.items, group.head.revertClock.value)
        return noteChildren + leadingChildren
    }

    private fun applyExpandedProgressNotes(
        group: WorkGroupHistoryItemViewModelImpl,
        expandedNotes: List<ExpandedProgressNote>,
        generation: Long,
    ) {
        if (expandedNotes.isEmpty()) return
        val current = group.state.value as? WorkGroupHistoryItemState.Expanded ?: return
        val byKey = expandedNotes.associateBy { it.row.toHistoryRowKey() }
        for (child in current.children) {
            val note = child as? ProgressNoteHistoryItemViewModelImpl ?: continue
            val preExpanded = byKey[note.rowKey] ?: continue
            note.expandImmediately(materializeWorkItems(preExpanded.items, generation), notifyStructure = false)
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
            is UnitRow.ProgressNote -> progressNoteGroupCache.getOrPut(item.cacheKey()) {
                createProgressNoteGroup(item, head)
            }
            is UnitRow.WorkGroup -> groupCache.getOrPut(item.cacheKey()) {
                WorkGroupHistoryItemViewModelImpl(
                    positionRange = item.positionRange,
                    itemCount = item.itemCount,
                    progressNoteCount = item.progressNoteCount,
                    groupElapsed = item.elapsed,
                    context = itemContext(generation, head),
                    onStructureChanged = { structureChanges.trySend(Unit) },
                    recoverySource = agentState,
                    recoveryScope = scope,
                    childFactory = {
                        val result = projection.readAt(AgentHistoryQuery.Group(head, item.positionRange))
                        materializeGroupChildren(result as AgentHistoryResult.Group)
                    },
                )
            }
        }
    }

    private fun pruneCaches(items: List<UnitRow>) {
        val retainedStable = items.mapNotNullTo(mutableSetOf()) { (it as? UnitRow.Stable)?.rowKey }
        itemCache.keys
            .filterNot(retainedStable::contains)
            .forEach { key -> itemCache.remove(key)?.release() }

        val retainedGroups = items.mapNotNullTo(mutableSetOf()) { (it as? UnitRow.WorkGroup)?.cacheKey() }
        groupCache.keys
            .filterNot(retainedGroups::contains)
            .forEach { key -> groupCache.remove(key)?.collapse() }

        val retainedNotes = items.mapNotNullTo(mutableSetOf()) { (it as? UnitRow.ProgressNote)?.cacheKey() }
        progressNoteGroupCache.keys
            .filterNot(retainedNotes::contains)
            .forEach { key -> progressNoteGroupCache.remove(key)?.release() }
    }

    private fun materializePages(result: AgentHistoryResult.Window): List<HistoryWindowChunk> {
        val page = result.window
        val creations = page.subagentCreations.associate { it.completion.toHistoryRowKey() to it.lookup }
        val expandedByAnchor = page.expandedGroups.associateBy { it.anchorPosition }
        return page.items.distinctBy { it.rowKey }.groupBy { it.rowKey.commitIndex }.values.toList().chunked(HistoryPaging.PageSize).map { groups ->
            val rows = groups.flatten()
            val items = rows.map { row ->
                val item = materializeProjection(row, result.head, creations)
                if (row is UnitRow.WorkGroup && item is WorkGroupHistoryItemViewModelImpl) {
                    expandedByAnchor[row.anchorPosition]?.let { expanded ->
                        check(expanded.group.head == result.head)
                        if (item.state.value is WorkGroupHistoryItemState.Expanded) {
                            applyExpandedProgressNotes(item, expanded.expandedProgressNotes, result.head.revertClock.value)
                        } else {
                            item.expandImmediately(
                                materializeGroupChildren(expanded.group, expanded.expandedProgressNotes),
                                notifyStructure = false,
                            )
                        }
                    }
                }
                item
            }
            HistoryWindowChunk(rows, items)
        }
    }

    /** The actor owns one generation. Replace matching rows, newly folded open-note work, and newly sealed open spans. */
    private fun List<HistoryWindowChunk>.excluding(
        pages: List<HistoryWindowChunk>,
        batch: Boundary? = null,
        previousSeal: HistoryPosition? = null,
        previousOpenProgressNote: Row? = null,
    ): List<HistoryWindowChunk> {
        val loadedRows = pages.flatMap { it.projections }
        val replaced = loadedRows.mapTo(mutableSetOf()) { it.rowKey }
        val loadedNoteRanges = loadedRows.mapNotNull { (it as? UnitRow.ProgressNote)?.workPositionRange }
        val nextSeal = batch?.sealedThrough
        val newlyFoldedNote = previousOpenProgressNote?.takeIf { prev ->
            (nextSeal == null || prev.position > nextSeal) &&
                batch?.openProgressNote?.let { latest -> prev.position < latest.position } == true
        }?.position
        return mapNotNull { chunk ->
            val retained = chunk.projections.indices.filter { position ->
                val row = chunk.projections[position]
                val key = row.rowKey
                val rowPos = row.position
                val sealed = batch != null &&
                    nextSeal != null &&
                    (previousSeal == null || rowPos > previousSeal) &&
                    rowPos <= nextSeal
                val coveredByLoadedNote = row.isWork && loadedNoteRanges.any { rowPos in it }
                val foldedAfterPreviousNote = newlyFoldedNote != null && row.isWork && rowPos > newlyFoldedNote
                key !in replaced &&
                    !(sealed && (row.isOpenSpanMember || row is UnitRow.WorkGroup)) &&
                    !coveredByLoadedNote &&
                    !foldedAfterPreviousNote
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
        sealedThrough: HistoryPosition?,
        openWorkGroup: OpenWorkGroupHistoryItemViewModelImpl?,
    ): List<HistoryWindowChunk> {
        var retained = pages
        while (retained.size > 2) {
            val hasOpen = retained.any { chunk -> chunk.projections.any { it.isInOpenSpan(sealedThrough) } }
            val extra = if (hasOpen) 1 else 0
            if (retained.sumOf { it.items.size } + extra <= HistoryPaging.MaxSize) break
            val items = retained.flatMap { it.items }
            val projections = retained.flatMap { it.projections }
            val access = accessRangeInChunks(items, projections, sealedThrough, openWorkGroup)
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
        progressNoteGroupCache.values.forEach(ProgressNoteHistoryItemViewModelImpl::release)
        progressNoteGroupCache.clear()
        openWorkGroupCache.values.forEach(OpenWorkGroupHistoryItemViewModelImpl::release)
        openWorkGroupCache.clear()
    }

    /** A single actor owns one revert generation. Only a generation change cancels an in-flight page. */
    private suspend fun runHistoryLoop(generation: Long) {
        if (closed || generation != sourceGeneration) return
        var publishedWindowHead: TimelineHead? = null
        var boundary: Boundary? = null
        var olderCursor: Long? = null
        var newerCursor: Long? = null
        var chunks: List<HistoryWindowChunk> = emptyList()
        var openWorkGroupCollapsed = false
        var collapsedOpenProgressNote: HistoryRowKey? = null
        var structureVersion = 0L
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
            mutablePendingTools.value = core?.state?.pending.orEmpty()
            val streaming = visibleStream()
            val hasOlder = olderCursor != null
            val hasNewer = newerCursor != null
            val sealedThrough = boundary?.sealedThrough
            val openNoteKey = boundary?.openProgressNote?.toHistoryRowKey()
            val openNoteSummary = boundary?.openProgressNoteSummary
            val openWorkGroupSummary = boundary?.openWorkGroupSummary
            val openPendingCount = boundary?.openPendingCount ?: 0
            val openNoteCollapsed = openNoteKey != null && collapsedOpenProgressNote == openNoteKey
            val hasLeadingStreamWork = !hasNewer && streaming?.hasLeadingOpenWork() == true

            val openPairs = collectOpenPairs(chunks, sealedThrough)
            if (openNoteKey != null) {
                val openItem = itemCache[openNoteKey] as? ProgressNoteHistoryItemViewModelImpl
                val snapshotIndex = if (hasNewer) {
                    chunks.firstOrNull()?.newestStorageIndex ?: openNoteKey.commitIndex
                } else {
                    publishedWindowHead?.headIndex ?: openNoteKey.commitIndex
                }
                openItem?.updateOpenState(
                    expanded = !openNoteCollapsed,
                    committedWorkCount = openNoteSummary?.itemCount ?: 0,
                    pendingWorkCount = openPendingCount,
                    hasLiveTail = !hasNewer && (openPendingCount > 0 || hasLeadingStreamWork),
                    elapsed = openNoteSummary?.elapsed ?: Duration.ZERO,
                    snapshotIndex = snapshotIndex,
                )
            }
            val openWorkGroup = if (openPairs.isEmpty() || openWorkGroupSummary == null) {
                if (openWorkGroupCache.isNotEmpty()) {
                    openWorkGroupCache.values.forEach(OpenWorkGroupHistoryItemViewModelImpl::release)
                    openWorkGroupCache.clear()
                }
                null
            } else {
                val existing = openWorkGroupCache[sealedThrough]
                if (existing != null) {
                    existing.updateOpenState(
                        range = openWorkGroupSummary.positionRange,
                        expanded = !openWorkGroupCollapsed,
                        committedWorkCount = openWorkGroupSummary.itemCount,
                        pendingWorkCount = openPendingCount,
                        progressNoteCount = openWorkGroupSummary.progressNoteCount,
                        elapsed = openWorkGroupSummary.elapsed,
                    )
                    existing
                } else {
                    openWorkGroupCache.values.forEach(OpenWorkGroupHistoryItemViewModelImpl::release)
                    openWorkGroupCache.clear()
                    val initial = WorkGroupHistoryItemState.Open(
                        expanded = !openWorkGroupCollapsed,
                        committedWorkCount = openWorkGroupSummary.itemCount,
                        pendingWorkCount = openPendingCount,
                        progressNoteCount = openWorkGroupSummary.progressNoteCount,
                        elapsed = openWorkGroupSummary.elapsed,
                    )
                    OpenWorkGroupHistoryItemViewModelImpl(
                        initialRange = openWorkGroupSummary.positionRange,
                        initialState = initial,
                        context = itemContext(generation),
                        onSetExpanded = { expanded ->
                            commands.trySend(HistoryCommand.SetOpenWorkGroupExpanded(sealedThrough, generation, expanded))
                        },
                    ).also { openWorkGroupCache[sealedThrough] = it }
                }
            }
            val liveTailState = when {
                hasNewer || openWorkGroup == null -> HistoryLiveTailState.Unowned
                openWorkGroupCollapsed -> HistoryLiveTailState(visible = false, depth = if (openNoteKey != null) 2 else 1)
                openNoteKey == null -> HistoryLiveTailState(visible = true, depth = 1)
                openNoteCollapsed -> HistoryLiveTailState(visible = false, depth = 2)
                else -> HistoryLiveTailState(visible = true, depth = 2)
            }
            val structure = HistoryWindowStructure(
                chunks = chunks,
                generation = generation,
                hasOlder = hasOlder,
                hasNewer = hasNewer,
                structureVersion = structureVersion,
                sealedThrough = sealedThrough,
                openWorkGroupCollapsed = openWorkGroupCollapsed,
                openNoteKey = openNoteKey,
                openNoteCollapsed = openNoteCollapsed,
                liveTailState = liveTailState,
            )
            // Stream tokens and pending count updates refresh heading flows without walking virtualized rows.
            if (structure == publishedStructure) {
                publishStreamingItem(generation, streaming, structure.liveTailState.depth)
            } else {
                publishHistoryItems(structure, openWorkGroup, streaming)
                publishedStructure = structure
            }
        }

        fun ready() {
            lastFailedAction = null
            mutableLoadState.value = AgentHistoryLoadState.Ready
        }

        fun accept(result: AgentHistoryResult.Window, updateBoundary: Boolean = true) {
            publishedWindowHead = result.head
            lastInvalidatingIndex = maxOf(lastInvalidatingIndex, result.lastStreamInvalidatingIndex ?: 0L)
            if (updateBoundary) {
                val next = result.window.openBoundary
                val prev = boundary
                if (prev != null && next.sealedThrough != prev.sealedThrough) {
                    openWorkGroupCollapsed = false
                    collapsedOpenProgressNote = null
                } else if (next.openProgressNote != prev?.openProgressNote) {
                    collapsedOpenProgressNote = null
                }
                boundary = next
            }
            structureVersion++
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
            val targetPos = target?.toPositionOrNull()
            val nextSeal = page.openBoundary.sealedThrough
            if (targetPos != null && (nextSeal == null || targetPos > nextSeal)) {
                openWorkGroupCollapsed = false
            }
            accessedItem.value = null
            mutableVisibleItems.value = emptyList()
            chunks = loaded
            olderCursor = page.older.cursorOrNull
            newerCursor = page.newer.cursorOrNull
            accept(result)
            if (closed || generation != sourceGeneration) return
            val window = mutableHistoryItems.value
            val position = target?.let { key ->
                (0 until window.size).firstOrNull { window.keyAt(it) == key }
                    ?: error("Missing resolved history row $key.")
            }
            // A generation refresh replaces data, not the user's follow intent. Around can
            // include newer rows (even later parts) in the same page.
            if (intent != null || position != null) {
                mutableFollowsLatest.value = newerCursor == null && (position == null || position == 0)
            }
            val destination = position?.let { HistoryScrollTarget.Item(window.peek(it)) }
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
            val currentSeal = boundary?.sealedThrough ?: result.window.openBoundary.sealedThrough
            chunks = trimPages(all, dropNewer = true, sealedThrough = currentSeal, openWorkGroup = openWorkGroupCache[currentSeal])
            if (chunks.size < all.size) newerCursor = chunks.first().newestStorageIndex
            olderCursor = next
            accept(result, updateBoundary = false)
        }

        suspend fun append(head: TimelineHead, cursor: Long, tail: Boolean) {
            val previousSeal = boundary?.sealedThrough
            val previousOpenNote = boundary?.openProgressNote?.takeIf { it.commitIndex <= cursor }
            val expand = mutablePendingAcpExpansion.value.toList()
            val query = if (tail) {
                WindowQuery.Tail(head, cursor, HistoryPaging.InitialLoadSize, expand, previousOpenNote)
            } else {
                WindowQuery.Newer(head, cursor, HistoryPaging.PageSize, expand, previousOpenNote)
            }
            val result = read(query) ?: return
            val page = result.window
            val next = page.newer.cursorOrNull
            check(next == null || next > cursor) { "Newer history cursor did not advance." }
            val loaded = materializePages(result)
            // A long tail burst or a truncated rewind must not bridge an unscanned interval.
            val gap = page.older.cursorOrNull
            val retained = if (gap != null) {
                emptyList()
            } else {
                chunks.excluding(loaded, page.openBoundary, previousSeal, previousOpenNote)
            }
            val all = loaded + retained
            val nextSeal = page.openBoundary.sealedThrough
            chunks = trimPages(all, dropNewer = false, sealedThrough = nextSeal, openWorkGroup = openWorkGroupCache[nextSeal])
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
            syncStreamingCollapseScope(generation, streaming = null, liveTailDepth = 0)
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
                structureChanges.onReceiveCatching { if (it.isSuccess) HistoryCommand.StructureChanged else null }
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
                    is HistoryCommand.SetOpenWorkGroupExpanded -> {
                        val currentSeal = boundary?.sealedThrough
                        if (command.generation == generation &&
                            command.sealedThrough == currentSeal &&
                            openWorkGroupCache[currentSeal] != null
                        ) {
                            val nextCollapsed = !command.expanded
                            if (openWorkGroupCollapsed != nextCollapsed) {
                                openWorkGroupCollapsed = nextCollapsed
                                structureVersion++
                                publish()
                            }
                        }
                    }
                    is HistoryCommand.ToggleOpenProgressNote -> {
                        val item = itemCache[command.key] as? ProgressNoteHistoryItemViewModelImpl
                        val openKey = boundary?.openProgressNote?.toHistoryRowKey()
                        if (command.generation == generation &&
                            command.key == openKey &&
                            item?.state?.value is ProgressNoteHistoryItemState.Open &&
                            mutableHistoryItems.value.items.any { it === item }
                        ) {
                            collapsedOpenProgressNote = openKey.takeUnless { it == collapsedOpenProgressNote }
                            structureVersion++
                            publish()
                        }
                    }
                    HistoryCommand.StructureChanged -> {
                        structureVersion++
                        publish()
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
        openWorkGroup: OpenWorkGroupHistoryItemViewModelImpl?,
        streaming: HistoryStreamingItem?,
    ) {
        val generation = structure.generation
        if (closed || sourceGeneration != generation) return
        val projected = projectVisibleRows(
            chunks = structure.chunks,
            sealedThrough = structure.sealedThrough,
            openWorkGroup = openWorkGroup,
            openWorkGroupCollapsed = structure.openWorkGroupCollapsed,
            openNoteKey = structure.openNoteKey,
            openNoteCollapsed = structure.openNoteCollapsed,
        )
        val items = projected.items
        val keys = projected.keys
        val depths = projected.depths
        val current = mutableHistoryItems.value
        if (
            current.generation == generation &&
            current.items.sameIdentities(items) &&
            current.hasOlder == structure.hasOlder &&
            current.hasNewer == structure.hasNewer &&
            current.keys == keys &&
            current.depths == depths &&
            current.liveTailState == structure.liveTailState
        ) {
            publishStreamingItem(generation, streaming, structure.liveTailState.depth)
            return
        }
        activeGeneration = generation
        syncStreamingCollapseScope(generation, streaming, structure.liveTailState.depth)
        mutableHistoryItems.value = HistoryItemWindowImpl(
            generation = generation,
            items = items,
            keys = keys,
            depths = depths,
            hasOlder = structure.hasOlder,
            hasNewer = structure.hasNewer,
            liveTailState = structure.liveTailState,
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

    private fun publishStreamingItem(
        generation: Long,
        item: HistoryStreamingItem?,
        liveTailDepth: Int,
    ) {
        if (closed) return
        syncStreamingCollapseScope(generation, item, liveTailDepth)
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

private fun collectOpenPairs(
    chunks: List<HistoryWindowChunk>,
    sealedThrough: HistoryPosition?,
): List<Pair<UnitRow, HistoryItemViewModel>> {
    val openPairs = mutableListOf<Pair<UnitRow, HistoryItemViewModel>>()
    for (chunk in chunks) {
        for (position in chunk.projections.indices) {
            val row = chunk.projections[position]
            if (row.isInOpenSpan(sealedThrough)) {
                openPairs += row to chunk.items[position]
            } else {
                return openPairs
            }
        }
    }
    return openPairs
}

private data class ProjectedHistoryRows(
    val items: List<HistoryItemViewModel>,
    val keys: List<HistoryRowKey>,
    val depths: List<Int>,
)

private fun projectVisibleRows(
    chunks: List<HistoryWindowChunk>,
    sealedThrough: HistoryPosition?,
    openWorkGroup: OpenWorkGroupHistoryItemViewModelImpl?,
    openWorkGroupCollapsed: Boolean,
    openNoteKey: HistoryRowKey?,
    openNoteCollapsed: Boolean,
): ProjectedHistoryRows {
    val items = mutableListOf<HistoryItemViewModel>()
    val keys = mutableListOf<HistoryRowKey>()
    val depths = mutableListOf<Int>()

    fun emit(item: HistoryItemViewModel, key: HistoryRowKey, depth: Int) {
        items += item
        keys += key
        depths += depth
    }

    fun emitExpandedProgressNoteChildren(note: ProgressNoteHistoryItemViewModel) {
        val state = note.state.value as? ProgressNoteHistoryItemState.Expanded ?: return
        for (childIndex in state.children.indices) {
            emit(state.children[childIndex], state.childKeys[childIndex], 2)
        }
    }

    fun emitExpandedWorkGroupChildren(group: WorkGroupHistoryItemViewModel) {
        val state = group.state.value as? WorkGroupHistoryItemState.Expanded ?: return
        for (childIndex in state.children.indices) {
            val child = state.children[childIndex]
            val childKey = state.childKeys[childIndex]
            if (child is ProgressNoteHistoryItemViewModel) {
                emitExpandedProgressNoteChildren(child)
            }
            emit(child, childKey, 1)
        }
    }

    var emittedOpenGroupHeading = false
    fun closeOpenGroupIfNeeded() {
        if (!emittedOpenGroupHeading && openWorkGroup != null) {
            emit(openWorkGroup, HistoryRowKey.openWorkGroup(sealedThrough), 0)
            emittedOpenGroupHeading = true
        }
    }

    for (chunk in chunks) {
        for (position in chunk.projections.indices) {
            val row = chunk.projections[position]
            val item = chunk.items[position]
            val key = row.rowKey
            if (row.isInOpenSpan(sealedThrough)) {
                if (openWorkGroupCollapsed) continue
                val ownedByOpenNote = openNoteKey != null && row.isWork && key.isAfter(openNoteKey)
                when {
                    ownedByOpenNote -> {
                        if (!openNoteCollapsed) emit(item, key, 2)
                    }
                    row is UnitRow.ProgressNote -> {
                        if (item is ProgressNoteHistoryItemViewModel) emitExpandedProgressNoteChildren(item)
                        emit(item, key, 1)
                    }
                    else -> emit(item, key, 1)
                }
            } else {
                closeOpenGroupIfNeeded()
                if (row is UnitRow.WorkGroup && item is WorkGroupHistoryItemViewModel) {
                    emitExpandedWorkGroupChildren(item)
                    emit(item, key, 0)
                } else {
                    emit(item, key, 0)
                }
            }
        }
    }
    closeOpenGroupIfNeeded()
    return ProjectedHistoryRows(items, keys, depths)
}

private val HistoryItemViewModel.storageIndex: Long
    get() = when (this) {
        is MessageHistoryItemViewModel -> index
        is ProgressNoteHistoryItemViewModel -> commitIndex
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
    val anchorPosition: HistoryPosition,
    val range: PositionSpan,
    val itemCount: Int,
    val progressNoteCount: Int,
)

private fun UnitRow.WorkGroup.cacheKey() = GroupKey(anchorPosition, positionRange, itemCount, progressNoteCount)

private data class ProgressNoteGroupKey(
    val rowKey: HistoryRowKey,
    val workRange: PositionSpan?,
    val itemCount: Int,
)

private fun UnitRow.ProgressNote.cacheKey() = ProgressNoteGroupKey(rowKey, workPositionRange, itemCount)

private sealed interface HistoryCommand {
    data object Refresh : HistoryCommand
    data object CoreChanged : HistoryCommand
    data class LoadOlder(val window: HistoryItemWindowImpl) : HistoryCommand
    data class LoadNewer(val window: HistoryItemWindowImpl) : HistoryCommand
    data class SetOpenWorkGroupExpanded(val sealedThrough: HistoryPosition?, val generation: Long, val expanded: Boolean) : HistoryCommand
    data class ToggleOpenProgressNote(val key: HistoryRowKey, val generation: Long) : HistoryCommand
    data object StructureChanged : HistoryCommand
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
    val depths: List<Int> = emptyList(),
    override val liveTailState: HistoryLiveTailState = HistoryLiveTailState.Unowned,
) : HistoryItemWindow {
    override val size: Int = items.size
    override val projectsExpandedChildren: Boolean = true

    override fun peek(index: Int): HistoryItemViewModel = items[index]
    override fun keyAt(index: Int): HistoryRowKey = keys[index]
    override fun nestingDepthAt(index: Int): Int = depths.getOrElse(index) { 0 }
    override fun get(index: Int): HistoryItemViewModel {
        val item = items[index]
        onAccess(this, index)
        return item
    }

    fun containsStableIndex(index: Long): Boolean =
        items.any { item ->
            when (item) {
                is WorkGroupHistoryItemViewModel -> index in item.indexRange
                is ProgressNoteHistoryItemViewModelImpl -> item.containsStableIndex(index)
                else -> item.storageIndex == index
            }
        }

    fun containsSubagent(rowKey: HistoryRowKey, childAgentId: AgentId): Boolean =
        items.indices.any { position ->
            val keyMatches = if (position < keys.size) keys[position] == rowKey else false
            val item = items[position] as? MessageHistoryItemViewModel ?: return@any false
            if (!keyMatches && item.rowKey != rowKey) return@any false
            when (val msg = item.message) {
                is HistoryMessageEvent.SubagentCreated -> msg.commit.childAgentId == childAgentId
                is HistoryMessageEvent.SubagentCompleted -> msg.commit.childAgentId == childAgentId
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

    val newestStorageIndex: Long = projections.first().let { row ->
        (row as? UnitRow.ProgressNote)?.workPositionRange?.lastInclusive?.commitIndex ?: row.rowKey.commitIndex
    }
}

private data class StreamingCollapseScope(
    val generation: Long,
    val streamIdentity: Any? = null,
    val standaloneWorkSegments: Set<UInt?> = emptySet(),
    val collapsed: Set<HistoryStreamingWorkGroupKey> = emptySet(),
)

private fun HistoryStreamingItem.Output.streamingScopeIdentity(): Any = typed?.stream ?: events

private data class HistoryWindowStructure(
    val chunks: List<HistoryWindowChunk>,
    val generation: Long,
    val hasOlder: Boolean,
    val hasNewer: Boolean,
    val structureVersion: Long,
    val sealedThrough: HistoryPosition?,
    val openWorkGroupCollapsed: Boolean,
    val openNoteKey: HistoryRowKey?,
    val openNoteCollapsed: Boolean,
    val liveTailState: HistoryLiveTailState,
)

private fun List<HistoryItemViewModel>.sameIdentities(
    other: List<HistoryItemViewModel>,
): Boolean =
    size == other.size && indices.all { index -> this[index] === other[index] }
