package io.github.stream29.kodex.frontend.component.historyindex.viewmodel.agent


import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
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
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryQuery
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryResult
import io.github.stream29.kodex.agentstorage.contract.HistoryDisplayRow
import io.github.stream29.kodex.agentstorage.contract.HistoryPaging
import io.github.stream29.kodex.agentstorage.contract.Span
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.frontend.component.historyindex.viewmodel.contract.HistoryIndexDependencies
import io.github.stream29.kodex.frontend.component.historyindex.viewmodel.contract.HistoryIndexEntry
import io.github.stream29.kodex.frontend.component.historyindex.viewmodel.contract.HistoryIndexEntryDetail
import io.github.stream29.kodex.frontend.component.historyindex.viewmodel.contract.HistoryIndexEntryKind
import io.github.stream29.kodex.frontend.component.historyindex.viewmodel.contract.HistoryIndexLoadFailure
import io.github.stream29.kodex.frontend.component.historyindex.viewmodel.contract.HistoryIndexViewModel
import io.github.stream29.kodex.frontend.component.historyindex.viewmodel.contract.HistoryIndexWindow
import io.github.stream29.kodex.frontend.component.historyindex.viewmodel.contract.editableHistoryText
import io.github.stream29.kodex.openai.AgentMessageInputContent
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.utils.coroutines.observeReadRecovery
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.time.Instant

public actual fun createHistoryIndexViewModel(
    dependencies: HistoryIndexDependencies,
    ownerScope: CoroutineScope,
): HistoryIndexViewModel = HistoryIndexViewModelImpl(dependencies, ownerScope)

