package io.github.stream29.kodex.cli.agent

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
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
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCreatedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSummaryCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTurnAborted
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.TurnAbortReason
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.app.agent.contract.HistoryIndexDependencies
import io.github.stream29.kodex.app.agent.contract.HistoryIndexEntry
import io.github.stream29.kodex.app.agent.contract.HistoryIndexEntryDetail
import io.github.stream29.kodex.app.agent.contract.HistoryIndexEntryKind
import io.github.stream29.kodex.app.agent.contract.HistoryIndexViewModel
import io.github.stream29.kodex.app.agent.contract.HistoryIndexWindow
import io.github.stream29.kodex.app.agent.contract.editableHistoryText
import io.github.stream29.kodex.openai.AgentMessageInputContent
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.StepStatus
import io.github.stream29.kodex.utils.rpcexception.CacheNonceMismatch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.Instant

public actual fun createHistoryIndexViewModel(
    dependencies: HistoryIndexDependencies,
    ownerScope: CoroutineScope,
): HistoryIndexViewModel = HistoryIndexViewModelImpl(dependencies, ownerScope)

internal const val HistoryIndexPageSize = 64
internal const val HistoryIndexPrefetchDistance = 16

internal class HistoryIndexViewModelImpl(
    private val dependencies: HistoryIndexDependencies,
    ownerScope: CoroutineScope,
) : HistoryIndexViewModel {
    private val job = SupervisorJob(ownerScope.coroutineContext[Job])
    private val scope = CoroutineScope(ownerScope.coroutineContext + job)
    private val scanMutex = Mutex()
    private var scannedThrough = -1
    private var oldestScannedFrom = 0
    private val olderScanInProgress = MutableStateFlow(false)
    // Local invalidation guard, never sent as or substituted for a backend cache nonce.
    private val readRevision = MutableStateFlow(0L)
    private val generation: Long? get() = dependencies.head?.value?.revertClock?.value ?: dependencies.cacheNonce?.value
    private val mutableWindow = MutableStateFlow(
        HistoryIndexWindow(generation ?: 0, emptyList()),
    )

    override val window: StateFlow<HistoryIndexWindow> = mutableWindow.asStateFlow()
    override val canRevertAndFork: StateFlow<Boolean> = dependencies.canRevertAndFork
    override val isActive: Boolean get() = job.isActive

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { advanceRevision() }
        }
        val head = dependencies.head
        if (head != null) scope.launch {
            head.collect { sync(it.headIndex, forceInvalidate = false) }
        } else {
            dependencies.cacheNonce?.let { nonce ->
                scope.launch { nonce.collect { sync(dependencies.latestIndex.value, forceInvalidate = true) } }
            }
            scope.launch {
                dependencies.latestIndex.collect { latest -> sync(latest, forceInvalidate = false) }
            }
        }
        if (head == null) scope.launch {
            var externalWriteStart: Int? = null
            dependencies.externalWrite.collect { writing ->
                if (writing) {
                    if (externalWriteStart == null) externalWriteStart = dependencies.latestIndex.value
                } else {
                    externalWriteStart?.let { start ->
                        val end = dependencies.latestIndex.value
                        sync(end, forceInvalidate = end <= start)
                    }
                    externalWriteStart = null
                }
            }
        }
    }

    override fun contains(generation: Long, index: Int): Boolean {
        val current = mutableWindow.value
        return isActive && current.generation == generation && current.revision == readRevision.value &&
            (this.generation?.let { it == generation } != false) &&
            current.indexes.binarySearch(index) >= 0
    }

    override fun onRowVisible(generation: Long, index: Int) {
        val current = mutableWindow.value
        if (oldestScannedFrom > 0 && current.generation == generation) {
            val position = current.indexes.binarySearch(index)
            if (position in 0 until HistoryIndexPrefetchDistance) {
                requestOlder(generation)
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

    override fun close() {
        advanceRevision()
        job.cancel()
    }

    private fun advanceRevision() {
        readRevision.update { it + 1 }
    }

    private suspend fun sync(latest: Int, forceInvalidate: Boolean) {
        scanMutex.withLock {
            val current = mutableWindow.value
            val head = dependencies.head?.value
            val nonce = head?.revertClock?.value ?: generation
            val target = head?.headIndex ?: if (dependencies.cacheNonce != null) dependencies.latestIndex.value else latest
            try {
                when {
                    forceInvalidate || (head == null && target < scannedThrough) ||
                        (nonce != null && nonce != current.generation) -> {
                        advanceRevision()
                        val page = loadLatestPage(target, head?.revertClock)
                        if (nonce != generation) return
                        oldestScannedFrom = page.oldestScannedFrom
                        mutableWindow.value = HistoryIndexWindow(
                            generation = nonce ?: (current.generation + 1),
                            entries = page.entries,
                            revision = readRevision.value,
                        )
                    }
                    target > scannedThrough -> {
                        if (scannedThrough < 0) {
                            val page = loadLatestPage(target, head?.revertClock)
                            if (nonce != generation) return
                            oldestScannedFrom = page.oldestScannedFrom
                            if (page.entries.isNotEmpty()) {
                                mutableWindow.value = current.copy(entries = page.entries)
                            }
                        } else {
                            val appended = loadAppendedEntries(scannedThrough + 1, target, head?.revertClock)
                            if (nonce != generation) return
                            if (appended.isNotEmpty()) {
                                val latestWindow = mutableWindow.value
                                mutableWindow.value = latestWindow.copy(entries = latestWindow.entries + appended)
                            }
                        }
                    }
                }
                if (head == null || nonce != current.generation || target >= scannedThrough) scannedThrough = target
            } catch (_: RevertClockMismatchException) {
                // The next Head carries the new clock and index together.
            } catch (failure: CacheNonceMismatch) {
                if (dependencies.cacheNonce == null) throw failure
                // Wait for subscribed nonce metadata; do not replay the stale query.
            }
        }
    }

    private fun requestOlder(generation: Long) {
        if (!isActive || oldestScannedFrom <= 0) return
        if (!olderScanInProgress.compareAndSet(expect = false, update = true)) return
        scope.launch {
            try {
                loadOlder(generation)
            } finally {
                olderScanInProgress.value = false
            }
        }
    }

    private suspend fun loadOlder(expectedGeneration: Long) {
        scanMutex.withLock {
            val current = mutableWindow.value
            val nonce = generation
            val upperExclusive = oldestScannedFrom
            if (
                !isActive ||
                upperExclusive <= 0 ||
                current.generation != expectedGeneration ||
                current.revision != readRevision.value ||
                (nonce != null && nonce != current.generation)
            ) {
                return
            }
            try {
                val page = loadLatestPage(upperExclusive - 1, dependencies.head?.value?.revertClock)
                if (
                    !isActive ||
                    nonce != generation ||
                    mutableWindow.value.generation != current.generation ||
                    mutableWindow.value.revision != current.revision
                ) {
                    return
                }
                oldestScannedFrom = page.oldestScannedFrom
                if (page.entries.isNotEmpty()) {
                    val latestWindow = mutableWindow.value
                    mutableWindow.value = latestWindow.copy(
                        entries = page.entries + latestWindow.entries,
                    )
                }
            } catch (_: RevertClockMismatchException) {
                // Superseded by a newer Head.
            } catch (failure: CacheNonceMismatch) {
                if (dependencies.cacheNonce == null) throw failure
            }
        }
    }

    private data class LoadedIndexPage(
        val entries: List<HistoryIndexEntry>,
        val oldestScannedFrom: Int,
    )

    private suspend fun loadLatestPage(toInclusive: Int, clock: RevertClock?): LoadedIndexPage =
        withContext(Dispatchers.Default) {
            if (toInclusive < 0) {
                LoadedIndexPage(emptyList(), 0)
            } else {
                val commits = dependencies.storage.getLastCommitsIn(
                    range = 0..toInclusive,
                    types = AgentCommitType.IndexTypes,
                    limit = HistoryIndexPageSize + 1,
                    expectedRevertClock = clock,
                )
                val indexes = commits.map { it.index }.distinct()
                val oldestFrom = if (indexes.size <= HistoryIndexPageSize) 0 else indexes[1]
                val entries = commits.asSequence().filter { it.index >= oldestFrom }.mapNotNull { it.toHistoryIndexEntryOrNull() }.toList()
                LoadedIndexPage(entries, oldestFrom)
            }
        }

    private suspend fun loadAppendedEntries(
        fromInclusive: Int, toInclusive: Int, clock: RevertClock?,
    ): List<HistoryIndexEntry> =
        withContext(Dispatchers.Default) {
            if (toInclusive < fromInclusive || toInclusive < 0) {
                emptyList()
            } else {
                dependencies.storage.getLastCommitsIn(
                    range = fromInclusive.coerceAtLeast(0)..toInclusive,
                    types = AgentCommitType.IndexTypes,
                    expectedRevertClock = clock,
                ).mapNotNull { it.toHistoryIndexEntryOrNull() }
            }
        }
}

private fun IndexedAgentCommit.toHistoryIndexEntryOrNull(): HistoryIndexEntry? {
    val event = commit as? IndexCommit ?: return null
    val kind = event.toHistoryIndexEntryKind()
    val summary = event.toHistoryIndexSummary()
    val detail = HistoryIndexEntryDetail(
        kind = kind,
        content = event.toHistoryIndexDetail(),
        requestUserInput = event as? StableAskUserEvent,
        plan = event as? PlanCommit,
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
    is StableUserMessage,
    is StableScheduleEvent,
        -> HistoryIndexEntryKind.UserMessage
    is StableAssistantMessage -> when (phase) {
        MessagePhase.Commentary -> HistoryIndexEntryKind.AssistantCommentary
        MessagePhase.FinalAnswer, null -> HistoryIndexEntryKind.AssistantFinal
    }
    is StableDeveloperMessage -> HistoryIndexEntryKind.DeveloperMessage
    is StableAgentMessage, is StableSubagentCreatedEvent, is StableSubagentCompletedEvent -> HistoryIndexEntryKind.AgentMessage
    is StableAskUserEvent -> HistoryIndexEntryKind.RequestUserInput
    is PlanCommit -> HistoryIndexEntryKind.PlanUpdate
    is StableTurnAborted -> HistoryIndexEntryKind.TurnAborted
}

private fun IndexCommit.toHistoryIndexSummary(): String = when (this) {
    is CompactionCheckpoint -> "Context compacted"
    is StableUserMessage -> content.toDisplayContent().toSummary()
    is StableAssistantMessage -> content.toDisplayContent().toSummary()
    is StableDeveloperMessage -> content.toDisplayContent().toSummary()
    is StableAgentMessage -> content.toAgentDisplayContent().toSummary()
    is StableAskUserEvent ->
        arguments.questions.joinToString(separator = " ") { it.question }.toSummary()
    is StableScheduleEvent -> "schedule #$scheduleId: $description".toSummary()
    is StableSubagentCreatedEvent -> if (childName.isEmpty()) notice.toSummary() else "$childName (spawned)".toSummary()
    is StableSubagentCompletedEvent -> notice.toSummary()
    is PlanCommit -> {
        val selected = arguments.plan.lastOrNull { it.status != StepStatus.Pending } ?: arguments.plan.firstOrNull()
        selected?.step.orEmpty().toSummary()
    }
    is StableTurnAborted -> buildString {
        append(turnAbortTitle())
        message?.takeIf(String::isNotBlank)?.let {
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
    is StableSubagentCreatedEvent -> notice.toDetail()
    is StableSubagentCompletedEvent -> notice.toDetail()
    is PlanCommit -> toPlanDetail()
    is StableTurnAborted -> buildList {
        add(turnAbortTitle())
        message?.takeIf(String::isNotBlank)?.let {
            add("")
            add(it)
        }
    }.joinToString("\n").toDetail()
}

private fun StableTurnAborted.turnAbortTitle(): String = when (reason) {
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
