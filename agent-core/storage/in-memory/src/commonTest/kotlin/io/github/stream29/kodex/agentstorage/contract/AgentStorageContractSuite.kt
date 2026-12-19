package io.github.stream29.kodex.agentstorage.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableResume
import de.infix.testBalloon.framework.core.TestFixture
import de.infix.testBalloon.framework.core.TestSuiteScope
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.toFailedCommitOrNull
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserAnswer
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserCancellation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserCancellationReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSource
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuationInvalid
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.TurnAbortReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.position
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableMessageCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableRetry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCreatedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSummaryCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableWebSearchCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.WorkCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.contract.ext.activeMessageWindowAt
import io.github.stream29.kodex.agentstorage.contract.ext.appendCompaction
import io.github.stream29.kodex.agentstorage.contract.ext.buildCompactionRetainedItems
import io.github.stream29.kodex.agentstorage.contract.ext.latestActiveContinuation
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.PlanItemArg
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.StepStatus
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolArguments
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import io.github.stream29.kodex.utils.testmodeldsl.stateMachineSuite
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * Isolated, initially empty storage timeline for one contract test or state-machine replay.
 *
 * [openHandle] opens an independent handle targeting the same durable timeline so concurrent
 * frontier CAS contracts contend across handles rather than one in-process reference.
 */
internal interface StorageContractFixture {
    val primary: MutableObservableKodexAgentStorage
    suspend fun openHandle(): MutableObservableKodexAgentStorage
    suspend fun close() {}
}

private val ContractSeeds: List<Long> = listOf(
    0L, 1L, -1L, 42L, 101L, 31337L, 20261211L, 0x5eedL,
    7001L, 8002L, 9003L, 10004L, 11005L, 12006L, 13007L, 14008L,
)

private val ContractCwd = AgentCwd("storage-contract-env", "/repo")
private val ContractQuestions = RequestUserInputArgs(
    listOf(RequestUserInputQuestion(id = "q1", header = "Confirm", question = "Proceed?")),
)

private fun contractSettings(model: String = "contract-model", windowNumber: Long = 0L): KodexAgentSettings =
    KodexAgentSettings(
        cwd = ContractCwd,
        runner = AgentRunnerSettings.Responses(
            AgentProviderConfig.Responses(
                providerId = "contract-provider",
                model = OpenAiModelId(model),
            ),
        ),
        windowNumber = windowNumber,
        firstWindowId = "w0",
        windowId = "w$windowNumber",
    )

private fun contractTs(step: Long): Instant = Instant.fromEpochSeconds(1_700_000_000L + step)
private val RevertCancelledPlaceholderInstant: Instant = Instant.fromEpochSeconds(0L)
private fun normalizeRevertTimestamp(ts: Instant): Instant =
    if (ts.epochSeconds in 1_700_000_000L..1_700_100_000L) ts else RevertCancelledPlaceholderInstant

private fun AskUserEntry.normalizeRevertTimestamps(): AskUserEntry =
    cancelled?.let { c ->
        val normalized = normalizeRevertTimestamp(c.cancelledAt)
        if (normalized == c.cancelledAt) this else copy(cancelled = c.copy(cancelledAt = normalized))
    } ?: this

private fun IndexedAgentCommit.normalizeRevertTimestamps(): IndexedAgentCommit {
    val normalizedCommit = when (val c = commit) {
        is AskUserSnapshot -> AskUserSnapshot(c.entries.map { it.normalizeRevertTimestamps() })
        else -> c
    }
    return copy(commit = normalizedCommit, createdAt = normalizeRevertTimestamp(createdAt))
}

private fun ActionOutcome.normalizeRevertTimestamps(): ActionOutcome = when (this) {
    is ActionOutcome.AskResult -> copy(entry = entry?.normalizeRevertTimestamps())
    is ActionOutcome.AskBatchResult -> copy(entries = entries.map { it.normalizeRevertTimestamps() })
    is ActionOutcome.PaginationResult -> copy(
        first = first.map { it.normalizeRevertTimestamps() },
        last = last.map { it.normalizeRevertTimestamps() },
    )
    else -> this
}
private fun contractUser(tag: String): StableUserMessage = StableUserMessage(listOf(ContentItem.InputText("u-$tag")))
private fun contractAssistant(tag: String, phase: MessagePhase): StableAssistantMessage =
    StableAssistantMessage(listOf(ContentItem.OutputText("a-$tag")), phase = phase)

private fun contractWork(tag: String): StableWebSearchCall =
    StableWebSearchCall(ResponseItem.WebSearchCall(status = "work-$tag"))

private fun contractPending(callId: String): PendingReadMedia =
    PendingReadMedia(callId = callId, arguments = ReadMediaToolArguments(path = "/work/$callId.png"))
private fun contractAnswer(text: String): RequestUserInputResponse =
    RequestUserInputResponse(answers = mapOf("q1" to RequestUserInputAnswer(listOf(text))))

private fun contractContinuation(tag: String, revertClock: Long): StableContinuation =
    StableContinuation(
        cursor = ContinuationCursor.Responses(
            providerId = "contract-provider",
            model = OpenAiModelId("contract-model"),
            cwd = ContractCwd,
            previousResponseId = "resp-$tag",
        ),
        revertClock = revertClock.coerceAtLeast(1L),
    )

private enum class ClockTarget { Current, StaleMinusOne, FuturePlusOne }
private enum class OptionalClockTarget { None, Current, StaleMinusOne }
private enum class MainIndexTarget { Current, StaleMinusOne, NullAny }
private enum class AskTarget { FirstPending, FirstAnswered, FirstCancelled, Unknown }
private enum class PendingTarget { FirstPresent, SecondPresent, Absent }
private enum class RevertBoundary { Empty, ZeroOrEmpty, MidPoint, HeadNoOp, NegativeInvalid }

private enum class TypeFilterSpec(val types: Set<AgentCommitType>) {
    All(AgentCommitType.All),
    Index(AgentCommitType.IndexTypes),
    Work(AgentCommitType.WorkTypes),
    AskUser(AgentCommitType.AskUserTypes),
    Observation(setOf(AgentCommitType.Retry, AgentCommitType.Error) + AgentCommitType.LlmRequestMetaTypes),
    Continuation(AgentCommitType.ContinuationTypes),
    UserOnly(setOf(AgentCommitType.UserMessage)),
    Empty(emptySet()),
}

private enum class RangeSpec {
    Full,
    FirstHalf,
    SecondHalf,
    TailTwo,
    EmptyReversed,
    BeyondHead,
}

private sealed interface CommitBatchSpec {
    fun materialize(currentRevertClock: Long): List<AgentCommit>

    data class InitSettings(val tag: String) : CommitBatchSpec {
        override fun materialize(currentRevertClock: Long): List<AgentCommit> =
            listOf(contractSettings("init-$tag"), LlmRequestMeta.Initialization(0L))
    }

    data class UserOnly(val tag: String) : CommitBatchSpec {
        override fun materialize(currentRevertClock: Long): List<AgentCommit> = listOf(contractUser(tag))
    }

    data class MultiSameTypeUsers(val tag: String) : CommitBatchSpec {
        override fun materialize(currentRevertClock: Long): List<AgentCommit> =
            listOf(contractUser("$tag-0"), contractUser("$tag-1"), contractUser("$tag-2"))
    }

    data class MixedWorkAndUser(val tag: String) : CommitBatchSpec {
        override fun materialize(currentRevertClock: Long): List<AgentCommit> =
            listOf(contractWork("$tag-0"), contractUser("$tag-1"), contractWork("$tag-2"))
    }

    data class AssistantFinal(val tag: String) : CommitBatchSpec {
        override fun materialize(currentRevertClock: Long): List<AgentCommit> =
            listOf(contractAssistant(tag, MessagePhase.FinalAnswer))
    }

    data class AssistantCommentaryWithContinuation(
        val tag: String,
        val staleRevertClock: Boolean = false,
    ) : CommitBatchSpec {
        override fun materialize(currentRevertClock: Long): List<AgentCommit> {
            val clock = if (staleRevertClock && currentRevertClock > 1L) currentRevertClock - 1L else currentRevertClock
            return listOf(contractAssistant(tag, MessagePhase.Commentary), contractContinuation(tag, clock))
        }
    }

    data class ContinuationOnly(val tag: String, val staleRevertClock: Boolean = false) : CommitBatchSpec {
        override fun materialize(currentRevertClock: Long): List<AgentCommit> {
            val clock = if (staleRevertClock && currentRevertClock > 1L) currentRevertClock - 1L else currentRevertClock
            return listOf(contractContinuation(tag, clock))
        }
    }

    data class ContinuationInvalidWithSettings(val tag: String) : CommitBatchSpec {
        override fun materialize(currentRevertClock: Long): List<AgentCommit> =
            listOf(contractSettings("switch-$tag"), StableContinuationInvalid("invalid-$tag"))
    }

    data class ObservationTrackBatch(val tag: String) : CommitBatchSpec {
        override fun materialize(currentRevertClock: Long): List<AgentCommit> =
            listOf(
                StableRetry(attempt = 1, message = "retry-$tag"),
                StableMessageCommit(message = "note-$tag"),
                LlmRequestMeta.Usage(totalTokens = 42L),
            )
    }

    data class AskTrackOnly(val tag: String, val stepTs: Long) : CommitBatchSpec {
        override fun materialize(currentRevertClock: Long): List<AgentCommit> =
            listOf(
                AskUserSnapshot(
                    listOf(
                        AskUserEntry(
                            askId = AskId(900),
                            questions = ContractQuestions,
                            createdAt = contractTs(stepTs),
                            deliveryMode = AskUserDeliveryMode.SynchronousCli,
                        ),
                    ),
                ),
            )
    }

    data class MixedAskAndObservation(val tag: String) : CommitBatchSpec {
        override fun materialize(currentRevertClock: Long): List<AgentCommit> =
            listOf(AskUserSnapshot(emptyList()), StableRetry(attempt = 2, message = "ao-$tag"))
    }

    data class PendingSnapshotBatch(val callIds: List<String>) : CommitBatchSpec {
        override fun materialize(currentRevertClock: Long): List<AgentCommit> =
            listOf(UnstableSnapshot(callIds.map(::contractPending)))
    }

    data class CompactionWithUserBefore(val tag: String) : CommitBatchSpec {
        override fun materialize(currentRevertClock: Long): List<AgentCommit> =
            listOf(
                contractUser("pre-ckpt-$tag"),
                StableContextCompaction(encryptedContent = "enc-$tag", retainedItems = listOf(contractUser("ret-$tag"))),
                contractUser("post-ckpt-$tag"),
                StableResume(),
            )
    }

    data object InvalidEmpty : CommitBatchSpec {
        override fun materialize(currentRevertClock: Long): List<AgentCommit> = emptyList()
    }

    data class InvalidDuplicateContinuation(val tag: String) : CommitBatchSpec {
        override fun materialize(currentRevertClock: Long): List<AgentCommit> =
            listOf(contractContinuation(tag, currentRevertClock), StableContinuationInvalid("dup-$tag"))
    }

    data class InvalidDuplicateCompaction(val tag: String) : CommitBatchSpec {
        override fun materialize(currentRevertClock: Long): List<AgentCommit> =
            listOf(StableContextCompaction(encryptedContent = "enc-$tag"), StableSummaryCompaction("sum-$tag"))
    }

    data object InvalidDuplicateUnstable : CommitBatchSpec {
        override fun materialize(currentRevertClock: Long): List<AgentCommit> =
            listOf(UnstableSnapshot(emptyList()), UnstableSnapshot(emptyList()))
    }
}

private sealed interface StorageAction {
    data class CommitInitial(
        val revertTarget: ClockTarget,
        val batch: CommitBatchSpec,
        val stepTs: Long,
    ) : StorageAction

    data object BeginTurn : StorageAction

    data class CommitIfAt(
        val revertTarget: ClockTarget,
        val turnTarget: ClockTarget,
        val mainIndexTarget: MainIndexTarget,
        val batch: CommitBatchSpec,
        val stepTs: Long,
    ) : StorageAction

    data class CreateAskUser(
        val revertTarget: OptionalClockTarget,
        val deliveryMode: AskUserDeliveryMode,
        val stepTs: Long,
    ) : StorageAction

    data class AnswerAskUser(
        val target: AskTarget,
        val revertTarget: OptionalClockTarget,
        val answerText: String,
        val stepTs: Long,
    ) : StorageAction

    data class CancelAskUser(
        val target: AskTarget,
        val revertTarget: OptionalClockTarget,
        val reason: AskUserCancellationReason,
        val stepTs: Long,
    ) : StorageAction

    data class CancelPendingAskUsers(
        val reason: AskUserCancellationReason,
        val stepTs: Long,
    ) : StorageAction

    data class SettlePending(
        val revertTarget: ClockTarget,
        val turnTarget: ClockTarget,
        val pendingTarget: PendingTarget,
        val withCompleted: Boolean,
        val stepTs: Long,
    ) : StorageAction

    data class AppendCompaction(
        val revertTarget: ClockTarget,
        val turnTarget: ClockTarget,
        val mainIndexTarget: MainIndexTarget,
        val preserveContinuation: Boolean,
        val summaryMode: Boolean,
        val tag: String,
        val stepTs: Long,
    ) : StorageAction

    data class RevertTo(
        val revertTarget: ClockTarget,
        val turnTarget: ClockTarget,
        val boundary: RevertBoundary,
    ) : StorageAction

    data class CheckPagination(
        val rangeSpec: RangeSpec,
        val typeFilter: TypeFilterSpec,
        val limit: Int,
        val revertTarget: OptionalClockTarget,
    ) : StorageAction
}

private sealed interface ActionOutcome {
    data object UnitSuccess : ActionOutcome
    data class IndexAllocated(val index: Int) : ActionOutcome
    data class TurnStarted(val head: TimelineHead, val frontier: MainTrackFrontier) : ActionOutcome
    data class Reverted(val head: TimelineHead) : ActionOutcome
    data class AskResult(val entry: AskUserEntry?) : ActionOutcome
    data class AskBatchResult(val entries: List<AskUserEntry>) : ActionOutcome
    data class PaginationResult(
        val count: Int,
        val first: List<IndexedAgentCommit>,
        val last: List<IndexedAgentCommit>,
    ) : ActionOutcome

    data class Failure(val kind: FailureKind) : ActionOutcome
}

private enum class FailureKind {
    RevertClockMismatch,
    MainTrackFrontierMismatch,
    PendingRecordMismatch,
    AskUserEntryNotFound,
    AskUserAlreadyAnswered,
    AskUserAlreadyCancelled,
    IllegalArgument,
    IllegalState,
}

private data class StorageObservation(
    val lastOutcome: ActionOutcome,
    val head: TimelineHead,
    val frontier: MainTrackFrontier,
    val observableNonce: Long,
    val observableTail: Int,
    val allCommits: List<IndexedAgentCommit>,
    val activeWindow: List<AgentCommit>,
    val activeContinuation: StableContinuation?,
    val askUsers: List<AskUserEntry>,
    val unstable: List<PendingRecord>?,
)

