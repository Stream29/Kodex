package io.github.stream29.kodex.cli.agent

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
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
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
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
import io.github.stream29.kodex.app.agent.contract.HistoryIndexLoadFailure
import io.github.stream29.kodex.app.agent.contract.HistoryIndexViewModel
import io.github.stream29.kodex.app.agent.contract.HistoryIndexWindow
import io.github.stream29.kodex.app.agent.contract.editableHistoryText
import io.github.stream29.kodex.openai.AgentMessageInputContent
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.StepStatus
import io.github.stream29.kodex.utils.rpcexception.CacheNonceMismatch
import io.github.stream29.kodex.utils.coroutines.observeReadRecovery
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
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

@OptIn(ExperimentalCoroutinesApi::class)
internal class HistoryIndexViewModelImpl(
    private val dependencies: HistoryIndexDependencies,
    ownerScope: CoroutineScope,
) : HistoryIndexViewModel {
    private val job = SupervisorJob(ownerScope.coroutineContext[Job])
    private val scope = CoroutineScope(ownerScope.coroutineContext + job)
    private val scanMutex = Mutex()
    private var scannedThrough = -1
    private var oldestScannedFrom = 0
    private var pendingSyncForceInvalidate = false
    private var failedOlderLoad = false
    private var lastSyncedNonce: Long? = null
    private val olderScanDemand = MutableStateFlow<OlderPageDemand?>(null)
    // Local invalidation guard, never sent as or substituted for a backend cache nonce.
    private val readRevision = MutableStateFlow(0L)
    private val generation: Long? get() = dependencies.head?.value?.revertClock?.value ?: dependencies.cacheNonce?.value
    private val mutableWindow = MutableStateFlow(
        HistoryIndexWindow(generation ?: 0, emptyList()),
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
                retry(failed)
            }
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { advanceRevision() }
        }
        val head = dependencies.head
        val pendingExternalSync = MutableStateFlow(0L)
        if (head == null) scope.launch {
            var externalWriteStart: Int? = null
            dependencies.externalWrite.collect { writing ->
                if (writing) {
                    if (externalWriteStart == null) externalWriteStart = dependencies.latestIndex.value
                } else {
                    externalWriteStart?.let { start ->
                        val end = dependencies.latestIndex.value
                        if (end <= start) {
                            scanMutex.withLock { pendingSyncForceInvalidate = true }
                        }
                        pendingExternalSync.update { it + 1 }
                    }
                    externalWriteStart = null
                }
            }
        }
        scope.launch {
            hasConsumers.collectLatest { active ->
                if (!active) return@collectLatest
                coroutineScope {
                    if (head != null) {
                        launch {
                            head.collect { sync(it.headIndex, forceInvalidate = false) }
                        }
                    } else {
                        dependencies.cacheNonce?.let { nonce ->
                            launch {
                                nonce.collect { value ->
                                    val changed = lastSyncedNonce != value
                                    sync(dependencies.latestIndex.value, forceInvalidate = changed)
                                    if (nonce.value == value) lastSyncedNonce = value
                                }
                            }
                        }
                        launch {
                            dependencies.latestIndex.collect { latest -> sync(latest, forceInvalidate = false) }
                        }
                        launch {
                            pendingExternalSync.collect {
                                val force = scanMutex.withLock { pendingSyncForceInvalidate }
                                if (force) sync(dependencies.latestIndex.value, forceInvalidate = true)
                            }
                        }
                    }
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
                requestOlder(current)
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
        if (!isActive) return
        val expected = loadFailure.value
        scope.launch { retry(expected) }
    }

    private suspend fun retry(expected: HistoryIndexLoadFailure?) {
        val olderDemand = scanMutex.withLock {
            val failure = mutableLoadFailure.value
            if (failure !== expected) return
            val current = mutableWindow.value
            if (failedOlderLoad && failure?.isOlderPage == true &&
                oldestScannedFrom > 0 && current.indexes.isNotEmpty()
            ) {
                OlderPageDemand(current)
            } else {
                null
            }
        }
        if (olderDemand != null) {
            loadOlder(olderDemand)
        } else {
            val target = dependencies.head?.value?.headIndex ?: dependencies.latestIndex.value
            sync(target, forceInvalidate = scanMutex.withLock { pendingSyncForceInvalidate })
        }
    }

    override fun close() {
        advanceRevision()
        job.cancel()
    }

    private fun advanceRevision() {
        readRevision.update { it + 1 }
    }

    private fun setLoadFailure(value: HistoryIndexLoadFailure?) {
        mutableLoadFailure.value = value
        recoveryLoadFailure.value = value
    }

    private suspend fun sync(latest: Int, forceInvalidate: Boolean) {
        scanMutex.withLock {
            val current = mutableWindow.value
            val head = dependencies.head?.value
            val nonce = head?.revertClock?.value ?: generation
            val target = head?.headIndex ?: if (dependencies.cacheNonce != null) dependencies.latestIndex.value else latest
            val destructive = forceInvalidate || pendingSyncForceInvalidate || (head == null && target < scannedThrough) ||
                (nonce != null && nonce != current.generation)
            try {
                var nextWindow = current
                when {
                    destructive -> {
                        advanceRevision()
                        val page = loadLatestPage(target, head?.revertClock)
                        if (nonce != generation) return
                        oldestScannedFrom = page.oldestScannedFrom
                        failedOlderLoad = false
                        nextWindow = HistoryIndexWindow(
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
                            failedOlderLoad = false
                            if (page.entries.isNotEmpty()) {
                                nextWindow = current.copy(entries = page.entries)
                            }
                        } else {
                            val appended = loadAppendedEntries(scannedThrough + 1, target, head?.revertClock)
                            if (nonce != generation) return
                            if (appended.isNotEmpty()) {
                                nextWindow = current.copy(entries = current.entries + appended)
                            }
                        }
                    }
                }
                if (head == null || nonce != current.generation || target >= scannedThrough) scannedThrough = target
                pendingSyncForceInvalidate = false
                if (destructive || mutableLoadFailure.value?.isOlderPage != true) {
                    setLoadFailure(null)
                }
                // Window collectors can resume inline and immediately inspect the scan failure.
                if (nextWindow !== current) mutableWindow.value = nextWindow
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: RevertClockMismatchException) {
                if (dependencies.head == null) {
                    pendingSyncForceInvalidate = pendingSyncForceInvalidate || destructive
                    setLoadFailure(HistoryIndexLoadFailure(
                        message = formatIndexReadFailure(failure),
                        cause = failure,
                        isOlderPage = false,
                    ))
                }
                // Otherwise the next Head carries the new clock and index together.
            } catch (failure: CacheNonceMismatch) {
                if (dependencies.cacheNonce == null) {
                    pendingSyncForceInvalidate = pendingSyncForceInvalidate || destructive
                    setLoadFailure(HistoryIndexLoadFailure(
                        message = formatIndexReadFailure(failure),
                        cause = failure,
                        isOlderPage = false,
                    ))
                }
                // Otherwise wait for subscribed nonce metadata; do not replay the stale query.
            } catch (failure: Throwable) {
                pendingSyncForceInvalidate = pendingSyncForceInvalidate || destructive
                setLoadFailure(HistoryIndexLoadFailure(
                    message = formatIndexReadFailure(failure),
                    cause = failure,
                    isOlderPage = false,
                ))
            }
        }
    }

    private fun requestOlder(window: HistoryIndexWindow) {
        if (!isActive || oldestScannedFrom <= 0 || failedOlderLoad) return
        val demand = OlderPageDemand(window)
        while (true) {
            val pending = olderScanDemand.value
            val current = mutableWindow.value
            if (!demand.matches(current) || pending?.matches(current) == true) return
            if (olderScanDemand.compareAndSet(pending, demand)) break
        }
        // A newly published older boundary can admit its own request before this scan returns.
        scope.launch { loadOlder(demand) }.invokeOnCompletion {
            olderScanDemand.compareAndSet(demand, null)
        }
    }

    private suspend fun loadOlder(demand: OlderPageDemand) {
        scanMutex.withLock {
            val current = mutableWindow.value
            val nonce = generation
            val upperExclusive = oldestScannedFrom
            if (
                !isActive ||
                upperExclusive <= 0 ||
                !demand.matches(current) ||
                current.revision != readRevision.value ||
                (nonce != null && nonce != current.generation)
            ) {
                return
            }
            fun isCurrentOlderRead(): Boolean =
                isActive &&
                    nonce == generation &&
                    mutableWindow.value.generation == current.generation &&
                    mutableWindow.value.revision == current.revision
            try {
                val page = loadLatestPage(upperExclusive - 1, dependencies.head?.value?.revertClock)
                if (!isCurrentOlderRead()) return
                oldestScannedFrom = page.oldestScannedFrom
                failedOlderLoad = false
                if (mutableLoadFailure.value?.isOlderPage == true) setLoadFailure(null)
                if (page.entries.isNotEmpty()) {
                    val latestWindow = mutableWindow.value
                    mutableWindow.value = latestWindow.copy(
                        entries = page.entries + latestWindow.entries,
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: RevertClockMismatchException) {
                if (dependencies.head == null && isCurrentOlderRead()) {
                    failedOlderLoad = true
                    setLoadFailure(HistoryIndexLoadFailure(
                        message = formatIndexReadFailure(failure),
                        cause = failure,
                        isOlderPage = true,
                    ))
                }
                // Otherwise superseded by a newer Head.
            } catch (failure: CacheNonceMismatch) {
                if (dependencies.cacheNonce == null && isCurrentOlderRead()) {
                    failedOlderLoad = true
                    setLoadFailure(HistoryIndexLoadFailure(
                        message = formatIndexReadFailure(failure),
                        cause = failure,
                        isOlderPage = true,
                    ))
                }
            } catch (failure: Throwable) {
                if (isCurrentOlderRead()) {
                    failedOlderLoad = true
                    setLoadFailure(HistoryIndexLoadFailure(
                        message = formatIndexReadFailure(failure),
                        cause = failure,
                        isOlderPage = true,
                    ))
                }
            }
        }
    }

    private class OlderPageDemand(window: HistoryIndexWindow) {
        private val generation = window.generation
        private val revision = window.revision
        private val oldestIndex = window.indexes.first()

        fun matches(window: HistoryIndexWindow): Boolean =
            window.generation == generation && window.revision == revision && window.indexes.firstOrNull() == oldestIndex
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

private fun IndexedAgentCommit.toHistoryIndexEntryOrNull(): HistoryIndexEntry? {
    val event = commit as? IndexCommit ?: return null
    if (event is StableAssistantMessage && event.phase != MessagePhase.Commentary &&
        event.content.isEmpty() && event.alertKind == null
    ) return null
    val kind = event.toHistoryIndexEntryKind()
    val summary = event.toHistoryIndexSummary()
    val detail = HistoryIndexEntryDetail(
        kind = kind,
        content = event.toHistoryIndexDetail(),
        requestUserInput = event as? StableAskUserEvent,
        plan = event as? PlanCommit,
        titleOverride = event.toHistoryIndexTitleOverride(),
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
    is StableAskUserEvent -> HistoryIndexEntryKind.RequestUserInput
    is PlanCommit -> HistoryIndexEntryKind.PlanUpdate
    is StableTurnAborted -> HistoryIndexEntryKind.TurnAborted
    is StableError -> HistoryIndexEntryKind.TurnAborted
}

private fun IndexCommit.toHistoryIndexTitleOverride(): String? = when (this) {
    is StableSubagentCreatedEvent -> "Subagent created"
    is StableSubagentCompletedEvent -> if (outcome == AgentCompletionOutcome.Failure) "Subagent failed" else "Subagent completed"
    is StableError -> "Turn failed"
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
    is StableError -> message.toSummary()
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
    is StableError -> message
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
