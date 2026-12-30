package io.github.stream29.kodex.frontend.component.historyindex.viewmodel.agent


import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.history.contract.item.HistoryAnswerKind
import io.github.stream29.kodex.app.history.contract.item.historyAnswerKind
import io.github.stream29.kodex.app.history.contract.item.historyDetail
import io.github.stream29.kodex.app.history.contract.item.historyTitle
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionCut
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryIndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentAskEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.TurnAbortReason
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryQuery
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryResult
import io.github.stream29.kodex.agentstorage.contract.HistoryDisplayRow
import io.github.stream29.kodex.agentstorage.contract.HistoryPaging
import io.github.stream29.kodex.agentstorage.contract.Span
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.frontend.component.historyindex.viewmodel.contract.HistoryIndexDependencies
import io.github.stream29.kodex.frontend.component.historyindex.viewmodel.contract.HistoryIndexDisplay
import io.github.stream29.kodex.frontend.component.historyindex.viewmodel.contract.HistoryIndexEntry
import io.github.stream29.kodex.frontend.component.historyindex.viewmodel.contract.HistoryIndexEntryDetail
import io.github.stream29.kodex.frontend.component.historyindex.viewmodel.contract.HistoryIndexEntryKind
import io.github.stream29.kodex.frontend.component.historyindex.viewmodel.contract.HistoryIndexLoadFailure
import io.github.stream29.kodex.frontend.component.historyindex.viewmodel.contract.HistoryIndexViewModel
import io.github.stream29.kodex.frontend.component.historyindex.viewmodel.contract.HistoryIndexWindow
import io.github.stream29.kodex.frontend.component.historyindex.viewmodel.contract.appendHistoryIndexEntries
import io.github.stream29.kodex.frontend.component.historyindex.viewmodel.contract.joinHistoryText
import io.github.stream29.kodex.frontend.component.historyindex.viewmodel.contract.prependHistoryIndexEntries
import io.github.stream29.kodex.openai.AgentMessageInputContent
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.utils.coroutines.observeReadRecovery
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.time.Instant

public actual fun createHistoryIndexViewModel(
    dependencies: HistoryIndexDependencies,
    ownerScope: CoroutineScope,
): HistoryIndexViewModel = HistoryIndexViewModelImpl(dependencies, ownerScope)

internal const val HistoryIndexPageSize = HistoryPaging.PageSize
internal const val HistoryIndexPrefetchDistance = 16

@OptIn(ExperimentalForInheritanceCoroutinesApi::class)
private class ConsumerCountedStateFlow<T>(
    private val source: MutableStateFlow<T>,
    private val consumerCount: MutableStateFlow<Int>,
) : MutableStateFlow<T> by source {
    override suspend fun collect(collector: FlowCollector<T>): Nothing {
        currentCoroutineContext().ensureActive()
        consumerCount.update { it + 1 }
        try {
            source.collect(collector)
        } finally {
            consumerCount.update { it - 1 }
        }
    }
}

