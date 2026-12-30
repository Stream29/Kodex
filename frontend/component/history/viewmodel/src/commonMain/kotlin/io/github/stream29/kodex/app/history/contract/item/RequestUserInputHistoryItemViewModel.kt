package io.github.stream29.kodex.app.history.contract.item

import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion

public actual fun RequestUserInputAnswer.historyAnswerKind(
    question: RequestUserInputQuestion,
): HistoryAnswerKind = when {
    answers.isEmpty() && userNote == null -> when {
        skipped -> HistoryAnswerKind.Skipped
        question.isSecret -> HistoryAnswerKind.HiddenEmpty
        else -> HistoryAnswerKind.Empty
    }
    question.isSecret -> HistoryAnswerKind.Hidden
    else -> HistoryAnswerKind.Visible
}
