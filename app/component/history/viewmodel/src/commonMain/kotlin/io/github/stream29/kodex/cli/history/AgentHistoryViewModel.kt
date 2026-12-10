package io.github.stream29.kodex.cli.history

import io.github.stream29.kodex.agentstate.contract.KodexAgentStateValue
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.WorkCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAcpToolCall
import io.github.stream29.kodex.agentstorage.contract.ObservableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.getCommitAtOrBefore
import io.github.stream29.kodex.agentstorage.contract.getCommitExact
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getUnstableAtOrNull
import io.github.stream29.kodex.utils.rpcexception.CacheNonceMismatch
import io.github.stream29.kodex.app.history.contract.AgentHistoryLoadState
import io.github.stream29.kodex.app.history.contract.AgentHistoryViewModel
import io.github.stream29.kodex.app.history.contract.HistoryItemWindow
import io.github.stream29.kodex.app.history.contract.HistoryScrollEffect
import io.github.stream29.kodex.app.history.contract.HistoryScrollTarget
import io.github.stream29.kodex.app.history.contract.HistoryStreamingItem
import io.github.stream29.kodex.app.history.contract.HistoryStreamingKind
import io.github.stream29.kodex.app.history.contract.item.ContextCompactionHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.HistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.MessageHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.PatchHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.PlanUpdateHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.ReasoningHistoryItemViewModel
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReasoning
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSummaryCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTurnAborted
import io.github.stream29.kodex.openai.ReasoningItemReasoningSummary
import io.github.stream29.kodex.openai.ReasoningItemContent
import io.github.stream29.kodex.app.history.contract.item.RequestUserInputHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.ToolHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.TurnStatusHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.WorkGroupChildHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.WorkGroupHistoryItemViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Instant