internal class HistoryIndexViewModelImpl(
    private val dependencies: HistoryIndexDependencies,
    ownerScope: CoroutineScope,
) : HistoryIndexViewModel {
    private val job = SupervisorJob(ownerScope.coroutineContext[Job])
    private val scope = CoroutineScope(ownerScope.coroutineContext + job)
    private val projection = dependencies.projection
    private var scannedThrough = 0L
    private var oldestScannedFrom = 1L
    private val olderScanDemand = MutableStateFlow<OlderPageDemand?>(null)
    private val generation: Long get() = projection.currentHead().revertClock.value
    private val state = MutableStateFlow(
        Scan(HistoryIndexWindow(generation, emptyList())),
    )
    private val consumerCount = MutableStateFlow(0)
    private val subscribed: Boolean get() = consumerCount.value > 0
    private val hasConsumers: Flow<Boolean> = consumerCount
        .map { it > 0 }
        .distinctUntilChanged()

    override val display: StateFlow<HistoryIndexDisplay> =
        ConsumerCountedStateFlow(state, consumerCount).asStateFlow()
    override val canRevertAndFork: StateFlow<Boolean> = dependencies.canRevertAndFork
    override val isActive: Boolean get() = job.isActive

    init {
        for (older in listOf(false, true)) {
            scope.launch {
                observeReadRecovery(
                    state.map { snapshot ->
                        snapshot.failures.firstOrNull { it.failure.display.isOlderPage == older }?.failure
                    },
                    dependencies.recoverySignal, dependencies.coreReady,
                    { it.display.cause?.let(dependencies.isRetryableFailure) == true },
                ) { requestRetry(it, Retry.Automatic) }
            }
        }
        scope.launch {
            // Only a replacement or the last consumer leaving cancels an in-flight page.
            // Same-generation appends conflate behind it, so a busy agent cannot starve publication.
            projection.head.map { it.revertClock }.distinctUntilChanged().collectLatest { clock ->
                if (state.value.window.generation != clock.value) {
                    scannedThrough = 0L
                    oldestScannedFrom = 1L
                    olderScanDemand.value = null
                    state.update { current ->
                        if (current.window.generation == clock.value) current
                        else Scan(HistoryIndexWindow(clock.value, emptyList(), current.window.revision + 1))
                    }
                }
                hasConsumers.collectLatest observe@{ active ->
                    if (!active) return@observe
                    while (isActive && generation == clock.value) {
                        currentCoroutineContext().ensureActive()
                        val head = projection.currentHead()
                        if (head.revertClock != clock) break
                        if (!subscribed) {
                            // A quick remount can conflate away the zero edge; wait on the live count.
                            consumerCount.first { it > 0 }
                            continue
                        }
                        if (!hasWork(head)) {
                            combine(
                                projection.head, olderScanDemand, state,
                                dependencies.coreReady ?: flowOf(true),
                            ) { _, _, _, _ -> Unit }.first {
                                val latest = projection.currentHead()
                                latest.revertClock != clock || hasWork(latest)
                            }
                            continue
                        }
                        if (canReadTail(head)) syncTail(head)
                        readOlderIfNeeded(head)
                    }
                }
            }
        }
    }

    override fun currentEntryOrNull(generation: Long, index: Long, partIndex: Int?): HistoryIndexEntry? {
        val current = state.value.window
        if (!isActive || current.generation != generation || this.generation != generation) return null
        return current.entryAtOrNull(index, partIndex)
    }

    override fun contains(generation: Long, index: Long): Boolean =
        currentEntryOrNull(generation, index, partIndex = null) != null

    override fun onRowVisible(generation: Long, index: Long) {
        val snapshot = state.value
        val current = snapshot.window
        if (oldestScannedFrom > 1 && current.generation == generation && snapshot.pending(older = true) == null) {
            val position = current.indexes.binarySearch(index)
            if (position in 0 until HistoryIndexPrefetchDistance) {
                olderScanDemand.value = OlderPageDemand(current.generation, current.indexes.first())
            }
        }
    }

    override fun checkOut(generation: Long, index: Long): Boolean {
        if (!contains(generation, index)) return false
        dependencies.requestScrollToStorageIndex(index)
        return true
    }

    override fun checkOut(generation: Long, index: Long, partIndex: Int): Boolean {
        if (currentEntryOrNull(generation, index, partIndex) == null) return false
        dependencies.requestScrollToStorageRow(index, partIndex)
        return true
    }

    override fun retry() {
        state.value.failures.firstOrNull()?.let { requestRetry(it.failure, Retry.Manual) }
    }

    override fun close() {
        job.cancel()
    }

    private class Failure(
        val display: HistoryIndexLoadFailure,
        val tailHead: TimelineHead?,
        val nextBudget: Long,
    )

    private enum class Retry { Automatic, Manual }
    private data class Pending(val failure: Failure, val retry: Retry? = null)
    private data class Scan(
        override val window: HistoryIndexWindow,
        val failures: List<Pending> = emptyList(),
    ) : HistoryIndexDisplay {
        override val loadFailure: HistoryIndexLoadFailure?
            get() = failures.firstOrNull()?.failure?.display
    }

    private fun Scan.pending(older: Boolean) = failures.firstOrNull { it.failure.display.isOlderPage == older }

    private fun pending(older: Boolean) = state.value.pending(older)

    private fun List<Pending>.settle(previous: Failure?, replacement: Failure? = null): List<Pending> {
        if (previous == null && replacement == null) return this
        val remaining = if (previous == null) this else filterNot { it.failure === previous }
        return if (replacement == null) remaining else remaining + Pending(replacement)
    }

    private fun requestRetry(failure: Failure, intent: Retry) {
        val expectedGeneration = generation
        if (!isActive || expectedGeneration != state.value.window.generation) return
        state.update { current ->
            if (current.window.generation != expectedGeneration) return@update current
            val updated = current.failures.map {
                if (it.failure === failure && it.retry != Retry.Manual) it.copy(retry = intent) else it
            }
            if (updated == current.failures) current else current.copy(failures = updated)
        }
    }

    private fun Pending?.canRead(): Boolean = this == null || retry == Retry.Manual ||
        (retry == Retry.Automatic && dependencies.coreReady?.value != false)

    private fun canReadTail(head: TimelineHead): Boolean {
        val failed = pending(older = false)
        return head.headIndex > scannedThrough && (failed.canRead() || failed?.failure?.tailHead != head)
    }

    private data class OlderPageDemand(val generation: Long, val oldestIndex: Long)

    private fun validDemand(): OlderPageDemand? = olderScanDemand.value?.takeIf {
        it.generation == generation && oldestScannedFrom > 1 && state.value.window.indexes.firstOrNull() == it.oldestIndex
    }

    private fun canReadOlder() = validDemand() != null && pending(older = true).canRead()

    private fun hasWork(head: TimelineHead) = canReadTail(head) || canReadOlder()

    private fun current(head: TimelineHead) = isActive && generation == head.revertClock.value

    private suspend fun readOlderIfNeeded(head: TimelineHead) {
        val demand = validDemand() ?: return
        val previous = pending(older = true)
        currentCoroutineContext().ensureActive()
        if (!current(head) || !subscribed || !previous.canRead()) return
        val upper = oldestScannedFrom - 1
        val budget = previous?.failure?.nextBudget ?: HistoryIndexPageSize.toLong()
        val limit = minOf(budget, upper).toInt()
        val page = try {
            loadLatestPage(head, upper, limit)
        } catch (cause: Throwable) {
            recordFailure(head, previous?.failure, cause, older = true, attempted = limit.toLong())
            return
        }
        currentCoroutineContext().ensureActive()
        if (!current(head) || validDemand() != demand) return
        oldestScannedFrom = page.oldestScannedFrom
        olderScanDemand.compareAndSet(demand, null)
        val previousFailure = previous?.failure
        val addedEntries = page.entries
        state.update { current ->
            val nextWindow = if (addedEntries.isNotEmpty()) {
                current.window.copy(entries = prependHistoryIndexEntries(current.window.entries, addedEntries))
            } else {
                current.window
            }
            val nextFailures = current.failures.settle(previousFailure)
            if (nextWindow === current.window && nextFailures == current.failures) current
            else Scan(nextWindow, nextFailures)
        }
    }

    private suspend fun recordFailure(
        head: TimelineHead,
        previous: Failure?,
        cause: Throwable,
        older: Boolean,
        attempted: Long,
    ) {
        if (cause is CancellationException || cause is Error) throw cause
        currentCoroutineContext().ensureActive()
        if (!current(head)) return
        val base = HistoryIndexPageSize.toLong()
        val nextBudget = if ((older || scannedThrough == 0L) && dependencies.isRetryableFailure(cause)) {
            previous?.nextBudget ?: base
        } else {
            (attempted / 2L).coerceIn(1L, base)
        }
        val display = HistoryIndexLoadFailure(formatIndexReadFailure(cause), cause, older)
        val replacement = Failure(display, head.takeUnless { older }, nextBudget)
        state.update { current ->
            val nextFailures = current.failures.settle(previous, replacement)
            if (nextFailures == current.failures) current else current.copy(failures = nextFailures)
        }
    }

    private suspend fun syncTail(head: TimelineHead) {
        val base = HistoryIndexPageSize.toLong()
        var through = scannedThrough
        var width = pending(older = false)?.failure?.nextBudget ?: base
        val buffer = mutableListOf<HistoryIndexEntry>()

        fun publish(settled: Failure? = null) {
            if (!current(head)) return
            val advanced = through != scannedThrough
            if (!advanced && settled == null) return
            if (advanced) scannedThrough = through
            val added = if (advanced && buffer.isNotEmpty()) buffer.toList() else emptyList()
            state.update { current ->
                val nextWindow = if (added.isNotEmpty()) {
                    current.window.copy(entries = appendHistoryIndexEntries(current.window.entries, added))
                } else {
                    current.window
                }
                val nextFailures = current.failures.settle(settled)
                if (nextWindow === current.window && nextFailures == current.failures) current
                else Scan(nextWindow, nextFailures)
            }
            if (added.isNotEmpty()) buffer.clear()
        }

        try {
            while (through < head.headIndex) {
                currentCoroutineContext().ensureActive()
                if (!current(head) || !subscribed || !canReadTail(head)) return
                val previous = pending(older = false)?.failure
                val cold = through == 0L
                val available = head.headIndex - through
                val attempt = if (cold) {
                    minOf(width, available)
                } else {
                    width = minOf(width, available)
                    width
                }
                val end = if (cold) head.headIndex else through + attempt
                val page = try {
                    if (cold) loadLatestPage(head, end, attempt.toInt()) else loadSegment(head, through + 1, end)
                } catch (cause: Throwable) {
                    publish()
                    recordFailure(head, previous, cause, older = false, attempted = attempt)
                    return
                }
                currentCoroutineContext().ensureActive()
                if (!current(head)) return
                if (page == null) {
                    width = base
                } else {
                    if (cold) oldestScannedFrom = page.oldestScannedFrom
                    buffer.addAll(page.entries)
                    through = end
                    if (previous != null) {
                        publish(previous)
                    }
                    val remaining = head.headIndex - through
                    width = if (page.entries.isNotEmpty()) base
                    else if (width >= remaining - width) remaining else width * 2
                }
                if (through < head.headIndex && canReadOlder()) {
                    publish()
                    readOlderIfNeeded(head)
                }
            }
        } finally {
            publish()
        }
    }

    private data class LoadedIndexPage(
        val entries: List<HistoryIndexEntry>,
        val oldestScannedFrom: Long,
    )

    private suspend fun loadLatestPage(head: TimelineHead, toInclusive: Long, limit: Int): LoadedIndexPage {
        val (page, _) = readPage(head, Span(1L, toInclusive), limit)
        val oldest = if (page.hasMore) page.commits.first().commitIndex else 1L
        val entries = page.commits.mapNotNull { it.toHistoryIndexEntryOrNull(projection.agentId) }
        return LoadedIndexPage(entries, oldest)
    }

    private suspend fun loadSegment(head: TimelineHead, start: Long, end: Long): LoadedIndexPage? {
        val (page, groupCount) = readPage(head, Span(start, end), HistoryIndexPageSize)
        // Keep non-terminal segmentation stable to avoid merging later empty segments into oversized reads.
        if (page.hasMore ||
            (end < head.headIndex &&
                groupCount == HistoryIndexPageSize &&
                page.commits.first().commitIndex > start)
        ) return null
        return LoadedIndexPage(page.commits.mapNotNull { it.toHistoryIndexEntryOrNull(projection.agentId) }, start)
    }

    private suspend fun readPage(head: TimelineHead, range: Span, limit: Int): Pair<AgentHistoryResult.IndexPage, Int> =
        withContext(Dispatchers.Default) {
            val page = projection.read(AgentHistoryQuery.IndexPage(head, range, limit)) as AgentHistoryResult.IndexPage
            check(page.head == head) { "Index page returned a different history boundary." }
            val bounds = range.toLongRange()
            check(page.commits.all { it.commitIndex in bounds && it.commit is HistoryIndexEvent }) {
                "Invalid history index row."
            }
            val groupCount = page.commits.distinctBy { it.commitIndex }.size
            check(groupCount <= limit) { "Too many history index groups." }
            val rows = page.commits.distinctBy { it.position }
            for (i in 1 until rows.size) check(rows[i - 1].position < rows[i].position) {
                "Unordered history index rows."
            }
            if (page.hasMore) {
                check(groupCount == limit && rows.isNotEmpty() && rows.first().commitIndex > range.firstInclusive) {
                    "Truncated history index page did not fill limit or left no earlier index."
                }
            }
            page.copy(commits = rows) to groupCount
        }
}

