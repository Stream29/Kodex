package io.github.stream29.kodex.cli.history

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableMessageCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatch
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatchToolExecutionResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCreatedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.WorkCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAcpToolCall
import io.github.stream29.kodex.agentstorage.contract.ObservableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.getUnstableAtOrNull
import io.github.stream29.kodex.utils.rpcexception.CacheNonceMismatch
import io.github.stream29.kodex.app.history.contract.AgentHistoryLoadState
import io.github.stream29.kodex.app.history.contract.AgentHistoryViewModel
import io.github.stream29.kodex.app.history.contract.HistoryItemWindow
import io.github.stream29.kodex.app.history.contract.HistoryReadFailure
import io.github.stream29.kodex.app.history.contract.HistoryScrollEffect
import io.github.stream29.kodex.app.history.contract.HistoryScrollTarget
import io.github.stream29.kodex.app.history.contract.HistoryStreamingItem
import io.github.stream29.kodex.app.history.contract.OpenMessageCommitTailState
import io.github.stream29.kodex.app.history.contract.belongsToOpenMessageCommit
import io.github.stream29.kodex.app.history.contract.item.ContextCompactionHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.HistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.MessageCommitHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.MessageCommitHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.MessageHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.MessageHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.PatchHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.PlanUpdateHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.ReasoningHistoryItemViewModel
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReasoning
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableRetry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.app.history.contract.HistoryRowKey
import io.github.stream29.kodex.app.history.contract.HistoryPresentation
import io.github.stream29.kodex.app.history.contract.HistoryStreamingOutput
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.app.history.contract.item.ObservationHistoryItemViewModel
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSummaryCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTurnAborted
import io.github.stream29.kodex.openai.ReasoningItemReasoningSummary
import io.github.stream29.kodex.openai.ReasoningItemContent
import io.github.stream29.kodex.app.history.contract.item.RequestUserInputHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.ToolHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.TurnStatusHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.WorkGroupChildHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.WorkGroupHistoryItemViewModel
import io.github.stream29.kodex.utils.coroutines.observeReadRecovery
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Instant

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
    private val turnDurationResolver = HistoryTurnDurationResolver(agentState.storage)
    private val observedGeneration: Long? get() = agentState.head?.value?.revertClock?.value ?: agentState.cacheNonce?.value
    private val latestIndex: Int get() = agentState.head?.value?.headIndex ?: agentState.latestIndex.value
    private var activeGeneration: Long = observedGeneration ?: 0
    private val sourceGeneration: Long get() = observedGeneration ?: activeGeneration
    private fun expectedClock(generation: Long): RevertClock? = agentState.head?.let { RevertClock(generation) }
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
    private val messageCommitGroupCache = mutableMapOf<MessageCommitGroupKey, MessageCommitHistoryItemViewModelImpl>()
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
    private val mutablePendingToolsFailure = MutableStateFlow<HistoryReadFailure?>(null)
    private val pendingRetryTrigger = MutableStateFlow(0L)
    override val pendingToolsFailure: StateFlow<HistoryReadFailure?> = mutablePendingToolsFailure.asStateFlow()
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
        scope.launch { runHistoryLoop() }
        scope.launch {
            observeReadRecovery(
                loadState.map { it as? AgentHistoryLoadState.Failed }, agentState.recoverySignal, agentState.coreReady,
                { it.cause?.let(agentState.isRetryableFailure) == true },
            ) { failed ->
                if (!closed && loadState.value === failed) sendCommand(HistoryCommand.Retry)
            }
        }
        scope.launch {
            observeReadRecovery(
                pendingToolsFailure, agentState.recoverySignal, agentState.coreReady,
                { agentState.isRetryableFailure(it.cause) },
            ) { failed ->
                if (!closed && pendingToolsFailure.value === failed) pendingRetryTrigger.update { it + 1 }
            }
        }
        val atomicHead = agentState.head
        if (atomicHead != null) scope.launch {
            atomicHead.collect { head -> sendCommand(HistoryCommand.Refresh(head.headIndex)) }
        } else scope.launch {
            agentState.latestIndex.collect { latestIndex ->
                sendCommand(HistoryCommand.Refresh(latestIndex))
            }
        }
        agentState.readEpoch?.let { epochs ->
            scope.launch {
                epochs.drop(1).filterNotNull().collect {
                    sendCommand(HistoryCommand.Refresh(latestIndex))
                }
            }
        }
        agentState.cacheNonce?.takeIf { atomicHead == null }?.let { nonce ->
            scope.launch {
                nonce.collect { generation ->
                    withdrawNavigation(preserveGeneration = generation)
                    sendCommand(HistoryCommand.Invalidate(generation))
                }
            }
        }
        scope.launch {
            val legacyNonce = pendingLegacyNonce
            val timeline = atomicHead?.map { it.headIndex to it.revertClock.value }
                ?: if (legacyNonce == null) agentState.latestIndex.map { it to null }
                else combine(agentState.latestIndex, legacyNonce) { index, nonce -> index to nonce }
            val changes = agentState.readEpoch?.let { epochs ->
                combine(timeline, epochs) { position, epoch -> position to epoch }
            } ?: timeline.map { it to null }
            var pendingGeneration: Long? = null
            combine(changes, pendingRetryTrigger) { change, _ -> change }.collectLatest { (position, epoch) ->
                val (latestIndex, nonce) = position
                if (pendingGeneration != nonce) {
                    pendingGeneration = nonce
                    sendCommand(HistoryCommand.PendingToolsChanged(emptyList(), latestIndex, nonce, epoch))
                    mutablePendingToolsFailure.value = null
                }
                if (agentState.readEpoch != null && epoch == null) return@collectLatest
                fun isCurrentRead(): Boolean =
                    !closed && latestIndex == this@AgentHistoryViewModelImpl.latestIndex &&
                        nonce == (atomicHead?.value?.revertClock?.value ?: legacyNonce?.value) &&
                        epoch === agentState.readEpoch?.value
                try {
                    val pending = loadPendingTools(latestIndex, nonce, epoch)
                    if (isCurrentRead()) {
                        sendCommand(HistoryCommand.PendingToolsChanged(pending, latestIndex, nonce, epoch))
                        mutablePendingToolsFailure.value = null
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    if (isCurrentRead()) mutablePendingToolsFailure.value = HistoryReadFailure(failure)
                }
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
            var ticker: Job? = null
            try {
                runningTurn.collect { active ->
                    ticker?.cancel()
                    ticker = if (active) {
                        scope.launch {
                            sendCommand(HistoryCommand.UpdateLatestTurn(active = true))
                            while (true) {
                                delay(1_000)
                                commands.trySend(HistoryCommand.TickActiveTurnDuration)
                            }
                        }
                    } else {
                        sendCommand(HistoryCommand.UpdateLatestTurn(active = false))
                        null
                    }
                }
            } finally {
                ticker?.cancel()
            }
        }
        val externalWrite = agentState.externalWrite
        if (atomicHead == null && externalWrite != null) scope.launch {
            var externalWriteStart: Int? = null
            externalWrite.collect { writing ->
                if (writing) {
                    if (externalWriteStart == null) {
                        externalWriteStart = agentState.latestIndex.value
                    }
                } else {
                    externalWriteStart?.let { startIndex ->
                        sendCommand(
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

    private val pendingLegacyNonce
        get() = agentState.cacheNonce ?: (agentState.storage as? ObservableKodexAgentStorage)?.cacheNonce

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

    override fun contains(generation: Long, storageIndex: Int): Boolean {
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

    override suspend fun readTurnPatches(generation: Long, patchIndex: Int): List<StablePatch> {
        check(contains(generation, patchIndex)) { "The recorded patch is no longer current." }
        val head = latestIndex
        val clock = expectedClock(generation)
        val snapshot = readInCurrentEpoch {
            val storage = agentState.storage
            val patchType = setOf(AgentCommitType.ToolPatch)
            check(storage.getFirstCommitsIn(patchIndex..patchIndex, patchType, 1, clock).isNotEmpty()) {
                "The recorded patch is no longer available."
            }
            val terminalTypes = AgentCommitType.TurnTerminalTypes
            val start = storage.getLastCommitsIn(0 until patchIndex, terminalTypes, 1, clock)
                .lastOrNull()?.index?.plus(1) ?: 0
            val end = storage.getFirstCommitsIn(patchIndex..head, terminalTypes, 1, clock)
                .firstOrNull()?.index ?: head
            // The end group may contain work immediately before the terminal at the same index.
            storage.getFirstCommitsIn(start..end, patchType, expectedRevertClock = clock)
                .map { it.commit as StablePatch }
                .filter { it.result is StablePatchToolExecutionResult.Success }
        }
        check(!closed && sourceGeneration == generation) { "The recorded turn is no longer current." }
        return snapshot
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

    override fun requestScrollToStorageIndex(storageIndex: Int) =
        seek(storageIndex, HistoryNavigationIntent(sourceGeneration))

    override fun requestScrollToRow(key: HistoryRowKey) =
        seek(key.commitIndex, HistoryNavigationIntent(sourceGeneration, ordinal = key.ordinal))

    override fun requestScrollToAnchor(storageIndex: Int, generation: Long, isCurrent: () -> Boolean) {
        if (sourceGeneration != generation) return
        seek(storageIndex, HistoryNavigationIntent(generation, exactAnchor = true, isTargetCurrent = isCurrent))
    }

    private fun seek(storageIndex: Int, intent: HistoryNavigationIntent) {
        if (closed || !intent.isTargetCurrent()) return
        navigationIntent = intent
        mutablePendingScrollEffect.value = null
        pendingNavigation.value = PendingNavigation.SeekToStorageIndex(storageIndex, intent)
        commands.trySend(HistoryCommand.Navigate)
    }

    override fun retry() {
        if (closed) return
        if (mutablePendingToolsFailure.value != null) {
            mutablePendingToolsFailure.value = null
            pendingRetryTrigger.update { it + 1 }
        }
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

    private fun materialize(
        descriptor: HistoryItemDescriptor,
        generation: Long = activeGeneration,
    ): HistoryItemViewModel {
        itemCache[descriptor.key]?.let { return it }
        return createItem(descriptor, generation).also { item ->
            itemCache[descriptor.key] = item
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

            HistoryItemKind.MessageCommit -> MessageCommitHistoryItemViewModelImpl(
                descriptor.index, (descriptor.event as StableMessageCommit).message, 0, descriptor.elapsed, context,
                onToggleOpen = { commands.trySend(HistoryCommand.ToggleOpenMessageCommit(descriptor.key, generation)) },
            ) { emptyList() }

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
            HistoryItemKind.Observation -> when (val event = descriptor.event) {
                is StableRetry -> ObservationHistoryItemViewModel(descriptor.index, event.message, event.attempt)
                is StableError -> ObservationHistoryItemViewModel(descriptor.index, event.message, null)
                else -> error("Expected a history observation")
            }
        }
    }

    private fun materializeProjection(
        item: HistoryProjectionItem,
        generation: Long = activeGeneration,
    ): HistoryItemViewModel = when (item) {
        is HistoryProjectionItem.Stable -> materialize(item.descriptor, generation)
        is HistoryProjectionItem.MessageCommitGroup -> messageCommitGroupCache.getOrPut(item.cacheKey()) {
            createMessageCommitGroup(item, generation)
        }
        is HistoryProjectionItem.WorkGroup -> groupCache.getOrPut(item.cacheKey()) {
            WorkGroupHistoryItemViewModelImpl(
                indexRange = item.indexRange,
                itemCount = item.itemCount,
                messageCommitCount = item.messageCommitCount,
                groupElapsed = item.elapsed,
                context = itemContext(generation),
                recoverySource = agentState,
                recoveryScope = scope,
                childFactory = {
                    materializeGroupChildren(item, generation)
                },
            )
        }
    }

    private fun findGroupsToAutoExpand(chunks: List<HistoryWindowChunk>): List<WorkGroupHistoryItemViewModelImpl> {
        val pendingIds = mutablePendingAcpExpansion.value
        if (pendingIds.isEmpty()) return emptyList()
        val expandedCommitIndexes = itemCache.mapNotNullTo(mutableSetOf()) { (key, child) ->
            val callId = when (child) {
                is ToolHistoryItemViewModelImpl -> child.historyCallId
                is PatchHistoryItemViewModelImpl -> child.historyCallId
                else -> null
            }
            if (callId != null && callId in pendingIds) key.commitIndex else null
        }
        if (expandedCommitIndexes.isEmpty()) return emptyList()
        return chunks.flatMap { it.items }
            .filterIsInstance<WorkGroupHistoryItemViewModelImpl>()
            .filter { group -> expandedCommitIndexes.any { it in group.indexRange } }
    }

    private suspend fun materializeGroupChildren(
        group: HistoryProjectionItem.WorkGroup,
        generation: Long,
    ): List<Pair<HistoryRowKey, WorkGroupChildHistoryItemViewModel>> = withContext(Dispatchers.Default) {
        val storage = agentState.storage
        val clock = expectedClock(generation)
        val messages = storage.getFirstCommitsIn(group.indexRange, AgentCommitType.MessageCommitTypes, expectedRevertClock = clock)
        val leadingRange = messages.firstOrNull()?.let { group.indexRange.first until it.index } ?: group.indexRange
        val leading = if (leadingRange.isEmpty()) emptyList() else {
            storage.getFirstCommitsIn(leadingRange, AgentCommitType.WorkTypes, expectedRevertClock = clock)
        }
        val previousTimestamp = if (leading.isNotEmpty() && group.indexRange.first > 0) {
            storage.getLastCommitsIn(
                0 until group.indexRange.first, AgentCommitType.IndexTypes, 1, clock,
            ).lastOrNull()?.createdAt
        } else null
        val spans = messageCommitSpans(messages, group.indexRange.last)
        val intervals = spans.mapNotNull { it.interval }
        val summaries = if (intervals.isEmpty()) emptyList() else storage.summarizeWorkIntervals(intervals)
        // Group-local children are owned by this expansion, never shared with the top-level cache.
        spans.toGroups(summaries).asReversed().map { it.key to createMessageCommitGroup(it, generation) } +
            materializeWorkItems(leading, previousTimestamp, generation)
    }

    private fun createMessageCommitGroup(
        group: HistoryProjectionItem.MessageCommitGroup,
        generation: Long,
    ): MessageCommitHistoryItemViewModelImpl = MessageCommitHistoryItemViewModelImpl(
        group.key.commitIndex, group.message, group.workItemCount, group.elapsed, itemContext(generation),
        group.workIndexRange,
    ) { materializeMessageCommitChildren(group, generation) }

    private suspend fun materializeMessageCommitChildren(
        group: HistoryProjectionItem.MessageCommitGroup,
        generation: Long,
    ): List<Pair<HistoryRowKey, WorkGroupChildHistoryItemViewModel>> = withContext(Dispatchers.Default) {
        val values = agentState.storage.getFirstCommitsIn(
            group.workIndexRange, AgentCommitType.WorkTypes, expectedRevertClock = expectedClock(generation),
        )
        materializeWorkItems(values, group.createdAt, generation)
    }

    private fun materializeWorkItems(
        values: List<IndexedAgentCommit>,
        previousCreatedAt: Instant?,
        generation: Long,
    ): List<Pair<HistoryRowKey, WorkGroupChildHistoryItemViewModel>> {
        var previousTimestamp = previousCreatedAt
        val descriptors = values.map { (index, commit, createdAt, ordinal) ->
            val event = commit as WorkCommit
            event.toHistoryItemDescriptor(
                index = index,
                source = HistoryItemSource.Work,
                elapsed = elapsedBetween(previousTimestamp, createdAt),
                createdAt = createdAt,
                ordinal = ordinal,
            ).also {
                previousTimestamp = createdAt
            }
        }
        return descriptors.asReversed().map { descriptor ->
            check(descriptor.isFoldable()) {
                "Only foldable work events can be nested in a History work group."
            }
            descriptor.key to (createItem(descriptor, generation) as WorkGroupChildHistoryItemViewModel)
        }
    }

    private fun pruneCaches(items: List<HistoryProjectionItem>, openMessageIndex: Int?) {
        val retainedIndexes = items.mapNotNullTo(mutableSetOf()) { item ->
            (item as? HistoryProjectionItem.Stable)?.descriptor?.key
        }
        // Keep the one active note across page eviction, but do not pin any of its action rows.
        if (openMessageIndex != null) retainedIndexes += HistoryRowKey(openMessageIndex, 0)
        itemCache.keys
            .filterNot(retainedIndexes::contains)
            .forEach { index -> itemCache.remove(index)?.release() }

        val retainedGroups = items.mapNotNullTo(mutableSetOf()) { (it as? HistoryProjectionItem.WorkGroup)?.cacheKey() }
        groupCache.keys
            .filterNot(retainedGroups::contains)
            .forEach { key -> groupCache.remove(key)?.collapse() }
        val retainedMessages = items.mapNotNullTo(mutableSetOf()) { (it as? HistoryProjectionItem.MessageCommitGroup)?.cacheKey() }
        messageCommitGroupCache.keys
            .filterNot(retainedMessages::contains)
            .forEach { key -> messageCommitGroupCache.remove(key)?.release() }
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
    ): List<HistoryWindowChunk> = page.items.groupBy { it.rowKey.commitIndex }.values.toList()
        .chunked(HistoryPaging.PageSize).mapIndexed { index, groups ->
        val items = groups.flatten()
        materializeChunk(
            if (index == 0) fromInclusive else items.first().rowKey.commitIndex,
            LoadedHistoryChunk(items, null),
            generation,
        )
    }

    /** Clip reprojected rows and remove obsolete open work, but never independent rows. */
    private fun List<HistoryWindowChunk>.before(
        pages: List<HistoryWindowChunk>,
        batch: LoadedHistoryChunk,
        previousOpenMessage: Int?,
    ): List<HistoryWindowChunk> {
        val firstNewIndex = pages.last().projections.last().rowKey.commitIndex
        val newlySealedMessage = previousOpenMessage?.takeIf {
            it > batch.sealedThrough && batch.openMessageIndex?.let { latest -> it < latest } == true
        }
        return mapNotNull { chunk ->
            val retained = chunk.projections.indices.filter { position ->
                val row = chunk.projections[position]
                val index = row.rowKey.commitIndex
                index < firstNewIndex &&
                    !(row.isOpenWorkSpanRow && index <= batch.sealedThrough) &&
                    // The prior open note may have been paged out. Don't leave any of its
                    // now-hidden actions flat in the retained window; the older cursor finds it.
                    !(newlySealedMessage != null && index > newlySealedMessage &&
                        row is HistoryProjectionItem.Stable && row.descriptor.source == HistoryItemSource.Work)
            }
            if (retained.isEmpty()) null else if (retained.size == chunk.items.size) chunk else HistoryWindowChunk(
                chunk.projections[retained.first()].rowKey.commitIndex,
                retained.map(chunk.projections::get),
                retained.map(chunk.items::get),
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
        messageCommitGroupCache.values.forEach(MessageCommitHistoryItemViewModelImpl::release)
        messageCommitGroupCache.clear()
    }

    private suspend fun runHistoryLoop() {
        var initialized = false
        var observedLatestIndex = -1
        var activeTurnSession = 0L
        var evaluatedTurnStartKey: ActiveTurnStartKey? = null
        var nextOlderIndex: Int? = null
        var hasNewer = false
        var lastInvalidation: Pair<Int, Int>? = null
        var activeTurn = runningTurn.value
        var activeTurnStart: Instant? = null
        var chunks: List<HistoryWindowChunk> = emptyList()
        var openMessageIndex: Int? = null
        var openMessageSummary: OpenMessageCommitSummary? = null
        var collapsedOpenMessageIndex: Int? = null
        var windowSnapshotIndex = -1
        var typedOutput: HistoryStreamingOutput? = null
        var lastInvalidatingIndex = -1
        var lastFailedAction: FailedHistoryAction? = null
        var publishedStructure: HistoryWindowStructure? = null

        fun updateOpenMessage(batch: LoadedHistoryChunk?) {
            if (openMessageIndex != batch?.openMessageIndex) collapsedOpenMessageIndex = null
            openMessageIndex = batch?.openMessageIndex
            openMessageSummary = batch?.openMessageSummary
        }

        fun publish(
            publishedChunks: List<HistoryWindowChunk> = chunks,
            generation: Long = activeGeneration,
            hasOlder: Boolean = nextOlderIndex != null,
            hasNewer: Boolean,
            streaming: HistoryStreamingItem? = mutableStreamingItem.value,
        ) {
            if (closed || sourceGeneration != generation) return
            val index = openMessageIndex
            val collapsed = index != null && collapsedOpenMessageIndex == index
            val pendingCount = if (hasNewer) 0 else mutablePendingTools.value.size
            if (index != null) {
                val summary = openMessageSummary
                val openItem = itemCache[HistoryRowKey(index, 0)] as? MessageCommitHistoryItemViewModelImpl
                openItem?.updateOpenState(
                    expanded = !collapsed,
                    committedWorkCount = summary?.workItemCount ?: 0,
                    pendingWorkCount = pendingCount,
                    hasLiveTail = pendingCount > 0 || (!hasNewer && streaming?.belongsToOpenMessageCommit() == true),
                    elapsed = summary?.elapsed ?: Duration.ZERO,
                    snapshotIndex = if (hasNewer) {
                        publishedChunks.firstOrNull()?.newestStorageIndex ?: index
                    } else windowSnapshotIndex,
                )
            }
            val tailState = when {
                hasNewer || index == null -> OpenMessageCommitTailState.None
                collapsed -> OpenMessageCommitTailState.Collapsed
                else -> OpenMessageCommitTailState.Expanded
            }
            val structure = HistoryWindowStructure(publishedChunks, generation, hasOlder, hasNewer, index, collapsed, tailState)
            // Stream tokens and pending changes update the heading without walking virtualized rows.
            if (structure == publishedStructure) {
                publishStreamingItem(streaming)
            } else {
                publishHistoryItems(structure, streaming)
                publishedStructure = structure
            }
        }

        fun visibleStream(generation: Long): HistoryStreamingItem? {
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

        suspend fun invalidatingIndex(fromExclusive: Int, through: Int, generation: Long): Int? =
            if (agentState.streaming == null || fromExclusive >= through) null
            else readInCurrentEpoch {
                agentState.storage.getLastCommitsIn(
                    (fromExclusive + 1)..through, StreamInvalidatingTypes, 1, expectedClock(generation),
                ).lastOrNull()?.index
            }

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
            if (!activeTurn) {
                activeTurnStart = null
                evaluatedTurnStartKey = null
                publishActiveTurnDuration()
                return
            }
            if (observedLatestIndex < 0) {
                activeTurnStart = null
                evaluatedTurnStartKey = null
                publishActiveTurnDuration()
                return
            }
            val key = ActiveTurnStartKey(activeTurnSession, activeGeneration, observedLatestIndex)
            if (force || evaluatedTurnStartKey != key) {
                activeTurnStart = turnDurationResolver.activeTurnStartTimestamp(
                    observedLatestIndex,
                )
                evaluatedTurnStartKey = key
            }
            publishActiveTurnDuration()
        }

        fun commitAndPublish(
            nextChunks: List<HistoryWindowChunk>,
            generation: Long = mutableHistoryItems.value.generation,
            hasOlder: Boolean,
            hasNewer: Boolean,
            streaming: HistoryStreamingItem? = mutableStreamingItem.value,
        ) {
            val groupsToExpand = findGroupsToAutoExpand(nextChunks)
            pruneCaches(nextChunks.flatMap { chunk -> chunk.projections }, openMessageIndex)
            publish(
                publishedChunks = nextChunks,
                generation = generation,
                hasOlder = hasOlder,
                hasNewer = hasNewer,
                streaming = streaming,
            )
            groupsToExpand.forEach { it.expand() }
        }

        suspend fun replaceWindow(
            latestIndex: Int,
            invalidate: Boolean,
        ) {
            accessedItem.value = null
            mutableVisibleItems.value = emptyList()
            val currentGeneration = mutableHistoryItems.value.generation
            val replacementGeneration = observedGeneration ?: if (invalidate) {
                check(currentGeneration < Long.MAX_VALUE) {
                    "History generations are exhausted."
                }
                currentGeneration + 1
            } else {
                currentGeneration
            }
            if (!initialized || invalidate) {
                showReadProgress(AgentHistoryLoadState.Initializing)
            }
            if (invalidate) {
                mutablePendingAcpExpansion.value = emptySet()
                mutablePendingTools.value = emptyList()
                collapsedOpenMessageIndex = null
                updateOpenMessage(null)
                withdrawNavigation(preserveGeneration = replacementGeneration.takeIf {
                    observedGeneration != null && it != currentGeneration
                })
                mutableVisibleItems.value = emptyList()
                activeGeneration = replacementGeneration
                initialized = false
                typedOutput = null
                lastInvalidatingIndex = -1
                releaseAllCachedItems()
                chunks = emptyList()
                publish(
                    generation = replacementGeneration,
                    hasOlder = false,
                    hasNewer = false,
                    streaming = visibleStream(replacementGeneration),
                )
            } else {
                activeGeneration = replacementGeneration
            }

            val batch = readInCurrentEpoch {
                agentState.storage.readHistoryPage(
                    fromInclusive = latestIndex,
                    snapshotIndex = latestIndex,
                    size = HistoryPaging.InitialLoadSize,
                    clock = expectedClock(replacementGeneration),
                )
            }
            val invalidating = invalidatingIndex(-1, latestIndex, replacementGeneration)
            if (closed || sourceGeneration != replacementGeneration) return
            if (invalidating != null) lastInvalidatingIndex = invalidating
            observedLatestIndex = latestIndex
            windowSnapshotIndex = latestIndex
            updateOpenMessage(batch)
            nextOlderIndex = batch.nextOlderIndex
            hasNewer = false
            initialized = true
            chunks = materializePages(latestIndex, batch, replacementGeneration)
            commitAndPublish(
                nextChunks = chunks,
                generation = replacementGeneration,
                hasOlder = nextOlderIndex != null,
                hasNewer = false,
                streaming = visibleStream(replacementGeneration),
            )
            lastFailedAction = null
            mutableLoadState.value = AgentHistoryLoadState.Ready
            refreshActiveTurnStart(force = invalidate)
        }

        suspend fun refresh(latestIndex: Int) {
            if (!initialized) {
                replaceWindow(latestIndex, invalidate = false)
                return
            }
            if (latestIndex < observedLatestIndex) {
                if (agentState.head != null) return
                lastInvalidation = observedLatestIndex to latestIndex
                replaceWindow(latestIndex, invalidate = true)
                return
            }
            if (latestIndex == observedLatestIndex) return
            val invalidating = invalidatingIndex(observedLatestIndex, latestIndex, activeGeneration)
            if (closed || sourceGeneration != activeGeneration) return
            if (chunks.isEmpty()) {
                replaceWindow(latestIndex, invalidate = false)
                return
            }
            if (!mutableFollowsLatest.value || hasNewer) {
                if (invalidating != null) lastInvalidatingIndex = invalidating
                observedLatestIndex = latestIndex
                hasNewer = true
                publish(
                    hasOlder = nextOlderIndex != null,
                    hasNewer = hasNewer,
                    streaming = visibleStream(activeGeneration),
                )
                lastFailedAction = null
                mutableLoadState.value = AgentHistoryLoadState.Ready
                refreshActiveTurnStart()
                return
            }
            val batch = readInCurrentEpoch {
                agentState.storage.readHistoryPage(
                    fromInclusive = latestIndex,
                    snapshotIndex = latestIndex,
                    newerThan = chunks.first().newestStorageIndex,
                    size = HistoryPaging.InitialLoadSize,
                    clock = expectedClock(activeGeneration),
                    previousOpenMessage = openMessageIndex,
                    previousOpenWork = chunks.newestOpenWork(),
                )
            }
            if (closed || sourceGeneration != activeGeneration) return
            if (invalidating != null) lastInvalidatingIndex = invalidating
            observedLatestIndex = latestIndex
            windowSnapshotIndex = latestIndex
            val previousOpenMessage = openMessageIndex
            updateOpenMessage(batch)
            if (batch.items.isEmpty()) {
                publish(hasNewer = hasNewer, streaming = visibleStream(activeGeneration))
                refreshActiveTurnStart()
                return
            }
            val newPages = materializePages(latestIndex, batch, activeGeneration)
            // A burst can publish more than a page. Do not join two disjoint ranges:
            // the missing interval must remain reachable through the older cursor.
            val retained = if (batch.nextOlderIndex != null) emptyList() else chunks.before(newPages, batch, previousOpenMessage)
            val all = newPages + retained
            val combined = trimPages(all, dropNewer = false)
            val removedOlder = all.drop(combined.size)
            chunks = combined
            if (removedOlder.isNotEmpty()) {
                nextOlderIndex = removedOlder.first().fromInclusive
            } else if (batch.nextOlderIndex != null) {
                nextOlderIndex = batch.nextOlderIndex
            } else if (retained.isEmpty()) {
                // The entire prior window may have been folded, including uncovered indexes
                // on the older side of its cursor. Keep that side reachable without duplicates.
                nextOlderIndex = nextOlderIndex?.let {
                    minOf(it, newPages.last().projections.last().rowKey.commitIndex - 1).takeIf { index -> index >= 0 }
                }
            }
            hasNewer = false
            commitAndPublish(
                nextChunks = chunks,
                hasOlder = nextOlderIndex != null,
                hasNewer = false,
                streaming = visibleStream(activeGeneration),
            )
            lastFailedAction = null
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
                showReadProgress(AgentHistoryLoadState.LoadingOlder)
                val batch = readInCurrentEpoch {
                    agentState.storage.readHistoryPage(
                        fromInclusive = fromInclusive,
                        snapshotIndex = windowSnapshotIndex,
                        clock = expectedClock(activeGeneration),
                    )
                }
                if (closed || sourceGeneration != activeGeneration) return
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
                commitAndPublish(
                    nextChunks = chunks,
                    hasOlder = nextOlderIndex != null,
                    hasNewer = hasNewer,
                )
            } finally {
                olderDemandPending.value = false
            }
            // Ready observers may synchronously request the next page.
            lastFailedAction = null
            mutableLoadState.value = AgentHistoryLoadState.Ready
        }

        suspend fun loadNewer() {
            try {
                val head = chunks.firstOrNull()
                if (head == null) {
                    replaceWindow(observedLatestIndex, invalidate = false)
                    return
                }
                showReadProgress(AgentHistoryLoadState.LoadingNewer)
                val previousOpenMessage = openMessageIndex?.takeIf { it <= head.newestStorageIndex }
                val visibleOpenMessage = chunks.asSequence().flatMap { it.projections.asSequence() }
                    .filterIsInstance<HistoryProjectionItem.Stable>()
                    .firstOrNull { it.descriptor.kind == HistoryItemKind.MessageCommit }?.descriptor?.index
                val targetLatest = maxOf(observedLatestIndex, latestIndex)
                val batch = readInCurrentEpoch {
                    agentState.storage.readNewerHistoryPage(
                        afterExclusive = head.newestStorageIndex,
                        snapshotIndex = targetLatest,
                        clock = expectedClock(activeGeneration),
                        previousOpenMessage = visibleOpenMessage,
                        previousOpenWork = chunks.newestOpenWork(),
                    )
                }
                if (closed || sourceGeneration != activeGeneration) return
                observedLatestIndex = maxOf(observedLatestIndex, targetLatest)
                if (batch == null || batch.items.isEmpty()) {
                    hasNewer = false
                } else {
                    val fromInclusive = batch.items.first().rowKey.commitIndex
                    val loaded = materializePages(fromInclusive, batch, activeGeneration)
                    val retained = chunks.before(loaded, batch, visibleOpenMessage ?: previousOpenMessage)
                    val all = loaded + retained
                    val combined = trimPages(all, dropNewer = false)
                    val removedOlder = all.drop(combined.size)
                    if (removedOlder.isNotEmpty()) {
                        nextOlderIndex = removedOlder.first().fromInclusive
                    } else if (retained.isEmpty()) {
                        nextOlderIndex = nextOlderIndex?.let {
                            minOf(it, loaded.last().projections.last().rowKey.commitIndex - 1).takeIf { index -> index >= 0 }
                        }
                    }
                    chunks = combined
                    hasNewer = loaded.first().newestStorageIndex < maxOf(observedLatestIndex, latestIndex)
                    windowSnapshotIndex = observedLatestIndex
                    updateOpenMessage(batch)
                }
                commitAndPublish(
                    nextChunks = chunks,
                    hasOlder = nextOlderIndex != null,
                    hasNewer = hasNewer,
                )
            } finally {
                newerDemandPending.value = false
            }
            lastFailedAction = null
            mutableLoadState.value = AgentHistoryLoadState.Ready
        }

        suspend fun seekToStorageIndex(storageIndex: Int, intent: HistoryNavigationIntent) {
            if (!isCurrent(intent)) return
            val snapshotIndex = latestIndex
            val epoch = readableEpoch()
            val indexEntry = readInCurrentEpoch(epoch) {
                agentState.storage.getFirstCommitsIn(
                    storageIndex..storageIndex, AgentCommitType.IndexTypes, 1, expectedClock(intent.generation),
                ).firstOrNull { intent.ordinal == null || it.ordinal == intent.ordinal }
            }
            if (!isCurrent(intent)) return
            if (intent.exactAnchor && indexEntry == null) return
            checkNotNull(indexEntry) { "The selected History entry is no longer available." }
            val displayIndex = storageIndex
            if (intent.exactAnchor && displayIndex > snapshotIndex) return
            check(displayIndex <= snapshotIndex) {
                "The selected History entry is no longer available."
            }
            if (!intent.exactAnchor) showReadProgress(AgentHistoryLoadState.Initializing)
            val batch = readInCurrentEpoch(epoch) {
                agentState.storage.readHistoryPage(
                    fromInclusive = displayIndex,
                    snapshotIndex = snapshotIndex,
                    clock = expectedClock(intent.generation),
                )
            }
            if (!isCurrent(intent) || (intent.exactAnchor && batch.items.isEmpty())) return
            check(batch.items.isNotEmpty()) {
                "The selected History entry has no visible History item."
            }
            val newer = readInCurrentEpoch(epoch) {
                agentState.storage.readNewerHistoryChunk(
                    afterExclusive = batch.items.first().rowKey.commitIndex,
                    snapshotIndex = snapshotIndex,
                    clock = expectedClock(intent.generation),
                )
            } != null
            if (!isCurrent(intent)) return
            val loaded = materializePages(displayIndex, batch, activeGeneration)
            val targetKey = HistoryRowKey(displayIndex, indexEntry.ordinal)
            val exact = loaded.firstNotNullOfOrNull { chunk ->
                chunk.projections.indexOfFirst { it.rowKey == targetKey }.takeIf { it >= 0 }?.let { chunk.items[it] }
            }
            if (intent.exactAnchor && exact == null) return
            accessedItem.value = null
            mutableVisibleItems.value = emptyList()
            observedLatestIndex = snapshotIndex
            windowSnapshotIndex = snapshotIndex
            updateOpenMessage(batch)
            nextOlderIndex = batch.nextOlderIndex
            hasNewer = newer
            initialized = true
            chunks = loaded
            if (navigationIntent === intent) mutableFollowsLatest.value = !newer
            commitAndPublish(
                nextChunks = chunks,
                hasOlder = nextOlderIndex != null,
                hasNewer = newer,
            )
            val target = exact ?: loaded.first().items.first()
            publishScrollEffect(intent, HistoryScrollTarget.Item(target))
            lastFailedAction = null
            mutableLoadState.value = AgentHistoryLoadState.Ready
            refreshActiveTurnStart()
        }

        suspend fun synchronizeGeneration() {
            while (!closed) {
                val generation = observedGeneration ?: return
                if (activeGeneration == generation) return
                replaceWindow(latestIndex, invalidate = true)
            }
        }

        suspend fun navigate(navigation: PendingNavigation) {
            // Retained navigation can run before the next channel receive as well.
            synchronizeGeneration()
            when (navigation) {
                is PendingNavigation.JumpToLatest -> if (isCurrent(navigation.intent)) {
                    replaceWindow(latestIndex, invalidate = false)
                    publishScrollEffect(navigation.intent, HistoryScrollTarget.Latest)
                }
                is PendingNavigation.SeekToStorageIndex -> seekToStorageIndex(navigation.storageIndex, navigation.intent)
            }
        }

        while (!closed) {
            val command = select<HistoryCommand?> {
                commands.onReceiveCatching { it.getOrNull() }
                previews.onReceiveCatching { it.getOrNull() }
            } ?: break
            try {
                if (command is HistoryCommand.TickActiveTurnDuration) {
                    publishActiveTurnDuration()
                    continue
                }
                // Invalidation wins over retained navigation, but only withdraws the old nonce.
                // A late queued Invalidate must not release the already-current destination.
                synchronizeGeneration()
                when (command) {
                    is HistoryCommand.Invalidate -> {
                        if (command.generation == observedGeneration &&
                            (!initialized || activeGeneration != command.generation)
                        ) replaceWindow(latestIndex, invalidate = true)
                    }
                    is HistoryCommand.Refresh -> refresh(
                        if (observedGeneration == null) command.latestIndex else latestIndex,
                    )
                    is HistoryCommand.LoadOlder -> {
                        if (isCurrent(command.window) && needsOlder(command.window)) loadOlder()
                        else olderDemandPending.value = false
                    }
                    is HistoryCommand.LoadNewer -> {
                        if (isCurrent(command.window) && needsNewer(command.window)) loadNewer()
                        else newerDemandPending.value = false
                    }
                    is HistoryCommand.ToggleOpenMessageCommit -> {
                        val item = itemCache[command.key] as? MessageCommitHistoryItemViewModelImpl
                        if (command.generation == activeGeneration && command.key.commitIndex == openMessageIndex &&
                            item?.state?.value is MessageCommitHistoryItemState.Open &&
                            mutableHistoryItems.value.items.any { it === item }
                        ) {
                            collapsedOpenMessageIndex = openMessageIndex.takeUnless { it == collapsedOpenMessageIndex }
                            publish(hasNewer = hasNewer)
                        }
                    }
                    is HistoryCommand.PendingToolsChanged -> {
                        val nonce = agentState.head?.value?.revertClock?.value ?: pendingLegacyNonce?.value
                        if (command.index == latestIndex && command.nonce == nonce && command.epoch === agentState.readEpoch?.value &&
                            mutablePendingTools.value != command.pending
                        ) {
                            mutablePendingTools.value = command.pending
                            publish(hasNewer = hasNewer)
                        }
                    }
                    HistoryCommand.Navigate -> Unit
                    HistoryCommand.Retry -> {
                        if (mutableLoadState.value is AgentHistoryLoadState.Failed) {
                            when (val action = lastFailedAction ?: FailedHistoryAction.Refresh(latestIndex, invalidate = false)) {
                                is FailedHistoryAction.Refresh -> {
                                    val targetLatest = if (observedGeneration == null) {
                                        maxOf(action.latestIndex, latestIndex)
                                    } else {
                                        latestIndex
                                    }
                                    if (!initialized || action.invalidate || targetLatest == observedLatestIndex) {
                                        replaceWindow(targetLatest, invalidate = action.invalidate)
                                    } else {
                                        refresh(targetLatest)
                                    }
                                }
                                FailedHistoryAction.LoadOlder -> {
                                    if (nextOlderIndex != null) loadOlder()
                                    else {
                                        lastFailedAction = null
                                        mutableLoadState.value = AgentHistoryLoadState.Ready
                                    }
                                }
                                FailedHistoryAction.LoadNewer -> {
                                    if (hasNewer) loadNewer()
                                    else {
                                        lastFailedAction = null
                                        mutableLoadState.value = AgentHistoryLoadState.Ready
                                    }
                                }
                                is FailedHistoryAction.Navigate -> {
                                    val previousIntent = action.navigation.intent
                                    if (previousIntent.exactAnchor && previousIntent.generation != sourceGeneration) {
                                        lastFailedAction = null
                                        mutableLoadState.value = AgentHistoryLoadState.Ready
                                    } else {
                                        val retryIntent = HistoryNavigationIntent(
                                            generation = sourceGeneration,
                                            exactAnchor = previousIntent.exactAnchor,
                                            isTargetCurrent = previousIntent.isTargetCurrent,
                                            ordinal = previousIntent.ordinal,
                                        )
                                        navigationIntent = retryIntent
                                        val retryNavigation = when (action.navigation) {
                                            is PendingNavigation.JumpToLatest -> PendingNavigation.JumpToLatest(retryIntent)
                                            is PendingNavigation.SeekToStorageIndex ->
                                                PendingNavigation.SeekToStorageIndex(action.navigation.storageIndex, retryIntent)
                                        }
                                        navigate(retryNavigation)
                                    }
                                }
                            }
                        }
                    }
                    HistoryCommand.RefreshAfterExpiry -> {
                        typedOutput = null
                        val durable = readInCurrentEpoch { agentState.storage.currentHead() }
                        if (durable.revertClock.value == activeGeneration) {
                            if (mutableFollowsLatest.value && !hasNewer) {
                                replaceWindow(maxOf(durable.headIndex, latestIndex), invalidate = false)
                            } else {
                                refresh(durable.headIndex)
                            }
                        }
                        publish(hasNewer = hasNewer, streaming = visibleStream(activeGeneration))
                    }
                    HistoryCommand.TurnChanged -> {
                        val phase = (agentState.streaming?.turnState?.value as? TurnState.Active)?.phase
                        val stream = (phase as? TurnPhase.RequestLlm)?.stream
                        if (stream != null && typedOutput?.stream != stream) typedOutput = null
                        if (stream == null && typedOutput != null) {
                            // The phase notification can precede the Head notification. Read the
                            // durable boundary before removing this flow so a committed row can
                            // replace it in the same frame.
                            val durable = readInCurrentEpoch { agentState.storage.currentHead() }
                            if (durable.revertClock.value == activeGeneration) refresh(durable.headIndex)
                            typedOutput = null
                        }
                        publish(hasNewer = hasNewer, streaming = visibleStream(activeGeneration))
                    }
                    is HistoryCommand.StreamOutput -> {
                        val stream = command.output?.stream
                        val phase = (agentState.streaming?.turnState?.value as? TurnState.Active)?.phase
                        if (stream == null || ((phase as? TurnPhase.RequestLlm)?.stream == stream &&
                            stream.revertClock.value == activeGeneration && stream.mainTrackIndex >= lastInvalidatingIndex)
                        ) {
                            typedOutput = command.output
                            publish(hasNewer = hasNewer, streaming = visibleStream(activeGeneration))
                        }
                    }

                    is HistoryCommand.UpdateLatestTurn -> {
                        val changed = activeTurn != command.active
                        activeTurn = command.active
                        if (changed && activeTurn) activeTurnSession++
                        refreshActiveTurnStart(force = changed && activeTurn)
                    }
                    HistoryCommand.TickActiveTurnDuration -> publishActiveTurnDuration()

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
                lastFailedAction = when (command) {
                    is HistoryCommand.Invalidate -> FailedHistoryAction.Refresh(latestIndex, invalidate = initialized)
                    is HistoryCommand.Refresh -> FailedHistoryAction.Refresh(
                        if (observedGeneration == null) command.latestIndex else latestIndex,
                        invalidate = false,
                    )
                    is HistoryCommand.LoadOlder -> FailedHistoryAction.LoadOlder
                    is HistoryCommand.LoadNewer -> FailedHistoryAction.LoadNewer
                    HistoryCommand.Retry -> lastFailedAction ?: FailedHistoryAction.Refresh(latestIndex, invalidate = false)
                    else -> FailedHistoryAction.Refresh(latestIndex, invalidate = false)
                }
                mutableLoadState.value = AgentHistoryLoadState.Failed(
                    HistoryReadFailure(failure).message, failure,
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
                    if (!navigation.intent.exactAnchor || isCurrent(navigation.intent)) {
                        lastFailedAction = FailedHistoryAction.Navigate(navigation)
                        mutableLoadState.value = AgentHistoryLoadState.Failed(HistoryReadFailure(failure).message, failure)
                    }
                }
            }
            // Accesses made while a read was suspended are retained, not lost at Ready.
            scheduleAccessDemand()
        }
    }

    private suspend fun loadPendingTools(latestIndex: Int, generation: Long?, epoch: Any?): List<PendingRecord> =
        readInCurrentEpoch(epoch) {
            if (latestIndex >= 0 && generation != null && agentState.head != null) {
                val pending = agentState.storage.getLastCommitsIn(
                    0..latestIndex, AgentCommitType.UnstableTypes, 1, RevertClock(generation),
                ).lastOrNull()?.commit as? UnstableSnapshot
                pending?.events.orEmpty()
            } else if (latestIndex >= 0) {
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
        structure: HistoryWindowStructure,
        streaming: HistoryStreamingItem?,
    ) {
        val (chunks, generation, hasOlder, hasNewer, openMessageIndex, openMessageCollapsed, tailState) = structure
        if (closed || sourceGeneration != generation) return
        val items = mutableListOf<HistoryItemViewModel>()
        val keys = mutableListOf<HistoryRowKey>()
        val depths = mutableListOf<Int>()
        val hiddenWorkIndexes = mutableSetOf<Int>()
        for (chunk in chunks) for ((position, row) in chunk.projections.withIndex()) {
            val owned = openMessageIndex != null && row is HistoryProjectionItem.Stable &&
                row.descriptor.source == HistoryItemSource.Work && row.descriptor.index > openMessageIndex
            if (owned && openMessageCollapsed) {
                hiddenWorkIndexes += row.rowKey.commitIndex
            } else {
                items += chunk.items[position]
                keys += row.rowKey
                depths += if (owned) 1 else 0
            }
        }
        val current = mutableHistoryItems.value
        if (
            current.generation == generation &&
            current.items.sameIdentities(items) &&
            current.hasOlder == hasOlder &&
            current.hasNewer == hasNewer &&
            current.depths == depths &&
            current.openMessageCommitTailState == tailState &&
            current.hiddenWorkIndexes == hiddenWorkIndexes
        ) {
            publishStreamingItem(streaming)
            return
        }
        activeGeneration = generation
        mutableHistoryItems.value = HistoryItemWindowImpl(
            generation = generation,
            items = items,
            keys = keys,
            depths = depths,
            openMessageCommitTailState = tailState,
            hiddenWorkIndexes = hiddenWorkIndexes,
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
        is ObservationHistoryItemViewModel -> index
        is MessageCommitHistoryItemViewModel -> commitIndex
        is WorkGroupHistoryItemViewModel -> indexRange.last
    }

private data class GroupKey(
    val anchorIndex: Int,
    val range: IntRange,
)

private fun HistoryProjectionItem.WorkGroup.cacheKey() = GroupKey(anchorIndex, indexRange)

private data class MessageCommitGroupKey(val key: HistoryRowKey, val workRange: IntRange)

private fun HistoryProjectionItem.MessageCommitGroup.cacheKey() = MessageCommitGroupKey(key, workIndexRange)

private sealed interface HistoryCommand {
    data class Invalidate(val generation: Long) : HistoryCommand
    data class Refresh(val latestIndex: Int) : HistoryCommand
    data class LoadOlder(val window: HistoryItemWindowImpl) : HistoryCommand
    data class LoadNewer(val window: HistoryItemWindowImpl) : HistoryCommand
    data class ToggleOpenMessageCommit(val key: HistoryRowKey, val generation: Long) : HistoryCommand
    data class PendingToolsChanged(
        val pending: List<PendingRecord>, val index: Int, val nonce: Long?, val epoch: Any?,
    ) : HistoryCommand
    data object Navigate : HistoryCommand
    data object Retry : HistoryCommand
    data object TurnChanged : HistoryCommand
    data object RefreshAfterExpiry : HistoryCommand
    data class StreamOutput(val output: HistoryStreamingOutput?) : HistoryCommand
    data class UpdateLatestTurn(val active: Boolean) : HistoryCommand
    data object TickActiveTurnDuration : HistoryCommand
    data class ExternalWriteFinished(
        val startIndex: Int,
        val endIndex: Int,
        val generation: Long?,
    ) : HistoryCommand
}

private sealed interface FailedHistoryAction {
    data class Refresh(val latestIndex: Int, val invalidate: Boolean) : FailedHistoryAction
    data object LoadOlder : FailedHistoryAction
    data object LoadNewer : FailedHistoryAction
    data class Navigate(val navigation: PendingNavigation) : FailedHistoryAction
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
    val ordinal: Int? = null,
)

private class HistoryItemWindowImpl(
    override val generation: Long,
    val items: List<HistoryItemViewModel>,
    override val hasOlder: Boolean,
    override val hasNewer: Boolean,
    private val onAccess: (HistoryItemWindowImpl, Int) -> Unit,
    private val keys: List<HistoryRowKey> = emptyList(),
    val depths: List<Int> = emptyList(),
    override val openMessageCommitTailState: OpenMessageCommitTailState = OpenMessageCommitTailState.None,
    val hiddenWorkIndexes: Set<Int> = emptySet(),
) : HistoryItemWindow {
    override val size: Int = items.size

    override fun peek(index: Int): HistoryItemViewModel = items[index]
    override fun keyAt(index: Int): HistoryRowKey = keys[index]
    override fun nestingDepthAt(index: Int): Int = depths[index]

    override fun get(index: Int): HistoryItemViewModel {
        val item = items[index]
        onAccess(this, index)
        return item
    }

    fun containsStableIndex(index: Int): Boolean =
        index in hiddenWorkIndexes || items.any { item ->
            when (item) {
                is WorkGroupHistoryItemViewModel -> index in item.indexRange
                is MessageCommitHistoryItemViewModelImpl -> item.containsStableIndex(index)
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
                is StableSubagentCreatedEvent -> event.childAgentId == childAgentId
                is StableSubagentCompletedEvent -> event.childAgentId == childAgentId
                else -> false
            }
        }
}

private data class ActiveTurnStartKey(
    val turnSession: Long,
    val generation: Long,
    val latestIndex: Int,
)

private data class HistoryWindowChunk(
    val fromInclusive: Int,
    val projections: List<HistoryProjectionItem>,
    val items: List<HistoryItemViewModel>,
) {
    init {
        require(projections.isNotEmpty())
        require(projections.size == items.size)
    }

    val newestStorageIndex: Int = projections.first().rowKey.commitIndex
}

private data class HistoryWindowStructure(
    val chunks: List<HistoryWindowChunk>,
    val generation: Long,
    val hasOlder: Boolean,
    val hasNewer: Boolean,
    val openMessageIndex: Int?,
    val openMessageCollapsed: Boolean,
    val tailState: OpenMessageCommitTailState,
)

private fun List<HistoryWindowChunk>.newestOpenWork(): HistoryItemDescriptor? =
    asSequence().flatMap { it.projections.asSequence() }
        .filterIsInstance<HistoryProjectionItem.Stable>()
        .firstOrNull { it.descriptor.source == HistoryItemSource.Work }?.descriptor

private fun List<HistoryItemViewModel>.sameIdentities(
    other: List<HistoryItemViewModel>,
): Boolean =
    size == other.size && indices.all { index -> this[index] === other[index] }