private data class OracleGroup(
    val index: Int,
    val records: List<IndexedAgentCommit>,
)

/**
 * Independent brute-force reference oracle derived directly from the storage contract.
 * Does not delegate to any production storage helper.
 */
private class StorageReferenceOracle {
    private var askClock = 0L
    var revertClock: Long = 1L
        private set
    var turnClock: Long = 0L
        private set
    val groups: MutableList<OracleGroup> = mutableListOf()
    var lastOutcome: ActionOutcome = ActionOutcome.UnitSuccess
        private set

    val headIndex: Int get() = groups.lastOrNull()?.index ?: -1
    val mainTrackIndex: Int
        get() = groups.lastOrNull { group ->
            group.records.any { it.commit.commitType in AgentCommitType.MainTrackTypes }
        }?.index ?: -1

    fun head(): TimelineHead = TimelineHead(RevertClock(revertClock), headIndex)
    fun frontier(): MainTrackFrontier = MainTrackFrontier(RevertClock(revertClock), TurnClock(turnClock), mainTrackIndex)

    fun allRecords(): List<IndexedAgentCommit> = groups.flatMap { it.records }

    fun latestAskUsers(): List<AskUserEntry> =
        allRecords().lastOrNull { it.commit is AskUserSnapshot }?.let { (it.commit as AskUserSnapshot).entries }.orEmpty()

    fun latestUnstable(): List<PendingRecord>? =
        allRecords().lastOrNull { it.commit is UnstableSnapshot }?.let { (it.commit as UnstableSnapshot).events }

    fun latestSettings(): KodexAgentSettings? =
        allRecords().lastOrNull { it.commit is KodexAgentSettings }?.commit as? KodexAgentSettings

    fun resolveRevertClock(target: ClockTarget): RevertClock = when (target) {
        ClockTarget.Current -> RevertClock(revertClock)
        ClockTarget.StaleMinusOne -> RevertClock(revertClock - 1L)
        ClockTarget.FuturePlusOne -> RevertClock(revertClock + 1L)
    }

    fun resolveOptionalRevertClock(target: OptionalClockTarget): RevertClock? = when (target) {
        OptionalClockTarget.None -> null
        OptionalClockTarget.Current -> RevertClock(revertClock)
        OptionalClockTarget.StaleMinusOne -> RevertClock(revertClock - 1L)
    }

    fun resolveTurnClock(target: ClockTarget): TurnClock = when (target) {
        ClockTarget.Current -> TurnClock(turnClock)
        ClockTarget.StaleMinusOne -> TurnClock(turnClock - 1L)
        ClockTarget.FuturePlusOne -> TurnClock(turnClock + 1L)
    }

    fun resolveMainIndex(target: MainIndexTarget): MainTrackCommitIndex? = when (target) {
        MainIndexTarget.Current -> mainTrackIndex
        MainIndexTarget.StaleMinusOne -> mainTrackIndex - 1
        MainIndexTarget.NullAny -> null
    }

    fun resolveAskId(target: AskTarget): AskId {
        val entries = latestAskUsers()
        return when (target) {
            AskTarget.FirstPending -> entries.firstOrNull { it.isPending }?.askId ?: AskId(777)
            AskTarget.FirstAnswered -> entries.firstOrNull { it.answer != null }?.askId ?: AskId(778)
            AskTarget.FirstCancelled -> entries.firstOrNull { it.cancelled != null }?.askId ?: AskId(779)
            AskTarget.Unknown -> AskId(9999)
        }
    }

    fun resolvePending(target: PendingTarget): PendingRecord {
        val current = latestUnstable().orEmpty()
        return when (target) {
            PendingTarget.FirstPresent -> current.firstOrNull() ?: contractPending("absent-first")
            PendingTarget.SecondPresent -> current.getOrNull(1) ?: current.firstOrNull() ?: contractPending("absent-second")
            PendingTarget.Absent -> contractPending("never-present")
        }
    }

    fun resolveRevertIndex(boundary: RevertBoundary): Int = when (boundary) {
        RevertBoundary.Empty -> -1
        RevertBoundary.ZeroOrEmpty -> if (headIndex >= 0) 0 else -1
        RevertBoundary.MidPoint -> if (headIndex > 0) headIndex / 2 else -1
        RevertBoundary.HeadNoOp -> headIndex
        RevertBoundary.NegativeInvalid -> -2
    }

    fun resolveRange(spec: RangeSpec): IntRange = when (spec) {
        RangeSpec.Full -> 0..Int.MAX_VALUE
        RangeSpec.FirstHalf -> if (headIndex < 0) 0..0 else 0..(headIndex / 2)
        RangeSpec.SecondHalf -> if (headIndex < 0) 0..0 else (headIndex / 2)..headIndex
        RangeSpec.TailTwo -> if (headIndex < 0) 0..0 else (headIndex - 1).coerceAtLeast(0)..headIndex
        RangeSpec.EmptyReversed -> 5..2
        RangeSpec.BeyondHead -> (headIndex + 2)..(headIndex + 10)
    }

    private fun isValidBatch(commits: List<AgentCommit>): Boolean {
        if (commits.isEmpty()) return false
        if (commits.any { it is StableResume || it.commitType == AgentCommitType.AssistantMessageFinal }) {
            val pending = commits.filterIsInstance<UnstableSnapshot>().singleOrNull()?.events ?: latestUnstable()
            if (!pending.isNullOrEmpty()) return false
        }
        val seenRoles = HashSet<String>()
        for (commit in commits) {
            val role = when (commit.commitType) {
                AgentCommitType.SettingsSnapshot -> "settings"
                AgentCommitType.UnstableSnapshot -> "unstable"
                AgentCommitType.AskUserSnapshot -> "ask"
                in AgentCommitType.ContinuationTypes -> "continuation"
                in AgentCommitType.CompactionCheckpointTypes -> "compaction"
                else -> continue
            }
            if (!seenRoles.add(role)) return false
        }
        return true
    }

    private fun appendGroup(commits: List<AgentCommit>, timestamp: Instant): Int {
        for (snapshot in commits.filterIsInstance<AskUserSnapshot>()) {
            askClock = maxOf(askClock, snapshot.entries.maxOfOrNull { it.askId.value } ?: 0L)
        }
        val index = headIndex + 1
        val indexed = commits.mapIndexed { ordinal, commit ->
            IndexedAgentCommit(index = index, commit = commit, createdAt = timestamp, ordinal = ordinal)
        }
        groups += OracleGroup(index, indexed)
        return index
    }

    fun countIn(range: IntRange, types: Set<AgentCommitType>): Int {
        if (range.isEmpty() || types.isEmpty()) return 0
        return groups
            .filter { it.index in range }
            .sumOf { group -> group.records.count { it.commit.commitType in types } }
    }

    fun firstGroupsIn(range: IntRange, types: Set<AgentCommitType>, limit: Int): List<IndexedAgentCommit> {
        if (limit == 0 || range.isEmpty() || types.isEmpty()) return emptyList()
        return groups
            .asSequence()
            .filter { it.index in range }
            .map { group -> group.records.filter { it.commit.commitType in types } }
            .filter { it.isNotEmpty() }
            .take(limit)
            .flatten()
            .toList()
    }

    fun lastGroupsIn(range: IntRange, types: Set<AgentCommitType>, limit: Int): List<IndexedAgentCommit> {
        if (limit == 0 || range.isEmpty() || types.isEmpty()) return emptyList()
        return groups
            .asReversed()
            .asSequence()
            .filter { it.index in range }
            .map { group -> group.records.filter { it.commit.commitType in types } }
            .filter { it.isNotEmpty() }
            .take(limit)
            .toList()
            .asReversed()
            .flatten()
    }

    fun summarizeWork(ranges: List<WorkIntervalRange>): List<WorkIntervalSummary> =
        ranges.map { range ->
            val matching = groups
                .filter { it.index in range.toIntRange() }
                .flatMap { it.records }
                .filter { it.commit.commitType in AgentCommitType.WorkSpanTypes }
            if (matching.isEmpty()) {
                WorkIntervalSummary()
            } else {
                WorkIntervalSummary(
                    firstIndex = matching.first().index,
                    lastIndex = matching.last().index,
                    itemCount = matching.count { it.commit.commitType in AgentCommitType.WorkTypes },
                    lastCreatedAt = matching.maxOf { it.createdAt },
                    messageCommitCount = matching.count { it.commit.commitType in AgentCommitType.MessageCommitTypes },
                )
            }
        }

    fun activeWindowAtHead(): List<AgentCommit> {
        if (headIndex < 0) return emptyList()
        val all = allRecords()
        val checkpoint = all.lastOrNull { it.commit.commitType in AgentCommitType.CompactionCheckpointTypes }
        return all
            .filter { record ->
                record.commit.commitType in AgentCommitType.CleanEventTypes &&
                    (checkpoint == null || record.index > checkpoint.index || (record.index == checkpoint.index && record.ordinal >= checkpoint.ordinal))
            }
            .map { it.commit }
    }

    fun activeContinuationAtHead(): StableContinuation? {
        if (headIndex < 0) return null
        val all = allRecords()
        val latest = all.lastOrNull { it.commit.commitType in AgentCommitType.ContinuationTypes } ?: return null
        val continuation = latest.commit as? StableContinuation ?: return null
        if (continuation.revertClock != revertClock) return null
        val invalidated = all.any {
            it.position > latest.position &&
                (it.commit.commitType in AgentCommitType.CompactionCheckpointTypes || it.commit.invalidatesContinuation)
        }
        return if (invalidated) null else continuation
    }

    fun apply(action: StorageAction) {
        lastOutcome = when (action) {
            is StorageAction.CommitInitial -> {
                val expected = resolveRevertClock(action.revertTarget)
                val commits = action.batch.materialize(revertClock)
                when {
                    expected.value != revertClock -> ActionOutcome.Failure(FailureKind.RevertClockMismatch)
                    mainTrackIndex != -1 -> ActionOutcome.Failure(FailureKind.IllegalState)
                    !isValidBatch(commits) -> ActionOutcome.Failure(FailureKind.IllegalArgument)
                    else -> {
                        appendGroup(commits, contractTs(action.stepTs))
                        ActionOutcome.UnitSuccess
                    }
                }
            }

            StorageAction.BeginTurn -> {
                turnClock += 1L
                ActionOutcome.TurnStarted(head(), frontier())
            }

            is StorageAction.CommitIfAt -> {
                val expectedRevert = resolveRevertClock(action.revertTarget)
                val expectedTurn = resolveTurnClock(action.turnTarget)
                val expectedMain = resolveMainIndex(action.mainIndexTarget)
                val commits = action.batch.materialize(revertClock)
                when {
                    expectedRevert.value != revertClock -> ActionOutcome.Failure(FailureKind.RevertClockMismatch)
                    expectedTurn.value != turnClock || (expectedMain != null && expectedMain != mainTrackIndex) ->
                        ActionOutcome.Failure(FailureKind.MainTrackFrontierMismatch)
                    !isValidBatch(commits) -> ActionOutcome.Failure(FailureKind.IllegalArgument)
                    else -> ActionOutcome.IndexAllocated(appendGroup(commits, contractTs(action.stepTs)))
                }
            }

            is StorageAction.CreateAskUser -> {
                val expected = resolveOptionalRevertClock(action.revertTarget)
                when {
                    expected != null && expected.value != revertClock -> ActionOutcome.Failure(FailureKind.RevertClockMismatch)
                    else -> {
                        val entries = latestAskUsers()
                        val nextAskId = askClock + 1
                        val created = AskUserEntry(
                            askId = AskId(nextAskId),
                            questions = ContractQuestions,
                            createdAt = contractTs(action.stepTs),
                            deliveryMode = action.deliveryMode,
                        )
                        appendGroup(listOf(AskUserSnapshot(entries + created)), contractTs(action.stepTs))
                        ActionOutcome.AskResult(created)
                    }
                }
            }

            is StorageAction.AnswerAskUser -> {
                val expected = resolveOptionalRevertClock(action.revertTarget)
                val askId = resolveAskId(action.target)
                val entries = latestAskUsers()
                val pos = entries.indexOfFirst { it.askId == askId }
                when {
                    expected != null && expected.value != revertClock -> ActionOutcome.Failure(FailureKind.RevertClockMismatch)
                    pos < 0 -> ActionOutcome.Failure(FailureKind.AskUserEntryNotFound)
                    entries[pos].answer != null -> ActionOutcome.Failure(FailureKind.AskUserAlreadyAnswered)
                    entries[pos].cancelled != null -> ActionOutcome.Failure(FailureKind.AskUserAlreadyCancelled)
                    else -> {
                        val ts = contractTs(action.stepTs)
                        val answered = entries[pos].copy(
                            answer = AskUserAnswer(contractAnswer(action.answerText), ts, resolvedEpoch = RevertClock(revertClock)),
                        )
                        val updated = entries.toMutableList().apply { set(pos, answered) }
                        appendGroup(listOf(AskUserSnapshot(updated)), ts)
                        ActionOutcome.AskResult(answered)
                    }
                }
            }

            is StorageAction.CancelAskUser -> {
                val expected = resolveOptionalRevertClock(action.revertTarget)
                val askId = resolveAskId(action.target)
                val entries = latestAskUsers()
                val target = entries.singleOrNull { it.askId == askId }
                when {
                    expected != null && expected.value != revertClock -> ActionOutcome.Failure(FailureKind.RevertClockMismatch)
                    target == null || !target.isPending -> ActionOutcome.AskResult(null)
                    else -> {
                        val ts = contractTs(action.stepTs)
                        val cancelled = target.copy(
                            cancelled = AskUserCancellation(action.reason, ts, resolvedEpoch = RevertClock(revertClock)),
                        )
                        appendGroup(listOf(AskUserSnapshot(entries.map { if (it.askId == askId) cancelled else it })), ts)
                        ActionOutcome.AskResult(cancelled)
                    }
                }
            }

            is StorageAction.CancelPendingAskUsers -> {
                val ts = contractTs(action.stepTs)
                val entries = latestAskUsers()
                val cancelledById = entries.filter { it.isPending }.associate { entry ->
                    entry.askId to entry.copy(
                        cancelled = AskUserCancellation(action.reason, ts, resolvedEpoch = RevertClock(revertClock)),
                    )
                }
                if (cancelledById.isNotEmpty()) {
                    appendGroup(listOf(AskUserSnapshot(entries.map { cancelledById[it.askId] ?: it })), ts)
                }
                ActionOutcome.AskBatchResult(cancelledById.values.toList())
            }

            is StorageAction.SettlePending -> {
                val expectedRevert = resolveRevertClock(action.revertTarget)
                val expectedTurn = resolveTurnClock(action.turnTarget)
                val pending = resolvePending(action.pendingTarget)
                val current = latestUnstable().orEmpty()
                val pos = current.indexOf(pending)
                when {
                    expectedRevert.value != revertClock -> ActionOutcome.Failure(FailureKind.RevertClockMismatch)
                    expectedTurn.value != turnClock -> ActionOutcome.Failure(FailureKind.MainTrackFrontierMismatch)
                    pos < 0 -> ActionOutcome.Failure(FailureKind.PendingRecordMismatch)
                    else -> {
                        val remaining = current.toMutableList().apply { removeAt(pos) }
                        val completed = if (action.withCompleted) contractWork("settled-${action.stepTs}") else null
                        val index = appendGroup(listOfNotNull(UnstableSnapshot(remaining), completed), contractTs(action.stepTs))
                        ActionOutcome.IndexAllocated(index)
                    }
                }
            }

            is StorageAction.AppendCompaction -> {
                val expectedRevert = resolveRevertClock(action.revertTarget)
                val expectedTurn = resolveTurnClock(action.turnTarget)
                val expectedMain = resolveMainIndex(action.mainIndexTarget) ?: mainTrackIndex
                val prevSettings = latestSettings() ?: contractSettings()
                val checkpoint = if (action.summaryMode) {
                    StableSummaryCompaction("summary-${action.tag}")
                } else {
                    StableContextCompaction(encryptedContent = "enc-${action.tag}")
                }
                val continuation = if (action.preserveContinuation) contractContinuation("cmp-${action.tag}", revertClock) else null
                when {
                    expectedRevert.value != revertClock -> ActionOutcome.Failure(FailureKind.RevertClockMismatch)
                    expectedTurn.value != turnClock || expectedMain != mainTrackIndex ->
                        ActionOutcome.Failure(FailureKind.MainTrackFrontierMismatch)
                    !latestUnstable().isNullOrEmpty() -> ActionOutcome.Failure(FailureKind.IllegalArgument)
                    else -> {
                        val nextSettings = prevSettings.copy(
                            windowNumber = prevSettings.windowNumber + 1L,
                            firstWindowId = prevSettings.firstWindowId,
                            previousWindowId = prevSettings.windowId,
                            windowId = "win-${action.tag}",
                        )
                        val contCommit = continuation ?: StableContinuationInvalid(
                            reason = if (action.summaryMode) "compaction_summary" else "compaction",
                        )
                        val index = appendGroup(
                            listOf(checkpoint, StableResume(), nextSettings, LlmRequestMeta.Compaction(0L), contCommit),
                            contractTs(action.stepTs),
                        )
                        ActionOutcome.IndexAllocated(index)
                    }
                }
            }

            is StorageAction.RevertTo -> {
                val boundary = resolveRevertIndex(action.boundary)
                val expectedRevert = resolveRevertClock(action.revertTarget)
                val expectedTurn = resolveTurnClock(action.turnTarget)
                when {
                    boundary < -1 -> ActionOutcome.Failure(FailureKind.IllegalArgument)
                    expectedRevert.value != revertClock -> ActionOutcome.Failure(FailureKind.RevertClockMismatch)
                    expectedTurn.value != turnClock -> ActionOutcome.Failure(FailureKind.MainTrackFrontierMismatch)
                    else -> {
                        groups.removeAll { it.index > boundary }
                        revertClock += 1L
                        val settlement = mutableListOf<AgentCommit>()
                        val retained = latestAskUsers()
                        if (retained.any { it.isPending && it.deliveryMode == AskUserDeliveryMode.SynchronousCli }) {
                            val cancellation = AskUserCancellation(
                                AskUserCancellationReason.WaiterDisconnected,
                                RevertCancelledPlaceholderInstant,
                                resolvedEpoch = RevertClock(revertClock),
                            )
                            val updated = retained.map { entry ->
                                if (entry.isPending && entry.deliveryMode == AskUserDeliveryMode.SynchronousCli) {
                                    entry.copy(cancelled = cancellation)
                                } else {
                                    entry
                                }
                            }
                            settlement += AskUserSnapshot(updated)
                        }
                        val pending = latestUnstable().orEmpty()
                        if (pending.isNotEmpty()) {
                            settlement += UnstableSnapshot(emptyList())
                            pending.mapNotNullTo(settlement) {
                                it.toFailedCommitOrNull("Interrupted by history revert; any external side effects were not undone.")
                            }
                        }
                        if (settlement.isNotEmpty()) appendGroup(settlement, RevertCancelledPlaceholderInstant)
                        ActionOutcome.Reverted(head())
                    }
                }
            }

            is StorageAction.CheckPagination -> {
                val expected = resolveOptionalRevertClock(action.revertTarget)
                val range = resolveRange(action.rangeSpec)
                val types = action.typeFilter.types
                when {
                    action.limit < 0 -> ActionOutcome.Failure(FailureKind.IllegalArgument)
                    expected != null && expected.value != revertClock -> ActionOutcome.Failure(FailureKind.RevertClockMismatch)
                    else -> ActionOutcome.PaginationResult(
                        count = countIn(range, types),
                        first = firstGroupsIn(range, types, action.limit),
                        last = lastGroupsIn(range, types, action.limit),
                    )
                }
            }
        }
    }