private fun formatIndexReadFailure(cause: Throwable): String = buildString {
    val seen = mutableListOf<Throwable>()
    var next: Throwable? = cause
    while (next != null) {
        val current = next
        if (seen.any { it === current }) break
        val detail = current.message?.takeIf(String::isNotBlank) ?: current.toString()
        if (seen.none { it.message?.contains(detail) == true }) {
            if (isNotEmpty()) append("; caused by ")
            append(detail)
        }
        seen += current
        next = current.cause
    }
}.ifBlank { cause.toString() }

/**
 * @return The projected history index entry, or `null` when this row's commit is not a [HistoryIndexEvent].
 */
private fun HistoryDisplayRow.toHistoryIndexEntryOrNull(agentId: AgentId): HistoryIndexEntry? {
    val event = commit as? HistoryIndexEvent ?: return null
    val kind = event.toHistoryIndexEntryKind()
    val titleOverride = event.toHistoryIndexTitleOverride(agentId)
    val timestamp = createdAt.takeIf { it != Instant.DISTANT_PAST }

    /**
     * @param editableUserText Raw editable text for a text-only user message, or `null` when unavailable.
     */
    fun entry(
        summary: String,
        content: String,
        editableUserText: String? = null,
    ): HistoryIndexEntry = HistoryIndexEntry(
        index = commitIndex,
        partIndex = partIndex,
        kind = kind,
        summary = summary,
        detail = HistoryIndexEntryDetail(
            kind = kind,
            content = content,
            titleOverride = titleOverride,
        ),
        timestamp = timestamp,
        createdChildAgentId = (event as? IndexEvent.NoSteer.SubagentCreated)?.childAgentId,
        editableUserText = editableUserText,
    )

    fun messageEntry(content: List<ContentItem>): HistoryIndexEntry {
        var editable = event is StableUserMessage
        val raw = content.joinHistoryText {
            editable = false
            "[image]"
        }
        return entry(
            summary = raw.toSummary(),
            content = raw.toDetail(),
            editableUserText = raw.takeIf { editable },
        )
    }

    return when (event) {
        is CompactionCut.Native, is CompactionCut.Handoff, is CompactionCut.Pruned, is CompactionCut.Repaired ->
            entry(
                summary = "Context compacted",
                content = "Context compacted",
            )
        is CompactionCut.Summary ->
            entry(
                summary = "Context compacted",
                content = event.summary.takeIf(String::isNotBlank)?.toDetail() ?: "Context compacted",
            )
        is StableUserMessage -> messageEntry(event.content)
        is AssistantMessage -> messageEntry(event.content)
        is IndexEvent.NoSteer.LegacyDeveloperMessage -> messageEntry(event.content)
        is StableAgentMessage -> {
            val raw = event.content.toAgentDisplayContent()
            entry(
                summary = raw.toSummary(),
                content = buildList {
                    add("Author: ${event.author}")
                    add("Recipient: ${event.recipient}")
                    add("")
                    add(raw.toDetail())
                }.joinToString("\n"),
            )
        }
        is StableAskUserEvent -> HistoryIndexEntry(
            index = commitIndex,
            partIndex = partIndex,
            kind = kind,
            summary = event.arguments.questions.joinToString(separator = " ") { it.question }.toSummary(),
            detail = HistoryIndexEntryDetail(
                kind = kind,
                requestUserInput = event,
                titleOverride = titleOverride,
            ),
            timestamp = timestamp,
        )
        is StableScheduleEvent ->
            entry(
                summary = "Schedule #${event.scheduleId}: ${event.description}".toSummary(),
                content = listOfNotNull(
                    "Schedule #${event.scheduleId}",
                    event.description,
                    event.message?.takeUnless { it == event.description },
                ).joinToString("\n\n").toDetail(),
            )
        is IndexEvent.NoSteer.SubagentCreated -> {
            val text = "Subagent ${subagentIndexIdentity(event.childAgentId, event.childName)} created"
            entry(
                summary = text.toSummary(),
                content = text.toDetail(),
            )
        }
        is StableSubagentCompletedEvent ->
            entry(
                summary = event.notice.toSummary(),
                content = event.notice,
            )
        is StableSubagentAskEvent ->
            entry(
                summary = "${event.childAgentId.value}:${event.askId.value}".toSummary(),
                content = event.notice,
            )
        is IndexEvent.NoSteer.ProgressNote ->
            entry(
                summary = event.message.toSummary(),
                content = event.message.toDetail(),
            )
        is IndexEvent.NoSteer.CompactionRejected ->
            entry(
                summary = event.message.toSummary(),
                content = event.message.toDetail(),
            )
        is IndexEvent.NoSteer.FailureNotice ->
            entry(
                summary = event.message.toSummary(),
                content = event.message.toDetail(),
            )
        is IndexEvent.Steer.TurnAborted -> {
            val detail = event.toHistoryIndexAbortDetail(titleOverride)
            HistoryIndexEntry(
                index = commitIndex,
                partIndex = partIndex,
                kind = kind,
                summary = detail.toHistoryIndexAbortSummary(),
                detail = detail,
                timestamp = timestamp,
            )
        }
    }
}