internal const val HistoryIndexPageSize = HistoryPaging.PageSize
internal const val HistoryIndexPrefetchDistance = 16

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
    private val failures = MutableStateFlow<List<Pending>>(emptyList())
    private val generation: Long get() = projection.currentHead().revertClock.value
    private val mutableWindow = MutableStateFlow(
        HistoryIndexWindow(generation, emptyList()),
    )
    private val mutableLoadFailure = MutableStateFlow<HistoryIndexLoadFailure?>(null)
    private val subscribed: Boolean get() =
        mutableWindow.subscriptionCount.value > 0 || mutableLoadFailure.subscriptionCount.value > 0
    private val hasConsumers: Flow<Boolean> = combine(
        mutableWindow.subscriptionCount,
        mutableLoadFailure.subscriptionCount,
    ) { windowSubscribers, failureSubscribers ->
        windowSubscribers > 0 || failureSubscribers > 0
    }.distinctUntilChanged()

    override val window: StateFlow<HistoryIndexWindow> = mutableWindow.asStateFlow()
    override val loadFailure: StateFlow<HistoryIndexLoadFailure?> = mutableLoadFailure.asStateFlow()
    override val canRevertAndFork: StateFlow<Boolean> = dependencies.canRevertAndFork
    override val isActive: Boolean get() = job.isActive

    init {
        for (older in listOf(false, true)) {
            scope.launch {
                observeReadRecovery(
                    failures.map { queue -> queue.firstOrNull { it.failure.display.isOlderPage == older }?.failure },
                    dependencies.recoverySignal, dependencies.coreReady,
                    { it.display.cause?.let(dependencies.isRetryableFailure) == true },
                ) { requestRetry(it, Retry.Automatic) }
            }
        }
        scope.launch {
            // Only a replacement or the last consumer leaving cancels an in-flight page.
            // Same-generation appends conflate behind it, so a busy agent cannot starve publication.
            projection.head.map { it.revertClock }.distinctUntilChanged().collectLatest { clock ->
                val previous = window.value
                if (previous.generation != clock.value) {
                    scannedThrough = 0L
                    oldestScannedFrom = 1L
                    olderScanDemand.value = null
                    publishFailures(emptyList())
                    mutableWindow.value = HistoryIndexWindow(clock.value, emptyList(), previous.revision + 1)
                }
                hasConsumers.collectLatest observe@{ active ->
                    if (!active) return@observe
                    while (isActive && generation == clock.value) {
                        currentCoroutineContext().ensureActive()
                        val head = projection.currentHead()
                        if (head.revertClock != clock) break
                        if (!subscribed || !hasWork(head)) {
                            // Re-sample both counts: a quick remount can conflate away the inactive edge.
                            combine(
                                projection.head, hasConsumers, olderScanDemand, failures,
                                dependencies.coreReady ?: flowOf(true),
                            ) { _, _, _, _, _ -> Unit }.first {
                                val latest = projection.currentHead()
                                latest.revertClock != clock || (subscribed && hasWork(latest))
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

    override fun contains(generation: Long, index: Long): Boolean {
        val current = mutableWindow.value
        return isActive && current.generation == generation && this.generation == generation &&
            current.indexes.binarySearch(index) >= 0
    }

    override fun onRowVisible(generation: Long, index: Long) {
        val current = mutableWindow.value
        if (oldestScannedFrom > 1 && current.generation == generation && pending(older = true) == null) {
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
        if (!contains(generation, index) || mutableWindow.value.entryAtOrNull(index, partIndex) == null) return false
        dependencies.requestScrollToStorageRow(index, partIndex)
        return true
    }

    override fun retry() {
        failures.value.firstOrNull()?.let { requestRetry(it.failure, Retry.Manual) }
    }

    override fun close() {
        job.cancel()
    }

    private class Failure(
        val display: HistoryIndexLoadFailure,
        val tailHead: TimelineHead?,
        val width: Long?,
    )

    private enum class Retry { Automatic, Manual }
    private data class Pending(val failure: Failure, val retry: Retry? = null)

    private fun pending(older: Boolean) = failures.value.firstOrNull { it.failure.display.isOlderPage == older }

    private fun publishFailures(queue: List<Pending>) {
        failures.value = queue
        mutableLoadFailure.value = queue.firstOrNull()?.failure?.display
    }

    private fun requestRetry(failure: Failure, intent: Retry) {
        if (!isActive || generation != window.value.generation) return
        publishFailures(failures.value.map {
            if (it.failure === failure && it.retry != Retry.Manual) it.copy(retry = intent) else it
        })
    }

    private fun settle(previous: Failure?, replacement: Failure? = null) {
        if (previous == null && replacement == null) return
        val remaining = failures.value.filterNot { it.failure === previous }
        publishFailures(if (replacement == null) remaining else remaining + Pending(replacement))
    }

    private fun Pending?.canRead(): Boolean = this == null || retry == Retry.Manual ||
        (retry == Retry.Automatic && dependencies.coreReady?.value != false)

    private fun canReadTail(head: TimelineHead): Boolean {
        val failed = pending(older = false)
        return head.headIndex > scannedThrough && (failed.canRead() || failed?.failure?.tailHead != head)
    }

    private data class OlderPageDemand(val generation: Long, val oldestIndex: Long)

    private fun validDemand(): OlderPageDemand? = olderScanDemand.value?.takeIf {
        it.generation == generation && oldestScannedFrom > 1 && window.value.indexes.firstOrNull() == it.oldestIndex
    }

    private fun canReadOlder() = validDemand() != null && pending(older = true).canRead()

    private fun hasWork(head: TimelineHead) = canReadTail(head) || canReadOlder()

    private fun current(head: TimelineHead) = isActive && generation == head.revertClock.value

    private suspend fun readOlderIfNeeded(head: TimelineHead) {
        val demand = validDemand() ?: return
        val previous = pending(older = true)
        currentCoroutineContext().ensureActive()
        if (!current(head) || !subscribed || !previous.canRead()) return
        val page = try {
            loadLatestPage(head, oldestScannedFrom - 1)
        } catch (cause: Throwable) {
            recordFailure(head, previous?.failure, cause, older = true)
            return
        }
        currentCoroutineContext().ensureActive()
        if (!current(head) || validDemand() != demand) return
        oldestScannedFrom = page.oldestScannedFrom
        olderScanDemand.compareAndSet(demand, null)
        settle(previous?.failure)
        val snapshot = window.value
        if (page.entries.isNotEmpty()) mutableWindow.value = snapshot.copy(entries = page.entries + snapshot.entries)
    }

    private suspend fun recordFailure(
        head: TimelineHead, previous: Failure?, cause: Throwable, older: Boolean, width: Long? = null,
    ) {
        if (cause is CancellationException || cause is Error) throw cause
        currentCoroutineContext().ensureActive()
        if (!current(head)) return
        val display = HistoryIndexLoadFailure(formatIndexReadFailure(cause), cause, older)
        settle(previous, Failure(display, head.takeUnless { older }, width))
    }

    private suspend fun syncTail(head: TimelineHead) {
        val base = HistoryIndexPageSize.toLong()
        var through = scannedThrough
        var width = pending(older = false)?.failure?.width?.let { (it / 2).coerceIn(1L, base) } ?: base
        val buffer = mutableListOf<HistoryIndexEntry>()

        fun publish() {
            if (through == scannedThrough || !current(head)) return
            scannedThrough = through
            if (buffer.isNotEmpty()) {
                val snapshot = window.value
                mutableWindow.value = snapshot.copy(entries = snapshot.entries + buffer)
                buffer.clear()
            }
        }

        try {
            while (through < head.headIndex) {
                currentCoroutineContext().ensureActive()
                if (!current(head) || !subscribed || !canReadTail(head)) return
                val previous = pending(older = false)?.failure
                val cold = through == 0L
                width = minOf(width, head.headIndex - through)
                val end = if (cold) head.headIndex else through + width
                val page = try {
                    if (cold) loadLatestPage(head, end) else loadSegment(head, through + 1, end)
                } catch (cause: Throwable) {
                    publish()
                    recordFailure(head, previous, cause, older = false, width = width.takeUnless { cold })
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
                        publish()
                        settle(previous)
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

    private suspend fun loadLatestPage(head: TimelineHead, toInclusive: Long): LoadedIndexPage {
        val commits = readPage(head, Span(1L, toInclusive), HistoryIndexPageSize + 1)
        val indexes = commits.map { it.commitIndex }.distinct()
        val oldest = if (indexes.size <= HistoryIndexPageSize) 1L else indexes[1]
        val entries = commits.asSequence().dropWhile { it.commitIndex < oldest }
            .mapNotNull { it.toHistoryIndexEntryOrNull(projection.agentId) }.toList()
        return LoadedIndexPage(entries, oldest)
    }

    private suspend fun loadSegment(head: TimelineHead, start: Long, end: Long): LoadedIndexPage? {
        val commits = readPage(head, Span(start, end), HistoryIndexPageSize)
        // Last(B) can hide earlier groups only if full and not anchored at the requested start.
        if (commits.firstOrNull()?.commitIndex != start &&
            commits.distinctBy { it.commitIndex }.size == HistoryIndexPageSize
        ) return null
        return LoadedIndexPage(commits.mapNotNull { it.toHistoryIndexEntryOrNull(projection.agentId) }, start)
    }

    private suspend fun readPage(head: TimelineHead, range: Span, limit: Int): List<HistoryDisplayRow> =
        withContext(Dispatchers.Default) {
            val page = projection.read(AgentHistoryQuery.IndexPage(head, range, limit)) as AgentHistoryResult.IndexPage
            check(page.head == head) { "Index page returned a different history boundary." }
            val bounds = range.toLongRange()
            check(page.commits.all { it.commitIndex in bounds && it.commit is HistoryIndexEvent }) {
                "Invalid history index row."
            }
            check(page.commits.distinctBy { it.commitIndex }.size <= limit) { "Too many history index groups." }
            page.commits.distinctBy { it.position }.also { rows ->
                for (i in 1 until rows.size) check(rows[i - 1].position < rows[i].position) {
                    "Unordered history index rows."
                }
            }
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

private fun HistoryDisplayRow.toHistoryIndexEntryOrNull(agentId: AgentId): HistoryIndexEntry? {
    val event = commit as? HistoryIndexEvent ?: return null
    val kind = event.toHistoryIndexEntryKind()
    val summary = event.toHistoryIndexSummary()
    val detail = HistoryIndexEntryDetail(
        kind = kind,
        content = event.toHistoryIndexDetail(),
        requestUserInput = event as? StableAskUserEvent,
        titleOverride = event.toHistoryIndexTitleOverride(agentId),
    )
    return HistoryIndexEntry(
        index = commitIndex,
        partIndex = partIndex,
        kind = kind,
        summary = summary,
        detail = detail,
        timestamp = createdAt.takeIf { it != Instant.DISTANT_PAST },
        createdChildAgentId = (event as? IndexEvent.NoSteer.SubagentCreated)?.childAgentId,
        editableUserText = (event as? StableUserMessage)?.editableHistoryText(),
    )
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

private fun HistoryIndexEvent.toHistoryIndexSummary(): String = when (this) {
    is CompactionCut -> "Context compacted"
    is StableUserMessage -> content.toDisplayContent().toSummary()
    is AssistantMessage -> content.toDisplayContent().toSummary()
    is IndexEvent.NoSteer.LegacyDeveloperMessage -> content.toDisplayContent().toSummary()
    is StableAgentMessage -> content.toAgentDisplayContent().toSummary()
    is StableAskUserEvent ->
        arguments.questions.joinToString(separator = " ") { it.question }.toSummary()
    is StableScheduleEvent -> "Schedule #$scheduleId: $description".toSummary()
    is IndexEvent.NoSteer.SubagentCreated -> "Subagent ${subagentIndexIdentity(childAgentId, childName)} created".toSummary()
    is StableSubagentCompletedEvent -> notice.toSummary()
    is StableSubagentAskEvent -> "${childAgentId.value}:${askId.value}".toSummary()
    is IndexEvent.NoSteer.ProgressNote -> message.toSummary()
    is IndexEvent.NoSteer.CompactionRejected -> message.toSummary()
    is IndexEvent.NoSteer.FailureNotice -> message.toSummary()
    is IndexEvent.Steer.TurnAborted -> buildString {
        append(historyTitle())
        historyDetail()?.let {
            append(": ")
            append(it)
        }
    }.toSummary()
}

private fun HistoryIndexEvent.toHistoryIndexDetail(): String = when (this) {
    is CompactionCut.Native, is CompactionCut.Handoff, is CompactionCut.Pruned, is CompactionCut.Repaired -> "Context compacted"
    is CompactionCut.Summary -> summary.takeIf(String::isNotBlank)?.toDetail() ?: "Context compacted"
    is StableUserMessage -> content.toDisplayContent().toDetail()
    is AssistantMessage -> content.toDisplayContent().toDetail()
    is IndexEvent.NoSteer.LegacyDeveloperMessage -> content.toDisplayContent().toDetail()
    is StableAgentMessage -> buildList {
        add("Author: $author")
        add("Recipient: $recipient")
        add("")
        add(content.toAgentDisplayContent().toDetail())
    }.joinToString("\n")
    is StableAskUserEvent -> toRequestUserInputDetail()
    is StableScheduleEvent -> listOfNotNull(
        "Schedule #$scheduleId", description, message?.takeUnless { it == description },
    ).joinToString("\n\n").toDetail()
    is IndexEvent.NoSteer.SubagentCreated -> "Subagent ${subagentIndexIdentity(childAgentId, childName)} created".toDetail()
    is StableSubagentCompletedEvent -> notice
    is StableSubagentAskEvent -> notice
    is IndexEvent.NoSteer.ProgressNote -> message.toDetail()
    is IndexEvent.NoSteer.CompactionRejected -> message.toDetail()
    is IndexEvent.NoSteer.FailureNotice -> message.toDetail()
    is IndexEvent.Steer.TurnAborted -> buildList {
        add(historyTitle())
        historyDetail()?.let {
            add("")
            add(it)
        }
    }.joinToString("\n").toDetail()
}

private fun List<ContentItem>.toDisplayContent(): String = joinToString("") {
    when (it) {
        is ContentItem.InputText -> it.text
        is ContentItem.OutputText -> it.text
        is ContentItem.InputImage -> "[image]"
    }
}

private fun List<AgentMessageInputContent>.toAgentDisplayContent(): String = joinToString("") {
    when (it) {
        is AgentMessageInputContent.InputText -> it.text
        is AgentMessageInputContent.EncryptedContent -> "[encrypted content]"
    }
}

private fun StableAskUserEvent.toRequestUserInputDetail(): String {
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
                when {
                    answer.skipped && answer.answers.isEmpty() && note == null -> {
                        add("Status:")
                        add("Skipped")
                    }
                    question.isSecret -> {
                        add("Answer:")
                        add("[hidden]")
                    }
                    answer.answers.isEmpty() && note == null -> {
                        add("Answer:")
                        add("[empty]")
                    }
                    else -> {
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
