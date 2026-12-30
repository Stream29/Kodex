package io.github.stream29.kodex.app.history.contract.item

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import kotlin.time.Duration

/**
 * One answered `ask_user` event (`StableAskUserEvent`) which always renders in full and breaks
 * automatic work folding.
 * @throws IllegalArgumentException if [index] is not positive or [elapsed] is negative/infinite.
 */
public data class RequestUserInputHistoryItemViewModel(
    public val index: Long,
    public val event: StableAskUserEvent,
    public val elapsed: Duration,
    public val agentId: AgentId,
) : HistoryItemViewModel {
    init {
        requireHistoryItemIndex(index)
        requireHistoryItemElapsed(elapsed)
    }
}

/**
 * Shared read-only display classification for a recorded [RequestUserInputAnswer].
 * Computed on demand from the answer and its [RequestUserInputQuestion]; never stored back.
 */
public enum class HistoryAnswerKind {
    Skipped,
    Empty,
    HiddenEmpty,
    Hidden,
    Visible,
}

/**
 * Classifies one present [RequestUserInputAnswer] against its [question] for read-only display.
 *
 * When [RequestUserInputAnswer.answers] is empty and [RequestUserInputAnswer.userNote] is `null`,
 * [RequestUserInputAnswer.skipped] yields [HistoryAnswerKind.Skipped]; otherwise
 * [RequestUserInputQuestion.isSecret] yields [HistoryAnswerKind.HiddenEmpty] or
 * [HistoryAnswerKind.Empty]. When any answer item or non-null note is present, only
 * [RequestUserInputQuestion.isSecret] decides between [HistoryAnswerKind.Hidden] and
 * [HistoryAnswerKind.Visible], even if [RequestUserInputAnswer.skipped] is also set.
 * Do not call for a missing answer.
 */
public expect fun RequestUserInputAnswer.historyAnswerKind(
    question: RequestUserInputQuestion,
): HistoryAnswerKind