/** Newest-first History state backed by a bounded, index-driven local window. */
internal class AgentHistoryViewModelImpl(
    private val agentState: AgentHistorySource,
    private val scope: CoroutineScope,
    private val runningTurn: StateFlow<Boolean>,
    override val environmentNames: StateFlow<Map<String, String>>,
    override val canRevertAndFork: StateFlow<Boolean>,
) : AgentHistoryViewModel {
    private val commands = Channel<HistoryCommand>(capacity = Channel.BUFFERED)
    private val olderDemandPending = MutableStateFlow(false)
    private val newerDemandPending = MutableStateFlow(false)
    private val accessedItem = MutableStateFlow<HistoryItemViewModel?>(null)
    private val turnDurationResolver = HistoryTurnDurationResolver(agentState.storage)
    private var activeGeneration: Long = agentState.cacheNonce?.value ?: 0
    private var closed = false

    private val itemCache = mutableMapOf<Int, HistoryItemViewModel>()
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
        if (closed || activeGeneration != generation || (agentState.cacheNonce?.value ?: generation) != generation) return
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
    private var visibleItems: List<HistoryItemViewModel> = emptyList()

    init {
        scope.launch { runHistoryLoop() }
        scope.launch {
            agentState.latestIndex.collect { latestIndex ->
                commands.send(HistoryCommand.Refresh(latestIndex))
            }
        }
        agentState.readEpoch?.let { epochs ->
            scope.launch {
                epochs.drop(1).filterNotNull().collect {
                    commands.send(HistoryCommand.Refresh(agentState.latestIndex.value))
                }
            }
        }
        agentState.cacheNonce?.let { nonce ->
            scope.launch {
                nonce.collect { generation ->
                    withdrawNavigation(preserveGeneration = generation)
                    commands.send(HistoryCommand.Invalidate(generation))
                }
            }
        }
        scope.launch {
            val observable = agentState.storage as? ObservableKodexAgentStorage
            val timeline = if (observable == null) agentState.latestIndex.map { it to null }
                else combine(agentState.latestIndex, observable.cacheNonce) { index, nonce -> index to nonce }
            val changes = agentState.readEpoch?.let { epochs ->
                combine(timeline, epochs.filterNotNull()) { position, epoch -> position to epoch }
            } ?: timeline.map { it to null }
            changes.collect { (position, epoch) ->
                val (latestIndex, nonce) = position
                try {
                    val pending = loadPendingTools(latestIndex)
                    if (nonce == observable?.cacheNonce?.value &&
                        epoch === agentState.readEpoch?.value
                    ) publishPendingTools(pending)
                } catch (failure: CacheNonceMismatch) {
                    if (observable == null) throw failure
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    if (agentState.readEpoch == null) throw failure
                }
            }
        }
        scope.launch {
            var ticker: Job? = null
            try {
                runningTurn.collect { active ->
                    ticker?.cancel()
                    ticker = if (active) {
                        scope.launch {
                            try {
                                commands.send(HistoryCommand.UpdateLatestTurn(active = true))
                                while (true) {
                                    delay(1_000)
                                    commands.send(HistoryCommand.UpdateLatestTurn(active = true))
                                }
                            } finally {
                                commands.trySend(HistoryCommand.UpdateLatestTurn(active = false))
                            }
                        }
                    } else null
                    if (!active) {
                        commands.send(HistoryCommand.UpdateLatestTurn(active = false))
                    }
                }
            } finally {
                ticker?.cancel()
            }
        }
        scope.launch {
            var externalWriteStart: Int? = null
            agentState.state.collect { state ->
                publishStreamingItem(state.toStreamingItem())
                if (state == KodexAgentStateValue.ExternalWrite) {
                    if (externalWriteStart == null) {
                        externalWriteStart = agentState.latestIndex.value
                    }
                } else {
                    externalWriteStart?.let { startIndex ->
                        commands.send(
                            HistoryCommand.ExternalWriteFinished(
                                startIndex = startIndex,
                                endIndex = agentState.latestIndex.value,
                                generation = agentState.cacheNonce?.value,
                            ),
                        )
                    }
                    externalWriteStart = null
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
        val positions = items.indices.filter { position ->
            items[position] === accessed || visibleItems.any { it === items[position] }
        }
        return if (positions.isEmpty()) null else positions.first()..positions.last()
    }

    private fun needsOlder(window: HistoryItemWindowImpl): Boolean =
        accessRange(window.items)?.let { window.size - 1 - it.last < HistoryPaging.PrefetchDistance } == true

    private fun needsNewer(window: HistoryItemWindowImpl): Boolean =
        accessRange(window.items)?.let { it.first < HistoryPaging.PrefetchDistance } == true

    private fun scheduleAccessDemand() {
        val window = mutableHistoryItems.value
        if (needsOlder(window)) registerOlderDemand(window)
        if (needsNewer(window)) registerNewerDemand(window)
    }

    override fun contains(generation: Long, storageIndex: Int): Boolean {
        val window = mutableHistoryItems.value
        return !closed && generation == window.generation &&
            (agentState.cacheNonce?.value?.let { it == generation } != false) &&
            window.containsStableIndex(storageIndex)
    }

    private fun isCurrent(window: HistoryItemWindow): Boolean =
        !closed && mutableHistoryItems.value === window &&
            (agentState.cacheNonce?.value?.let { it == window.generation } != false)

    override fun reportViewport(
        window: HistoryItemWindow,
        visibleItems: List<HistoryItemViewModel>,
    ) {
        if (!isCurrent(window)) return
        val current = mutableHistoryItems.value.items
        if (visibleItems.any { visible -> current.none { it === visible } }) return
        this.visibleItems = visibleItems.toList()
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
            intent.generation == (agentState.cacheNonce?.value ?: activeGeneration)

    private fun publishScrollEffect(intent: HistoryNavigationIntent, target: HistoryScrollTarget) {
        val window = mutableHistoryItems.value
        if (isCurrent(intent) && intent.generation == window.generation && isCurrent(window)) {
            mutablePendingScrollEffect.value = HistoryScrollEffect(window.generation, target, intent.isTargetCurrent)
        }
    }

    override fun requestScrollToLatest() {
        if (closed) return
        mutableFollowsLatest.value = true
        val intent = HistoryNavigationIntent(agentState.cacheNonce?.value ?: activeGeneration)
        navigationIntent = intent
        mutablePendingScrollEffect.value = null
        pendingNavigation.value = PendingNavigation.JumpToLatest(intent)
        commands.trySend(HistoryCommand.Navigate)
    }

    override fun requestScrollToStorageIndex(storageIndex: Int) =
        seek(storageIndex, HistoryNavigationIntent(agentState.cacheNonce?.value ?: activeGeneration))

    override fun requestScrollToAnchor(storageIndex: Int, generation: Long, isCurrent: () -> Boolean) {
        if ((agentState.cacheNonce?.value ?: activeGeneration) != generation) return
        seek(storageIndex, HistoryNavigationIntent(generation, exactAnchor = true, isTargetCurrent = isCurrent))
    }

    private fun seek(storageIndex: Int, intent: HistoryNavigationIntent) {
        if (closed || !intent.isTargetCurrent()) return
        navigationIntent = intent
        mutablePendingScrollEffect.value = null
        pendingNavigation.value = PendingNavigation.SeekToStorageIndex(storageIndex, intent)
        commands.trySend(HistoryCommand.Navigate)
    }

    override fun close() {
        closed = true
        withdrawNavigation()
        visibleItems = emptyList()
        accessedItem.value = null
        commands.close()
        releaseAllCachedItems()
        scope.cancel()
    }

    private fun itemContext(generation: Long): HistoryItemLoadContext =
        HistoryItemLoadContext(
            agentState = agentState,
            scope = scope,
            isGenerationCurrent = {
                !closed && activeGeneration == generation &&
                    (agentState.cacheNonce?.value?.let { it == generation } != false)
            },
            environmentNames = environmentNames,
            isAcpExpanded = { it in mutablePendingAcpExpansion.value },
            clearAcpExpansion = { callId -> mutablePendingAcpExpansion.update { it - callId } },
        )

    private fun materialize(
        descriptor: HistoryItemDescriptor,
        generation: Long = activeGeneration,
    ): HistoryItemViewModel {
        itemCache[descriptor.index]?.let { return it }
        return createItem(descriptor, generation).also { item ->
            itemCache[descriptor.index] = item
        }
    }

    private fun createItem(
        descriptor: HistoryItemDescriptor,
        generation: Long,
    ): HistoryItemViewModel {
        val context = itemContext(generation)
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
                val summary = (descriptor.event as? StableSummaryCompaction)
                    ?.summary
                    ?.takeIf(String::isNotBlank)
                ContextCompactionHistoryItemViewModel(descriptor.index, descriptor.elapsed, summary)
            }

            HistoryItemKind.TurnStatus ->
                TurnStatusHistoryItemViewModel(
                    index = descriptor.index,
                    event = descriptor.event as StableTurnAborted,
                    elapsed = descriptor.elapsed,
                )
        }
    }

    private fun materializeProjection(
        item: HistoryProjectionItem,
        generation: Long = activeGeneration,
    ): HistoryItemViewModel = when (item) {
        is HistoryProjectionItem.Stable -> materialize(item.descriptor, generation)
        is HistoryProjectionItem.WorkGroup -> {
            val disclosesLiveTool = itemCache.any { (index, child) ->
                index in item.indexRange && when (child) {
                    is ToolHistoryItemViewModelImpl -> child.historyCallId in mutablePendingAcpExpansion.value
                    is PatchHistoryItemViewModelImpl -> child.historyCallId in mutablePendingAcpExpansion.value
                    else -> false
                }
            }
            itemCache.keys
                .filter { index -> index in item.indexRange }
                .forEach { index -> itemCache.remove(index)?.release() }
            val key = GroupKey(
                oldestIndex = item.indexRange.first,
                newestIndex = item.indexRange.last,
            )
            groupCache.getOrPut(key) {
                WorkGroupHistoryItemViewModelImpl(
                    indexRange = item.indexRange,
                    itemCount = item.itemCount,
                    groupElapsed = item.elapsed,
                    context = itemContext(generation),
                    childFactory = {
                        materializeGroupChildren(item, generation)
                    },
                )
            }.also { if (disclosesLiveTool) it.expand() }
        }
    }

    private suspend fun materializeGroupChildren(
        group: HistoryProjectionItem.WorkGroup,
        generation: Long,
    ): List<WorkGroupChildHistoryItemViewModel> = withContext(Dispatchers.Default) {
        val values = agentState.storage.getCommitsIn(group.indexRange, AgentCommitType.WorkTypes)
        check(values.size == group.itemCount) {
            "History work group ${group.indexRange} expected ${group.itemCount} values, " +
                "but storage returned ${values.size}."
        }
        var previousTimestamp = if (group.indexRange.first > 0) {
            agentState.storage.getCommitAtOrBefore(
                group.indexRange.first - 1,
                AgentCommitType.CleanEventTypes,
            )?.createdAt
        } else {
            null
        }
        val descriptors = values.map { (index, commit, createdAt) ->
            val event = commit as WorkCommit
            event.toHistoryItemDescriptor(
                index = index,
                source = HistoryItemSource.Work,
                elapsed = elapsedBetween(previousTimestamp, createdAt),
                createdAt = createdAt,
            ).also {
                previousTimestamp = createdAt
            }
        }
        descriptors.asReversed().map { descriptor ->
            check(descriptor.isFoldable()) {
                "Only foldable work events can be nested in a History work group."
            }
            createItem(descriptor, generation) as WorkGroupChildHistoryItemViewModel
        }
    }

    private fun pruneCaches(items: List<HistoryProjectionItem>) {
        val retainedIndexes = items.mapNotNullTo(mutableSetOf()) { item ->
            (item as? HistoryProjectionItem.Stable)?.descriptor?.index
        }
        itemCache.keys
            .filterNot(retainedIndexes::contains)
            .forEach { index -> itemCache.remove(index)?.release() }

        val retainedGroups = items.mapNotNullTo(mutableSetOf()) { item ->
            (item as? HistoryProjectionItem.WorkGroup)?.let { group ->
                GroupKey(group.indexRange.first, group.indexRange.last)
            }
        }
        groupCache.keys
            .filterNot(retainedGroups::contains)
            .forEach { key -> groupCache.remove(key)?.collapse() }
    }

    private fun materializeChunk(
        fromInclusive: Int,
        chunk: LoadedHistoryChunk,
        generation: Long,
    ): HistoryWindowChunk = HistoryWindowChunk(
        fromInclusive = fromInclusive,
        projections = chunk.items,
        items = chunk.items.map { item -> materializeProjection(item, generation) },
    )

    private fun materializePages(
        fromInclusive: Int,
        page: LoadedHistoryChunk,
        generation: Long,
    ): List<HistoryWindowChunk> = page.items.chunked(HistoryPaging.PageSize).mapIndexed { index, items ->
        materializeChunk(
            if (index == 0) fromInclusive else items.first().newestStorageIndex,
            LoadedHistoryChunk(items, null),
            generation,
        )
    }

    /** Clip overlap at item boundaries; a new sealed group may replace an open-work suffix. */
    private fun List<HistoryWindowChunk>.olderThan(index: Int): List<HistoryWindowChunk> = mapNotNull { chunk ->
        val start = chunk.projections.indexOfFirst { it.newestStorageIndex < index }
        when {
            start < 0 -> null
            start == 0 -> chunk
            else -> HistoryWindowChunk(
                chunk.projections[start].newestStorageIndex,
                chunk.projections.drop(start),
                chunk.items.drop(start),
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

    private suspend fun runHistoryLoop() {
        var initialized = false
        var observedLatestIndex = -1
        var observedTurnIndexEntry: Int? = null
        var nextOlderIndex: Int? = null
        var hasNewer = false
        var lastInvalidation: Pair<Int, Int>? = null
        var activeTurn = runningTurn.value
        var activeTurnStart: Instant? = null
        var chunks: List<HistoryWindowChunk> = emptyList()

        fun publishActiveTurnDuration() {
            mutableActiveTurnDuration.value = if (activeTurn) {
                activeTurnStart?.let { start ->
                    (Clock.System.now() - start)
                        .takeIf { duration ->
                            duration >= Duration.ZERO && duration.isFinite()
                        }
                }
            } else {
                null
            }
        }

        suspend fun refreshActiveTurnStart(force: Boolean = false) {
            val currentIndexEntry = if (observedLatestIndex >= 0) {
                agentState.storage.getCommitAtOrBefore(observedLatestIndex, AgentCommitType.IndexTypes)?.index
            } else {
                null
            }
            if (!activeTurn) {
                activeTurnStart = null
                observedTurnIndexEntry = currentIndexEntry
                publishActiveTurnDuration()
                return
            }
            if (force || currentIndexEntry != observedTurnIndexEntry) {
                activeTurnStart = turnDurationResolver.activeTurnStartTimestamp(
                    observedLatestIndex,
                )
                observedTurnIndexEntry = currentIndexEntry
            }
            publishActiveTurnDuration()
        }

        suspend fun replaceWindow(
            latestIndex: Int,
            invalidate: Boolean,
        ) {
            accessedItem.value = null
            visibleItems = emptyList()
            val currentGeneration = mutableHistoryItems.value.generation
            val replacementGeneration = agentState.cacheNonce?.value ?: if (invalidate) {
                check(currentGeneration < Long.MAX_VALUE) {
                    "History generations are exhausted."
                }
                currentGeneration + 1
            } else {
                currentGeneration
            }
            if (!initialized || invalidate) {
                mutableLoadState.value = AgentHistoryLoadState.Initializing
            }
            if (invalidate) {
                mutablePendingAcpExpansion.value = emptySet()
                withdrawNavigation(preserveGeneration = replacementGeneration.takeIf {
                    agentState.cacheNonce != null && it != currentGeneration
                })
                visibleItems = emptyList()
                activeGeneration = replacementGeneration
                initialized = false
                releaseAllCachedItems()
                chunks = emptyList()
                publishHistoryItems(
                    chunks = chunks,
                    generation = replacementGeneration,
                    hasOlder = false,
                    hasNewer = false,
                )
            } else {
                activeGeneration = replacementGeneration
            }

            val batch = readInCurrentEpoch {
                agentState.storage.readHistoryPage(
                    fromInclusive = latestIndex,
                    snapshotIndex = latestIndex,
                    size = HistoryPaging.InitialLoadSize,
                )
            }
            if (closed || agentState.cacheNonce?.value?.let { it != replacementGeneration } == true) return
            observedLatestIndex = latestIndex
            nextOlderIndex = batch.nextOlderIndex
            hasNewer = false
            initialized = true
            chunks = materializePages(latestIndex, batch, replacementGeneration)
            pruneCaches(chunks.flatMap { chunk -> chunk.projections })
            publishHistoryItems(
                chunks = chunks,
                generation = replacementGeneration,
                hasOlder = nextOlderIndex != null,
                hasNewer = false,
            )
            mutableLoadState.value = AgentHistoryLoadState.Ready
            refreshActiveTurnStart(force = invalidate)
        }

        suspend fun refresh(latestIndex: Int) {
            if (!initialized) {
                replaceWindow(latestIndex, invalidate = false)
                return
            }
            if (latestIndex < observedLatestIndex) {
                lastInvalidation = observedLatestIndex to latestIndex
                replaceWindow(latestIndex, invalidate = true)
                return
            }
            if (latestIndex == observedLatestIndex) return
            if (!mutableFollowsLatest.value || hasNewer) {
                observedLatestIndex = latestIndex
                hasNewer = chunks.isNotEmpty()
                publishHistoryItems(
                    chunks = chunks,
                    hasOlder = nextOlderIndex != null,
                    hasNewer = hasNewer,
                )
                mutableLoadState.value = AgentHistoryLoadState.Ready
                refreshActiveTurnStart()
                return
            }

            if (chunks.isEmpty()) {
                replaceWindow(latestIndex, invalidate = false)
                return
            }
            val batch = readInCurrentEpoch {
                agentState.storage.readHistoryPage(
                    fromInclusive = latestIndex,
                    snapshotIndex = latestIndex,
                    newerThan = chunks.first().newestStorageIndex,
                    size = HistoryPaging.InitialLoadSize,
                )
            }
            if (closed || agentState.cacheNonce?.value?.let { it != activeGeneration } == true) return
            observedLatestIndex = latestIndex
            if (batch.items.isEmpty()) {
                refreshActiveTurnStart()
                return
            }
            val newPages = materializePages(latestIndex, batch, activeGeneration)
            // A burst can publish more than a page. Do not join two disjoint ranges:
            // the missing interval must remain reachable through the older cursor.
            val retained = if (batch.nextOlderIndex != null &&
                batch.nextOlderIndex > chunks.first().newestStorageIndex
            ) emptyList() else chunks.olderThan(newPages.last().oldestStorageIndex)
            val all = newPages + retained
            val combined = trimPages(all, dropNewer = false)
            val removedOlder = all.drop(combined.size)
            chunks = combined
            if (removedOlder.isNotEmpty()) {
                nextOlderIndex = removedOlder.first().fromInclusive
            } else if (retained.isEmpty()) {
                nextOlderIndex = batch.nextOlderIndex
            }
            hasNewer = false
            pruneCaches(chunks.flatMap { chunk -> chunk.projections })
            publishHistoryItems(
                chunks = chunks,
                hasOlder = nextOlderIndex != null,
                hasNewer = false,
            )
            mutableLoadState.value = AgentHistoryLoadState.Ready
            refreshActiveTurnStart()
        }

        suspend fun loadOlder() {
            try {
                val fromInclusive = nextOlderIndex
                if (fromInclusive == null) {
                    mutableLoadState.value = AgentHistoryLoadState.Ready
                    return
                }
                mutableLoadState.value = AgentHistoryLoadState.LoadingOlder
                val batch = readInCurrentEpoch {
                    agentState.storage.readHistoryPage(
                        fromInclusive = fromInclusive,
                        snapshotIndex = observedLatestIndex,
                    )
                }
                if (closed || agentState.cacheNonce?.value?.let { it != activeGeneration } == true) return
                if (batch.items.isEmpty()) {
                    nextOlderIndex = batch.nextOlderIndex
                } else {
                    val loaded = materializePages(fromInclusive, batch, activeGeneration)
                    val all = chunks + loaded
                    val combined = trimPages(all, dropNewer = true)
                    if (combined.size < all.size) hasNewer = true
                    chunks = combined
                    nextOlderIndex = batch.nextOlderIndex
                }
                pruneCaches(chunks.flatMap { chunk -> chunk.projections })
                publishHistoryItems(
                    chunks = chunks,
                    hasOlder = nextOlderIndex != null,
                    hasNewer = hasNewer,
                )
            } finally {
                olderDemandPending.value = false
            }
            // Ready observers may synchronously request the next page.
            mutableLoadState.value = AgentHistoryLoadState.Ready
        }

        suspend fun loadNewer() {
            try {
                val head = chunks.firstOrNull()
                if (head == null) {
                    replaceWindow(observedLatestIndex, invalidate = false)
                    return
                }
                mutableLoadState.value = AgentHistoryLoadState.LoadingNewer
                val batch = readInCurrentEpoch {
                    agentState.storage.readNewerHistoryPage(
                        afterExclusive = head.newestStorageIndex,
                        snapshotIndex = observedLatestIndex,
                    )
                }
                if (closed || agentState.cacheNonce?.value?.let { it != activeGeneration } == true) return
                if (batch == null || batch.items.isEmpty()) {
                    hasNewer = false
                } else {
                    val fromInclusive = batch.items.maxOf { item -> item.newestStorageIndex }
                    val loaded = materializePages(fromInclusive, batch, activeGeneration)
                    val retained = chunks.olderThan(loaded.last().oldestStorageIndex)
                    val all = loaded + retained
                    val combined = trimPages(all, dropNewer = false)
                    val removedOlder = all.drop(combined.size)
                    if (removedOlder.isNotEmpty()) {
                        nextOlderIndex = removedOlder.first().fromInclusive
                    }
                    chunks = combined
                    hasNewer = loaded.first().newestStorageIndex < observedLatestIndex
                }
                pruneCaches(chunks.flatMap { chunk -> chunk.projections })
                publishHistoryItems(
                    chunks = chunks,
                    hasOlder = nextOlderIndex != null,
                    hasNewer = hasNewer,
                )
            } finally {
                newerDemandPending.value = false
            }
            mutableLoadState.value = AgentHistoryLoadState.Ready
        }

        suspend fun seekToStorageIndex(storageIndex: Int, intent: HistoryNavigationIntent) {
            if (!isCurrent(intent)) return
            val snapshotIndex = agentState.latestIndex.value
            val epoch = readableEpoch()
            val indexEntry = readInCurrentEpoch(epoch) {
                agentState.storage.getCommitExact(storageIndex, AgentCommitType.IndexTypes)?.commit as? IndexCommit
            }
            if (!isCurrent(intent)) return
            if (intent.exactAnchor && indexEntry == null) return
            checkNotNull(indexEntry) { "The selected History entry is no longer available." }
            val displayIndex = storageIndex
            if (intent.exactAnchor && displayIndex > snapshotIndex) return
            check(displayIndex <= snapshotIndex) {
                "The selected History entry is no longer available."
            }
            if (!intent.exactAnchor) mutableLoadState.value = AgentHistoryLoadState.Initializing
            val batch = readInCurrentEpoch(epoch) {
                agentState.storage.readHistoryPage(
                    fromInclusive = displayIndex,
                    snapshotIndex = snapshotIndex,
                )
            }
            if (!isCurrent(intent) || (intent.exactAnchor && batch.items.isEmpty())) return
            check(batch.items.isNotEmpty()) {
                "The selected History entry has no visible History item."
            }
            val newer = readInCurrentEpoch(epoch) {
                agentState.storage.readNewerHistoryChunk(
                    afterExclusive = batch.items.first().newestStorageIndex,
                    snapshotIndex = snapshotIndex,
                )
            } != null
            if (!isCurrent(intent)) return
            val loaded = materializePages(displayIndex, batch, activeGeneration)
            val exact = loaded.flatMap { it.items }.firstOrNull { it.storageIndex == displayIndex }
            if (intent.exactAnchor && exact == null) return
            accessedItem.value = null
            visibleItems = emptyList()
            observedLatestIndex = snapshotIndex
            nextOlderIndex = batch.nextOlderIndex
            hasNewer = newer
            initialized = true
            chunks = loaded
            if (navigationIntent === intent) mutableFollowsLatest.value = !newer
            pruneCaches(chunks.flatMap { chunk -> chunk.projections })
            publishHistoryItems(
                chunks = chunks,
                hasOlder = nextOlderIndex != null,
                hasNewer = newer,
            )
            val target = exact ?: loaded.first().items.first()
            publishScrollEffect(intent, HistoryScrollTarget.Item(target))
            mutableLoadState.value = AgentHistoryLoadState.Ready
            refreshActiveTurnStart()
        }

        suspend fun synchronizeGeneration() {
            while (!closed) {
                val generation = agentState.cacheNonce?.value ?: return
                if (activeGeneration == generation) return
                replaceWindow(agentState.latestIndex.value, invalidate = true)
            }
        }

        suspend fun navigate(navigation: PendingNavigation) {
            // Retained navigation can run before the next channel receive as well.
            synchronizeGeneration()
            when (navigation) {
                is PendingNavigation.JumpToLatest -> if (isCurrent(navigation.intent)) {
                    replaceWindow(agentState.latestIndex.value, invalidate = false)
                    publishScrollEffect(navigation.intent, HistoryScrollTarget.Latest)
                }
                is PendingNavigation.SeekToStorageIndex -> seekToStorageIndex(navigation.storageIndex, navigation.intent)
            }
        }

        for (command in commands) {
            try {
                // Invalidation wins over retained navigation, but only withdraws the old nonce.
                // A late queued Invalidate must not release the already-current destination.
                synchronizeGeneration()
                when (command) {
                    is HistoryCommand.Invalidate -> {
                        if (command.generation == agentState.cacheNonce?.value &&
                            (!initialized || activeGeneration != command.generation)
                        ) replaceWindow(agentState.latestIndex.value, invalidate = true)
                    }
                    is HistoryCommand.Refresh -> refresh(
                        if (agentState.cacheNonce == null) command.latestIndex else agentState.latestIndex.value,
                    )
                    is HistoryCommand.LoadOlder -> {
                        if (isCurrent(command.window) && needsOlder(command.window)) loadOlder()
                        else olderDemandPending.value = false
                    }
                    is HistoryCommand.LoadNewer -> {
                        if (isCurrent(command.window) && needsNewer(command.window)) loadNewer()
                        else newerDemandPending.value = false
                    }
                    HistoryCommand.Navigate -> Unit

                    is HistoryCommand.UpdateLatestTurn -> {
                        val changed = activeTurn != command.active
                        activeTurn = command.active
                        refreshActiveTurnStart(force = changed && activeTurn)
                    }

                    is HistoryCommand.ExternalWriteFinished -> {
                        if (command.generation != null) {
                            // The authoritative nonce has already been reconciled above.
                            // Completion of that same write is not another destructive change.
                            // Its captured cursor can also precede later same-nonce appends.
                            if (command.generation == agentState.cacheNonce?.value) {
                                refresh(agentState.latestIndex.value)
                            }
                        } else {
                            // Without a nonce, completion still detects same-cursor rewrites.
                            val invalidation = command.startIndex to command.endIndex
                            if (
                                command.endIndex <= command.startIndex &&
                                invalidation != lastInvalidation
                            ) {
                                lastInvalidation = invalidation
                                replaceWindow(command.endIndex, invalidate = true)
                            } else {
                                refresh(command.endIndex)
                            }
                            lastInvalidation = null
                        }
                    }
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Throwable) {
                olderDemandPending.value = false
                newerDemandPending.value = false
                mutableLoadState.value = AgentHistoryLoadState.Failed(
                    failure.message ?: failure.toString(),
                )
            }
            // One retained intent, not a journal. A full command buffer itself guarantees
            // another loop iteration; no successful wake admission is needed to retain the intent.
            pendingNavigation.getAndUpdate { null }?.let { navigation ->
                try {
                    navigate(navigation)
                } catch (failure: CancellationException) {
                    throw failure
                } catch (failure: Throwable) {
                    if (!navigation.intent.exactAnchor || (failure is Error && isCurrent(navigation.intent))) {
                        mutableLoadState.value = AgentHistoryLoadState.Failed(failure.message ?: failure.toString())
                    }
                }
            }
            // Accesses made while a read was suspended are retained, not lost at Ready.
            scheduleAccessDemand()
        }
    }

    private suspend fun loadPendingTools(latestIndex: Int): List<PendingRecord> =
        readInCurrentEpoch {
            if (latestIndex >= 0) {
                agentState.storage.getUnstableAtOrNull(latestIndex).orEmpty()
            } else {
                emptyList()
            }
        }

    private fun readableEpoch(): Any? = agentState.readEpoch?.let {
        it.value ?: throw CacheNonceMismatch()
    }

    private suspend fun <T> readInCurrentEpoch(epoch: Any? = readableEpoch(), read: suspend () -> T): T {
        if (epoch !== agentState.readEpoch?.value) throw CacheNonceMismatch()
        val result = withContext(Dispatchers.Default) { read() }
        if (epoch !== agentState.readEpoch?.value) throw CacheNonceMismatch()
        return result
    }

    private fun publishHistoryItems(
        chunks: List<HistoryWindowChunk>,
        generation: Long = mutableHistoryItems.value.generation,
        hasOlder: Boolean,
        hasNewer: Boolean,
    ) {
        if (closed || agentState.cacheNonce?.value?.let { it != generation } == true) return
        val items = chunks.flatMap { chunk -> chunk.items }
        val current = mutableHistoryItems.value
        if (
            current.generation == generation &&
            current.items.sameIdentities(items) &&
            current.hasOlder == hasOlder &&
            current.hasNewer == hasNewer
        ) {
            return
        }
        activeGeneration = generation
        mutableHistoryItems.value = HistoryItemWindowImpl(
            generation = generation,
            items = items,
            hasOlder = hasOlder,
            hasNewer = hasNewer,
            onAccess = ::registerAccess,
        )
        visibleItems = visibleItems.filter { visible -> items.any { it === visible } }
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

    private fun publishPendingTools(pending: List<PendingRecord>) {
        if (mutablePendingTools.value == pending) return
        mutablePendingTools.value = pending
    }

    private fun publishStreamingItem(item: HistoryStreamingItem?) {
        if (mutableStreamingItem.value == item) return
        mutableStreamingItem.value = item
    }
}

public actual fun createAgentHistoryViewModel(
    source: AgentHistorySource,
    ownerScope: CoroutineScope,
    running: StateFlow<Boolean>,
    environmentNames: StateFlow<Map<String, String>>,
    canRevertAndFork: StateFlow<Boolean>,
): AgentHistoryViewModel = AgentHistoryViewModelImpl(source, ownerScope, running, environmentNames, canRevertAndFork)

private fun KodexAgentStateValue.toStreamingItem(): HistoryStreamingItem? = when (this) {
    KodexAgentStateValue.RequestResponse.Started -> HistoryStreamingItem.Started
    is KodexAgentStateValue.RequestResponse.Message ->
        HistoryStreamingItem.Output(HistoryStreamingKind.Message, events)

    is KodexAgentStateValue.RequestResponse.AgentMessage ->
        HistoryStreamingItem.Output(HistoryStreamingKind.AgentMessage, events)

    is KodexAgentStateValue.RequestResponse.Reasoning ->
        HistoryStreamingItem.Output(HistoryStreamingKind.Reasoning, events)

    is KodexAgentStateValue.RequestResponse.ToolCall ->
        HistoryStreamingItem.Output(HistoryStreamingKind.ToolCall, events)

    is KodexAgentStateValue.RequestResponse.Unknown ->
        HistoryStreamingItem.Output(HistoryStreamingKind.Unknown, events)

    KodexAgentStateValue.Compacting -> HistoryStreamingItem.Compacting
    else -> null
}

private val HistoryItemViewModel.storageIndex: Int
    get() = when (this) {
        is MessageHistoryItemViewModel -> index
        is ReasoningHistoryItemViewModel -> index
        is ToolHistoryItemViewModel -> index
        is RequestUserInputHistoryItemViewModel -> index
        is PatchHistoryItemViewModel -> index
        is PlanUpdateHistoryItemViewModel -> index
        is ContextCompactionHistoryItemViewModel -> index
        is TurnStatusHistoryItemViewModel -> index
        is WorkGroupHistoryItemViewModel -> indexRange.last
    }

private data class GroupKey(
    val oldestIndex: Int,
    val newestIndex: Int,
)

private sealed interface HistoryCommand {
    data class Invalidate(val generation: Long) : HistoryCommand
    data class Refresh(val latestIndex: Int) : HistoryCommand
    data class LoadOlder(val window: HistoryItemWindowImpl) : HistoryCommand
    data class LoadNewer(val window: HistoryItemWindowImpl) : HistoryCommand
    data object Navigate : HistoryCommand
    data class UpdateLatestTurn(val active: Boolean) : HistoryCommand
    data class ExternalWriteFinished(
        val startIndex: Int,
        val endIndex: Int,
        val generation: Long?,
    ) : HistoryCommand
}

private sealed interface PendingNavigation {
    val intent: HistoryNavigationIntent
    data class JumpToLatest(override val intent: HistoryNavigationIntent) : PendingNavigation
    data class SeekToStorageIndex(val storageIndex: Int, override val intent: HistoryNavigationIntent) : PendingNavigation
}

private class HistoryNavigationIntent(
    val generation: Long,
    val exactAnchor: Boolean = false,
    val isTargetCurrent: () -> Boolean = { true },
)

private class HistoryItemWindowImpl(
    override val generation: Long,
    val items: List<HistoryItemViewModel>,
    override val hasOlder: Boolean,
    override val hasNewer: Boolean,
    private val onAccess: (HistoryItemWindowImpl, Int) -> Unit,
) : HistoryItemWindow {
    override val size: Int = items.size

    override fun peek(index: Int): HistoryItemViewModel = items[index]

    override fun get(index: Int): HistoryItemViewModel {
        val item = items[index]
        onAccess(this, index)
        return item
    }

    fun containsStableIndex(index: Int): Boolean =
        items.any { item ->
            when (item) {
                is WorkGroupHistoryItemViewModel -> index in item.indexRange
                else -> item.storageIndex == index
            }
        }
}

private data class HistoryWindowChunk(
    val fromInclusive: Int,
    val projections: List<HistoryProjectionItem>,
    val items: List<HistoryItemViewModel>,
) {
    init {
        require(projections.isNotEmpty())
        require(projections.size == items.size)
    }

    val newestStorageIndex: Int = projections.first().newestStorageIndex
    val oldestStorageIndex: Int = projections.last().oldestStorageIndex
}

private fun List<HistoryItemViewModel>.sameIdentities(
    other: List<HistoryItemViewModel>,
): Boolean =
    size == other.size && indices.all { index -> this[index] === other[index] }