    fun observe(): StorageObservation = StorageObservation(
        lastOutcome = lastOutcome,
        head = head(),
        frontier = frontier(),
        observableNonce = revertClock,
        observableTail = headIndex,
        allCommits = allRecords(),
        activeWindow = activeWindowAtHead(),
        activeContinuation = activeContinuationAtHead(),
        askUsers = latestAskUsers(),
        unstable = latestUnstable(),
    )
}

private class SutRunner(val fixture: StorageContractFixture) {
    val storage: MutableObservableKodexAgentStorage get() = fixture.primary
    var lastOutcome: ActionOutcome = ActionOutcome.UnitSuccess
        private set

    private suspend fun executeCapturing(block: suspend () -> ActionOutcome) {
        lastOutcome = try {
            block()
        } catch (ex: Throwable) {
            when (ex) {
                is RevertClockMismatchException -> ActionOutcome.Failure(FailureKind.RevertClockMismatch)
                is MainTrackFrontierMismatchException -> ActionOutcome.Failure(FailureKind.MainTrackFrontierMismatch)
                is PendingRecordMismatchException -> ActionOutcome.Failure(FailureKind.PendingRecordMismatch)
                is AskUserEntryNotFound -> ActionOutcome.Failure(FailureKind.AskUserEntryNotFound)
                is AskUserAlreadyAnswered -> ActionOutcome.Failure(FailureKind.AskUserAlreadyAnswered)
                is AskUserAlreadyCancelled -> ActionOutcome.Failure(FailureKind.AskUserAlreadyCancelled)
                is IllegalArgumentException -> ActionOutcome.Failure(FailureKind.IllegalArgument)
                is IllegalStateException -> ActionOutcome.Failure(FailureKind.IllegalState)
                else -> throw ex
            }
        }
    }

    suspend fun apply(action: StorageAction) {
        val head = storage.currentHead()
        val frontier = storage.currentMainTrackFrontier()
        val revertClock = head.revertClock.value
        val turnClock = frontier.turnClock.value
        val mainIndex = frontier.mainTrackIndex

        fun resolveRevert(target: ClockTarget): RevertClock = when (target) {
            ClockTarget.Current -> RevertClock(revertClock)
            ClockTarget.StaleMinusOne -> RevertClock(revertClock - 1L)
            ClockTarget.FuturePlusOne -> RevertClock(revertClock + 1L)
        }

        fun resolveOptRevert(target: OptionalClockTarget): RevertClock? = when (target) {
            OptionalClockTarget.None -> null
            OptionalClockTarget.Current -> RevertClock(revertClock)
            OptionalClockTarget.StaleMinusOne -> RevertClock(revertClock - 1L)
        }

        fun resolveTurn(target: ClockTarget): TurnClock = when (target) {
            ClockTarget.Current -> TurnClock(turnClock)
            ClockTarget.StaleMinusOne -> TurnClock(turnClock - 1L)
            ClockTarget.FuturePlusOne -> TurnClock(turnClock + 1L)
        }

        fun resolveMain(target: MainIndexTarget): MainTrackCommitIndex? = when (target) {
            MainIndexTarget.Current -> mainIndex
            MainIndexTarget.StaleMinusOne -> mainIndex - 1
            MainIndexTarget.NullAny -> null
        }

        suspend fun resolveAskId(target: AskTarget): AskId {
            val entries = if (head.headIndex >= 0) storage.getAskUsersAt(head.headIndex) else emptyList()
            return when (target) {
                AskTarget.FirstPending -> entries.firstOrNull { it.isPending }?.askId ?: AskId(777)
                AskTarget.FirstAnswered -> entries.firstOrNull { it.answer != null }?.askId ?: AskId(778)
                AskTarget.FirstCancelled -> entries.firstOrNull { it.cancelled != null }?.askId ?: AskId(779)
                AskTarget.Unknown -> AskId(9999)
            }
        }

        when (action) {
            is StorageAction.CommitInitial -> executeCapturing {
                storage.commitInitial(resolveRevert(action.revertTarget), action.batch.materialize(revertClock), contractTs(action.stepTs))
                ActionOutcome.UnitSuccess
            }

            StorageAction.BeginTurn -> executeCapturing {
                val (newHead, newFrontier) = storage.beginTurn()
                ActionOutcome.TurnStarted(newHead, newFrontier)
            }

            is StorageAction.CommitIfAt -> executeCapturing {
                val expectedRevert = resolveRevert(action.revertTarget)
                val expectedTurn = resolveTurn(action.turnTarget)
                val expectedMain = resolveMain(action.mainIndexTarget)
                try {
                    val idx = storage.commitIfAt(
                        expectedRevert,
                        expectedTurn,
                        expectedMain,
                        action.batch.materialize(revertClock),
                        contractTs(action.stepTs),
                    )
                    ActionOutcome.IndexAllocated(idx)
                } catch (ex: MainTrackFrontierMismatchException) {
                    assertEquals(frontier, ex.actual, "MainTrackFrontierMismatchException must report exact actual frontier")
                    throw ex
                }
            }

            is StorageAction.CreateAskUser -> executeCapturing {
                val entry = storage.createAskUser(
                    questions = ContractQuestions,
                    timestamp = contractTs(action.stepTs),
                    deliveryMode = action.deliveryMode,
                    expectedRevertClock = resolveOptRevert(action.revertTarget),
                )
                ActionOutcome.AskResult(entry)
            }

            is StorageAction.AnswerAskUser -> executeCapturing {
                val answered = storage.answerAskUser(
                    askId = resolveAskId(action.target),
                    response = contractAnswer(action.answerText),
                    timestamp = contractTs(action.stepTs),
                    expectedRevertClock = resolveOptRevert(action.revertTarget),
                )
                ActionOutcome.AskResult(answered)
            }

            is StorageAction.CancelAskUser -> executeCapturing {
                ActionOutcome.AskResult(
                    storage.cancelAskUser(
                        askId = resolveAskId(action.target),
                        reason = action.reason,
                        timestamp = contractTs(action.stepTs),
                        expectedRevertClock = resolveOptRevert(action.revertTarget),
                    ),
                )
            }

            is StorageAction.CancelPendingAskUsers -> executeCapturing {
                ActionOutcome.AskBatchResult(storage.cancelPendingAskUsers(action.reason, contractTs(action.stepTs)))
            }

            is StorageAction.SettlePending -> executeCapturing {
                val current = if (head.headIndex >= 0) storage.getUnstableAtOrNull(head.headIndex).orEmpty() else emptyList()
                val pending = when (action.pendingTarget) {
                    PendingTarget.FirstPresent -> current.firstOrNull() ?: contractPending("absent-first")
                    PendingTarget.SecondPresent -> current.getOrNull(1) ?: current.firstOrNull() ?: contractPending("absent-second")
                    PendingTarget.Absent -> contractPending("never-present")
                }
                val completed = if (action.withCompleted) contractWork("settled-${action.stepTs}") else null
                val idx = storage.settlePendingIfAt(
                    resolveRevert(action.revertTarget),
                    resolveTurn(action.turnTarget),
                    pending,
                    completed,
                    contractTs(action.stepTs),
                )
                ActionOutcome.IndexAllocated(idx)
            }

            is StorageAction.AppendCompaction -> executeCapturing {
                val prevSettings = (if (head.headIndex >= 0) storage.getSettingsAtOrNull(head.headIndex) else null) ?: contractSettings()
                val checkpoint = if (action.summaryMode) {
                    StableSummaryCompaction("summary-${action.tag}")
                } else {
                    StableContextCompaction(encryptedContent = "enc-${action.tag}")
                }
                val continuation = if (action.preserveContinuation) contractContinuation("cmp-${action.tag}", revertClock) else null
                val expectedFrontier = MainTrackFrontier(
                    revertClock = resolveRevert(action.revertTarget),
                    turnClock = resolveTurn(action.turnTarget),
                    mainTrackIndex = resolveMain(action.mainIndexTarget) ?: mainIndex,
                )
                val idx = storage.appendCompaction(
                    expected = expectedFrontier,
                    output = checkpoint,
                    timestamp = contractTs(action.stepTs),
                    nextWindowId = "win-${action.tag}",
                    previousSettings = prevSettings,
                    continuation = continuation,
                )
                ActionOutcome.IndexAllocated(idx)
            }

            is StorageAction.RevertTo -> executeCapturing {
                val boundary = when (action.boundary) {
                    RevertBoundary.Empty -> -1
                    RevertBoundary.ZeroOrEmpty -> if (head.headIndex >= 0) 0 else -1
                    RevertBoundary.MidPoint -> if (head.headIndex > 0) head.headIndex / 2 else -1
                    RevertBoundary.HeadNoOp -> head.headIndex
                    RevertBoundary.NegativeInvalid -> -2
                }
                val reverted = storage.revertTo(
                    resolveRevert(action.revertTarget),
                    resolveTurn(action.turnTarget),
                    boundary,
                )
                ActionOutcome.Reverted(reverted)
            }

            is StorageAction.CheckPagination -> executeCapturing {
                val range = when (action.rangeSpec) {
                    RangeSpec.Full -> 0..Int.MAX_VALUE
                    RangeSpec.FirstHalf -> if (head.headIndex < 0) 0..0 else 0..(head.headIndex / 2)
                    RangeSpec.SecondHalf -> if (head.headIndex < 0) 0..0 else (head.headIndex / 2)..head.headIndex
                    RangeSpec.TailTwo -> if (head.headIndex < 0) 0..0 else (head.headIndex - 1).coerceAtLeast(0)..head.headIndex
                    RangeSpec.EmptyReversed -> 5..2
                    RangeSpec.BeyondHead -> (head.headIndex + 2)..(head.headIndex + 10)
                }
                val expected = resolveOptRevert(action.revertTarget)
                val types = action.typeFilter.types
                val first = try {
                    storage.getFirstCommitsIn(range, types, action.limit, expected)
                } catch (ex: RevertClockMismatchException) {
                    assertFailsWith<RevertClockMismatchException> {
                        storage.getLastCommitsIn(range, types, action.limit, expected)
                    }
                    assertFailsWith<RevertClockMismatchException> {
                        storage.countCommitsIn(range, types, expected)
                    }
                    throw ex
                }
                val last = storage.getLastCommitsIn(range, types, action.limit, expected)
                val count = storage.countCommitsIn(range, types, expected)
                ActionOutcome.PaginationResult(count = count, first = first, last = last)
            }
        }
    }

