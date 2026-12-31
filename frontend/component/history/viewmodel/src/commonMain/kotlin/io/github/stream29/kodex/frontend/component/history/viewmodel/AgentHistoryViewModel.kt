package io.github.stream29.kodex.frontend.component.history.viewmodel

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionCut
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReadMediaResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReasoning
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SubagentHistoryCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.WorkCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolCall
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryQuery
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryResult
import io.github.stream29.kodex.agentstorage.contract.Boundary
import io.github.stream29.kodex.agentstorage.contract.ChildKind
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
import io.github.stream29.kodex.agentstorage.contract.requireHistoryBoundary
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStream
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
import io.github.stream29.kodex.app.history.contract.HistoryStreamingPart
import io.github.stream29.kodex.app.history.contract.HistoryStreamingSegment
import io.github.stream29.kodex.app.history.contract.HistoryStreamingWorkGroupKey
import io.github.stream29.kodex.app.history.contract.findSubagentRow
import io.github.stream29.kodex.app.history.contract.hasLeadingOpenWork
import io.github.stream29.kodex.app.history.contract.kind
import io.github.stream29.kodex.app.history.contract.projectSegments
import io.github.stream29.kodex.app.history.contract.item.ContextCompactionHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.HistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.HistoryMessageEvent
import io.github.stream29.kodex.app.history.contract.item.MessageHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.NoticeHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.PatchHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.ProgressNoteHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.ProgressNoteHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.ReasoningHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.RequestUserInputHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.SubagentEventHistoryItemViewModel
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
    private val previews = Channel<Unit>(Channel.CONFLATED)
    private val previewSlot = HistoryPreviewSlot { previews.trySend(Unit) }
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
    private val mutablePresentation = MutableStateFlow(HistoryPresentation(mutableHistoryItems.value, null, emptyList()))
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

    private val failures = MutableStateFlow<List<HistoryFailure>>(emptyList())
    private val urgentRead = MutableStateFlow<UrgentReadRequest?>(null)

    private fun observeFailures(navigation: Boolean) {
        scope.launch {
            observeReadRecovery(
                failures.map { records -> records.firstOrNull { it.isNavigation == navigation } },
                agentState.recoverySignal, agentState.coreReady,
                { it.state.cause is HandoffNotCaughtUpException || it.state.cause?.let(agentState.isRetryableFailure) == true },
            ) { sendCommand(HistoryCommand.Retry(it)) }
        }
    }

    init {
        scope.launch {
            projection.head.map { it.revertClock.value }.distinctUntilChanged().collectLatest { generation ->
                runHistoryLoop(generation)
            }
        }
        scope.launch { projection.head.collect { refreshes.trySend(HistoryCommand.Refresh) } }
        scope.launch { projection.publishedCore.collect { sendCommand(HistoryCommand.CoreChanged) } }
        observeFailures(navigation = false)
        observeFailures(navigation = true)
        val typedSource = agentState.streaming
        if (typedSource != null) {
            scope.launch {
                typedSource.turnState.collect { sendCommand(HistoryCommand.TurnChanged) }
            }
            scope.launch {
                combine(mutablePresentation.subscriptionCount, mutableStreamingItem.subscriptionCount) { frames, items ->
                    frames > 0 || items > 0
                }.distinctUntilChanged().collectLatest { visible ->
                    if (!visible) return@collectLatest
                    try {
                        typedSource.collectOutput(agentState.isRetryableFailure, previewSlot) { stream ->
                            if (!closed && stream.revertClock.value == sourceGeneration) {
                                val token = ExpiredReadToken(stream)
                                urgentRead.update { current ->
                                    val gen = stream.revertClock.value
                                    val base = current?.takeIf { it.generation == gen }
                                    UrgentReadRequest(gen, expired = token, calibration = base?.calibration)
                                }
                                refreshes.trySend(HistoryCommand.Refresh)
                            }
                        }
                    } finally {
                        previewSlot.clear()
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

    private fun hasAccessIn(window: HistoryItemWindowImpl, range: IntRange): Boolean {
        val accessed = accessedItem.value
        val visible = mutableVisibleItems.value
        for (index in range) {
            val item = window.items[index]
            if (item === accessed || visible.any { it === item }) return true
        }
        return false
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

    private fun needsOlder(window: HistoryItemWindowImpl): Boolean {
        if (!window.hasOlder) return false
        if (window.size == 0) return true
        val k = minOf(window.size, HistoryPaging.PrefetchDistance)
        return hasAccessIn(window, window.size - k until window.size)
    }

    private fun needsNewer(window: HistoryItemWindowImpl): Boolean {
        if (!window.hasNewer) return false
        if (window.size == 0) return !window.hasOlder
        val k = minOf(window.size, HistoryPaging.PrefetchDistance)
        return hasAccessIn(window, 0 until k)
    }

    private fun scheduleAccessDemand() {
        if (failures.value.any { it.isStaleNavigation() }) refreshes.trySend(HistoryCommand.Refresh)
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
            window.findSubagentRow(childAgentId, rowKey) != null
    }

    override suspend fun readTurnPatches(generation: Long, patchIndex: Long): AgentHistoryResult.TurnPatches? {
        check(contains(generation, patchIndex)) { "The recorded patch is no longer current." }
        val head = projection.currentHead()
        check(head.revertClock.value == generation) { "The recorded turn is no longer current." }
        val result = projection.readAt(AgentHistoryQuery.TurnPatches(head, patchIndex)) as AgentHistoryResult.TurnPatches
        check(contains(generation, patchIndex)) { "The recorded patch is no longer current." }
        check(result.turnStartIndex <= patchIndex) { "The recorded turn starts after patch $patchIndex." }
        return result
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
            val record = result.items.map { it.row.commit }.filterIsInstance<StableReadMedia>().singleOrNull()
            (record?.result as? StableReadMediaResult.Success)?.output?.imageUrl
        } else {
            val result = projection.readAt(
                AgentHistoryQuery.IndexPage(head, Span(commitIndex, commitIndex), limit = 1),
            ) as AgentHistoryResult.IndexPage
            val record = result.commits.map { it.commit }.filterIsInstance<StableUserMessage>().singleOrNull()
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
        if (!followsLatest) refreshes.trySend(HistoryCommand.Refresh)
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
        seek(Target.ByRow(storageIndex, partIndex = null, exactAnchor = false), HistoryNavigationIntent(sourceGeneration))

    override fun requestScrollToRow(key: HistoryRowKey) =
        seek(Target.ByRow(key.commitIndex, partIndex = key.partIndex, exactAnchor = false), HistoryNavigationIntent(sourceGeneration))

    override fun requestScrollToChild(childId: AgentId, event: ChildKind, generation: Long, isCurrent: () -> Boolean) {
        if (sourceGeneration != generation) return
        seek(
            Target.ByChild(childId, event, null, exactAnchor = true),
            HistoryNavigationIntent(generation, isTargetCurrent = isCurrent),
        )
    }

    private fun seek(target: Target, intent: HistoryNavigationIntent) {
        if (closed || !intent.isTargetCurrent()) return
        navigationIntent = intent
        mutablePendingScrollEffect.value = null
        pendingNavigation.value = PendingNavigation.Seek(target, intent)
        commands.trySend(HistoryCommand.Navigate)
    }

    override fun retry() {
        if (closed) return
        val failed = failures.value.firstOrNull() ?: return
        scope.launch { sendCommand(HistoryCommand.Retry(failed)) }
    }

    private fun HistoryFailure.isStaleNavigation(): Boolean = action is PendingNavigation && !isCurrent(action.intent)

    override fun close() {
        closedState.value = true
        withdrawNavigation()
        mutableVisibleItems.value = emptyList()
        accessedItem.value = null
        mutableStreamingCollapseScope.update {
            it.copy(streamIdentity = null, standaloneWorkSegments = emptySet(), collapsed = emptySet())
        }
        scope.cancel()
        previewSlot.clear()
        commands.close()
        previews.close()
        refreshes.close()
        structureChanges.close()
        urgentRead.value = null
        replacementWindow = null
        releaseAllCachedItems()
    }

    private fun itemContext(generation: Long): HistoryItemLoadContext =
        HistoryItemLoadContext(
            agentState = agentState,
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
    ): HistoryItemViewModel {
        return when (descriptor.kind) {
            HistoryItemKind.Message -> MessageHistoryItemViewModelImpl(
                index = descriptor.index,
                message = checkNotNull(HistoryMessageEvent.fromOrNull(descriptor.event as IndexCommit)) {
                    "History item ${descriptor.index} is not a conversation message: ${descriptor.event.commitType.wireName}"
                },
                descriptor = descriptor,
                context = itemContext(generation),
            )

            HistoryItemKind.Reasoning -> {
                val reasoning = descriptor.event as StableReasoning
                val summaries = reasoning.item.summary.orEmpty()
                    .filterIsInstance<ReasoningItemReasoningSummary.SummaryText>()
                    .map { it.text }
                val summary = (if (summaries.any(String::isNotBlank)) summaries else reasoning.item.content.orEmpty()
                    .map { part ->
                        when (part) {
                            is ReasoningItemContent.ReasoningText -> part.text
                            is ReasoningItemContent.Text -> part.text
                        }
                    }).joinToString("\n\n")
                ReasoningHistoryItemViewModel(descriptor.index, descriptor.elapsed, summary)
            }

            HistoryItemKind.Tool ->
                ToolHistoryItemViewModelImpl(descriptor.index, descriptor, itemContext(generation))

            HistoryItemKind.Patch ->
                PatchHistoryItemViewModelImpl(descriptor.index, descriptor, itemContext(generation))

            HistoryItemKind.RequestUserInput -> RequestUserInputHistoryItemViewModel(
                index = descriptor.index,
                event = descriptor.event as StableAskUserEvent,
                elapsed = descriptor.elapsed,
                agentId = projection.agentId,
            )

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

            HistoryItemKind.SubagentEvent -> SubagentEventHistoryItemViewModel(
                descriptor.key, descriptor.event as SubagentHistoryCommit, descriptor.elapsed,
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
            context = itemContext(generation),
            workPositionRange = note.workPositionRange,
            onStructureChanged = { structureChanges.trySend(Unit) },
            childFactory = {
                val range = checkNotNull(note.workPositionRange)
                val result = projection.readAt(AgentHistoryQuery.Group(head, range)) as AgentHistoryResult.Group
                materializeWorkItems(result.items, generation)
            },
        )
        if (preExpanded != null) {
            vm.expandImmediately(materializeWorkItems(preExpanded.items, generation))
        }
        return vm
    }

    private fun materializeWorkItems(
        items: List<WorkItem>,
        generation: Long,
    ): List<Pair<HistoryRowKey, WorkGroupChildHistoryItemViewModel>> =
        items.asReversed().map { (row, elapsed) ->
            val descriptor = row.commit.toHistoryItemDescriptor(
                row.commitIndex, HistoryItemSource.Work, elapsed, row.createdAt, partIndex = row.partIndex,
            )
            descriptor.key to (createItem(descriptor, generation) as WorkGroupChildHistoryItemViewModel)
        }

    private fun materializeGroupChildren(
        group: AgentHistoryResult.Group,
        expandedNotes: List<ExpandedProgressNote> = emptyList(),
    ): List<Pair<HistoryRowKey, WorkGroupChildHistoryItemViewModel>> {
        val expandedByKey = expandedNotes.associateBy { it.row.toHistoryRowKey() }
        val trailingChildren = materializeWorkItems(group.items, group.head.revertClock.value)
        val noteChildren = group.progressNotes.asReversed().map { note ->
            note.rowKey to createProgressNoteGroup(note, group.head, expandedByKey[note.rowKey])
        }
        return trailingChildren + noteChildren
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
            note.expandImmediately(materializeWorkItems(preExpanded.items, generation))
        }
    }

    private fun materializeProjection(
        item: UnitRow,
        head: TimelineHead,
    ): HistoryItemViewModel {
        val generation = head.revertClock.value
        return when (item) {
            is UnitRow.Stable -> itemCache.getOrPut(item.rowKey) {
                when (val event = item.row.commit) {
                    is CompactionCut -> ContextCompactionHistoryItemViewModel(
                        item.row.commitIndex,
                        item.elapsed,
                        (event as? CompactionCut.Summary)?.summary?.takeIf(String::isNotBlank),
                    )
                    is WorkCommit -> createItem(item.descriptor(event), generation)
                    is IndexEvent -> createItem(item.descriptor(event), generation)
                    is AssistantMessage -> createItem(item.descriptor(event), generation)
                }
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
                    context = itemContext(generation),
                    onStructureChanged = { structureChanges.trySend(Unit) },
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
        val expandedByAnchor = page.expandedGroups.associateBy { it.anchorPosition }
        val expandedNotesByKey = page.expandedProgressNotes.associateBy { it.row.toHistoryRowKey() }
        return page.items.distinctBy { it.rowKey }.groupBy { it.rowKey.commitIndex }.values.toList().chunked(HistoryPaging.PageSize).map { groups ->
            val rows = groups.flatten()
            val items = rows.map { row ->
                val item = materializeProjection(row, result.head)
                if (row is UnitRow.WorkGroup && item is WorkGroupHistoryItemViewModelImpl) {
                    expandedByAnchor[row.anchorPosition]?.let { expanded ->
                        check(expanded.group.head == result.head)
                        if (item.state.value is WorkGroupHistoryItemState.Expanded) {
                            applyExpandedProgressNotes(item, expanded.expandedProgressNotes, result.head.revertClock.value)
                        } else {
                            item.expandImmediately(
                                materializeGroupChildren(expanded.group, expanded.expandedProgressNotes),
                            )
                        }
                    }
                } else if (row is UnitRow.ProgressNote && item is ProgressNoteHistoryItemViewModelImpl) {
                    expandedNotesByKey[row.rowKey]?.let { expanded ->
                        item.expandImmediately(
                            materializeWorkItems(expanded.items, result.head.revertClock.value),
                        )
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
    ): List<HistoryWindowChunk> {
        val loadedRows = pages.flatMap { it.projections }
        val replaced = loadedRows.mapTo(mutableSetOf()) { it.rowKey }
        val loadedNoteRanges = loadedRows.mapNotNull { (it as? UnitRow.ProgressNote)?.workPositionRange }
        val nextSeal = batch?.sealedThrough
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
                key !in replaced &&
                    !(sealed && (row.isOpenSpanMember || row is UnitRow.WorkGroup)) &&
                    !coveredByLoadedNote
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
        var publishedWindowAuthoritative = false
        var boundary: Boundary? = null
        var olderCursor: Long? = null
        var newerCursor: Long? = null
        var chunks: List<HistoryWindowChunk> = emptyList()
        var openWorkGroupCollapsed = false
        var structureVersion = 0L
        var typedOutput: HistoryPreview? = null
        var lastPublishedPreview: PublishedPreview? = null
        var activeHold: PreviewLifetime? = null
        var holdOwnedCalibration: CalibrationDemand? = null
        var lastCalibratedLifetime: PreviewLifetime? = null
        var probedTailHead: ProbedTailHead? = null
        var lastCoreInvalidatingIndex = 0L
        var lastWindowInvalidatingIndex = 0L
        var acceptedWindow = false
        var navigationCompleted = false
        var urgentNoOpSettled = false
        var notCaughtUpFailure: String? = null
        var failedUrgentTicket: UrgentReadRequest? = null
        var urgentPublished = false
        var yielded = false
        var progress: AgentHistoryLoadState = AgentHistoryLoadState.Initializing
        var publishedStructure: HistoryWindowStructure? = null

        fun live() = !closed && generation == sourceGeneration
        fun followingTail() = mutableFollowsLatest.value && newerCursor == null
        fun currentUrgent(): UrgentReadRequest? = urgentRead.value?.takeIf { it.generation == generation && !it.isEmpty }
        fun expiry(): TurnStream? = urgentRead.value?.takeIf { it.generation == generation }?.expired?.stream

        fun currentCoverage(): WindowCoverage? = publishedWindowHead?.let {
            WindowCoverage(
                generation = it.revertClock.value,
                headIndex = it.headIndex,
                newerCursor = newerCursor,
                lastWindowInvalidatingIndex = lastWindowInvalidatingIndex,
                authoritative = publishedWindowAuthoritative,
            )
        }

        fun mergeCalibrationDemand(demand: CalibrationDemand, trackAsOwned: Boolean): CalibrationDemand? {
            if (demand.isEmpty) return null
            return urgentRead.updateAndGetOutcome { current ->
                val base = current?.takeIf { it.generation == generation }
                val merged = base?.calibration?.merge(demand) ?: demand
                val next = UrgentReadRequest(generation, expired = base?.expired, calibration = merged)
                val owned = if (trackAsOwned && base?.calibration == null) merged else null
                next to owned
            }
        }

        fun clearHoldState() {
            activeHold = null
            holdOwnedCalibration = null
        }

        fun clearOwnedHoldDemand() {
            val owned = holdOwnedCalibration ?: return
            urgentRead.update { current ->
                if (current == null || current.generation != generation || current.calibration !== owned) {
                    current
                } else {
                    UrgentReadRequest(generation, expired = current.expired, calibration = null)
                        .takeUnless { it.isEmpty }
                }
            }
        }

        fun currentCoreSnapshot() = projection.publishedCore.value?.takeIf { it.head.revertClock.value == generation }
        fun currentCore() = currentCoreSnapshot()?.core

        fun maxInvalidatingIndex(): Long = maxOf(lastCoreInvalidatingIndex, lastWindowInvalidatingIndex)

        fun syncStreamBoundary() = currentCore().also { core ->
            lastCoreInvalidatingIndex = maxOf(lastCoreInvalidatingIndex, core?.lastStreamInvalidatingIndex ?: 0L)
            previewSlot.updateInvalidatingIndex(maxInvalidatingIndex())
        }

        fun corePendingCallIdsFor(
            coreSnapshot: io.github.stream29.kodex.rpc.models.AgentSnapshotResult?,
            published: PublishedOutputSnapshot,
        ): Set<String>? {
            val proof = published.sealed
            val qualifying = if (proof != null) {
                coreSnapshot?.takeIf {
                    it.head.revertClock.value == generation &&
                        it.head.headIndex >= proof.commitIndex &&
                        (it.core.lastStreamInvalidatingIndex ?: 0L) >= proof.commitIndex
                }
            } else {
                coreSnapshot?.takeIf {
                    it.head.revertClock.value == generation &&
                        (it.core.lastStreamInvalidatingIndex ?: 0L) > published.stream.mainTrackIndex
                }
            }
            return qualifying?.core?.state?.pending?.mapNotNullTo(mutableSetOf()) { record ->
                (record as? PendingToolCall)?.callId?.takeIf(String::isNotBlank)
            }
        }

        fun isSatisfiedBeforeCalibration(
            published: PublishedOutputSnapshot,
            coreSnapshot: io.github.stream29.kodex.rpc.models.AgentSnapshotResult?,
        ): Boolean {
            if (!followingTail() || expiry() != null) return false
            if (published.stream.revertClock.value != generation) return false
            if (published.retirement is StreamRetirement.ExplicitRevoke ||
                published.retirement is StreamRetirement.Expired
            ) return false
            val proof = published.sealed
            val hasHistoryParts = published.parts.any { !(it is HistoryStreamingPart.ToolCall && it.pendingTool) }
            val window = currentCoverage()
            val historyDone = !hasHistoryParts || if (proof != null) {
                window?.coversCommit(generation, proof.commitIndex) == true
            } else {
                window?.passedAnchor(generation, published.stream.mainTrackIndex) == true
            }
            if (!historyDone) return false
            val pendingIds = corePendingCallIdsFor(coreSnapshot, published)
            return published.parts.none { part ->
                part is HistoryStreamingPart.ToolCall &&
                    part.pendingTool &&
                    (pendingIds == null || part.callId !in pendingIds)
            }
        }

        fun publishActiveTurnDuration() {
            val start = currentCore()?.activeTurnStart
            mutableActiveTurnDuration.value = if (runningTurn.value && start != null) {
                (Clock.System.now() - start).takeIf { it >= Duration.ZERO && it.isFinite() }
            } else null
        }

        fun resolveVisibleStream(
            coreSnapshot: io.github.stream29.kodex.rpc.models.AgentSnapshotResult?,
            commitSideEffects: Boolean = true,
        ): HistoryStreamingItem? {
            val source = agentState.streaming ?: return null
            val phase = (source.turnState.value as? TurnState.Active)?.phase
            val invalidating = maxInvalidatingIndex()
            val current = typedOutput
            if (current != null && current.isAllowedAt(generation, invalidating)) {
                val proof = current.effectiveSealed
                if (proof != null) {
                    val coreAtK = coreSnapshot?.takeIf {
                        it.head.headIndex >= proof.commitIndex &&
                            (it.core.lastStreamInvalidatingIndex ?: 0L) >= proof.commitIndex
                    }
                    val windowCoversK = publishedWindowHead?.let {
                        publishedWindowAuthoritative &&
                            it.revertClock.value == generation &&
                            it.headIndex >= proof.commitIndex &&
                            newerCursor == null &&
                            lastWindowInvalidatingIndex >= proof.commitIndex
                    } == true
                    val pendingCallIds = coreAtK?.core?.state?.pending?.mapNotNullTo(mutableSetOf()) { record ->
                        (record as? PendingToolCall)?.callId?.takeIf(String::isNotBlank)
                    }
                    val remaining = current.output.withoutHandedOff(
                        historyHandedOff = windowCoversK,
                        pendingCallIds = pendingCallIds,
                    )
                    if (remaining != null && remaining.parts.isNotEmpty()) {
                        return HistoryStreamingItem.Output(
                            remaining.kind, noLegacyStreamEvents, remaining,
                        )
                    }
                    if (remaining == null && commitSideEffects) {
                        typedOutput = null
                        previewSlot.markHandedOff(current.binding)
                    }
                    return when (phase) {
                        TurnPhase.Compacting -> HistoryStreamingItem.Compacting
                        else -> null
                    }
                }
                return HistoryStreamingItem.Output(
                    current.output.kind, noLegacyStreamEvents, current.output,
                )
            }
            if (commitSideEffects && current != null && (!current.lifetime.active || current.effectiveSealed != null)) {
                if (current.effectiveSealed != null) previewSlot.revoke(current.binding)
                typedOutput = null
            }
            return when (phase) {
                is TurnPhase.RequestLlm -> {
                    val stream = phase.stream
                    if (stream == null || (stream.revertClock.value == generation &&
                            stream.mainTrackIndex >= invalidating)
                    ) HistoryStreamingItem.Started else null
                }
                TurnPhase.Compacting -> HistoryStreamingItem.Compacting
                else -> null
            }
        }

        fun publish() {
            if (!live()) return
            val coreSnapshot = currentCoreSnapshot()
            val core = coreSnapshot?.core
            lastCoreInvalidatingIndex = maxOf(lastCoreInvalidatingIndex, core?.lastStreamInvalidatingIndex ?: 0L)
            previewSlot.updateInvalidatingIndex(maxInvalidatingIndex())

            val priorPublished = lastPublishedPreview
            if (priorPublished != null) {
                if (!followingTail()) {
                    clearHoldState()
                } else {
                    val snapshot = priorPublished.toSnapshot()
                    val pureNext = resolveVisibleStream(coreSnapshot, commitSideEffects = false)
                    val nextSameStream = pureNext is HistoryStreamingItem.Output &&
                        pureNext.typed?.stream == snapshot.stream
                    val decision = evaluateHandoff(
                        HandoffInput(
                            published = snapshot,
                            generation = generation,
                            followingLatest = true,
                            hasExpiredStream = expiry() != null,
                            turnState = agentState.streaming?.turnState?.value,
                            coreInvalidatingIndex = lastCoreInvalidatingIndex,
                            corePendingCallIds = corePendingCallIdsFor(coreSnapshot, snapshot),
                            window = currentCoverage(),
                            nextStreamSameBinding = nextSameStream,
                            alreadyCalibrated = priorPublished.preview.lifetime === lastCalibratedLifetime &&
                                activeHold !== priorPublished.preview.lifetime,
                            blockedByFailure = failures.value.isNotEmpty(),
                            existingFreshRead = urgentRead.value?.takeIf { it.generation == generation }?.calibration?.freshRead,
                        ),
                    )
                    when (decision) {
                        is HandoffDecision.Hold -> {
                            val wasHolding = activeHold === priorPublished.preview.lifetime
                            activeHold = priorPublished.preview.lifetime
                            lastCalibratedLifetime = priorPublished.preview.lifetime
                            val owned = mergeCalibrationDemand(decision.demand, trackAsOwned = !wasHolding)
                            if (!wasHolding) {
                                holdOwnedCalibration = owned
                            } else if (holdOwnedCalibration != null) {
                                holdOwnedCalibration = urgentRead.value?.takeIf { it.generation == generation }?.calibration
                            }
                            return
                        }
                        is HandoffDecision.QueueWithoutHold -> {
                            lastCalibratedLifetime = priorPublished.preview.lifetime
                            mergeCalibrationDemand(decision.demand, trackAsOwned = false)
                            clearHoldState()
                        }
                        HandoffDecision.Release -> {
                            if (activeHold != null &&
                                priorPublished.preview.lifetime === activeHold &&
                                !nextSameStream &&
                                isSatisfiedBeforeCalibration(snapshot, coreSnapshot)
                            ) {
                                clearOwnedHoldDemand()
                            }
                            clearHoldState()
                        }
                    }
                }
            } else {
                clearHoldState()
            }

            val pending = core?.state?.pending.orEmpty()
            mutablePendingTools.value = pending
            val streaming = resolveVisibleStream(coreSnapshot, commitSideEffects = true)
            val hasOlder = olderCursor != null
            val hasNewer = newerCursor != null
            val sealedThrough = boundary?.sealedThrough
            val openWorkGroupSummary = boundary?.openWorkGroupSummary
            val openPendingCount = boundary?.openPendingCount ?: 0

            val openWorkGroup = if (
                chunks.firstOrNull()?.projections?.first()?.isInOpenSpan(sealedThrough) != true ||
                openWorkGroupSummary == null
            ) {
                if (openWorkGroupCache.isNotEmpty()) {
                    openWorkGroupCache.values.forEach(OpenWorkGroupHistoryItemViewModelImpl::release)
                    openWorkGroupCache.clear()
                }
                null
            } else {
                val range = openWorkGroupSummary.positionRange
                val state = WorkGroupHistoryItemState.Open(
                    expanded = !openWorkGroupCollapsed,
                    committedWorkCount = openWorkGroupSummary.itemCount,
                    pendingWorkCount = openPendingCount,
                    progressNoteCount = openWorkGroupSummary.progressNoteCount,
                    elapsed = openWorkGroupSummary.elapsed,
                )
                val existing = openWorkGroupCache[sealedThrough]
                if (existing != null) {
                    existing.updateOpenState(range = range, state = state)
                    existing
                } else {
                    openWorkGroupCache.values.forEach(OpenWorkGroupHistoryItemViewModelImpl::release)
                    openWorkGroupCache.clear()
                    OpenWorkGroupHistoryItemViewModelImpl(
                        initialRange = range,
                        initialState = state,
                        context = itemContext(generation),
                        onSetExpanded = { expanded ->
                            commands.trySend(HistoryCommand.SetOpenWorkGroupExpanded(sealedThrough, generation, expanded))
                        },
                    ).also { openWorkGroupCache[sealedThrough] = it }
                }
            }
            val liveTailState = when {
                hasNewer || openWorkGroup == null -> HistoryLiveTailState.Unowned
                openWorkGroupCollapsed -> HistoryLiveTailState(visible = false, depth = 1)
                else -> HistoryLiveTailState(visible = true, depth = 1)
            }
            val structure = HistoryWindowStructure(
                chunks = chunks,
                generation = generation,
                hasOlder = hasOlder,
                hasNewer = hasNewer,
                structureVersion = structureVersion,
                sealedThrough = sealedThrough,
                openWorkGroupCollapsed = openWorkGroupCollapsed,
                liveTailState = liveTailState,
            )
            // Stream tokens and pending count updates refresh heading flows without walking virtualized rows.
            if (structure == publishedStructure) {
                publishPresentation(mutableHistoryItems.value, streaming, pending, structure.liveTailState.depth)
            } else {
                publishHistoryItems(structure, openWorkGroup, streaming, pending)
                publishedStructure = structure
            }
            lastPublishedPreview = if (
                live() &&
                followingTail() &&
                streaming is HistoryStreamingItem.Output &&
                streaming.typed != null
            ) {
                typedOutput
                    ?.takeIf { it.stream == streaming.typed.stream }
                    ?.let { PublishedPreview(it, streaming.typed.parts) }
            } else {
                null
            }
        }

        fun syncCandidateFromSlot(emitRefreshIfSealed: Boolean = true): Boolean {
            if (!live()) return false
            syncStreamBoundary()
            val previous = typedOutput
            val next = previewSlot.read(previous, generation, maxInvalidatingIndex())
            if (next === previous) return false
            typedOutput = next
            val proof = next?.effectiveSealed
            if (emitRefreshIfSealed && proof != null && previous?.effectiveSealed != proof) {
                val covered = publishedWindowHead?.let {
                    publishedWindowAuthoritative &&
                        it.revertClock.value == generation &&
                        it.headIndex >= proof.commitIndex &&
                        newerCursor == null &&
                        lastWindowInvalidatingIndex >= proof.commitIndex
                } == true
                if (!covered) refreshes.trySend(HistoryCommand.Refresh)
            }
            return true
        }

        fun readPreview() {
            if (!live()) return
            val changed = syncCandidateFromSlot()
            if (changed || activeHold != null) publish()
        }

        fun publishLoad(records: List<HistoryFailure> = failures.value) {
            if (!live()) return
            val unblocked = failures.value.isNotEmpty() && records.isEmpty()
            failures.value = records
            mutableLoadState.value = records.firstOrNull()?.state ?: progress
            if (unblocked) refreshes.trySend(HistoryCommand.Refresh)
        }

        fun showReadProgress(state: AgentHistoryLoadState) {
            progress = state
            publishLoad()
        }

        fun dropFollowOnlyIfDetached() {
            if (followingTail()) return
            clearHoldState()
            probedTailHead = null
            val (clearedExpired, clearedCalibration) = urgentRead.updateAndGetOutcome { current ->
                if (current == null || current.generation != generation) {
                    current to (false to false)
                } else {
                    null to ((current.expired != null) to (current.calibration != null))
                }
            }
            if (clearedExpired || clearedCalibration) {
                val filtered = failures.value.filterNot { failure ->
                    failure.action === HistoryAction.UrgentRead &&
                        (failure.calibrationOnly || (clearedExpired && failure.expiredOnly))
                }
                if (filtered.size != failures.value.size) publishLoad(filtered)
            }
            val previous = publishedWindowHead
            if (previous != null && projection.currentHead().headIndex > previous.headIndex && newerCursor == null) {
                newerCursor = previous.headIndex
                publishedWindowAuthoritative = false
                publish()
            } else if (lastPublishedPreview != null) {
                publish()
            }
        }

        fun accept(
            result: AgentHistoryResult.Window,
            updateBoundary: Boolean = true,
            authoritative: Boolean = publishedWindowAuthoritative,
        ) {
            if (updateBoundary) {
                publishedWindowHead = result.head
                publishedWindowAuthoritative = if (newerCursor == null) authoritative else false
                lastWindowInvalidatingIndex = maxOf(lastWindowInvalidatingIndex, result.lastStreamInvalidatingIndex ?: 0L)
                previewSlot.updateInvalidatingIndex(maxInvalidatingIndex())
                val next = result.window.openBoundary
                val prev = boundary
                if (prev != null && next.sealedThrough != prev.sealedThrough) {
                    openWorkGroupCollapsed = false
                }
                boundary = next
            }
            structureVersion++
            pruneCaches(chunks.flatMap { it.projections })
            publish()
            acceptedWindow = true
        }

        suspend fun read(
            query: WindowQuery,
            allowReplacementSeed: Boolean = true,
        ): AgentHistoryResult.Window? {
            if (closed || generation != sourceGeneration) return null
            val request = AgentHistoryQuery.Window(query)
            val result = (if (query.atHead == null) projection.read(request) else projection.readAt(request))
                as AgentHistoryResult.Window
            if (closed) return null
            if (generation != sourceGeneration) {
                if (allowReplacementSeed && query is InitialWindow.Latest && result.head.revertClock.value == sourceGeneration) {
                    replacementWindow = result
                }
                return null
            }
            check(result.head.revertClock.value == generation) { "History window returned a different generation." }
            return result
        }

        fun install(
            result: AgentHistoryResult.Window,
            coveredTicket: UrgentReadRequest?,
            intent: HistoryNavigationIntent? = null,
            isFullLatest: Boolean = false,
            resultAuthoritative: Boolean = result.window.isAuthoritativeLatest(
                head = result.head,
                generation = generation,
                previousHeadIndex = publishedWindowHead?.headIndex,
                previousAuthoritative = publishedWindowAuthoritative,
                isTailOrNewer = false,
            ),
            resultCoverage: WindowCoverage = WindowCoverage(
                generation = generation,
                headIndex = result.head.headIndex,
                newerCursor = result.window.newer.cursorOrNull,
                lastWindowInvalidatingIndex = result.lastStreamInvalidatingIndex ?: 0L,
                authoritative = resultAuthoritative,
            ),
            settleAsUrgent: Boolean = false,
        ) {
            if (!live() || (intent != null && !isCurrent(intent))) return
            val page = result.window
            val target = when (val resolution = page.targetResolution) {
                is TargetResolution.Found -> resolution.row.toHistoryRowKey()
                is TargetResolution.ScanBudgetReached -> error("History target search requires continuation at ${resolution.resumeCursor}.")
                TargetResolution.NotFound, null -> null
            }
            val loaded = materializePages(result)
            val targetPos = target?.toPositionOrNull()
            val nextSeal = page.openBoundary.sealedThrough
            if (targetPos != null && (nextSeal == null || targetPos > nextSeal)) {
                openWorkGroupCollapsed = false
            }
            val previousInv = lastWindowInvalidatingIndex
            accessedItem.value = null
            mutableVisibleItems.value = emptyList()
            chunks = loaded
            olderCursor = page.older.cursorOrNull
            newerCursor = page.newer.cursorOrNull
            if (settleAsUrgent) {
                val outcome = urgentRead.updateAndGetOutcome { current ->
                    val settlement = settleUrgentRead(
                        current = current,
                        ticket = coveredTicket,
                        generation = generation,
                        isFullLatest = isFullLatest,
                        isNavigationInstall = intent != null,
                        isProbeSameHead = false,
                        coverage = resultCoverage,
                        rawLastInvalidatingIndex = result.lastStreamInvalidatingIndex,
                        previousWindowInvalidatingIndex = previousInv,
                        satisfiedFreshRead = if (isFullLatest) coveredTicket?.calibration?.freshRead else null,
                    )
                    settlement.remaining to settlement
                }
                if (outcome.notCaughtUp) {
                    notCaughtUpFailure = outcome.reason ?: "History calibration did not catch up."
                }
                clearHoldState()
                syncCandidateFromSlot()
                urgentPublished = true
            }
            accept(result, authoritative = resultAuthoritative)
            if (!live() || (intent != null && !isCurrent(intent))) return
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
            if (!settleAsUrgent) {
                if (!followingTail()) {
                    clearHoldState()
                    lastPublishedPreview = null
                    val clearedExpired = urgentRead.updateAndGetOutcome { current ->
                        if (current == null || current.generation != generation) {
                            current to false
                        } else {
                            null to (current.expired != null)
                        }
                    }
                    val filtered = failures.value.filterNot {
                        it.action === HistoryAction.UrgentRead && (it.calibrationOnly || (clearedExpired && it.expiredOnly))
                    }
                    if (filtered.size != failures.value.size) publishLoad(filtered)
                } else {
                    val outcome = urgentRead.updateAndGetOutcome { current ->
                        val settlement = settleUrgentRead(
                            current = current,
                            ticket = coveredTicket,
                            generation = generation,
                            isFullLatest = isFullLatest,
                            isNavigationInstall = intent != null,
                            isProbeSameHead = false,
                            coverage = resultCoverage,
                            rawLastInvalidatingIndex = result.lastStreamInvalidatingIndex,
                            previousWindowInvalidatingIndex = previousInv,
                            satisfiedFreshRead = if (isFullLatest || intent != null) {
                                coveredTicket?.calibration?.freshRead
                            } else null,
                        )
                        settlement.remaining to settlement
                    }
                    if (intent != null) probedTailHead = null
                    if (outcome.notCaughtUp) {
                        notCaughtUpFailure = outcome.reason ?: "History calibration did not catch up."
                    }
                }
            }
            val destination = position?.let { HistoryScrollTarget.Item(window.peek(it)) }
                ?: HistoryScrollTarget.Latest
            if (intent != null) {
                publishScrollEffect(intent, destination)
                navigationCompleted = true
            } else if (position != null && navigationIntent == null) {
                mutablePendingScrollEffect.value = HistoryScrollEffect(generation, destination)
            }
        }

        suspend fun loadOlder() {
            val cursor = olderCursor ?: return
            val head = publishedWindowHead ?: return
            val prevProgress = progress
            showReadProgress(AgentHistoryLoadState.LoadingOlder)
            if (closed || generation != sourceGeneration) return
            val request = AgentHistoryQuery.Window(WindowQuery.Older(head, cursor, HistoryPaging.PageSize))
            projection.currentHead().requireHistoryBoundary(head)
            val rawResult = projection.read(request)
            var accepted = false
            var primaryFailure: Throwable? = null
            try {
                check(rawResult.head == head) { "Expected history at $head, received ${rawResult.head}." }
                projection.currentHead().requireHistoryBoundary(head)
                val result = rawResult as AgentHistoryResult.Window
                if (closed || generation != sourceGeneration) return
                check(result.head.revertClock.value == generation) { "History window returned a different generation." }
                if (shouldYieldInFlightWindow(
                        current = urgentRead.value,
                        preRead = null,
                        generation = generation,
                        followingLatest = followingTail(),
                        isLoadOlder = true,
                        windowCoverage = null,
                        heldAnchor = null,
                    )
                ) {
                    yielded = true
                    showReadProgress(prevProgress)
                    return
                }
                val next = result.window.older.cursorOrNull
                check(next == null || next < cursor) { "Older history cursor did not advance." }
                val all = chunks + materializePages(result).excluding(chunks)
                val currentSeal = boundary?.sealedThrough ?: result.window.openBoundary.sealedThrough
                chunks = trimPages(all, dropNewer = true, sealedThrough = currentSeal, openWorkGroup = openWorkGroupCache[currentSeal])
                if (chunks.size < all.size) {
                    newerCursor = chunks.first().newestStorageIndex
                    publishedWindowAuthoritative = false
                }
                olderCursor = next
                accept(result, updateBoundary = false)
                accepted = true
            } catch (failure: Throwable) {
                primaryFailure = failure
                throw failure
            } finally {
                try {
                    projection.onOlderResultSettled(rawResult, accepted)
                } catch (hookFailure: Throwable) {
                    val existing = primaryFailure
                    if (existing != null) {
                        if (existing !== hookFailure) existing.addSuppressed(hookFailure)
                    } else {
                        throw hookFailure
                    }
                }
            }
        }

        var withdrawn = false

        suspend fun append(
            head: TimelineHead,
            cursor: Long,
            tail: Boolean,
            preReadUrgent: UrgentReadRequest? = null,
            urgentTicket: UrgentReadRequest? = null,
            probeSatisfiedFreshRead: FreshReadToken? = null,
        ) {
            val previous = publishedWindowHead
            val previousAuthoritative = publishedWindowAuthoritative
            val previousSeal = boundary?.sealedThrough
            val previousInv = lastWindowInvalidatingIndex
            val expand = mutablePendingAcpExpansion.value.toList()
            val prevProgress = progress
            val query = if (tail) {
                WindowQuery.Tail(head, cursor, HistoryPaging.InitialLoadSize, expand)
            } else {
                WindowQuery.Newer(head, cursor, HistoryPaging.PageSize, expand)
            }
            val result = read(query) ?: return
            val page = result.window
            val resultAuthoritative = page.isAuthoritativeLatest(
                head = result.head,
                generation = generation,
                previousHeadIndex = previous?.headIndex,
                previousAuthoritative = previousAuthoritative,
                isTailOrNewer = true,
                expectedAfterExclusive = cursor,
                requirePreviousAuthoritative = tail,
            )
            val resultCoverage = WindowCoverage(
                generation = generation,
                headIndex = result.head.headIndex,
                newerCursor = page.newer.cursorOrNull,
                lastWindowInvalidatingIndex = result.lastStreamInvalidatingIndex ?: 0L,
                authoritative = resultAuthoritative,
            )
            if (urgentTicket == null && tail && shouldYieldInFlightWindow(
                    current = urgentRead.value,
                    preRead = preReadUrgent,
                    generation = generation,
                    followingLatest = followingTail(),
                    isLoadOlder = false,
                    windowCoverage = resultCoverage,
                    heldAnchor = lastPublishedPreview?.preview?.stream?.mainTrackIndex,
                )
            ) {
                yielded = true
                showReadProgress(prevProgress)
                return
            }
            if (tail && !followingTail()) {
                withdrawn = true
                if (newerCursor == null && previous != null && result.head.headIndex > previous.headIndex) {
                    newerCursor = previous.headIndex
                }
                dropFollowOnlyIfDetached()
                clearHoldState()
                syncCandidateFromSlot()
                publish()
                if (urgentTicket != null) urgentPublished = true
                return
            }
            val next = page.newer.cursorOrNull
            check(next == null || next > cursor) { "Newer history cursor did not advance." }
            val loaded = materializePages(result)
            // A long tail burst must not bridge an unscanned interval.
            val gap = page.older.cursorOrNull
            val retained = if (gap != null) {
                emptyList()
            } else {
                chunks.excluding(loaded, page.openBoundary, previousSeal)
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
            if (urgentTicket != null) {
                val outcome = urgentRead.updateAndGetOutcome { current ->
                    val settlement = settleUrgentRead(
                        current = current,
                        ticket = urgentTicket,
                        generation = generation,
                        isFullLatest = false,
                        isNavigationInstall = false,
                        isProbeSameHead = false,
                        coverage = resultCoverage,
                        rawLastInvalidatingIndex = result.lastStreamInvalidatingIndex,
                        previousWindowInvalidatingIndex = previousInv,
                        satisfiedFreshRead = probeSatisfiedFreshRead,
                    )
                    settlement.remaining to settlement
                }
                probedTailHead = null
                if (outcome.notCaughtUp) {
                    notCaughtUpFailure = outcome.reason ?: "History calibration did not catch up."
                }
                clearHoldState()
                syncCandidateFromSlot()
                urgentPublished = true
            } else if (tail && urgentRead.value?.takeIf { it.generation == generation }?.calibration != null) {
                urgentRead.updateAndGetOutcome { current ->
                    val settlement = settleUrgentRead(
                        current = current,
                        ticket = null,
                        generation = generation,
                        isFullLatest = false,
                        isNavigationInstall = false,
                        isProbeSameHead = false,
                        coverage = resultCoverage,
                        rawLastInvalidatingIndex = result.lastStreamInvalidatingIndex,
                        previousWindowInvalidatingIndex = previousInv,
                        satisfiedFreshRead = null,
                    )
                    settlement.remaining to settlement
                }
            }
            accept(result, authoritative = resultAuthoritative)
        }

        suspend fun loadNewer() {
            val cursor = newerCursor ?: return
            showReadProgress(AgentHistoryLoadState.LoadingNewer)
            append(projection.currentHead(), cursor, tail = false)
        }

        suspend fun runUrgentRead() {
            dropFollowOnlyIfDetached()
            val request = currentUrgent()
            if (request == null) {
                urgentNoOpSettled = true
                clearHoldState()
                syncCandidateFromSlot()
                publish()
                urgentPublished = true
                return
            }
            val previous = publishedWindowHead
            val head = projection.currentHead()
            val currentProbed = probedTailHead?.takeIf { it.head.revertClock.value == generation }
            val plan = selectReadPlan(
                ReadPlanInput(
                    hasExpired410 = request.expired != null,
                    hasFreshRead = request.calibration?.freshRead != null,
                    knownTarget = request.calibration?.knownTarget,
                    previousHeadIndex = previous?.headIndex,
                    previousAuthoritative = publishedWindowAuthoritative,
                    currentHeadIndex = head.headIndex,
                    hasExpandedAcp = mutablePendingAcpExpansion.value.isNotEmpty(),
                    followingTail = followingTail(),
                    probedTailHeadIndex = currentProbed?.head?.headIndex,
                    probedCoversFreshRead = currentProbed?.freshRead != null &&
                        currentProbed.freshRead === request.calibration?.freshRead,
                ),
            )
            when (plan) {
                ReadPlan.NoOp -> {
                    if (!followingTail()) {
                        withdrawn = true
                        if (previous != null && head.headIndex > previous.headIndex && newerCursor == null) {
                            newerCursor = previous.headIndex
                        }
                        dropFollowOnlyIfDetached()
                    } else {
                        urgentNoOpSettled = true
                    }
                    clearHoldState()
                    syncCandidateFromSlot()
                    publish()
                    urgentPublished = true
                }
                is ReadPlan.FullLatest -> {
                    val ticket = urgentRead.value?.takeIf { it.generation == generation }
                    failedUrgentTicket = ticket
                    val seed = if (plan.bypassSeed) null else {
                        replacementWindow?.takeIf { it.head.revertClock.value == generation }
                            ?: projection.initialWindow?.takeIf { it.head.revertClock.value == generation }
                    }
                    replacementWindow = null
                    val result = seed ?: read(InitialWindow.Latest(HistoryPaging.InitialLoadSize)) ?: return
                    if (!followingTail() && previous != null) {
                        withdrawn = true
                        if (result.head.headIndex > previous.headIndex && newerCursor == null) {
                            newerCursor = previous.headIndex
                        }
                        dropFollowOnlyIfDetached()
                        clearHoldState()
                        syncCandidateFromSlot()
                        publish()
                        urgentPublished = true
                        return
                    }
                    probedTailHead = null
                    val resultAuthoritative = result.window.isAuthoritativeLatest(
                        head = result.head,
                        generation = generation,
                        previousHeadIndex = previous?.headIndex,
                        previousAuthoritative = publishedWindowAuthoritative,
                        isTailOrNewer = false,
                    )
                    val resultCoverage = WindowCoverage(
                        generation = generation,
                        headIndex = result.head.headIndex,
                        newerCursor = result.window.newer.cursorOrNull,
                        lastWindowInvalidatingIndex = result.lastStreamInvalidatingIndex ?: 0L,
                        authoritative = resultAuthoritative,
                    )
                    install(
                        result = result,
                        coveredTicket = ticket,
                        intent = null,
                        isFullLatest = true,
                        resultAuthoritative = resultAuthoritative,
                        resultCoverage = resultCoverage,
                        settleAsUrgent = true,
                    )
                    if (result.head.headIndex < projection.currentHead().headIndex) {
                        refreshes.trySend(HistoryCommand.Refresh)
                    }
                }
                is ReadPlan.Tail -> {
                    val ticket = urgentRead.value?.takeIf { it.generation == generation }
                    failedUrgentTicket = ticket
                    val probed = currentProbed?.takeIf { plan.useProbedHead }
                    val tailHead = if (probed != null && probed.head.headIndex > head.headIndex) probed.head else head
                    val cursor = checkNotNull(previous).headIndex
                    append(
                        head = tailHead,
                        cursor = cursor,
                        tail = true,
                        urgentTicket = ticket,
                        probeSatisfiedFreshRead = probed?.freshRead,
                    )
                    if (projection.currentHead().headIndex > tailHead.headIndex) {
                        refreshes.trySend(HistoryCommand.Refresh)
                    }
                }
                ReadPlan.ProbeThenTail -> {
                    val previousHead = checkNotNull(previous)
                    val ticket = urgentRead.value?.takeIf { it.generation == generation }
                    failedUrgentTicket = ticket
                    val probe = read(InitialWindow.Latest(1), allowReplacementSeed = false) ?: return
                    if (!followingTail()) {
                        withdrawn = true
                        if (probe.head.headIndex > previousHead.headIndex && newerCursor == null) {
                            newerCursor = previousHead.headIndex
                        }
                        dropFollowOnlyIfDetached()
                        clearHoldState()
                        syncCandidateFromSlot()
                        publish()
                        urgentPublished = true
                        return
                    }
                    if (probe.head.headIndex <= previousHead.headIndex) {
                        probedTailHead = null
                        val probeCoverage = WindowCoverage(
                            generation = generation,
                            headIndex = probe.head.headIndex,
                            newerCursor = null,
                            lastWindowInvalidatingIndex = probe.lastStreamInvalidatingIndex ?: 0L,
                            authoritative = true,
                        )
                        val outcome = urgentRead.updateAndGetOutcome { current ->
                            val settlement = settleUrgentRead(
                                current = current,
                                ticket = ticket,
                                generation = generation,
                                isFullLatest = false,
                                isNavigationInstall = false,
                                isProbeSameHead = true,
                                coverage = probeCoverage,
                                rawLastInvalidatingIndex = probe.lastStreamInvalidatingIndex,
                                previousWindowInvalidatingIndex = lastWindowInvalidatingIndex,
                                satisfiedFreshRead = ticket?.calibration?.freshRead,
                            )
                            settlement.remaining to settlement
                        }
                        if (outcome.notCaughtUp) {
                            notCaughtUpFailure = outcome.reason ?: "History calibration did not catch up."
                        } else if (outcome.remaining == null) {
                            urgentNoOpSettled = true
                        }
                        clearHoldState()
                        syncCandidateFromSlot()
                        publish()
                        urgentPublished = true
                        return
                    }
                    probedTailHead = ProbedTailHead(probe.head, ticket?.calibration?.freshRead)
                    val currentNow = projection.currentHead()
                    val tailHead = if (currentNow.headIndex >= probe.head.headIndex) currentNow else probe.head
                    append(
                        head = tailHead,
                        cursor = previousHead.headIndex,
                        tail = true,
                        urgentTicket = ticket,
                        probeSatisfiedFreshRead = ticket?.calibration?.freshRead,
                    )
                    if (projection.currentHead().headIndex > tailHead.headIndex) {
                        refreshes.trySend(HistoryCommand.Refresh)
                    }
                }
            }
        }

        suspend fun refresh() {
            val head = projection.currentHead()
            val previous = publishedWindowHead
            if (previous == null) {
                val seed = replacementWindow?.takeIf { it.head.revertClock.value == generation }
                    ?: projection.initialWindow?.takeIf { it.head.revertClock.value == generation }
                replacementWindow = null
                val ticket = urgentRead.value?.takeIf { it.generation == generation }
                val result = seed ?: read(InitialWindow.Latest(HistoryPaging.InitialLoadSize)) ?: return
                install(result, ticket, isFullLatest = seed == null)
                if (result.head.headIndex < projection.currentHead().headIndex) refreshes.trySend(HistoryCommand.Refresh)
                return
            }
            if (head.headIndex <= previous.headIndex) return
            if (!followingTail()) {
                withdrawn = true
                if (newerCursor == null) newerCursor = previous.headIndex
                dropFollowOnlyIfDetached()
                clearHoldState()
                publish()
                return
            }
            val preReadUrgent = urgentRead.value?.takeIf { it.generation == generation }
            append(head, previous.headIndex, tail = true, preReadUrgent = preReadUrgent)
            if (!yielded && projection.currentHead().headIndex > head.headIndex) delay(120)
        }

        suspend fun navigate(navigation: PendingNavigation) {
            val intent = navigation.intent
            if (!isCurrent(intent)) return
            when (navigation) {
                is PendingNavigation.JumpToLatest -> {
                    val ticket = urgentRead.value?.takeIf { it.generation == generation }
                    val result = read(InitialWindow.Latest(HistoryPaging.InitialLoadSize)) ?: return
                    if (!isCurrent(intent)) return
                    install(result, ticket, intent, isFullLatest = true)
                }
                is PendingNavigation.Seek -> {
                    var target = navigation.target
                    while (isCurrent(intent)) {
                        val query = InitialWindow.Around(
                            RevertClock(generation),
                            target,
                            HistoryPaging.InitialLoadSize / 2,
                            HistoryPaging.InitialLoadSize / 2,
                        )
                        val ticket = urgentRead.value?.takeIf { it.generation == generation }
                        val result = projection.read(query)
                        // Intent identity is the request sequence, including repeated seeks to the same key.
                        if (closed || !isCurrent(intent)) return
                        check(result.head.revertClock.value == generation) { "History navigation returned a different generation." }
                        when (result) {
                            is AgentHistoryResult.NoWindow -> {
                                val resume = result.resumeCursor
                                if (resume != null) {
                                    val child = target as? Target.ByChild
                                        ?: error("Non-child history target returned continuation cursor $resume.")
                                    val previous = child.beforeRowExclusive
                                    check(resume > 0L && resume <= result.head.headIndex) {
                                        "Invalid child continuation cursor $resume for head ${result.head.headIndex}."
                                    }
                                    check(previous == null || resume < previous.commitIndex) { "Child cursor did not advance." }
                                    target = child.copy(beforeRowExclusive = Row(resume, 0))
                                } else {
                                    check(target.exactAnchor) {
                                        "Non-exact history target returned no window without continuation."
                                    }
                                    navigationCompleted = true
                                    return
                                }
                            }
                            is AgentHistoryResult.Window -> {
                                when (val resolution = result.window.targetResolution) {
                                    is TargetResolution.Found -> {
                                        install(result, ticket, intent, isFullLatest = false)
                                        return
                                    }
                                    TargetResolution.NotFound -> {
                                        check(!target.exactAnchor) {
                                            "Exact history target returned window on miss."
                                        }
                                        install(result, ticket, intent, isFullLatest = true)
                                        return
                                    }
                                    is TargetResolution.ScanBudgetReached -> error(
                                        "Navigation window unexpectedly returned continuation cursor ${resolution.resumeCursor}.",
                                    )
                                    null -> error("Navigation window missing target resolution.")
                                }
                            }
                            else -> error("Unexpected history result for navigation: $result.")
                        }
                    }
                }
            }
        }

        fun discardStaleNavigation() {
            if (failures.value.any { it.isStaleNavigation() }) {
                publishLoad(failures.value.filterNot { it.isNavigation })
            }
        }

        // Settle once, after both window publication and any target lookup. A missing
        // resolved row can fail navigation even though the old cursors are already gone.
        suspend fun perform(action: HistoryAction) {
            if (!live()) return
            acceptedWindow = false
            navigationCompleted = false
            urgentNoOpSettled = false
            notCaughtUpFailure = null
            failedUrgentTicket = null
            urgentPublished = false
            yielded = false
            withdrawn = false
            val runningUrgent = action === HistoryAction.UrgentRead ||
                (action === HistoryAction.Refresh && currentUrgent() != null)
            var failed: HistoryFailure? = null
            try {
                when (action) {
                    HistoryAction.Refresh -> if (runningUrgent) runUrgentRead() else refresh()
                    HistoryAction.UrgentRead -> runUrgentRead()
                    HistoryAction.LoadOlder -> loadOlder()
                    HistoryAction.LoadNewer -> loadNewer()
                    is PendingNavigation -> navigate(action)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                if (!live()) return
                if (action !is PendingNavigation || isCurrent(action.intent)) {
                    val failedTicket = failedUrgentTicket
                    val expiredOnly = runningUrgent &&
                        failedTicket?.expired != null &&
                        failedTicket.calibration == null
                    failed = HistoryFailure(
                        action = action,
                        state = AgentHistoryLoadState.Failed(HistoryReadFailure(failure).message, failure),
                        calibrationOnly = false,
                        expiredOnly = expiredOnly,
                    )
                }
            }
            if (!live() || yielded) return
            val notCaughtUpMessage = notCaughtUpFailure
            if (failed == null && notCaughtUpMessage != null) {
                failed = HistoryFailure(
                    action = HistoryAction.UrgentRead,
                    state = AgentHistoryLoadState.Failed(notCaughtUpMessage, HandoffNotCaughtUpException(notCaughtUpMessage)),
                    calibrationOnly = true,
                    expiredOnly = false,
                )
            }
            if (runningUrgent && !urgentPublished) {
                clearHoldState()
                syncCandidateFromSlot()
                publish()
            }
            if (acceptedWindow || navigationCompleted || urgentNoOpSettled || (withdrawn && publishedWindowHead != null)) {
                progress = AgentHistoryLoadState.Ready
            }
            val retained = failures.value.filterNot {
                it.isStaleNavigation() || it.isNavigation == failed?.isNavigation ||
                    (if (it.isNavigation) navigationCompleted else acceptedWindow || withdrawn || urgentNoOpSettled)
            }
            publishLoad(if (failed == null) retained else listOf(failed) + retained)
        }

        suspend fun refreshIfUnblocked() {
            dropFollowOnlyIfDetached()
            if (failures.value.isNotEmpty()) {
                if (activeHold != null) {
                    clearHoldState()
                    syncCandidateFromSlot()
                    publish()
                }
                return
            }
            perform(if (currentUrgent() != null) HistoryAction.UrgentRead else HistoryAction.Refresh)
        }

        suspend fun runPendingCalibrationIfReady() {
            dropFollowOnlyIfDetached()
            if (currentUrgent() == null) {
                if (activeHold != null) {
                    clearHoldState()
                    syncCandidateFromSlot()
                    publish()
                }
                return
            }
            if (failures.value.isNotEmpty()) {
                if (activeHold != null) {
                    clearHoldState()
                    syncCandidateFromSlot()
                    publish()
                }
                return
            }
            perform(HistoryAction.UrgentRead)
        }

        urgentRead.update { it?.takeIf { req -> req.generation == sourceGeneration } }
        if (activeGeneration != generation) {
            activeGeneration = generation
            previewSlot.resetGeneration()
            withdrawNavigation(preserveGeneration = generation)
            mutableVisibleItems.value = emptyList()
            accessedItem.value = null
            mutablePendingAcpExpansion.value = emptySet()
            syncStreamingCollapseScope(generation, streaming = null, liveTailDepth = 0)
            releaseAllCachedItems()
            publishLoad(emptyList())
            publish()
        }
        olderDemandPending.value = false
        newerDemandPending.value = false
        publishActiveTurnDuration()
        refreshIfUnblocked()
        readPreview()
        while (live()) {
            val navigation = pendingNavigation.getAndUpdate { if (it?.intent?.generation == generation) null else it }
            if (navigation != null && navigation.intent.generation == generation) {
                perform(navigation)
                continue
            }
            if (!live()) return
            discardStaleNavigation()
            if (pendingNavigation.value != null) continue
            runPendingCalibrationIfReady()
            if (!live()) return
            if (pendingNavigation.value != null) continue
            scheduleAccessDemand()
            val command = selectUnbiased<HistoryCommand?> {
                refreshes.onReceiveCatching { it.getOrNull() }
                commands.onReceiveCatching { it.getOrNull() }
                previews.onReceiveCatching { if (it.isSuccess) HistoryCommand.PreviewChanged else null }
                structureChanges.onReceiveCatching { if (it.isSuccess) HistoryCommand.StructureChanged else null }
            } ?: break
            if (closed || generation != sourceGeneration) return
            if (pendingNavigation.value == null) discardStaleNavigation()
            try {
                when (command) {
                    HistoryCommand.Refresh -> refreshIfUnblocked()
                    HistoryCommand.CoreChanged -> {
                        publishActiveTurnDuration()
                        publish()
                    }
                    is HistoryCommand.LoadOlder -> {
                        if (failures.value.isEmpty() && currentUrgent() == null && isCurrent(command.window) && needsOlder(command.window)) {
                            perform(HistoryAction.LoadOlder)
                        }
                    }
                    is HistoryCommand.LoadNewer -> {
                        if (failures.value.isEmpty() && currentUrgent() == null && isCurrent(command.window) && needsNewer(command.window)) {
                            perform(HistoryAction.LoadNewer)
                        }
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
                    HistoryCommand.StructureChanged -> {
                        structureVersion++
                        publish()
                    }
                    HistoryCommand.Navigate -> Unit
                    is HistoryCommand.Retry -> {
                        if (failures.value.any { it === command.failure }) perform(command.failure.action)
                    }
                    HistoryCommand.TurnChanged -> {
                        val turnState = agentState.streaming?.turnState?.value
                        val current = typedOutput?.takeIf { it.lifetime.active }
                        when (val signal = turnState?.toStreamSignal()) {
                            is TurnStateSignal.ActiveStream -> {
                                if (current != null && signal.binding != current.binding) {
                                    typedOutput = previewSlot
                                        .read(null, generation, maxInvalidatingIndex())
                                        ?.takeIf { it.binding == signal.binding }
                                } else {
                                    typedOutput = current
                                }
                            }
                            TurnStateSignal.AmbiguousHint -> {
                                val active = turnState as? TurnState.Active
                                val differentLease = active != null && current != null && active.leaseId != current.binding.leaseId
                                val differentTurn = active?.turnClock != null && current != null && active.turnClock != current.stream.turnClock
                                if (differentLease || differentTurn) {
                                    typedOutput = null
                                } else {
                                    typedOutput = current
                                    if (current != null) refreshes.trySend(HistoryCommand.Refresh)
                                }
                            }
                            TurnStateSignal.ExplicitRevoke -> {
                                typedOutput = null
                            }
                            null -> typedOutput = current
                        }
                        publish()
                    }
                    HistoryCommand.PreviewChanged -> readPreview()
                    HistoryCommand.TickActiveTurnDuration -> publishActiveTurnDuration()
                }
            } finally {
                if (command is HistoryCommand.LoadOlder) olderDemandPending.value = false
                if (command is HistoryCommand.LoadNewer) newerDemandPending.value = false
            }
        }
    }

    private fun publishHistoryItems(
        structure: HistoryWindowStructure,
        openWorkGroup: OpenWorkGroupHistoryItemViewModelImpl?,
        streaming: HistoryStreamingItem?,
        pending: List<PendingRecord>,
    ) {
        val generation = structure.generation
        if (closed || sourceGeneration != generation) return
        val projected = projectVisibleRows(
            chunks = structure.chunks,
            sealedThrough = structure.sealedThrough,
            openWorkGroup = openWorkGroup,
            openWorkGroupCollapsed = structure.openWorkGroupCollapsed,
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
            publishPresentation(current, streaming, pending, structure.liveTailState.depth)
            return
        }
        activeGeneration = generation
        val nextWindow = HistoryItemWindowImpl(
            generation = generation,
            items = items,
            keys = keys,
            depths = depths,
            hasOlder = structure.hasOlder,
            hasNewer = structure.hasNewer,
            liveTailState = structure.liveTailState,
            onAccess = ::registerAccess,
        )
        publishPresentation(nextWindow, streaming, pending, structure.liveTailState.depth, updateWindow = true)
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

    private fun publishPresentation(
        window: HistoryItemWindowImpl,
        streaming: HistoryStreamingItem?,
        pending: List<PendingRecord>,
        liveTailDepth: Int,
        updateWindow: Boolean = false,
    ) {
        if (closed) return
        syncStreamingCollapseScope(window.generation, streaming, liveTailDepth)
        if (updateWindow) mutableHistoryItems.value = window
        val current = mutablePresentation.value
        if (current.window !== window || current.streaming != streaming || current.pendingTools !== pending) {
            mutablePresentation.value = HistoryPresentation(window, streaming, pending)
        }
        mutableStreamingItem.value = mutablePresentation.value.streaming
    }
}

public actual fun createAgentHistoryViewModel(
    source: AgentHistorySource,
    ownerScope: CoroutineScope,
    running: StateFlow<Boolean>,
    canRevertAndFork: StateFlow<Boolean>,
): AgentHistoryViewModel = AgentHistoryViewModelImpl(source, ownerScope, running, canRevertAndFork)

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
                if (row is UnitRow.ProgressNote && item is ProgressNoteHistoryItemViewModel) {
                    emitExpandedProgressNoteChildren(item)
                    emit(item, key, 1)
                } else {
                    emit(item, key, 1)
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
        is ContextCompactionHistoryItemViewModel -> index
        is TurnStatusHistoryItemViewModel -> index
        is NoticeHistoryItemViewModel -> index
        is WorkEventHistoryItemViewModel -> index
        is SubagentEventHistoryItemViewModel -> index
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
    data object StructureChanged : HistoryCommand
    data object Navigate : HistoryCommand
    data class Retry(val failure: HistoryFailure) : HistoryCommand
    data object TurnChanged : HistoryCommand
    data object PreviewChanged : HistoryCommand
    data object TickActiveTurnDuration : HistoryCommand
}

private class HandoffNotCaughtUpException(message: String) : Exception(message)

private class PublishedPreview(
    val preview: HistoryPreview,
    val parts: List<HistoryStreamingPart>,
) {
    fun toSnapshot(): PublishedOutputSnapshot = PublishedOutputSnapshot(
        binding = preview.binding,
        parts = parts,
        sealed = preview.effectiveSealed,
        lifetimeActive = preview.lifetime.active,
        retirement = preview.lifetime.retirement,
    )
}

private class ProbedTailHead(
    val head: TimelineHead,
    val freshRead: FreshReadToken?,
)

private inline fun <T, R> MutableStateFlow<T>.updateAndGetOutcome(
    transform: (T) -> Pair<T, R>,
): R {
    while (true) {
        val current = value
        val (next, outcome) = transform(current)
        if (compareAndSet(current, next)) return outcome
    }
}

private sealed interface HistoryAction {
    data object Refresh : HistoryAction
    data object LoadOlder : HistoryAction
    data object LoadNewer : HistoryAction
    data object UrgentRead : HistoryAction
}

private class HistoryFailure(
    val action: HistoryAction,
    val state: AgentHistoryLoadState.Failed,
    val calibrationOnly: Boolean = false,
    val expiredOnly: Boolean = false,
) {
    val isNavigation: Boolean get() = action is PendingNavigation
}

private sealed interface PendingNavigation : HistoryAction {
    val intent: HistoryNavigationIntent
    data class JumpToLatest(override val intent: HistoryNavigationIntent) : PendingNavigation
    data class Seek(val target: Target, override val intent: HistoryNavigationIntent) : PendingNavigation
}

private class HistoryNavigationIntent(
    val generation: Long,
    val isTargetCurrent: () -> Boolean = { true },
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
    val liveTailState: HistoryLiveTailState,
)

private fun List<HistoryItemViewModel>.sameIdentities(
    other: List<HistoryItemViewModel>,
): Boolean =
    size == other.size && indices.all { index -> this[index] === other[index] }
