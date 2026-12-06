package io.github.stream29.kodex.app.acp

import io.github.stream29.kodex.acp.contract.AcpCommitDirection.Asc
import io.github.stream29.kodex.acp.contract.AcpCommitDirection.Desc
import io.github.stream29.kodex.acp.contract.AcpCommitType
import io.github.stream29.kodex.acp.contract.AcpCommitType.Companion.IndexTypes
import io.github.stream29.kodex.acp.contract.AcpSessionStateValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal class AcpHistoryViewModelImpl(
    parent: CoroutineScope,
    private val reader: AcpCommitReader,
    private val transient: AcpLiveHistory,
) : AcpViewModelOwner(parent), AcpHistoryViewModel {
    private enum class Edge { Older, Newer }

    private val load = MutableStateFlow<AcpHistoryLoadState>(AcpHistoryLoadState.Initializing)
    private val follow = MutableStateFlow(true)
    private val scroll = MutableStateFlow<AcpHistoryScrollEffect?>(null)
    private val presentation = MutableStateFlow(Window(emptyList(), older = false, newer = false))
    private val currentWindow: Window get() = presentation.value
    private var pages = emptyList<List<AcpHistoryItem>>()
    private var viewport = emptyList<Int>()
    private var observedLatest: Int? = null
    private var fence: Int? = null
    private var older = false
    private var newerAtFence = false
    private var loadJob: Job? = null
    private var navigateLatest = false
    private var navigationIndex: Int? = null
    private var hint: Edge? = null
    private var evictionEdge: Edge? = null
    private var pausedByFailure = false

    override val window: StateFlow<AcpHistoryWindow> = presentation.asStateFlow()
    override val loadState = load.asStateFlow()
    override val followsLatest = follow.asStateFlow()
    override val pendingScrollEffect = scroll.asStateFlow()
    override val activeToolCalls = transient.activeToolCalls
    override val liveThoughtText = transient.liveThoughtText
    override val liveMessageText = transient.liveMessageText
    override val activeTurnDuration = transient.activeTurnDuration

    init {
        scope.coroutineContext[Job]?.invokeOnCompletion {
            transient.update(null, -1)
            pages.flatten().forEach(AcpHistoryItem::release)
            pages = emptyList()
            viewport = emptyList()
            scroll.value = null
            presentation.value = Window(emptyList(), older = false, newer = false)
        }
    }

    fun updateLatest(cursor: Int) {
        if (!active || cursor <= (observedLatest ?: Int.MIN_VALUE)) return
        observedLatest = cursor
        pausedByFailure = false
        if (fence != null && (!follow.value || newerAtFence || navigationIndex != null)) publish()
        pump()
    }

    fun updateRunning(running: AcpSessionStateValue.Running?, latest: Int) = transient.update(running, latest)

    override fun reportViewport(window: AcpHistoryWindow, visibleItems: List<AcpHistoryItem>) {
        val current = currentWindow
        if (!active || window !== current || visibleItems.any { visible -> current.items.none { it === visible } }) return
        val previous = viewport
        viewport = visibleItems.map(AcpHistoryItem::commitIndex).distinct().sorted()
        if (viewport != previous) {
            pausedByFailure = false
            compactWindow()
        }
        if (visibleItems.isNotEmpty()) {
            val compacted = currentWindow
            val indexes = viewport.mapNotNull { key -> compacted.items.indexOfFirst { it.commitIndex == key }.takeIf { it >= 0 } }
            if (indexes.isNotEmpty()) {
                val before = indexes.min()
                val after = compacted.size - 1 - indexes.max()
                when {
                    compacted.hasNewer && before <= after && before < AcpPrefetchDistance -> requestPage(Edge.Newer)
                    compacted.hasOlder && after < AcpPrefetchDistance -> requestPage(Edge.Older)
                    compacted.hasNewer && before < AcpPrefetchDistance -> requestPage(Edge.Newer)
                }
            }
        }
    }

    override fun setFollowsLatest(window: AcpHistoryWindow, followsLatest: Boolean) {
        if (!active || window !== presentation.value || followsLatest && window.hasNewer) return
        follow.value = followsLatest
    }

    override fun acknowledgeScrollEffect(effect: AcpHistoryScrollEffect) {
        if (active && scroll.value === effect) scroll.value = null
    }

    override fun requestScrollToLatest() = navigate(latest = true, index = null)
    override fun requestScrollToCommitIndex(commitIndex: Int) {
        if (commitIndex >= 0) navigate(latest = false, index = commitIndex)
    }

    private fun navigate(latest: Boolean, index: Int?) {
        if (!active) return
        scroll.value = null
        hint = null
        pausedByFailure = false
        navigateLatest = latest
        navigationIndex = index
        loadJob?.cancel()
        loadJob = null
        pump()
    }

    private fun requestPage(edge: Edge) {
        if (!active || pausedByFailure || loadJob != null || !canGrow(edge)) return
        // A retained-window renderer may read both edges during layout. Coalesce identical hints;
        // an actual visible report will submit its nearest edge when this operation completes.
        hint = edge
        pump()
    }

    private fun canGrow(edge: Edge): Boolean {
        val current = presentation.value
        if (edge == Edge.Older && !current.hasOlder || edge == Edge.Newer && !current.hasNewer) return false
        if (current.size <= AcpMaxSize) return true
        val evict = edge.opposite()
        return !protected(pages, evict)
    }

    private fun pump() {
        val latest = observedLatest ?: return
        if (!active || loadJob != null || pausedByFailure) return
        val target = navigationIndex
        val latestRequested = navigateLatest
        val edge = hint
        when {
            target != null -> launchLoad(AcpHistoryLoadState.LoadingNewer) {
                navigationIndex = null
                seek(target, latest)
            }
            latestRequested || fence == null -> launchLoad(AcpHistoryLoadState.Initializing) {
                navigateLatest = false
                resetToLatest(latest, latestRequested)
            }
            edge != null -> {
                hint = null
                launchLoad(if (edge == Edge.Older) AcpHistoryLoadState.LoadingOlder else AcpHistoryLoadState.LoadingNewer) {
                    when (edge) {
                        Edge.Older -> loadOlder()
                        Edge.Newer -> if (newerAtFence) loadNewer() else advanceTail(latest, explicit = true)
                    }
                }
            }
            follow.value && !newerAtFence && latest > checkNotNull(fence) ->
                launchLoad(AcpHistoryLoadState.LoadingNewer) { advanceTail(latest, explicit = false) }
        }
    }

    private fun launchLoad(loading: AcpHistoryLoadState, action: suspend CoroutineScope.() -> Unit) {
        load.value = loading
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val self = coroutineContext[Job]
            try {
                reportAcpFailure(
                    { message ->
                        pausedByFailure = true
                        load.value = AcpHistoryLoadState.Failed(message)
                    },
                    {
                        action()
                        load.value = AcpHistoryLoadState.Ready
                    },
                )
            } finally {
                if (loadJob === self) {
                    loadJob = null
                    pump()
                }
            }
        }
        loadJob = job
        job.start()
    }

    private suspend fun CoroutineScope.resetToLatest(latest: Int, explicitlyRequested: Boolean) {
        val rows = reader.projection(this@AcpHistoryViewModelImpl.scope, latest)
            .page(0, latest, Desc, AcpInitialLoadSize + 1)
        ensureActive()
        viewport = emptyList()
        evictionEdge = null
        fence = latest
        older = rows.size > AcpInitialLoadSize
        newerAtFence = false
        follow.value = true
        replace(rows.take(AcpInitialLoadSize).chunked(AcpPageSize))
        if (explicitlyRequested) scroll.value = AcpHistoryScrollEffect(AcpHistoryScrollTarget.Latest)
    }

    private suspend fun CoroutineScope.seek(target: Int, latest: Int) {
        val currentRow = currentWindow.items.firstOrNull { target in it.commitIndex..it.lastIndex }
        if (currentRow != null && (target == currentRow.commitIndex || reader.first(target, target) != null)) {
            ensureActive()
            follow.value = currentRow === presentation.value.peek(0) && !presentation.value.hasNewer
            scroll.value = AcpHistoryScrollEffect(AcpHistoryScrollTarget.Item(currentRow))
            return
        }
        val projection = reader.projection(this@AcpHistoryViewModelImpl.scope, latest)
        val end = projection.targetEnd(target) ?: error("ACP history commit $target is not available")
        val olderLimit = AcpInitialLoadSize - AcpPageSize
        val before = projection.page(0, end, Desc, olderLimit + 1)
        val row = before.firstOrNull()?.takeIf { target in it.commitIndex..it.lastIndex }
            ?: error("ACP history commit $target has no visible row")
        val after = if (row.lastIndex < latest) projection.page(row.lastIndex + 1, latest, Asc, AcpPageSize + 1)
        else emptyList()
        ensureActive()
        viewport = emptyList()
        evictionEdge = null
        fence = latest
        older = before.size > olderLimit
        newerAtFence = after.size > AcpPageSize
        follow.value = after.isEmpty() && (observedLatest ?: latest) <= latest
        replace((after.take(AcpPageSize).asReversed() + before.take(olderLimit)).chunked(AcpPageSize))
        val materialized = currentWindow.items.first { it.commitIndex == row.commitIndex }
        scroll.value = AcpHistoryScrollEffect(AcpHistoryScrollTarget.Item(materialized))
    }

    private suspend fun CoroutineScope.loadOlder() {
        val last = currentWindow.items.lastOrNull() ?: return
        val currentFence = checkNotNull(fence)
        val incoming = reader.projection(this@AcpHistoryViewModelImpl.scope, currentFence)
            .page(0, last.commitIndex - 1, Desc, AcpPageSize + 1)
        ensureActive()
        older = incoming.size > AcpPageSize
        merge(pages + incoming.take(AcpPageSize).chunked(AcpPageSize), Edge.Older)
    }

    private suspend fun CoroutineScope.loadNewer() {
        val currentFence = checkNotNull(fence)
        val first = currentWindow.items.firstOrNull() ?: return
        val incoming = if (first.lastIndex < currentFence) {
            reader.projection(this@AcpHistoryViewModelImpl.scope, currentFence)
                .page(first.lastIndex + 1, currentFence, Asc, AcpPageSize + 1)
        } else emptyList()
        ensureActive()
        newerAtFence = incoming.size > AcpPageSize
        merge(incoming.take(AcpPageSize).asReversed().chunked(AcpPageSize) + pages, Edge.Newer)
    }

    private suspend fun CoroutineScope.advanceTail(latest: Int, explicit: Boolean) {
        val previousFence = checkNotNull(fence)
        if (latest <= previousFence) return
        val projection = reader.projection(this@AcpHistoryViewModelImpl.scope, latest)
        val closesTail = reader.first(previousFence + 1, latest, IndexTypes) != null
        val from = if (closesTail) (reader.last(previousFence, IndexTypes)?.commitIndex ?: -1) + 1 else previousFence + 1
        val limit = if (explicit || viewport.isNotEmpty()) AcpPageSize else AcpInitialLoadSize
        // Forward order avoids omitting any rows even if many commits landed while disconnected.
        val incoming = projection.page(from, latest, Asc, limit + 1)
        val rows = currentWindow.items.filter { it.commitIndex < from }
        val assistant = rows.firstOrNull { it is AcpHistoryItem.Assistant } as? AcpHistoryItem.Assistant
        val terminalArrived = assistant != null && assistant.turnDuration == null &&
            reader.first(previousFence + 1, latest, setOf(AcpCommitType.TurnFinished)) != null
        val duration = if (terminalArrived) projection.assistantDuration(checkNotNull(assistant).commitIndex) else null
        // A collapsed group can restore the portion of the oldest edge that was previously clipped
        // out of a long open work tail. Recompute that one boundary rather than retaining a stale flag.
        val first = incoming.firstOrNull()
        val restoreOlder = older && rows.isEmpty() && first != null &&
            projection.page(0, first.commitIndex - 1, Desc, 1).isNotEmpty()
        ensureActive()
        if (!explicit && !follow.value) {
            publish()
            return
        }
        if (!explicit && currentWindow.size > AcpMaxSize && protected(pages, Edge.Older)) {
            follow.value = false
            publish()
            return
        }
        if (!explicit && viewport.isEmpty() && scroll.value == null && incoming.size > limit) {
            resetToLatest(latest, explicitlyRequested = false)
            return
        }
        fence = latest
        if (rows.isEmpty()) older = restoreOlder
        newerAtFence = incoming.size > limit
        if (newerAtFence) follow.value = false
        val retained = pages.map { page ->
            page.filter { it.commitIndex < from }.map {
                if (it === assistant && duration != null) checkNotNull(assistant).copy(turnDuration = duration) else it
            }
        }.filter { it.isNotEmpty() }
        merge(incoming.take(limit).asReversed().chunked(AcpPageSize) + retained, Edge.Newer)
    }

    private fun merge(next: List<List<AcpHistoryItem>>, added: Edge) {
        val evict = added.opposite()
        evictionEdge = evict
        val trimmed = trim(next, evict)
        if (trimmed.size != next.size) {
            if (evict == Edge.Older) older = true else newerAtFence = true
        }
        replace(trimmed)
    }

    private fun compactWindow() {
        val edge = evictionEdge ?: return
        if (loadJob != null) return
        val compacted = trim(pages, edge)
        if (compacted === pages) return
        if (edge == Edge.Older) older = true else newerAtFence = true
        replace(compacted)
    }

    private fun trim(next: List<List<AcpHistoryItem>>, edge: Edge): List<List<AcpHistoryItem>> {
        var result = next
        while (result.sumOf { it.size } > AcpMaxSize && !protected(result, edge)) {
            result = if (edge == Edge.Older) result.dropLast(1) else result.drop(1)
        }
        return result
    }

    private fun protected(next: List<List<AcpHistoryItem>>, edge: Edge): Boolean {
        val items = next.flatten()
        val candidate = if (edge == Edge.Older) next.lastOrNull() else next.firstOrNull()
        if (candidate == null || next.size <= 1) return true
        val pinned = (scroll.value?.target as? AcpHistoryScrollTarget.Item)?.item
        if (pinned != null && candidate.any { pinned.commitIndex in it.commitIndex..it.lastIndex }) return true
        val positions = items.indices.filter { itIndex ->
            val item = items[itIndex]
            viewport.any { it in item.commitIndex..item.lastIndex }
        }
        if (positions.isEmpty()) return false
        val head = (positions.first() - AcpPrefetchDistance).coerceAtLeast(0)
        val tail = (positions.last() + AcpPrefetchDistance).coerceAtMost(items.lastIndex)
        return if (edge == Edge.Newer) candidate.lastIndex >= head else items.size - candidate.size <= tail
    }

    private fun replace(next: List<List<AcpHistoryItem>>) {
        val previous = currentWindow.items
        val previousByKey = previous.associateBy(AcpHistoryItem::commitIndex)
        pages = next.map { page ->
            page.map { row ->
                val existing = previousByKey[row.commitIndex]
                when {
                    existing != null && existing == row -> existing
                    existing is AcpReasoningItem && row is AcpReasoningItem && existing.text == row.text -> existing
                    existing is AcpWorkGroupItem && row is AcpWorkGroupItem &&
                        existing.lastCommitIndex == row.lastCommitIndex && existing.itemCount == row.itemCount -> existing
                    else -> row
                }
            }
        }
        publish()
        val current = currentWindow
        val pinned = (scroll.value?.target as? AcpHistoryScrollTarget.Item)?.item
        if (pinned != null && !current.containsIdentity(pinned)) {
            val replacement = current.items.firstOrNull { pinned.commitIndex in it.commitIndex..it.lastIndex }
            scroll.value = replacement?.let { AcpHistoryScrollEffect(AcpHistoryScrollTarget.Item(it)) }
        }
        previous.forEach { if (!current.containsIdentity(it)) it.release() }
    }

    private fun publish() {
        val rows = pages.flatten()
        val hasNewer = newerAtFence || (observedLatest ?: -1) > (fence ?: -1)
        val previous = currentWindow
        if (previous.hasOlder != older || previous.hasNewer != hasNewer ||
            previous.items.size != rows.size || rows.indices.any { rows[it] !== previous.items[it] }
        ) {
            presentation.value = Window(rows, older, hasNewer)
        }
    }

    private fun Edge.opposite() = if (this == Edge.Older) Edge.Newer else Edge.Older

    private inner class Window(
        val items: List<AcpHistoryItem>,
        older: Boolean,
        newer: Boolean,
    ) : AcpHistoryWindow {
        override val size = items.size
        override val hasOlder = older
        override val hasNewer = newer
        override fun peek(index: Int) = items.getOrNull(index)
        fun containsIdentity(row: AcpHistoryItem) = items.any { it === row }

        override fun get(index: Int): AcpHistoryItem? {
            val row = peek(index) ?: return null
            if (this === presentation.value) {
                val after = size - 1 - index
                when {
                    hasNewer && index <= after && index < AcpPrefetchDistance -> requestPage(Edge.Newer)
                    hasOlder && after < AcpPrefetchDistance -> requestPage(Edge.Older)
                    hasNewer && index < AcpPrefetchDistance -> requestPage(Edge.Newer)
                }
            }
            return row
        }
    }
}