/**
 * Projects a [IndexEvent.Steer.TurnAborted] detail without prepending the status title.
 *
 * @param titleOverride Precomputed status title to store on the detail, or `null` to fall back
 *   to [historyTitle].
 */
private fun IndexEvent.Steer.TurnAborted.toHistoryIndexAbortDetail(
    titleOverride: String?,
): HistoryIndexEntryDetail {
    val title = titleOverride ?: historyTitle()
    val detail = historyDetail()
    val content = when {
        detail == null || detail.isBlank() -> ""
        else -> {
            val trimmed = detail.trim()
            if (trimmed == title || (abortReason == TurnAbortReason.Cancelled && trimmed == "$title.")) {
                ""
            } else {
                detail.trimEnd()
            }
        }
    }
    return HistoryIndexEntryDetail(
        kind = HistoryIndexEntryKind.TurnAborted,
        content = content,
        titleOverride = title,
    )
}

private fun HistoryIndexEntryDetail.toHistoryIndexAbortSummary(): String {
    val title = checkNotNull(titleOverride) { "Turn aborted detail requires a status title." }
    return buildString {
        append(title)
        if (content.isNotEmpty()) {
            append(": ")
            append(content)
        }
    }.toSummary()
}

private fun HistoryIndexEvent.toHistoryIndexEntryKind(): HistoryIndexEntryKind = when (this) {
    is CompactionCut -> HistoryIndexEntryKind.CompactionPoint
    is StableUserMessage -> HistoryIndexEntryKind.UserMessage
    is StableScheduleEvent -> HistoryIndexEntryKind.ScheduleEvent
    is AssistantMessage -> when (phase) {
        MessagePhase.Commentary -> HistoryIndexEntryKind.AssistantCommentary
        MessagePhase.FinalAnswer, null -> HistoryIndexEntryKind.AssistantFinal
    }
    is IndexEvent.NoSteer.LegacyDeveloperMessage -> HistoryIndexEntryKind.DeveloperMessage
    is StableAgentMessage, is IndexEvent.NoSteer.SubagentCreated, is StableSubagentCompletedEvent -> HistoryIndexEntryKind.AgentMessage
    is StableAskUserEvent, is StableSubagentAskEvent -> HistoryIndexEntryKind.RequestUserInput
    is IndexEvent.Steer.TurnAborted -> HistoryIndexEntryKind.TurnAborted
    is IndexEvent.NoSteer.ProgressNote -> HistoryIndexEntryKind.ProgressNote
    is IndexEvent.NoSteer.CompactionRejected -> HistoryIndexEntryKind.CompactionRejected
    is IndexEvent.NoSteer.FailureNotice -> HistoryIndexEntryKind.FailureNotice
}

