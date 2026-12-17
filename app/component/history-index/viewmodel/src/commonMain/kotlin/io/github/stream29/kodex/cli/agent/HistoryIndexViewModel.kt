package io.github.stream29.kodex.cli.agent

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentLifecycleCommit
import io.github.stream29.kodex.app.history.contract.item.historyTitle
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionCheckpoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.PlanCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableDeveloperMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentAskEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentCompleted
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentReopened
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCreatedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSummaryCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTurnAborted
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.TurnAbortReason
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryQuery
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryResult
import io.github.stream29.kodex.agentstorage.contract.HistoryPaging
import io.github.stream29.kodex.agentstorage.contract.Span
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.isSilentTurnSeal
import io.github.stream29.kodex.app.agent.contract.HistoryIndexDependencies
import io.github.stream29.kodex.app.agent.contract.HistoryIndexEntry
import io.github.stream29.kodex.app.agent.contract.HistoryIndexEntryDetail
import io.github.stream29.kodex.app.agent.contract.HistoryIndexEntryKind
import io.github.stream29.kodex.app.agent.contract.HistoryIndexLoadFailure
import io.github.stream29.kodex.app.agent.contract.HistoryIndexViewModel
import io.github.stream29.kodex.app.agent.contract.HistoryIndexWindow
import io.github.stream29.kodex.app.agent.contract.editableHistoryText
import io.github.stream29.kodex.openai.AgentMessageInputContent
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.StepStatus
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
    private var scannedThrough = -1
    private var oldestScannedFrom = 0
    private var failedHead: TimelineHead? = null
    private val olderScanDemand = MutableStateFlow<OlderPageDemand?>(null)
    private val retryDemand = MutableStateFlow<HistoryIndexLoadFailure?>(null)
    private val generation: Long get() = projection.currentHead().revertClock.value
    private val mutableWindow = MutableStateFlow(
        HistoryIndexWindow(generation, emptyList()),
    )
    private val mutableLoadFailure = MutableStateFlow<HistoryIndexLoadFailure?>(null)
    // Separate internal signal so observeReadRecovery does not count as an active UI consumer.
    private val recoveryLoadFailure = MutableStateFlow<HistoryIndexLoadFailure?>(null)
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
        scope.launch {
            observeReadRecovery(
                recoveryLoadFailure, dependencies.recoverySignal, dependencies.coreReady,
                { it.cause?.let(dependencies.isRetryableFailure) == true },
            ) { failed ->
                hasConsumers.first { it }
                if (loadFailure.value === failed) retryDemand.value = failed
            }
        }
        scope.launch {
            // Only a replacement or the last consumer leaving cancels an in-flight page.
            // Same-generation appends conflate behind it, so a busy agent cannot starve publication.
            projection.head.map { it.revertClock }.distinctUntilChanged().collectLatest { clock ->
                val previous = window.value
                if (previous.generation != clock.value) {
                    scannedThrough = -1
                    oldestScannedFrom = 0
                    failedHead = null
                    olderScanDemand.value = null
                    retryDemand.value = null
                    setLoadFailure(null)
                    mutableWindow.value = HistoryIndexWindow(clock.value, emptyList(), previous.revision + 1)
                }
                hasConsumers.collectLatest observe@{ active ->
                    if (!active) return@observe
                    combine(projection.head, olderScanDemand, retryDemand) { _, _, _ -> Unit }.collect {
                        val head = projection.currentHead()
                        if (head.revertClock == clock) sync(head)
                    }
                }
            }
        }
    }

    override fun contains(generation: Long, index: Int): Boolean {
        val current = mutableWindow.value
        return isActive && current.generation == generation && this.generation == generation &&
            current.indexes.binarySearch(index) >= 0
    }

    override fun onRowVisible(generation: Long, index: Int) {
        val current = mutableWindow.value
        if (oldestScannedFrom > 0 && current.generation == generation && loadFailure.value == null) {
            val position = current.indexes.binarySearch(index)
            if (position in 0 until HistoryIndexPrefetchDistance) {
                olderScanDemand.value = OlderPageDemand(current.generation, current.indexes.first())
            }
        }
    }

    override fun checkOut(generation: Long, index: Int): Boolean {
        if (!contains(generation, index)) return false
        dependencies.requestScrollToStorageIndex(index)
        return true
    }

    override fun checkOut(generation: Long, index: Int, ordinal: Int): Boolean {
        if (!contains(generation, index) || mutableWindow.value.entryAtOrNull(index, ordinal) == null) return false
        dependencies.requestScrollToStorageRow(index, ordinal)
        return true
    }

    override fun retry() {
        if (isActive) retryDemand.value = loadFailure.value
    }

    override fun close() {
        job.cancel()
    }

    private fun setLoadFailure(value: HistoryIndexLoadFailure?) {
        mutableLoadFailure.value = value
        recoveryLoadFailure.value = value
    }

    private data class OlderPageDemand(val generation: Long, val oldestIndex: Int)

    private suspend fun sync(head: TimelineHead) {
        val failure = loadFailure.value
        val retry = failure != null && retryDemand.value === failure
        val older = olderScanDemand.value
        var readingOlder = false
        try {
            if (head.headIndex > scannedThrough && (retry || failedHead != head)) {
                val current = window.value
                val page = if (scannedThrough < 0) {
                    loadLatestPage(head, head.headIndex)
                } else {
                    val commits = readPage(head, Span(scannedThrough + 1, head.headIndex), null)
                    LoadedIndexPage(commits.mapNotNull { it.toHistoryIndexEntryOrNull(projection.agentId) }, oldestScannedFrom)
                }
                if (generation != current.generation) return
                scannedThrough = head.headIndex
                oldestScannedFrom = page.oldestScannedFrom
                failedHead = null
                if (failure?.isOlderPage != true) setLoadFailure(null)
                if (page.entries.isNotEmpty()) mutableWindow.value = current.copy(entries = current.entries + page.entries)
            }
            val current = window.value
            if (older == null || older.generation != generation || current.indexes.firstOrNull() != older.oldestIndex ||
                oldestScannedFrom <= 0 || (loadFailure.value != null && !retry)
            ) return
            readingOlder = true
            val page = loadLatestPage(head, oldestScannedFrom - 1)
            if (generation != current.generation) return
            oldestScannedFrom = page.oldestScannedFrom
            olderScanDemand.compareAndSet(older, null)
            setLoadFailure(null)
            if (page.entries.isNotEmpty()) mutableWindow.value = current.copy(entries = page.entries + current.entries)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (cause: Throwable) {
            if (cause is Error) throw cause
            currentCoroutineContext().ensureActive()
            if (head.revertClock.value != generation) return
            if (!readingOlder) failedHead = head
            setLoadFailure(HistoryIndexLoadFailure(formatIndexReadFailure(cause), cause, readingOlder))
        } finally {
            if (retry) retryDemand.compareAndSet(failure, null)
        }
    }

    private data class LoadedIndexPage(
        val entries: List<HistoryIndexEntry>,
        val oldestScannedFrom: Int,
    )

    private suspend fun loadLatestPage(head: TimelineHead, toInclusive: Int): LoadedIndexPage {
        var last = toInclusive
        while (true) {
            val commits = readPage(head, Span(0, last), HistoryIndexPageSize + 1)
            val indexes = commits.map { it.index }.distinct()
            val oldest = if (indexes.size <= HistoryIndexPageSize) 0 else indexes[1]
            val entries = commits.asSequence().dropWhile { it.index < oldest }
                .mapNotNull { it.toHistoryIndexEntryOrNull(projection.agentId) }.toList()
            if (entries.isNotEmpty() || oldest == 0) return LoadedIndexPage(entries, oldest)
            // No visible row can trigger prefetch when a whole page consists of silent seals.
            last = oldest - 1
        }
    }

    private suspend fun readPage(head: TimelineHead, range: Span, limit: Int?): List<IndexedAgentCommit> =
        withContext(Dispatchers.Default) {
            val page = projection.read(AgentHistoryQuery.IndexPage(head, range, limit)) as AgentHistoryResult.IndexPage
            check(page.head == head) { "Index page returned a different history boundary." }
            page.commits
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

private fun IndexedAgentCommit.toHistoryIndexEntryOrNull(agentId: AgentId): HistoryIndexEntry? {
    val event = commit as? IndexCommit ?: return null
    if (event is StableAssistantMessage && event.isSilentTurnSeal()) return null
    val kind = event.toHistoryIndexEntryKind()
    val summary = event.toHistoryIndexSummary()
    val detail = HistoryIndexEntryDetail(
        kind = kind,
        content = event.toHistoryIndexDetail(),
        requestUserInput = event as? StableAskUserEvent,
        plan = event as? PlanCommit,
        titleOverride = event.toHistoryIndexTitleOverride(agentId),
    )
    return HistoryIndexEntry(
        index = index,
        ordinal = ordinal,
        kind = kind,
        summary = summary,
        detail = detail,
        timestamp = createdAt.takeIf { it != Instant.DISTANT_PAST },
        createdChildAgentId = (event as? StableSubagentCreatedEvent)?.childAgentId,
        editableUserText = (event as? StableUserMessage)?.editableHistoryText(),
    )
}

private fun IndexCommit.toHistoryIndexEntryKind(): HistoryIndexEntryKind = when (this) {
    is CompactionCheckpoint -> HistoryIndexEntryKind.CompactionPoint
    is StableUserMessage -> HistoryIndexEntryKind.UserMessage
    is StableScheduleEvent -> HistoryIndexEntryKind.ScheduleEvent
    is StableAssistantMessage -> when (phase) {
        MessagePhase.Commentary -> HistoryIndexEntryKind.AssistantCommentary
        MessagePhase.FinalAnswer, null -> HistoryIndexEntryKind.AssistantFinal
    }
    is StableDeveloperMessage -> HistoryIndexEntryKind.DeveloperMessage
    is StableAgentMessage, is StableSubagentCreatedEvent, is StableSubagentCompletedEvent -> HistoryIndexEntryKind.AgentMessage
    is StableAskUserEvent, is StableSubagentAskEvent -> HistoryIndexEntryKind.RequestUserInput
    is PlanCommit -> HistoryIndexEntryKind.PlanUpdate
    is StableTurnAborted -> HistoryIndexEntryKind.TurnAborted
    is StableError -> HistoryIndexEntryKind.TurnAborted
    is StableAgentCompleted -> if (outcome == AgentCompletionOutcome.Failure) {
        HistoryIndexEntryKind.TurnAborted
    } else HistoryIndexEntryKind.AgentMessage
    is StableAgentReopened -> HistoryIndexEntryKind.AgentMessage
}

private fun IndexCommit.toHistoryIndexTitleOverride(agentId: AgentId): String? = when (this) {
    is StableSubagentCreatedEvent -> "Subagent created"
    is StableSubagentCompletedEvent -> if (outcome == AgentCompletionOutcome.Failure) "Subagent failed" else "Subagent completed"
    is StableSubagentAskEvent -> "Ask ${childAgentId.value}:${askId.value} · from subagent"
    is StableAskUserEvent -> "Ask ${agentId.value}:${askId.value} · answered"
    is StableError -> "Turn failed"
    is AgentLifecycleCommit -> historyTitle
    is StableUserMessage -> if (authorAgentId != null || authorName != null) {
        "Subagent ${subagentIndexIdentity(authorAgentId, authorName)}"
    } else null
    is StableTurnAborted -> turnAbortTitle()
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

private fun IndexCommit.toHistoryIndexSummary(): String = when (this) {
    is CompactionCheckpoint -> "Context compacted"
    is StableUserMessage -> content.toDisplayContent().toSummary()
    is StableAssistantMessage -> content.toDisplayContent().toSummary()
    is StableDeveloperMessage -> content.toDisplayContent().toSummary()
    is StableAgentMessage -> content.toAgentDisplayContent().toSummary()
    is StableAskUserEvent ->
        arguments.questions.joinToString(separator = " ") { it.question }.toSummary()
    is StableScheduleEvent -> "Schedule #$scheduleId: $description".toSummary()
    is StableSubagentCreatedEvent -> "Subagent ${subagentIndexIdentity(childAgentId, childName)} created".toSummary()
    is StableSubagentCompletedEvent -> notice.toSummary()
    is StableSubagentAskEvent -> "${childAgentId.value}:${askId.value}".toSummary()
    is StableError -> message.toSummary()
    is StableAgentCompleted -> (reason ?: historyTitle).toSummary()
    is StableAgentReopened -> historyTitle
    is PlanCommit -> {
        val selected = arguments.plan.lastOrNull { it.status != StepStatus.Pending } ?: arguments.plan.firstOrNull()
        selected?.step.orEmpty().toSummary()
    }
    is StableTurnAborted -> buildString {
        append(turnAbortTitle())
        turnAbortDetail()?.let {
            append(": ")
            append(it)
        }
    }.toSummary()
}

private fun IndexCommit.toHistoryIndexDetail(): String = when (this) {
    is StableContextCompaction -> "Context compacted"
    is StableSummaryCompaction -> summary.takeIf(String::isNotBlank)?.toDetail() ?: "Context compacted"
    is StableUserMessage -> content.toDisplayContent().toDetail()
    is StableAssistantMessage -> content.toDisplayContent().toDetail()
    is StableDeveloperMessage -> content.toDisplayContent().toDetail()
    is StableAgentMessage -> buildList {
        add("Author: $author")
        add("Recipient: $recipient")
        add("")
        add(content.toAgentDisplayContent().toDetail())
    }.joinToString("\n")
    is StableAskUserEvent -> toRequestUserInputDetail()
    is StableScheduleEvent -> "Schedule #$scheduleId\n\n$description".toDetail()
    is StableSubagentCreatedEvent -> "Subagent ${subagentIndexIdentity(childAgentId, childName)} created".toDetail()
    is StableSubagentCompletedEvent -> notice
    is StableSubagentAskEvent -> notice
    is StableError -> message
    is StableAgentCompleted -> reason ?: historyTitle
    is StableAgentReopened -> historyTitle
    is PlanCommit -> toPlanDetail()
    is StableTurnAborted -> buildList {
        add(turnAbortTitle())
        turnAbortDetail()?.let {
            add("")
            add(it)
        }
    }.joinToString("\n").toDetail()
}

private fun StableTurnAborted.isIndexCancellation(): Boolean =
    reason == TurnAbortReason.Cancelled ||
        message?.trim()?.trimEnd('.')?.equals("Job was cancelled", ignoreCase = true) == true

private fun StableTurnAborted.turnAbortDetail(): String? = message?.takeIf { value ->
    value.isNotBlank() && (!isIndexCancellation() ||
        !value.trim().trimEnd('.').equals("ACP turn cancelled", ignoreCase = true) &&
        !value.trim().trimEnd('.').equals("Job was cancelled", ignoreCase = true) &&
        !value.trim().trimEnd('.').equals("Turn cancelled", ignoreCase = true))
}

private fun StableTurnAborted.turnAbortTitle(): String = if (isIndexCancellation()) "Turn cancelled" else when (reason) {
    TurnAbortReason.Cancelled -> "Turn cancelled"
    TurnAbortReason.Interrupted -> "Turn interrupted"
    TurnAbortReason.Failed -> "Turn failed"
    TurnAbortReason.NonMessageStop -> rawStopReason?.takeIf(String::isNotBlank)
        ?.let { "Turn stopped ($it)" }
        ?: "Turn stopped"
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
                add("")
                add("Answer:")
                if (question.isSecret) add("[hidden]")
                else answer.answers.ifEmpty { listOf("[empty]") }.forEach { add(it.ifBlank { "[empty]" }) }
            }
        }.joinToString("\n")
    }
    return questions.joinToString("\n\n").toDetail()
}

private fun PlanCommit.toPlanDetail(): String = buildList {
    arguments.explanation?.takeIf { it.isNotBlank() }?.let(::add)
    if (arguments.plan.isNotEmpty()) {
        if (isNotEmpty()) add("")
        arguments.plan.forEach {
            val marker = when (it.status) {
                StepStatus.Pending -> "[ ]"
                StepStatus.InProgress -> "[>]"
                StepStatus.Completed -> "[x]"
            }
            add("$marker ${it.step.ifBlank { "[empty]" }}")
        }
    }
}.joinToString("\n").toDetail()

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