    suspend fun observe(): StorageObservation {
        val head = storage.currentHead()
        val frontier = storage.currentMainTrackFrontier()
        val all = storage.getCommitsIn(0..Int.MAX_VALUE)
        val activeWindow = if (head.headIndex >= 0) storage.activeMessageWindowAt(head.headIndex, head.revertClock) else emptyList()
        val activeContinuation = storage.latestActiveContinuation(head.revertClock.value, head.headIndex)
        val askUsers = if (head.headIndex >= 0) storage.getAskUsersAt(head.headIndex) else emptyList()
        val unstable = if (head.headIndex >= 0) storage.getUnstableAtOrNull(head.headIndex) else null
        return StorageObservation(
            lastOutcome = lastOutcome.normalizeRevertTimestamps(),
            head = head,
            frontier = frontier,
            observableNonce = storage.cacheNonce.value,
            observableTail = storage.latestIndexFlow.value,
            allCommits = all.map { it.normalizeRevertTimestamps() },
            activeWindow = activeWindow,
            activeContinuation = activeContinuation,
            askUsers = askUsers.map { it.normalizeRevertTimestamps() },
            unstable = unstable,
        )
    }
}

private fun generateStorageTrace(random: Random): List<StorageAction> {
    val length = random.nextInt(18, 32)
    return buildList(length) {
        if (random.nextBoolean()) {
            add(StorageAction.CommitInitial(ClockTarget.Current, CommitBatchSpec.InitSettings("s0"), 1L))
        }
        add(StorageAction.BeginTurn)
        for (step in 2L..(length.toLong() + 2L)) {
            val tag = "s$step"
            val roll = random.nextInt(112)
            val action: StorageAction = when {
                roll < 5 -> StorageAction.CommitInitial(
                    revertTarget = if (random.nextInt(4) == 0) ClockTarget.StaleMinusOne else ClockTarget.Current,
                    batch = CommitBatchSpec.InitSettings(tag),
                    stepTs = step,
                )

                roll < 14 -> StorageAction.BeginTurn

                roll < 48 -> {
                    val batch = when (random.nextInt(15)) {
                        0 -> CommitBatchSpec.UserOnly(tag)
                        1 -> CommitBatchSpec.MultiSameTypeUsers(tag)
                        2 -> CommitBatchSpec.MixedWorkAndUser(tag)
                        3 -> CommitBatchSpec.AssistantFinal(tag)
                        4 -> CommitBatchSpec.AssistantCommentaryWithContinuation(tag, staleRevertClock = random.nextInt(4) == 0)
                        5 -> CommitBatchSpec.ContinuationOnly(tag, staleRevertClock = random.nextInt(4) == 0)
                        6 -> CommitBatchSpec.ContinuationInvalidWithSettings(tag)
                        7 -> CommitBatchSpec.ObservationTrackBatch(tag)
                        8 -> CommitBatchSpec.AskTrackOnly(tag, step)
                        9 -> CommitBatchSpec.MixedAskAndObservation(tag)
                        10 -> CommitBatchSpec.PendingSnapshotBatch(listOf("c-$step-a", "c-$step-b"))
                        11 -> CommitBatchSpec.CompactionWithUserBefore(tag)
                        12 -> CommitBatchSpec.InvalidEmpty
                        13 -> CommitBatchSpec.InvalidDuplicateContinuation(tag)
                        else -> if (random.nextBoolean()) CommitBatchSpec.InvalidDuplicateCompaction(tag) else CommitBatchSpec.InvalidDuplicateUnstable
                    }
                    StorageAction.CommitIfAt(
                        revertTarget = when (random.nextInt(10)) {
                            0 -> ClockTarget.StaleMinusOne
                            1 -> ClockTarget.FuturePlusOne
                            else -> ClockTarget.Current
                        },
                        turnTarget = when (random.nextInt(8)) {
                            0 -> ClockTarget.StaleMinusOne
                            else -> ClockTarget.Current
                        },
                        mainIndexTarget = when (random.nextInt(6)) {
                            0 -> MainIndexTarget.StaleMinusOne
                            1 -> MainIndexTarget.NullAny
                            else -> MainIndexTarget.Current
                        },
                        batch = batch,
                        stepTs = step,
                    )
                }

                roll < 60 -> StorageAction.CreateAskUser(
                    revertTarget = when (random.nextInt(5)) {
                        0 -> OptionalClockTarget.StaleMinusOne
                        1 -> OptionalClockTarget.None
                        else -> OptionalClockTarget.Current
                    },
                    deliveryMode = if (random.nextBoolean()) AskUserDeliveryMode.SteerTurn else AskUserDeliveryMode.SynchronousCli,
                    stepTs = step,
                )

                roll < 70 -> StorageAction.AnswerAskUser(
                    target = when (random.nextInt(5)) {
                        0 -> AskTarget.FirstAnswered
                        1 -> AskTarget.FirstCancelled
                        2 -> AskTarget.Unknown
                        else -> AskTarget.FirstPending
                    },
                    revertTarget = if (random.nextInt(5) == 0) OptionalClockTarget.StaleMinusOne else OptionalClockTarget.Current,
                    answerText = "ans-$step",
                    stepTs = step,
                )

                roll < 78 -> StorageAction.SettlePending(
                    revertTarget = if (random.nextInt(6) == 0) ClockTarget.StaleMinusOne else ClockTarget.Current,
                    turnTarget = if (random.nextInt(6) == 0) ClockTarget.StaleMinusOne else ClockTarget.Current,
                    pendingTarget = when (random.nextInt(3)) {
                        0 -> PendingTarget.FirstPresent
                        1 -> PendingTarget.SecondPresent
                        else -> PendingTarget.Absent
                    },
                    withCompleted = random.nextBoolean(),
                    stepTs = step,
                )

                roll < 84 -> StorageAction.AppendCompaction(
                    revertTarget = if (random.nextInt(6) == 0) ClockTarget.StaleMinusOne else ClockTarget.Current,
                    turnTarget = if (random.nextInt(6) == 0) ClockTarget.StaleMinusOne else ClockTarget.Current,
                    mainIndexTarget = if (random.nextInt(5) == 0) MainIndexTarget.StaleMinusOne else MainIndexTarget.Current,
                    preserveContinuation = random.nextBoolean(),
                    summaryMode = random.nextBoolean(),
                    tag = tag,
                    stepTs = step,
                )

                roll < 92 -> StorageAction.RevertTo(
                    revertTarget = if (random.nextInt(6) == 0) ClockTarget.StaleMinusOne else ClockTarget.Current,
                    turnTarget = if (random.nextInt(6) == 0) ClockTarget.StaleMinusOne else ClockTarget.Current,
                    boundary = when (random.nextInt(5)) {
                        0 -> RevertBoundary.Empty
                        1 -> RevertBoundary.ZeroOrEmpty
                        2 -> RevertBoundary.MidPoint
                        3 -> RevertBoundary.HeadNoOp
                        else -> RevertBoundary.NegativeInvalid
                    },
                )

                roll < 100 -> StorageAction.CheckPagination(
                    rangeSpec = RangeSpec.entries[random.nextInt(RangeSpec.entries.size)],
                    typeFilter = TypeFilterSpec.entries[random.nextInt(TypeFilterSpec.entries.size)],
                    limit = listOf(0, 1, 2, Int.MAX_VALUE)[random.nextInt(4)],
                    revertTarget = when (random.nextInt(4)) {
                        0 -> OptionalClockTarget.StaleMinusOne
                        1 -> OptionalClockTarget.None
                        else -> OptionalClockTarget.Current
                    },
                )

                roll < 108 -> StorageAction.CancelAskUser(
                    target = AskTarget.entries[random.nextInt(AskTarget.entries.size)],
                    revertTarget = OptionalClockTarget.entries[random.nextInt(OptionalClockTarget.entries.size)],
                    reason = AskUserCancellationReason.WaiterDisconnected,
                    stepTs = step,
                )

                else -> StorageAction.CancelPendingAskUsers(AskUserCancellationReason.AgentCompleted, step)
            }
            add(action)
        }
    }
}