private fun HistoryIndexEvent.toHistoryIndexTitleOverride(agentId: AgentId): String? = when (this) {
    is IndexEvent.NoSteer.SubagentCreated -> "Subagent created"
    is StableSubagentCompletedEvent -> if (outcome == AgentCompletionOutcome.Failure) "Subagent failed" else "Subagent completed"
    is StableSubagentAskEvent -> "Ask ${childAgentId.value}:${askId.value} (from subagent)"
    is StableAskUserEvent -> "Ask ${agentId.value}:${askId.value} (answered)"
    is StableUserMessage -> if (authorAgentId != null || authorName != null) {
        "Subagent ${subagentIndexIdentity(authorAgentId, authorName)}"
    } else null
    is IndexEvent.Steer.TurnAborted -> historyTitle()
    else -> null
}

private fun subagentIndexIdentity(id: AgentId?, name: String?): String {
    val label = name?.takeIf(String::isNotBlank)
    return when {
        label != null && id != null -> "$label (#$id)"
        label != null -> label
        id != null -> "#$id"
        else -> "Unknown agent"
    }
}

private fun List<AgentMessageInputContent>.toAgentDisplayContent(): String = joinToString("") {
    when (it) {
        is AgentMessageInputContent.InputText -> it.text
        is AgentMessageInputContent.EncryptedContent -> "[encrypted content]"
    }
}

