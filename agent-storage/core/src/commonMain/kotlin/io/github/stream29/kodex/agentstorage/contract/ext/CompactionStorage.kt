package io.github.stream29.kodex.agentstorage.contract.ext

import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserAnswer
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionCheckpoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuationInvalid
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSummaryCompaction
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlin.time.Instant

/** Appends one compaction output, updated settings, metadata, and continuation record at a single index. */
public actual suspend fun MutableKodexAgentStorage.appendCompaction(
    output: CompactionCheckpoint,
    timestamp: Instant,
    nextWindowId: String,
    previousSettings: KodexAgentSettings,
    continuation: StableContinuation?,
): Int {
    val nextSettings = previousSettings.copy(
        windowNumber = previousSettings.windowNumber + 1,
        firstWindowId = previousSettings.firstWindowId,
        previousWindowId = previousSettings.windowId,
        windowId = nextWindowId,
    )
    return commit(
        listOf(
            output,
            nextSettings,
            LlmRequestMeta.Compaction(0L),
            continuation ?: StableContinuationInvalid(
                reason = if (output is StableSummaryCompaction) "compaction_summary" else "compaction",
            ),
        ),
        timestamp,
    )
}

public actual suspend fun MutableKodexAgentStorage.createAskUser(
    questions: RequestUserInputArgs,
    timestamp: Instant,
    deliveryMode: AskUserDeliveryMode,
): AskUserEntry {
    val currentLatest = latestIndex()
    require(currentLatest >= 0) { "AskUser updates require an existing state index." }
    val existing = getAskUsersAt(currentLatest)
    val nextAskId = AskId((existing.maxOfOrNull { it.askId.value } ?: 0) + 1)
    val created = AskUserEntry(
        askId = nextAskId,
        questions = questions,
        answer = null,
        createdAt = timestamp,
        deliveryMode = deliveryMode,
    )
    commit(listOf(AskUserSnapshot(existing + created)), timestamp)
    return created
}

public actual suspend fun MutableKodexAgentStorage.answerAskUser(
    askId: AskId,
    response: RequestUserInputResponse,
    timestamp: Instant,
): AskUserEntry {
    val currentLatest = latestIndex()
    require(currentLatest >= 0) { "AskUser updates require an existing state index." }
    val existing = getAskUsersAt(currentLatest)
    val entryIndex = existing.indexOfFirst { it.askId == askId }
    if (entryIndex < 0) throw AskUserEntryNotFound(askId)
    val target = existing[entryIndex]
    if (target.answer != null) throw AskUserAlreadyAnswered(askId)

    val answeredEntry = target.copy(
        answer = AskUserAnswer(
            response = response,
            answeredAt = timestamp,
        ),
    )
    val updatedEntries = existing.toMutableList().apply {
        set(entryIndex, answeredEntry)
    }
    commit(
        listOf(AskUserSnapshot(updatedEntries)),
        timestamp,
    )
    return answeredEntry
}