private fun namedStorageEdgeCases(): Map<String, List<StorageAction>> = mapOf(
    "commitInitial fencing and empty timeline reads" to listOf(
        StorageAction.CheckPagination(RangeSpec.Full, TypeFilterSpec.All, 2, OptionalClockTarget.Current),
        StorageAction.CheckPagination(RangeSpec.EmptyReversed, TypeFilterSpec.Empty, 0, OptionalClockTarget.StaleMinusOne),
        StorageAction.CommitInitial(ClockTarget.StaleMinusOne, CommitBatchSpec.InitSettings("bad"), 1L),
        StorageAction.CommitInitial(ClockTarget.Current, CommitBatchSpec.InvalidEmpty, 2L),
        StorageAction.CommitInitial(ClockTarget.Current, CommitBatchSpec.InitSettings("ok"), 3L),
        StorageAction.CommitInitial(ClockTarget.Current, CommitBatchSpec.InitSettings("dup"), 4L),
        StorageAction.RevertTo(ClockTarget.Current, ClockTarget.Current, RevertBoundary.Empty),
        StorageAction.CommitInitial(ClockTarget.StaleMinusOne, CommitBatchSpec.InitSettings("old-gen"), 5L),
        StorageAction.CommitInitial(ClockTarget.Current, CommitBatchSpec.InitSettings("reinit"), 6L),
    ),
    "group pagination and same-index ordinal preservation" to listOf(
        StorageAction.CommitInitial(ClockTarget.Current, CommitBatchSpec.InitSettings("pg"), 1L),
        StorageAction.BeginTurn,
        StorageAction.CommitIfAt(ClockTarget.Current, ClockTarget.Current, MainIndexTarget.Current, CommitBatchSpec.MixedWorkAndUser("g1"), 2L),
        StorageAction.CommitIfAt(ClockTarget.Current, ClockTarget.Current, MainIndexTarget.Current, CommitBatchSpec.MultiSameTypeUsers("g2"), 3L),
        StorageAction.CreateAskUser(OptionalClockTarget.Current, AskUserDeliveryMode.SteerTurn, 4L),
        StorageAction.CommitIfAt(ClockTarget.Current, ClockTarget.Current, MainIndexTarget.Current, CommitBatchSpec.MixedWorkAndUser("g4"), 5L),
        StorageAction.CheckPagination(RangeSpec.Full, TypeFilterSpec.Work, 1, OptionalClockTarget.Current),
        StorageAction.CheckPagination(RangeSpec.Full, TypeFilterSpec.Work, 2, OptionalClockTarget.Current),
        StorageAction.CheckPagination(RangeSpec.Full, TypeFilterSpec.UserOnly, 1, OptionalClockTarget.Current),
        StorageAction.CheckPagination(RangeSpec.Full, TypeFilterSpec.UserOnly, 2, OptionalClockTarget.Current),
        StorageAction.CheckPagination(RangeSpec.Full, TypeFilterSpec.All, 0, OptionalClockTarget.Current),
        StorageAction.CheckPagination(RangeSpec.EmptyReversed, TypeFilterSpec.Work, 1, OptionalClockTarget.StaleMinusOne),
        StorageAction.CheckPagination(RangeSpec.Full, TypeFilterSpec.Empty, 0, OptionalClockTarget.StaleMinusOne),
        StorageAction.CheckPagination(RangeSpec.Full, TypeFilterSpec.All, -1, OptionalClockTarget.None),
    ),
    "A-track and O-track vs MainTrackCommitIndex separation" to listOf(
        StorageAction.CommitInitial(ClockTarget.Current, CommitBatchSpec.InitSettings("ao"), 1L),
        StorageAction.BeginTurn,
        StorageAction.CommitIfAt(ClockTarget.Current, ClockTarget.Current, MainIndexTarget.Current, CommitBatchSpec.ContinuationOnly("c1"), 2L),
        // Pure A-track writes advance headIndex (2, 3, 4) while keeping mainTrackIndex at 1.
        StorageAction.CreateAskUser(OptionalClockTarget.Current, AskUserDeliveryMode.SynchronousCli, 3L),
        StorageAction.AnswerAskUser(AskTarget.FirstPending, OptionalClockTarget.Current, "yes", 4L),
        StorageAction.CommitIfAt(ClockTarget.Current, ClockTarget.Current, MainIndexTarget.Current, CommitBatchSpec.AskTrackOnly("a4", 5L), 5L),
        // Active turn's main-track write succeeds using mainTrackIndex=1 and allocates headIndex+1 = 5.
        StorageAction.CommitIfAt(ClockTarget.Current, ClockTarget.Current, MainIndexTarget.Current, CommitBatchSpec.ObservationTrackBatch("o5"), 6L),
        // O-track advanced mainTrackIndex to 5, stayed out of activeMessageWindowAt, and kept continuation c1 active.
        StorageAction.CommitIfAt(ClockTarget.Current, ClockTarget.Current, MainIndexTarget.StaleMinusOne, CommitBatchSpec.UserOnly("rejected"), 7L),
        // Mixed A + O at same index advances mainTrackIndex to 6.
        StorageAction.CommitIfAt(ClockTarget.Current, ClockTarget.Current, MainIndexTarget.Current, CommitBatchSpec.MixedAskAndObservation("ao6"), 8L),
        StorageAction.CommitIfAt(ClockTarget.Current, ClockTarget.Current, MainIndexTarget.Current, CommitBatchSpec.UserOnly("u7"), 9L),
    ),
    "AskUser cancellation, idempotency and rewind" to listOf(
        StorageAction.CancelPendingAskUsers(AskUserCancellationReason.AgentCompleted, 1L),
        StorageAction.CreateAskUser(OptionalClockTarget.Current, AskUserDeliveryMode.SynchronousCli, 2L),
        StorageAction.CancelAskUser(AskTarget.FirstPending, OptionalClockTarget.Current, AskUserCancellationReason.WaiterDisconnected, 3L),
        StorageAction.CancelAskUser(AskTarget.FirstCancelled, OptionalClockTarget.Current, AskUserCancellationReason.AgentCompleted, 4L),
        StorageAction.AnswerAskUser(AskTarget.FirstCancelled, OptionalClockTarget.Current, "too-late", 5L),
        StorageAction.RevertTo(ClockTarget.Current, ClockTarget.Current, RevertBoundary.ZeroOrEmpty),
        StorageAction.CancelAskUser(AskTarget.FirstPending, OptionalClockTarget.StaleMinusOne, AskUserCancellationReason.WaiterDisconnected, 6L),
        StorageAction.CancelPendingAskUsers(AskUserCancellationReason.AgentCompleted, 7L),
        StorageAction.CancelPendingAskUsers(AskUserCancellationReason.AgentCompleted, 8L),
    ),
    "Continuation and Continuation.Invalid lifecycle across compaction and revert" to listOf(
        StorageAction.CommitInitial(ClockTarget.Current, CommitBatchSpec.InitSettings("cont"), 1L),
        StorageAction.BeginTurn,
        // Same-index commentary + continuation stays active.
        StorageAction.CommitIfAt(ClockTarget.Current, ClockTarget.Current, MainIndexTarget.Current, CommitBatchSpec.AssistantCommentaryWithContinuation("c1"), 2L),
        // User, A-track, and O-track do not invalidate continuation.
        StorageAction.CommitIfAt(ClockTarget.Current, ClockTarget.Current, MainIndexTarget.Current, CommitBatchSpec.UserOnly("u2"), 3L),
        StorageAction.CreateAskUser(OptionalClockTarget.Current, AskUserDeliveryMode.SteerTurn, 4L),
        StorageAction.CommitIfAt(ClockTarget.Current, ClockTarget.Current, MainIndexTarget.Current, CommitBatchSpec.ObservationTrackBatch("o4"), 5L),
        // Strictly later model output invalidates continuation.
        StorageAction.CommitIfAt(ClockTarget.Current, ClockTarget.Current, MainIndexTarget.Current, CommitBatchSpec.AssistantFinal("a5"), 6L),
        // New continuation restores validity; ContinuationInvalid supersedes it.
        StorageAction.CommitIfAt(ClockTarget.Current, ClockTarget.Current, MainIndexTarget.Current, CommitBatchSpec.ContinuationOnly("c6"), 7L),
        StorageAction.CommitIfAt(ClockTarget.Current, ClockTarget.Current, MainIndexTarget.Current, CommitBatchSpec.ContinuationInvalidWithSettings("inv7"), 8L),
        // Compaction with preserved continuation keeps it active; compaction without continuation writes ContinuationInvalid.
        StorageAction.AppendCompaction(ClockTarget.Current, ClockTarget.Current, MainIndexTarget.Current, preserveContinuation = true, summaryMode = false, tag = "k1", stepTs = 9L),
        StorageAction.AppendCompaction(ClockTarget.Current, ClockTarget.Current, MainIndexTarget.Current, preserveContinuation = false, summaryMode = true, tag = "k2", stepTs = 10L),
        // Compaction checkpoint with same-index pre/post user records obeys ordinal boundary.
        StorageAction.CommitIfAt(ClockTarget.Current, ClockTarget.Current, MainIndexTarget.Current, CommitBatchSpec.CompactionWithUserBefore("k3"), 11L),
        StorageAction.CommitIfAt(ClockTarget.Current, ClockTarget.Current, MainIndexTarget.Current, CommitBatchSpec.ContinuationOnly("c-pre-rev"), 12L),
        // No-op revert keeps the continuation row at headIndex, yet bumps revertClock so latestActiveContinuation returns null.
        StorageAction.RevertTo(ClockTarget.Current, ClockTarget.Current, RevertBoundary.HeadNoOp),
    ),
    "turn_clock and revertClock frontier fencing and pending settlement" to listOf(
        StorageAction.CommitInitial(ClockTarget.Current, CommitBatchSpec.InitSettings("fence"), 1L),
        StorageAction.BeginTurn,
        StorageAction.CommitIfAt(ClockTarget.Current, ClockTarget.Current, MainIndexTarget.Current, CommitBatchSpec.PendingSnapshotBatch(listOf("p1", "p2")), 2L),
        // New turn fences stale turn_clock even when mainTrackIndex did not move and even with mainTrackIndex=null.
        StorageAction.BeginTurn,
        StorageAction.CommitIfAt(ClockTarget.Current, ClockTarget.StaleMinusOne, MainIndexTarget.Current, CommitBatchSpec.UserOnly("stale-turn"), 3L),
        StorageAction.CommitIfAt(ClockTarget.Current, ClockTarget.StaleMinusOne, MainIndexTarget.NullAny, CommitBatchSpec.AskTrackOnly("stale-null", 4L), 4L),
        StorageAction.SettlePending(ClockTarget.Current, ClockTarget.StaleMinusOne, PendingTarget.FirstPresent, withCompleted = true, stepTs = 5L),
        StorageAction.RevertTo(ClockTarget.Current, ClockTarget.StaleMinusOne, RevertBoundary.ZeroOrEmpty),
        // Valid settlements remove exact records one by one, then reject missing record.
        StorageAction.SettlePending(ClockTarget.Current, ClockTarget.Current, PendingTarget.SecondPresent, withCompleted = true, stepTs = 6L),
        StorageAction.SettlePending(ClockTarget.Current, ClockTarget.Current, PendingTarget.FirstPresent, withCompleted = false, stepTs = 7L),
        StorageAction.SettlePending(ClockTarget.Current, ClockTarget.Current, PendingTarget.FirstPresent, withCompleted = false, stepTs = 8L),
        // Revert bumps revertClock (preserving turnClock) and fences stale revertClock on writes/reads/asks.
        StorageAction.RevertTo(ClockTarget.Current, ClockTarget.Current, RevertBoundary.ZeroOrEmpty),
        StorageAction.CommitIfAt(ClockTarget.StaleMinusOne, ClockTarget.Current, MainIndexTarget.Current, CommitBatchSpec.UserOnly("stale-rev"), 9L),
        StorageAction.CreateAskUser(OptionalClockTarget.StaleMinusOne, AskUserDeliveryMode.SteerTurn, 10L),
        StorageAction.CommitIfAt(ClockTarget.Current, ClockTarget.Current, MainIndexTarget.Current, CommitBatchSpec.UserOnly("fresh-rev"), 11L),
    ),
    "Revert atomically cancels retained SynchronousCli asks while preserving SteerTurn asks" to listOf(
        StorageAction.CommitInitial(ClockTarget.Current, CommitBatchSpec.InitSettings("rev-ask"), 1L),
        StorageAction.BeginTurn,
        StorageAction.CreateAskUser(OptionalClockTarget.Current, AskUserDeliveryMode.SynchronousCli, 2L),
        StorageAction.CreateAskUser(OptionalClockTarget.Current, AskUserDeliveryMode.SteerTurn, 3L),
        StorageAction.CommitIfAt(ClockTarget.Current, ClockTarget.Current, MainIndexTarget.Current, CommitBatchSpec.UserOnly("after-asks"), 4L),
        StorageAction.RevertTo(ClockTarget.Current, ClockTarget.Current, RevertBoundary.MidPoint),
        StorageAction.AnswerAskUser(AskTarget.FirstPending, OptionalClockTarget.Current, "async-still-open", 5L),
    ),
    "invalid singleton-role batches leave storage unchanged" to listOf(
        StorageAction.BeginTurn,
        StorageAction.CommitIfAt(ClockTarget.Current, ClockTarget.Current, MainIndexTarget.Current, CommitBatchSpec.InvalidEmpty, 1L),
        StorageAction.CommitIfAt(ClockTarget.Current, ClockTarget.Current, MainIndexTarget.Current, CommitBatchSpec.InvalidDuplicateUnstable, 2L),
        StorageAction.CommitIfAt(ClockTarget.Current, ClockTarget.Current, MainIndexTarget.Current, CommitBatchSpec.InvalidDuplicateContinuation("d1"), 3L),
        StorageAction.CommitIfAt(ClockTarget.Current, ClockTarget.Current, MainIndexTarget.Current, CommitBatchSpec.InvalidDuplicateCompaction("d2"), 4L),
        StorageAction.CommitIfAt(ClockTarget.Current, ClockTarget.Current, MainIndexTarget.Current, CommitBatchSpec.UserOnly("clean-zero"), 5L),
    ),
)

private val StorageInvariants: List<suspend (StorageReferenceOracle, SutRunner) -> Unit> = listOf(
    { model, sut ->
        val all = sut.storage.getCommitsIn(0..Int.MAX_VALUE)
        val grouped = all.groupBy { it.index }
        val expectedIndices = if (model.headIndex < 0) emptyList() else (0..model.headIndex).toList()
        assertEquals(expectedIndices, grouped.keys.sorted(), "Indices must be dense headIndex+1 allocations from 0..headIndex")
        for ((index, rows) in grouped) {
            assertEquals((0 until rows.size).toList(), rows.map { it.ordinal }, "Ordinals at index $index must be contiguous 0..n-1")
        }
    },
    { model, sut ->
        val head = sut.storage.currentHead()
        val frontier = sut.storage.currentMainTrackFrontier()
        assertTrue(frontier.mainTrackIndex <= head.headIndex, "MainTrackCommitIndex (${frontier.mainTrackIndex}) must never exceed headIndex (${head.headIndex})")
        assertEquals(model.mainTrackIndex, frontier.mainTrackIndex, "MainTrackCommitIndex must point to the latest group containing a main-track record")
        if (head.headIndex >= 0) {
            val window = sut.storage.activeMessageWindowAt(head.headIndex, head.revertClock)
            assertTrue(
                window.all { it is IndexCommit || it is WorkCommit },
                "activeMessageWindowAt must contain only H_state commits (never A, O, H_meta, or P)",
            )
        }
    },
    { model, sut ->
        if (model.headIndex >= 0) {
            val range = 0..model.headIndex
            for (types in listOf(AgentCommitType.WorkTypes, AgentCommitType.IndexTypes, AgentCommitType.AskUserTypes, AgentCommitType.ContinuationTypes)) {
                assertEquals(model.countIn(range, types), sut.storage.countCommitsIn(range, types, RevertClock(model.revertClock)))
                assertEquals(
                    model.firstGroupsIn(range, types, 1),
                    sut.storage.getFirstCommitsIn(range, types, 1, RevertClock(model.revertClock)).map { it.normalizeRevertTimestamps() },
                )
                assertEquals(
                    model.lastGroupsIn(range, types, 1),
                    sut.storage.getLastCommitsIn(range, types, 1, RevertClock(model.revertClock)).map { it.normalizeRevertTimestamps() },
                )
                val mid = model.headIndex / 2
                assertEquals(
                    model.lastGroupsIn(0..mid, types, 1).lastOrNull(),
                    sut.storage.getCommitAtOrBefore(mid, types)?.normalizeRevertTimestamps(),
                )
                assertEquals(
                    model.firstGroupsIn(mid..model.headIndex, types, 1).firstOrNull(),
                    sut.storage.getCommitAtOrAfter(mid, types)?.normalizeRevertTimestamps(),
                )
            }
            val intervals = listOf(WorkIntervalRange(0, model.headIndex), WorkIntervalRange(model.headIndex, model.headIndex))
            assertEquals(model.summarizeWork(intervals), sut.storage.summarizeWorkIntervals(intervals))
            assertEquals(
                model.groups.last().records,
                sut.storage.getCommitExact(model.headIndex).map { it.normalizeRevertTimestamps() },
            )
        }
    },
)

/**
 * Registers the shared cross-implementation [MutableObservableKodexAgentStorage] contract suite
 * (deterministic state-machine trajectories + concurrent multi-handle CAS contracts).
 */