internal actual fun StableAskUserEvent.toRequestUserInputDetail(): String {
    val answered = response.answers
    val questions = arguments.questions.map { question ->
        buildList {
            if (question.header.isNotBlank()) add(question.header)
            add(question.question.ifBlank { "[empty]" })
            question.options?.takeIf { it.isNotEmpty() }?.let { options ->
                add("")
                add("Options:")
                options.forEach { option ->
                    val description = option.description.takeIf { it.isNotBlank() }
                    add(if (description == null) "- ${option.label}" else "- ${option.label} — $description")
                }
            }
            answered[question.id]?.let { answer ->
                val note = answer.userNote
                val hasOptions = !question.options.isNullOrEmpty()
                add("")
                when (answer.historyAnswerKind(question)) {
                    HistoryAnswerKind.Skipped -> {
                        add("Status:")
                        add("Skipped")
                    }
                    HistoryAnswerKind.Empty -> {
                        add("Answer:")
                        add("[empty]")
                    }
                    HistoryAnswerKind.HiddenEmpty, HistoryAnswerKind.Hidden -> {
                        add("Answer:")
                        add("[hidden]")
                    }
                    HistoryAnswerKind.Visible -> {
                        add("Answer:")
                        answer.answers.forEach { add(it.ifBlank { "[empty]" }) }
                        if (note != null) {
                            if (hasOptions) add("Other:")
                            add(note.ifBlank { "[empty]" })
                        }
                    }
                }
            }
        }.joinToString("\n")
    }
    return questions.joinToString("\n\n").toDetail()
}