internal fun TestSuiteScope.registerAgentStorageContract(
    fixtureFactory: TestFixture<suspend () -> StorageContractFixture>,
    seedOverride: Long? = null,
) {
    stateMachineSuite(
        name = "storage trajectory contract",
        modelFactory = ::StorageReferenceOracle,
        sutFactory = { SutRunner(fixtureFactory().invoke()) },
        actions = ::generateStorageTrace,
        applyModel = StorageReferenceOracle::apply,
        applySut = { sut, action -> sut.apply(action) },
        observeModel = StorageReferenceOracle::observe,
        observeSut = SutRunner::observe,
        invariants = StorageInvariants,
        edgeCases = namedStorageEdgeCases(),
        seeds = ContractSeeds,
        seedOverride = seedOverride,
        closeSut = { it.fixture.close() },
    )

    test("message commits advance the head without fencing a concurrent turn write") {
        val fixture = fixtureFactory().invoke()
        try {
            val storage = fixture.primary
            val handle = fixture.openHandle()
            val (head, turn) = storage.beginTurn()
            val todo = listOf(PlanItemArg("Review", StepStatus.InProgress))
            val note = handle.appendMessageCommit("first step", contractTs(1), turn.revertClock, todo)
            assertEquals(IndexedAgentCommit(head.headIndex + 1, StableMessageCommit("first step", todo = todo), contractTs(1)), note)
            assertEquals(contractTs(1), note.createdAt)
            assertEquals(listOf(note), storage.getCommitExact(note.index))
            assertEquals(head.copy(headIndex = note.index), storage.currentHead())
            assertEquals(turn, storage.currentMainTrackFrontier())

            val user = contractUser("concurrent")
            val (concurrentNote, userIndex) = coroutineScope {
                val append = async(Dispatchers.Default) {
                    handle.appendMessageCommit("second step", contractTs(2), turn.revertClock, todo = emptyList())
                }
                val write = async(Dispatchers.Default) {
                    storage.commitIfAt(turn.revertClock, turn.turnClock, turn.mainTrackIndex, listOf(user), contractTs(3))
                }
                append.await() to write.await()
            }
            assertEquals(setOf(note.index + 1, note.index + 2), setOf(concurrentNote.index, userIndex))
            assertEquals(turn.copy(mainTrackIndex = userIndex), storage.currentMainTrackFrontier())
            assertEquals(listOf(note, concurrentNote), storage.getCommitsIn(0..Int.MAX_VALUE, AgentCommitType.MessageCommitTypes))
            assertEquals(StableMessageCommit("second step", todo = emptyList()), concurrentNote.commit)
            assertEquals(listOf(user), storage.activeMessageWindowAt(storage.latestIndex(), turn.revertClock))
        } finally {
            fixture.close()
        }
    }

    test("message commits reject a stale revert clock without writing") {
        val fixture = fixtureFactory().invoke()
        try {
            val storage = fixture.primary
            val (_, turn) = storage.beginTurn()
            val note = storage.appendMessageCommit("discard this step", contractTs(1))
            val reverted = storage.revertTo(turn.revertClock, turn.turnClock, note.index - 1)
            val failure = assertFailsWith<RevertClockMismatchException> {
                storage.appendMessageCommit("stale step", contractTs(2), turn.revertClock)
            }
            assertEquals(turn.revertClock, failure.expected)
            assertEquals(reverted.revertClock, failure.actual)
            assertEquals(reverted, storage.currentHead())
            assertEquals(emptyList(), storage.getCommitsIn(0..Int.MAX_VALUE, AgentCommitType.MessageCommitTypes))
            val fresh = storage.appendMessageCommit("fresh step", contractTs(3), reverted.revertClock)
            assertEquals(reverted.headIndex + 1, fresh.index)
            assertEquals(turn.copy(revertClock = reverted.revertClock), storage.currentMainTrackFrontier())
        } finally {
            fixture.close()
        }
    }

    test("a trailing subagent creation moves the head but not the frontier and remains visible in history and retention") {
        val fixture = fixtureFactory().invoke()
        try {
            val storage = fixture.primary
            val writer = fixture.openHandle()
            val (_, turn) = storage.beginTurn()
            val user = contractUser("spawn")
            val index = storage.commitIfAt(turn.revertClock, turn.turnClock, turn.mainTrackIndex, listOf(user), contractTs(1))
            val frontier = turn.copy(mainTrackIndex = index)
            val spawn = StableSubagentCreatedEvent(AgentId(91), "Reviewer")
            val spawnIndex = writer.commitIfAt(turn.revertClock, turn.turnClock, null, listOf(spawn), contractTs(2))
            val head = storage.currentHead()

            assertEquals(index + 1, spawnIndex)
            assertEquals(TimelineHead(turn.revertClock, spawnIndex), head)
            assertEquals(frontier, storage.currentMainTrackFrontier())
            assertEquals(spawn, storage.getCommitExact(spawnIndex, AgentCommitType.IndexTypes).single().commit)
            assertEquals(listOf(user, spawn), storage.activeMessageWindowAt(head.headIndex, head.revertClock))
            assertEquals(listOf(user, spawn), storage.buildCompactionRetainedItems(head.headIndex, head.revertClock))
            val next = storage.commitIfAt(turn.revertClock, turn.turnClock, index, listOf(contractUser("next")), contractTs(3))
            assertEquals(spawnIndex + 1, next)
        } finally {
            fixture.close()
        }
    }

    test("work interval summaries count work records and message commits separately") {
        val fixture = fixtureFactory().invoke()
        try {
            val storage = fixture.primary
            val (_, turn) = storage.beginTurn()
            val first = storage.appendMessageCommit("first step", contractTs(5)).index
            val second = storage.appendMessageCommit("second step", contractTs(2)).index
            val retry = storage.commitIfAt(
                turn.revertClock, turn.turnClock, turn.mainTrackIndex, listOf(StableRetry(1, "retry")), contractTs(6),
            )
            val work = storage.commitIfAt(
                turn.revertClock, turn.turnClock, retry, listOf(contractWork("a"), contractWork("b")), contractTs(3),
            )
            val last = storage.appendMessageCommit("last step", contractTs(4)).index
            assertEquals(
                listOf(
                    WorkIntervalSummary(first, last, 2, contractTs(5), messageCommitCount = 3),
                    WorkIntervalSummary(first, second, 0, contractTs(5), messageCommitCount = 2),
                    WorkIntervalSummary(),
                    WorkIntervalSummary(work, work, 2, contractTs(3)),
                    WorkIntervalSummary(work, last, 2, contractTs(4), messageCommitCount = 1),
                ),
                storage.summarizeWorkIntervals(
                    listOf(
                        WorkIntervalRange(first, last),
                        WorkIntervalRange(first, second),
                        WorkIntervalRange(retry, retry),
                        WorkIntervalRange(work, work),
                        WorkIntervalRange(work, last),
                    ),
                ),
            )
        } finally {
            fixture.close()
        }
    }

    test("concurrent pending additions merge in commit order and reject stale clocks") {
        val fixture = fixtureFactory().invoke()
        try {
            val storage = fixture.primary
            val other = fixture.openHandle()
            val (_, turn) = storage.beginTurn()
            val initial = contractPending("initial")
            val first = contractPending("first")
            val second = contractPending("second")
            val initialIndex = storage.addPendingIfAt(turn.revertClock, turn.turnClock, initial, contractTs(1))
            val (firstIndex, secondIndex) = coroutineScope {
                val a = async(Dispatchers.Default) { storage.addPendingIfAt(turn.revertClock, turn.turnClock, first, contractTs(2)) }
                val b = async(Dispatchers.Default) { other.addPendingIfAt(turn.revertClock, turn.turnClock, second, contractTs(3)) }
                a.await() to b.await()
            }
            assertEquals(listOf(initial), storage.getUnstableAtOrNull(initialIndex))
            val merged = listOf(initial) + listOf(firstIndex to first, secondIndex to second).sortedBy { it.first }.map { it.second }
            val head = storage.currentHead()
            assertEquals(listOf(initialIndex + 1, initialIndex + 2), listOf(firstIndex, secondIndex).sorted())
            assertEquals(merged, storage.getUnstableAtOrNull(head.headIndex))
            assertEquals(turn.copy(mainTrackIndex = head.headIndex), storage.currentMainTrackFrontier())

            val (_, nextTurn) = other.beginTurn()
            assertFailsWith<MainTrackFrontierMismatchException> {
                storage.addPendingIfAt(turn.revertClock, turn.turnClock, first, contractTs(4))
            }
            val reverted = storage.revertTo(nextTurn.revertClock, nextTurn.turnClock, head.headIndex)
            assertFailsWith<RevertClockMismatchException> {
                other.addPendingIfAt(turn.revertClock, nextTurn.turnClock, second, contractTs(5))
            }
            assertEquals(reverted, storage.currentHead())
            assertEquals(merged, storage.getUnstableAtOrNull(head.headIndex))
            assertEquals(head.headIndex + 1, reverted.headIndex)
            assertEquals(emptyList(), storage.getUnstableAtOrNull(reverted.headIndex))
        } finally {
            fixture.close()
        }
    }

    test("only a model-visible stop after the cursor invalidates it, including within one group") {
        val fixture = fixtureFactory().invoke()
        try {
            val storage = fixture.primary
            val clock = storage.currentHead().revertClock
            storage.commitInitial(clock, listOf(contractSettings()), contractTs(0))
            val cursor = contractContinuation("before-stop", clock.value)
            val internal = StableError("tool failed", stopCommandId = "failed", modelVisible = false)
            val stop = StableError("interrupted", abortReason = TurnAbortReason.Interrupted, modelVisible = true)
            assertFalse(internal.invalidatesContinuation)
            assertFalse(internal.wasCancelled)
            assertFalse(stop.copy(modelVisible = false).invalidatesContinuation)
            assertTrue(stop.invalidatesContinuation)

            suspend fun append(vararg records: AgentCommit): Int {
                val (_, frontier) = storage.beginTurn()
                return storage.commitIfAt(
                    clock, frontier.turnClock, frontier.mainTrackIndex, records.toList(), contractTs(frontier.turnClock.value),
                )
            }
            val kept = append(cursor, internal)
            assertEquals(cursor, storage.latestActiveContinuation(clock.value, kept))
            val stopped = append(stop)
            assertNull(storage.latestActiveContinuation(clock.value, stopped))
            val hidden = append(StableError("later internal failure"))
            assertNull(storage.latestActiveContinuation(clock.value, hidden))
            assertEquals(cursor, storage.latestActiveContinuation(clock.value, kept))
            val replaced = contractContinuation("after-stop", clock.value)
            val after = append(stop, replaced)
            assertEquals(replaced, storage.latestActiveContinuation(clock.value, after))
            val before = append(replaced, stop)
            assertNull(storage.latestActiveContinuation(clock.value, before))
        } finally {
            fixture.close()
        }
    }

    test("a revert command records its automatic note as a system notice") {
        val fixture = fixtureFactory().invoke()
        try {
            val storage = fixture.primary
            val (head, turn) = storage.beginTurn()
            storage.appendMessageCommit("discard", contractTs(1))
            val next = storage.revertTo(turn.revertClock, turn.turnClock, head.headIndex, commandId = "revert-note")
            assertEquals(StableMessageCommit("History reverted.", systemNotice = true), storage.getCommitExact(next.headIndex).single().commit)
        } finally {
            fixture.close()
        }
    }

    test("settlement merges settings, pending records and trailing commits at one index") {
        val fixture = fixtureFactory().invoke()
        try {
            val storage = fixture.primary
            val other = fixture.openHandle()
            val (head, turn) = storage.beginTurn()
            val settings = contractSettings()
            storage.commitInitial(head.revertClock, listOf(settings), contractTs(0))
            val target = contractPending("target")
            val remaining = contractPending("remaining")
            storage.addPendingIfAt(turn.revertClock, turn.turnClock, target, contractTs(1))
            other.addPendingIfAt(turn.revertClock, turn.turnClock, remaining, contractTs(2))
            val renamed = settings.copy(name = "Renamed")
            val renameIndex = assertNotNull(
                other.patchSettingsIfAt(turn.revertClock, timestamp = contractTs(3)) { it.copy(name = renamed.name) },
            )
            val instructions = "Check the result"
            val completed = contractWork("completed")
            val continuation = contractContinuation("settled", turn.revertClock.value)
            val trailing = listOf(continuation, StableMessageCommit("Tool finished"))
            val timestamp = contractTs(4)
            val index = storage.settlePendingIfAt(
                turn.revertClock, turn.turnClock, target, completed, timestamp, trailing, patchSettings = { it.copy(instructions = instructions) },
            )
            val expected = listOf(UnstableSnapshot(listOf(remaining)), completed, renamed.copy(instructions = instructions)) + trailing

            assertEquals(renameIndex + 1, index)
            assertEquals(expected.mapIndexed { ordinal, commit -> IndexedAgentCommit(index, commit, timestamp, ordinal) }, storage.getCommitExact(index))
            assertEquals(renamed, storage.getSettingsAt(renameIndex))
            assertEquals(continuation, storage.latestActiveContinuation(turn.revertClock.value, index))
            assertFailsWith<PendingRecordMismatchException> {
                other.settlePendingIfAt(
                    turn.revertClock, turn.turnClock, target, completed, timestamp, trailing,
                    patchSettings = { error("A rejected settlement must not invoke the patch") },
                )
            }
            assertFailsWith<IllegalArgumentException> {
                other.settlePendingIfAt(
                    turn.revertClock, turn.turnClock, remaining, null, timestamp,
                    patchSettings = { it.copy(cwd = AgentCwd(ContractCwd.environmentId, "/different")) },
                )
            }
            assertEquals(index, storage.latestIndex())
            assertEquals(listOf(remaining), storage.getUnstableAtOrNull(index))
        } finally {
            fixture.close()
        }
    }

    test("settings patches preserve independent fields, reject stale clocks and binding changes, and skip empty writes") {
        val fixture = fixtureFactory().invoke()
        try {
            val storage = fixture.primary
            val other = fixture.openHandle()
            val (head, turn) = storage.beginTurn()
            val initial = contractSettings()
            storage.commitInitial(head.revertClock, listOf(initial), contractTs(0))
            val instructions = "Review"
            val user = contractUser("with-instructions")
            val (renameIndex, instructionsIndex) = coroutineScope {
                val rename = async(Dispatchers.Default) {
                    storage.patchSettingsIfAt(turn.revertClock, timestamp = contractTs(1)) { it.copy(name = "Renamed") }
                }
                val instructionsPatch = async(Dispatchers.Default) {
                    other.patchSettingsIfAt(turn.revertClock, turn.turnClock, listOf(user), contractTs(2)) { it.copy(instructions = instructions) }
                }
                assertNotNull(rename.await()) to assertNotNull(instructionsPatch.await())
            }
            val after = storage.currentHead()
            val patched = initial.copy(name = "Renamed", instructions = instructions)
            assertEquals(listOf(1, 2), listOf(renameIndex, instructionsIndex).sorted())
            assertEquals(patched, storage.getSettingsAt(after.headIndex))
            val batch = storage.getCommitExact(instructionsIndex)
            assertEquals(listOf(0, 1), batch.map { it.ordinal })
            assertEquals(instructions, (batch.first().commit as KodexAgentSettings).instructions)
            assertEquals(user, batch.last().commit)
            assertNull(storage.patchSettingsIfAt(turn.revertClock, timestamp = contractTs(3)) { null })
            assertNull(storage.patchSettingsIfAt(turn.revertClock, timestamp = contractTs(3)) { it.copy() })

            assertFailsWith<IllegalArgumentException> {
                storage.patchSettingsIfAt(turn.revertClock, timestamp = contractTs(3)) {
                    it.copy(runner = contractSettings(model = "another-model").runner)
                }
            }
            assertFailsWith<IllegalArgumentException> {
                storage.patchSettingsIfAt(
                    turn.revertClock, trailingCommits = listOf(initial), timestamp = contractTs(3),
                ) { null }
            }
            val (_, nextTurn) = other.beginTurn()
            assertFailsWith<MainTrackFrontierMismatchException> {
                storage.patchSettingsIfAt(turn.revertClock, turn.turnClock, timestamp = contractTs(4)) {
                    error("A stale turn must not invoke the patch")
                }
            }
            assertEquals(after, storage.currentHead())
            val reverted = storage.revertTo(nextTurn.revertClock, nextTurn.turnClock, after.headIndex)
            assertFailsWith<RevertClockMismatchException> {
                storage.patchSettingsIfAt(turn.revertClock, timestamp = contractTs(5)) {
                    error("A stale revert clock must not invoke the patch")
                }
            }
            val note = StableMessageCommit("Trailing only")
            val noteIndex = assertNotNull(storage.patchSettingsIfAt(
                reverted.revertClock, trailingCommits = listOf(note), timestamp = contractTs(6),
            ) { it })
            assertEquals(after.headIndex + 1, noteIndex)
            assertEquals(note, storage.getCommitExact(noteIndex).single().commit)
            assertEquals(patched, storage.getSettingsAt(noteIndex))
        } finally {
            fixture.close()
        }
    }

    test("replacePendingIfAt replaces a spawn at its original position and appends only the updated snapshot") {
        val fixture = fixtureFactory().invoke()
        try {
            val storage = fixture.primary
            val handle = fixture.openHandle()
            storage.commitInitial(storage.currentHead().revertClock, listOf(contractSettings("replace-pending")), contractTs(0))
            val (_, turn) = storage.beginTurn()
            val args = SpawnTerminalArguments("echo ready", "Run fixture", timeout = 5)
            val spawn = PendingSpawnTerminal("spawn", arguments = args)
            val await = PendingSpawnTerminalAwait(
                callId = spawn.callId,
                arguments = args,
                terminalId = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA"),
                startedAt = contractTs(5),
                timeoutAt = contractTs(10),
            )
            val oldSnapshot = UnstableSnapshot(listOf(contractPending("first"), spawn, contractPending("last")))
            val oldIndex = storage.commitIfAt(
                turn.revertClock, turn.turnClock, turn.mainTrackIndex, listOf(oldSnapshot), contractTs(1),
            )
            val earlier = storage.currentMainTrackFrontier()
            storage.commitIfAt(
                earlier.revertClock, earlier.turnClock, earlier.mainTrackIndex, listOf(contractUser("advanced")), contractTs(2),
            )
            val ask = storage.createAskUser(ContractQuestions, contractTs(3))
            val head = storage.currentHead()

            val newIndex = handle.replacePendingIfAt(turn.revertClock, turn.turnClock, spawn, await, contractTs(5))
            val newSnapshot = UnstableSnapshot(listOf(oldSnapshot.events.first(), await, oldSnapshot.events.last()))
            assertEquals(head.headIndex + 1, newIndex)
            assertEquals(IndexedAgentCommit(newIndex, newSnapshot, contractTs(5), ordinal = 0), storage.getCommitExact(newIndex).single())
            assertEquals(oldSnapshot.events, storage.getUnstableAtOrNull(oldIndex))
            assertEquals(newSnapshot.events, storage.getUnstableAtOrNull(newIndex))
            assertEquals(listOf(ask), storage.getAskUsersAt(newIndex))
            assertEquals(turn.copy(mainTrackIndex = newIndex), storage.currentMainTrackFrontier())
        } finally {
            fixture.close()
        }
    }

    test("replacePendingIfAt rejects wrong clocks and old records missing from the latest snapshot without a write") {
        val fixture = fixtureFactory().invoke()
        try {
            val storage = fixture.primary
            val (_, turn) = storage.beginTurn()
            val old = contractPending("target")
            val changed = contractPending("changed").copy(callId = old.callId)
            val replacement = contractPending("replacement").copy(callId = old.callId)

            assertFailsWith<PendingRecordMismatchException> {
                storage.replacePendingIfAt(turn.revertClock, turn.turnClock, old, replacement, contractTs(1))
            }
            assertEquals(-1, storage.currentHead().headIndex)
            storage.commitIfAt(
                turn.revertClock, turn.turnClock, null, listOf(UnstableSnapshot(listOf(old))), contractTs(2),
            )
            storage.commitIfAt(
                turn.revertClock, turn.turnClock, null, listOf(UnstableSnapshot(listOf(changed))), contractTs(3),
            )
            val head = storage.currentHead()
            val frontier = storage.currentMainTrackFrontier()
            assertFailsWith<RevertClockMismatchException> {
                storage.replacePendingIfAt(RevertClock(turn.revertClock.value + 1), turn.turnClock, changed, replacement, contractTs(4))
            }
            assertFailsWith<MainTrackFrontierMismatchException> {
                storage.replacePendingIfAt(turn.revertClock, TurnClock(turn.turnClock.value + 1), changed, replacement, contractTs(4))
            }
            assertFailsWith<PendingRecordMismatchException> {
                storage.replacePendingIfAt(turn.revertClock, turn.turnClock, old, replacement, contractTs(4))
            }
            assertEquals(head, storage.currentHead())
            assertEquals(frontier, storage.currentMainTrackFrontier())
            assertEquals(listOf(changed), storage.getUnstableAtOrNull(head.headIndex))
        } finally {
            fixture.close()
        }
    }

    test("concurrent replacePendingIfAt has one winner for the same old pending record") {
        val fixture = fixtureFactory().invoke()
        try {
            val storage = fixture.primary
            val handles = listOf(storage, fixture.openHandle())
            val (_, turn) = storage.beginTurn()
            val old = contractPending("target")
            val replacements = List(handles.size) { contractPending("replacement-$it").copy(callId = old.callId) }
            val index = storage.commitIfAt(
                turn.revertClock, turn.turnClock, null, listOf(UnstableSnapshot(listOf(old))), contractTs(1),
            )
            val results = coroutineScope {
                handles.zip(replacements).map { (handle, replacement) ->
                    async(Dispatchers.Default) {
                        runCatching {
                            handle.replacePendingIfAt(turn.revertClock, turn.turnClock, old, replacement, contractTs(2))
                        }
                    }
                }.awaitAll()
            }
            val winner = results.indexOfFirst { it.isSuccess }
            assertEquals(index + 1, results.single { it.isSuccess }.getOrThrow())
            assertTrue(results.single { it.isFailure }.exceptionOrNull() is PendingRecordMismatchException)
            assertEquals(index + 1, storage.currentHead().headIndex)
            assertEquals(listOf(replacements[winner]), storage.getUnstableAtOrNull(index + 1))
        } finally {
            fixture.close()
        }
    }

    test("concurrent commitIfAt at the same frontier has exactly one winner") {
        val fixture = fixtureFactory().invoke()
        try {
            val handles = List(8) { if (it == 0) fixture.primary else fixture.openHandle() }
            val (_, frontier) = handles.first().beginTurn()
            handles.first().commitIfAt(
                frontier.revertClock,
                frontier.turnClock,
                frontier.mainTrackIndex,
                listOf(contractSettings("cas")),
                contractTs(1L),
            )
            val contested = handles.first().currentMainTrackFrontier()
            val results = coroutineScope {
                handles.mapIndexed { idx, handle ->
                    async(Dispatchers.Default) {
                        runCatching {
                            handle.commitIfAt(
                                contested.revertClock,
                                contested.turnClock,
                                contested.mainTrackIndex,
                                listOf(contractUser("winner-$idx")),
                                contractTs(10L + idx),
                            )
                        }
                    }
                }.awaitAll()
            }
            assertEquals(1, results.count { it.getOrNull() == 1 }, "Exactly one concurrent frontier CAS must win")
            assertEquals(7, results.count { it.exceptionOrNull() is MainTrackFrontierMismatchException })
            assertEquals(contested.copy(mainTrackIndex = 1), fixture.primary.currentMainTrackFrontier())
            assertEquals(1, fixture.primary.currentHead().headIndex)
            assertEquals(1, fixture.primary.getCommitExact(1).size)
        } finally {
            fixture.close()
        }
    }

    test("concurrent beginTurn allocates distinct monotonic turnClocks and fences all earlier turns") {
        val fixture = fixtureFactory().invoke()
        try {
            val handles = List(8) { if (it == 0) fixture.primary else fixture.openHandle() }
            val started = coroutineScope {
                handles.map { handle -> async(Dispatchers.Default) { handle.beginTurn() } }.awaitAll()
            }
            val turnClocks = started.map { it.second.turnClock.value }.sorted()
            assertEquals((1L..8L).toList(), turnClocks)

            val writeResults = coroutineScope {
                started.mapIndexed { idx, (_, frontier) ->
                    async(Dispatchers.Default) {
                        runCatching {
                            handles[idx].commitIfAt(
                                frontier.revertClock,
                                frontier.turnClock,
                                frontier.mainTrackIndex,
                                listOf(contractUser("turn-${frontier.turnClock.value}")),
                                contractTs(20L + idx),
                            )
                        }
                    }
                }.awaitAll()
            }
            val winners = writeResults.withIndex().filter { it.value.isSuccess }
            assertEquals(1, winners.size, "Only the highest turn_clock may commit")
            assertEquals(TurnClock(8L), started[winners.single().index].second.turnClock)
            assertEquals(7, writeResults.count { it.exceptionOrNull() is MainTrackFrontierMismatchException })
            assertEquals(listOf(contractUser("turn-8")), fixture.primary.getCommitExact(0).map { it.commit })
        } finally {
            fixture.close()
        }
    }

    test("concurrent revertTo at the same revertClock has exactly one winner") {
        val fixture = fixtureFactory().invoke()
        try {
            val handles = List(6) { if (it == 0) fixture.primary else fixture.openHandle() }
            val (_, frontier) = handles.first().beginTurn()
            handles.first().commitIfAt(frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex, listOf(contractUser("base")), contractTs(1L))
            handles.first().commitIfAt(frontier.revertClock, frontier.turnClock, 0, listOf(contractUser("tail")), contractTs(2L))
            val results = coroutineScope {
                handles.map { handle ->
                    async(Dispatchers.Default) {
                        runCatching { handle.revertTo(frontier.revertClock, frontier.turnClock, 0) }
                    }
                }.awaitAll()
            }
            assertEquals(1, results.count { it.getOrNull() == TimelineHead(RevertClock(2L), 0) })
            assertEquals(5, results.count { it.exceptionOrNull() is RevertClockMismatchException })
            assertEquals(TimelineHead(RevertClock(2L), 0), fixture.primary.currentHead())
            assertEquals(MainTrackFrontier(RevertClock(2L), frontier.turnClock, 0), fixture.primary.currentMainTrackFrontier())
        } finally {
            fixture.close()
        }
    }

    test("concurrent revertTo vs commitIfAt serializes cleanly on revertClock") {
        val fixture = fixtureFactory().invoke()
        try {
            val writer = fixture.primary
            val reverter = fixture.openHandle()
            val (_, turn0) = writer.beginTurn()
            writer.commitIfAt(turn0.revertClock, turn0.turnClock, turn0.mainTrackIndex, listOf(contractUser("anchor")), contractTs(1L))
            repeat(8) { round ->
                val frontier = writer.currentMainTrackFrontier()
                val (writeResult, revertResult) = coroutineScope {
                    val w = async(Dispatchers.Default) {
                        runCatching {
                            writer.commitIfAt(
                                frontier.revertClock,
                                frontier.turnClock,
                                frontier.mainTrackIndex,
                                listOf(contractUser("race-$round")),
                                contractTs(10L + round),
                            )
                        }
                    }
                    val r = async(Dispatchers.Default) {
                        runCatching { reverter.revertTo(frontier.revertClock, frontier.turnClock, 0) }
                    }
                    w.await() to r.await()
                }
                val expectedHead = TimelineHead(RevertClock(frontier.revertClock.value + 1L), 0)
                assertEquals(expectedHead, revertResult.getOrThrow())
                if (writeResult.isFailure) {
                    assertTrue(writeResult.exceptionOrNull() is RevertClockMismatchException)
                } else {
                    assertEquals(1, writeResult.getOrThrow())
                }
                assertEquals(expectedHead, writer.currentHead())
                assertEquals(listOf(contractUser("anchor")), writer.getCommitsIn(0..Int.MAX_VALUE).map { it.commit })
            }
        } finally {
            fixture.close()
        }
    }

    test("concurrent A-track creates and answers preserve single answer winner and active turn frontier") {
        val fixture = fixtureFactory().invoke()
        try {
            val handles = List(8) { if (it == 0) fixture.primary else fixture.openHandle() }
            handles.first().commitInitial(
                handles.first().currentHead().revertClock,
                listOf(contractSettings("concurrent-asks")),
                contractTs(0L),
            )
            val (_, turnFrontier) = handles.first().beginTurn()
            assertEquals(
                1,
                handles.first().commitIfAt(
                    turnFrontier.revertClock,
                    turnFrontier.turnClock,
                    turnFrontier.mainTrackIndex,
                    listOf(contractUser("before-asks")),
                    contractTs(1L),
                ),
            )
            val preAskFrontier = handles.first().currentMainTrackFrontier()
            val asks = coroutineScope {
                handles.mapIndexed { idx, handle ->
                    async(Dispatchers.Default) {
                        handle.createAskUser(
                            ContractQuestions,
                            contractTs(10L + idx),
                            AskUserDeliveryMode.SynchronousCli,
                            preAskFrontier.revertClock,
                        )
                    }
                }.awaitAll()
            }
            assertEquals((1..8).map(::AskId).toSet(), asks.map { it.askId }.toSet())
            assertEquals(9, fixture.primary.currentHead().headIndex)
            assertEquals(preAskFrontier, fixture.primary.currentMainTrackFrontier())

            // Active turn's main-track write still succeeds at preAskFrontier and allocates headIndex + 1 = 10.
            assertEquals(
                10,
                handles.first().commitIfAt(
                    preAskFrontier.revertClock,
                    preAskFrontier.turnClock,
                    preAskFrontier.mainTrackIndex,
                    listOf(contractUser("after-asks")),
                    contractTs(30L),
                ),
            )
            assertEquals(10, fixture.primary.currentMainTrackFrontier().mainTrackIndex)

            val targetAsk = asks.first().askId
            val answerResults = coroutineScope {
                handles.take(6).mapIndexed { idx, handle ->
                    async(Dispatchers.Default) {
                        runCatching {
                            handle.answerAskUser(
                                targetAsk,
                                contractAnswer("choice-$idx"),
                                contractTs(40L + idx),
                                preAskFrontier.revertClock,
                            )
                        }
                    }
                }.awaitAll()
            }
            assertEquals(1, answerResults.count { it.isSuccess })
            assertEquals(5, answerResults.count { it.exceptionOrNull() is AskUserAlreadyAnswered })
            assertEquals(11, fixture.primary.currentHead().headIndex)
            assertEquals(10, fixture.primary.currentMainTrackFrontier().mainTrackIndex)
        } finally {
            fixture.close()
        }
    }

    test("cancelAskUser fences stale requests and only transitions pending entries") {
        val fixture = fixtureFactory().invoke()
        try {
            val storage = fixture.primary
            storage.commitInitial(storage.currentHead().revertClock, listOf(contractSettings("cancel-ask")), contractTs(0L))
            val pending = storage.createAskUser(ContractQuestions, contractTs(1L))
            assertTrue(pending.isPending)
            val toAnswer = storage.createAskUser(ContractQuestions, contractTs(2L))
            val answered = storage.answerAskUser(toAnswer.askId, contractAnswer("yes"), contractTs(3L))
            assertFalse(answered.isPending)

            val frontier = storage.currentMainTrackFrontier()
            val before = storage.currentHead()
            val reason = AskUserCancellationReason.WaiterDisconnected
            val stale = RevertClock(before.revertClock.value - 1)
            for (askId in listOf(pending.askId, answered.askId, AskId(9999))) {
                val mismatch = assertFailsWith<RevertClockMismatchException> {
                    storage.cancelAskUser(askId, reason, contractTs(4L), stale)
                }
                assertEquals(before.revertClock, mismatch.actual)
            }
            assertEquals(before, storage.currentHead())
            assertEquals(listOf(pending, answered), storage.getAskUsersAt(before.headIndex))

            val cancelled = assertNotNull(storage.cancelAskUser(pending.askId, reason, contractTs(5L), before.revertClock))
            assertEquals(pending.copy(cancelled = AskUserCancellation(reason, contractTs(5L), resolvedEpoch = before.revertClock)), cancelled)
            assertFalse(cancelled.isPending)
            val after = storage.currentHead()
            assertEquals(before.copy(headIndex = before.headIndex + 1), after)
            assertEquals(listOf(AskUserSnapshot(listOf(cancelled, answered))), storage.getCommitExact(after.headIndex).map { it.commit })
            assertEquals(frontier, storage.currentMainTrackFrontier())

            val otherReason = AskUserCancellationReason.AgentCompleted
            for (askId in listOf(cancelled.askId, answered.askId, AskId(9999))) {
                assertNull(storage.cancelAskUser(askId, otherReason, contractTs(6L)))
            }
            assertFailsWith<AskUserAlreadyCancelled> { storage.answerAskUser(cancelled.askId, contractAnswer("too late")) }
            assertFailsWith<AskUserAlreadyAnswered> { storage.answerAskUser(answered.askId, contractAnswer("duplicate")) }
            assertEquals(after, storage.currentHead())
            assertEquals(after.headIndex, storage.latestIndexFlow.value)
            assertEquals(listOf(cancelled, answered), storage.getAskUsersAt(after.headIndex))
        } finally {
            fixture.close()
        }
    }

    test("cancelPendingAskUsers appends one snapshot for all pending entries and none when already closed") {
        val fixture = fixtureFactory().invoke()
        try {
            val storage = fixture.primary
            val reason = AskUserCancellationReason.AgentCompleted
            val emptyHead = storage.currentHead()
            assertTrue(storage.cancelPendingAskUsers(reason, contractTs(1L)).isEmpty())
            assertEquals(emptyHead, storage.currentHead())

            storage.commitInitial(emptyHead.revertClock, listOf(contractSettings("cancel-pending-asks")), contractTs(1L))
            val first = storage.createAskUser(ContractQuestions, contractTs(2L))
            val toAnswer = storage.createAskUser(ContractQuestions, contractTs(3L))
            val answered = storage.answerAskUser(toAnswer.askId, contractAnswer("yes"), contractTs(4L))
            val toCancel = storage.createAskUser(ContractQuestions, contractTs(5L))
            val previouslyCancelled = assertNotNull(
                storage.cancelAskUser(toCancel.askId, AskUserCancellationReason.WaiterDisconnected, contractTs(6L)),
            )
            val last = storage.createAskUser(ContractQuestions, contractTs(7L), AskUserDeliveryMode.SynchronousCli)

            val frontier = storage.currentMainTrackFrontier()
            val before = storage.currentHead()
            val cancellation = AskUserCancellation(reason, contractTs(8L), resolvedEpoch = before.revertClock)
            val expected = listOf(first.copy(cancelled = cancellation), last.copy(cancelled = cancellation))
            assertEquals(expected, storage.cancelPendingAskUsers(reason, cancellation.cancelledAt))
            val after = storage.currentHead()
            assertEquals(before.copy(headIndex = before.headIndex + 1), after)
            val expectedSnapshot = AskUserSnapshot(listOf(expected.first(), answered, previouslyCancelled, expected.last()))
            val commit = storage.getCommitExact(after.headIndex).single()
            assertEquals(expectedSnapshot, commit.commit)
            assertEquals(cancellation.cancelledAt, commit.createdAt)
            assertEquals(listOf(first, answered, previouslyCancelled, last), storage.getAskUsersAt(before.headIndex))
            assertEquals(frontier, storage.currentMainTrackFrontier())

            val allCommits = storage.getCommitsIn(0..Int.MAX_VALUE)
            assertTrue(storage.cancelPendingAskUsers(reason, contractTs(9L)).isEmpty())
            assertEquals(allCommits, storage.getCommitsIn(0..Int.MAX_VALUE))
            assertEquals(after, storage.currentHead())
            assertEquals(after.headIndex, storage.latestIndexFlow.value)
        } finally {
            fixture.close()
        }
    }

    test("concurrent answer and cancellation allow only one terminal transition") {
        val fixture = fixtureFactory().invoke()
        try {
            val storage = fixture.primary
            val other = fixture.openHandle()
            storage.commitInitial(storage.currentHead().revertClock, listOf(contractSettings("concurrent-cancel")), contractTs(0L))
            val pending = storage.createAskUser(ContractQuestions, contractTs(1L))
            val before = storage.currentHead()
            val (answer, cancellation) = coroutineScope {
                val answering = async(Dispatchers.Default) {
                    runCatching { storage.answerAskUser(pending.askId, contractAnswer("yes"), contractTs(2L)) }
                }
                val cancelling = async(Dispatchers.Default) {
                    other.cancelAskUser(pending.askId, AskUserCancellationReason.WaiterDisconnected, contractTs(3L))
                }
                answering.await() to cancelling.await()
            }
            val winner = if (cancellation == null) {
                answer.getOrThrow().also { assertNotNull(it.answer) }
            } else {
                assertTrue(answer.exceptionOrNull() is AskUserAlreadyCancelled)
                cancellation
            }
            assertFalse(winner.isPending)
            assertEquals(before.copy(headIndex = before.headIndex + 1), storage.currentHead())
            assertEquals(listOf(winner), storage.getAskUsersAt(before.headIndex + 1))
        } finally {
            fixture.close()
        }
    }

    test("concurrent settlePendingIfAt merges distinct records and allows exactly one winner per duplicate target") {
        val fixture = fixtureFactory().invoke()
        try {
            val handles = List(6) { if (it == 0) fixture.primary else fixture.openHandle() }
            val (_, frontier) = handles.first().beginTurn()
            val pendingRecords = List(4) { contractPending("distinct-$it") }
            val contested = contractPending("contested")
            handles.first().commitIfAt(
                frontier.revertClock,
                frontier.turnClock,
                frontier.mainTrackIndex,
                listOf(UnstableSnapshot(pendingRecords + contested)),
                contractTs(1L),
            )

            // 4 distinct pending records settle concurrently and merge without dropping each other.
            val mergedIndices = coroutineScope {
                pendingRecords.mapIndexed { idx, record ->
                    async(Dispatchers.Default) {
                        handles[idx].settlePendingIfAt(
                            frontier.revertClock,
                            frontier.turnClock,
                            record,
                            contractWork("done-$idx"),
                            contractTs(10L + idx),
                        )
                    }
                }.awaitAll()
            }
            assertEquals(listOf(1, 2, 3, 4), mergedIndices.sorted())
            assertEquals(listOf(contested), fixture.primary.getUnstableAtOrNull(4))

            // 6 handles race to settle the same remaining pending record: exactly one wins.
            val contestedResults = coroutineScope {
                handles.mapIndexed { idx, handle ->
                    async(Dispatchers.Default) {
                        runCatching {
                            handle.settlePendingIfAt(
                                frontier.revertClock,
                                frontier.turnClock,
                                contested,
                                contractWork("contested-$idx"),
                                contractTs(20L + idx),
                            )
                        }
                    }
                }.awaitAll()
            }
            assertEquals(1, contestedResults.count { it.getOrNull() == 5 })
            assertEquals(5, contestedResults.count { it.exceptionOrNull() is PendingRecordMismatchException })
            assertEquals(emptyList(), fixture.primary.getUnstableAtOrNull(5))
            assertNull(fixture.primary.latestActiveContinuation(frontier.revertClock.value, 5))
        } finally {
            fixture.close()
        }
    }

    test("revertTo atomically cancels only retained pending SynchronousCli asks without moving mainTrackIndex") {
        val fixture = fixtureFactory().invoke()
        try {
            val storage = fixture.primary
            val (_, turn) = storage.beginTurn()
            storage.commitInitial(turn.revertClock, listOf(contractSettings("revert-sync-ask")), contractTs(1L))
            val u0 = storage.commitIfAt(turn.revertClock, turn.turnClock, 0, listOf(contractUser("base")), contractTs(2L))
            val syncAsk = storage.createAskUser(ContractQuestions, contractTs(3L), AskUserDeliveryMode.SynchronousCli)
            val asyncAsk = storage.createAskUser(ContractQuestions, contractTs(4L), AskUserDeliveryMode.SteerTurn)
            val boundary = storage.currentHead().headIndex
            val afterIdx = storage.commitIfAt(turn.revertClock, turn.turnClock, u0, listOf(contractUser("discarded")), contractTs(5L))
            assertTrue(afterIdx > boundary)

            val reverted = storage.revertTo(turn.revertClock, turn.turnClock, boundary)
            assertEquals(RevertClock(turn.revertClock.value + 1L), reverted.revertClock)
            assertEquals(boundary + 1, reverted.headIndex)
            assertEquals(
                MainTrackFrontier(reverted.revertClock, turn.turnClock, u0),
                storage.currentMainTrackFrontier(),
            )
            val cancelCommit = storage.getCommitExact(reverted.headIndex).single()
            val snapshot = cancelCommit.commit as AskUserSnapshot
            val cancelledSync = snapshot.entries.single { it.askId == syncAsk.askId }
            val preservedAsync = snapshot.entries.single { it.askId == asyncAsk.askId }
            assertEquals(AskUserCancellationReason.WaiterDisconnected, cancelledSync.cancelled?.reason)
            assertEquals(cancelCommit.createdAt, cancelledSync.cancelled?.cancelledAt)
            assertFalse(cancelledSync.isPending)
            assertTrue(preservedAsync.isPending)
            assertEquals(asyncAsk, preservedAsync)

            // Answering the preserved SteerTurn ask still succeeds in the new generation.
            val answered = storage.answerAskUser(asyncAsk.askId, contractAnswer("ok"), contractTs(6L), reverted.revertClock)
            assertEquals("ok", answered.answer?.response?.answers?.get("q1")?.answers?.single())

            // Case 3: no pending sync asks -> zero append, headIndex stays unchanged.
            val beforeNoSync = storage.currentHead()
            val afterNoSync = storage.revertTo(beforeNoSync.revertClock, turn.turnClock, beforeNoSync.headIndex)
            assertEquals(RevertClock(beforeNoSync.revertClock.value + 1L), afterNoSync.revertClock)
            assertEquals(beforeNoSync.headIndex, afterNoSync.headIndex)
        } finally {
            fixture.close()
        }
    }

    test("commitIfAt replayThrough fences non-main-track clean event drift without rejecting AskUser or message commits") {
        val fixture = fixtureFactory().invoke()
        try {
            val storage = fixture.primary
            val writer = fixture.openHandle()
            storage.commitInitial(storage.currentHead().revertClock, listOf(contractSettings("replay-through")), contractTs(0))
            val (_, turn) = storage.beginTurn()
            val userIdx = storage.commitIfAt(turn.revertClock, turn.turnClock, turn.mainTrackIndex, listOf(contractUser("base")), contractTs(1))

            // Non-null replayThrough requires a non-null mainTrackIndex and replayThrough >= mainTrackIndex.
            assertFailsWith<IllegalArgumentException> {
                storage.commitIfAt(turn.revertClock, turn.turnClock, null, listOf(contractUser("bad")), contractTs(2), replayThrough = userIdx)
            }
            assertFailsWith<IllegalArgumentException> {
                storage.commitIfAt(turn.revertClock, turn.turnClock, userIdx, listOf(contractUser("bad")), contractTs(2), replayThrough = userIdx - 1)
            }

            // Unrelated AskUser and message commits after replayThrough must NOT trigger false drift rejection.
            val frozenHead1 = storage.currentHead()
            writer.createAskUser(ContractQuestions, contractTs(3), AskUserDeliveryMode.SteerTurn, frozenHead1.revertClock)
            writer.appendMessageCommit("progress note", contractTs(4), frozenHead1.revertClock)
            assertTrue(storage.currentHead().headIndex > frozenHead1.headIndex)
            val afterNonClean = storage.commitIfAt(
                turn.revertClock,
                turn.turnClock,
                userIdx,
                listOf(contractUser("allowed-after-ask-and-note")),
                contractTs(5),
                replayThrough = frozenHead1.headIndex,
            )
            assertTrue(afterNonClean > frozenHead1.headIndex)

            // A concurrent EventSubagentCreated (CleanEventTypes intersect NonMainTrackTypes) after replayThrough MUST reject.
            val frozenHead2 = storage.currentHead()
            val spawnIndex = writer.commitIfAt(
                turn.revertClock,
                turn.turnClock,
                null,
                listOf(StableSubagentCreatedEvent(AgentId(92), "Worker")),
                contractTs(6),
            )
            assertEquals(afterNonClean, storage.currentMainTrackFrontier().mainTrackIndex)
            assertEquals(spawnIndex, storage.currentHead().headIndex)
            val driftError = assertFailsWith<MainTrackFrontierMismatchException> {
                storage.commitIfAt(
                    turn.revertClock,
                    turn.turnClock,
                    afterNonClean,
                    listOf(contractUser("must-reject-on-subagent-drift")),
                    contractTs(7),
                    replayThrough = frozenHead2.headIndex,
                )
            }
            assertEquals(frozenHead2.headIndex, driftError.expectedReplayThrough)
            assertEquals(spawnIndex, driftError.actualHeadIndex)
            assertEquals(spawnIndex, storage.currentHead().headIndex)

            // Retrying with the refreshed replayThrough succeeds.
            val afterRetry = storage.commitIfAt(
                turn.revertClock,
                turn.turnClock,
                afterNonClean,
                listOf(contractUser("retry-with-fresh-replay-bound")),
                contractTs(8),
                replayThrough = spawnIndex,
            )
            assertEquals(spawnIndex + 1, afterRetry)
        } finally {
            fixture.close()
        }
    }

    test("createAskUser rejects a stale epoch without allocating AskId or writing snapshots") {
        val fixture = fixtureFactory().invoke()
        try {
            val storage = fixture.primary
            storage.commitInitial(storage.currentHead().revertClock, listOf(contractSettings("ask-epoch")), contractTs(2L))
            val first = storage.createAskUser(ContractQuestions, contractTs(3L))
            assertEquals(AskId(1), first.askId)

            val headBeforeReject = storage.currentHead()
            assertFailsWith<RevertClockMismatchException> {
                storage.createAskUser(ContractQuestions, contractTs(5L), expectedRevertClock = RevertClock(headBeforeReject.revertClock.value + 1))
            }
            assertEquals(headBeforeReject, storage.currentHead())
            assertEquals(listOf(first), storage.getAskUsersAt(headBeforeReject.headIndex))

            val second = storage.createAskUser(ContractQuestions, contractTs(8L), expectedRevertClock = headBeforeReject.revertClock)
            assertEquals(AskId(2), second.askId)
        } finally {
            fixture.close()
        }
    }

    test("sourced Ask creation is atomic across handles and preserves the answer on replay") {
        val fixture = fixtureFactory().invoke()
        try {
            val storage = fixture.primary
            val epoch = storage.currentHead().revertClock
            storage.commitInitial(epoch, listOf(contractSettings("ask-source")), contractTs(1L))
            val other = fixture.openHandle()
            val source = AskUserSource.AcpNative("session", "call\u0000raw")
            val start = storage.currentHead()
            val results = coroutineScope {
                listOf(storage, other).map { writer ->
                    async(Dispatchers.Default) {
                        writer.createAskUser(ContractQuestions, contractTs(2L), AskUserDeliveryMode.SteerTurn, epoch, source)
                    }
                }.awaitAll()
            }
            assertEquals(1, results.count { it.created })
            val entry = results.first().entry
            assertEquals(listOf(entry, entry), results.map { it.entry })
            assertEquals(source, entry.source)
            assertEquals(start.headIndex + 1, storage.currentHead().headIndex)

            val answered = storage.answerAskUser(entry.askId, RequestUserInputResponse(emptyMap()), contractTs(3L), epoch)
            val beforeReplay = storage.currentHead()
            val replay = other.createAskUser(ContractQuestions, contractTs(4L), AskUserDeliveryMode.SteerTurn, epoch, source)
            assertEquals(AskUserCreation(answered, created = false), replay)
            assertEquals(beforeReplay, storage.currentHead())

            for ((index, distinctSource) in listOf(source.copy(toolCallId = "callraw"), source.copy(externalSessionId = "other")).withIndex()) {
                val fresh = other.createAskUser(
                    ContractQuestions, contractTs(5L + index), AskUserDeliveryMode.SteerTurn, epoch, distinctSource,
                )
                assertTrue(fresh.created)
                assertEquals(AskId(2 + index), fresh.entry.askId)
            }
        } finally {
            fixture.close()
        }
    }
}