private val SummaryWhitespace = Regex("""\s+""")
private val SummaryBlockPrefixes = Regex("""^[ \t]*(?:(?:#{1,6}|>|[-+*]|[0-9]{1,9}[.)])[ \t]+)+""")
private val SummaryFenceStart = Regex("""[ \t]*(`{3,}|~{3,})[^`~]*""")
private val SummaryInlineMarkup = Regex(
    // Capture the readable text in group 2 (code), 3 (link), or 5 (emphasis).
    """(?<![\\`])(`+)(?!`)(.*?)(?<!`)\1(?!`)""" +
        """|(?<!\\)\[([^\[\]]+)\]\([^()\s]*(?:\([^()\s]*\)[^()\s]*)*\)""" +
        """|(?<![\p{L}\p{N}_*\\])(\*{1,3}|_{1,3})(?![\s*_])(.+?)(?<![\s\\])\4(?![\p{L}\p{N}_*])""",
)

private fun String.stripSummaryInlineMarkup(): String = SummaryInlineMarkup.replace(this) { match ->
    // Code is literal; link labels and emphasis can contain more inline markup.
    match.groups[2]?.value?.trim()
        ?: match.groupValues[3].ifEmpty { match.groupValues[5] }.stripSummaryInlineMarkup()
}

private fun String.toSummary(): String {
    val plainText = buildString {
        var fence: String? = null
        for (line in this@toSummary.lineSequence()) {
            val openFence = fence
            if (openFence != null) {
                val trimmed = line.trim()
                if (trimmed.length >= openFence.length && trimmed.all { it == openFence.first() }) {
                    fence = null
                    continue
                }
                append(line)
            } else {
                fence = SummaryFenceStart.matchEntire(line)?.groupValues?.get(1)
                if (fence != null) continue
                append(line.replaceFirst(SummaryBlockPrefixes, "").stripSummaryInlineMarkup())
            }
            append(' ')
        }
    }
    return plainText.trim().replace(SummaryWhitespace, " ").ifEmpty { "[empty]" }
}

private fun String.toDetail(): String = trim().ifEmpty { "[empty]" }
