package io.github.stream29.kodex.frontend.component.history.view

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.app.history.contract.item.HistoryAnswerKind
import io.github.stream29.kodex.app.history.contract.item.historyAnswerKind
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds

@Composable
public actual fun HistoryRequestUserInputContent(
    event: StableAskUserEvent, elapsed: Duration?, renderer: HistoryFormRenderer,
) {
    renderer.Frame {
        event.requestUserInputHistoryRows(elapsed).forEach { renderer.Row(it) }
    }
}

public actual fun StableAskUserEvent.requestUserInputHistoryRows(
    elapsed: Duration?,
): List<RequestUserInputHistoryRowModel> = buildList {
    val elapsedSuffix = elapsed?.historyElapsedSuffix().orEmpty()
    if (arguments.questions.isEmpty()) {
        add(
            RequestUserInputHistoryRowModel(
                value = "Answered question" + elapsedSuffix,
                role = RequestUserInputHistoryRowRole.Header,
            ),
        )
    } else {
        val answered = response.answers
        arguments.questions.forEachIndexed { index, question ->
            add(
                RequestUserInputHistoryRowModel(
                    value = (if (question.header.isBlank()) question.question else "${question.header}: ${question.question}") +
                        if (index == 0) elapsedSuffix else "",
                    role = RequestUserInputHistoryRowRole.Header,
                ),
            )
            answered[question.id]?.let { answer ->
                addAll(answer.readOnlyRows(question))
            }
        }
    }
}

private fun RequestUserInputAnswer.readOnlyRows(
    question: RequestUserInputQuestion,
): List<RequestUserInputHistoryRowModel> {
    when (historyAnswerKind(question)) {
        HistoryAnswerKind.Skipped -> return listOf(supportingPlainRow("Skipped"))
        HistoryAnswerKind.Empty, HistoryAnswerKind.HiddenEmpty -> return emptyList()
        HistoryAnswerKind.Hidden -> return freeFormRows("[hidden]")
        HistoryAnswerKind.Visible -> Unit
    }
    val note = userNote

    val options = question.options.orEmpty()
    if (note != null) {
        return buildList {
            if (options.isEmpty()) {
                answers.forEach { value -> addAll(freeFormRows(value)) }
                addAll(freeFormRows(note))
            } else {
                answers.forEach { value ->
                    add(selectedOptionRow(value))
                    options
                        .firstOrNull { option -> option.label == value }
                        ?.description
                        ?.takeIf(String::isNotBlank)
                        ?.let { description -> add(optionDescriptionRow(description)) }
                }
                add(supportingPlainRow("Other"))
                addAll(freeFormRows(note))
            }
        }
    }

    if (options.isEmpty()) {
        return buildList {
            answers.forEach { value ->
                addAll(freeFormRows(value.removePrefix(UserNotePrefix)))
            }
        }
    }

    return buildList {
        var renderedOther = false
        answers.forEach { value ->
            val matchedOption = options.firstOrNull { option -> option.label == value }
            when {
                matchedOption != null -> {
                    add(selectedOptionRow(value))
                    matchedOption.description
                        .takeIf(String::isNotBlank)
                        ?.let { description -> add(optionDescriptionRow(description)) }
                }
                value.startsWith(UserNotePrefix) -> {
                    if (!renderedOther) {
                        add(supportingPlainRow("Other"))
                        renderedOther = true
                    }
                    addAll(freeFormRows(value.removePrefix(UserNotePrefix)))
                }
                else -> add(selectedOptionRow(value))
            }
        }
    }
}

internal fun supportingPlainRow(value: String): RequestUserInputHistoryRowModel =
    RequestUserInputHistoryRowModel(
        value = value,
        role = RequestUserInputHistoryRowRole.Supporting,
        kind = HistoryFormValueKind.Plain,
    )

private fun optionDescriptionRow(description: String): RequestUserInputHistoryRowModel =
    RequestUserInputHistoryRowModel(
        value = description,
        role = RequestUserInputHistoryRowRole.Supporting,
        kind = HistoryFormValueKind.OptionDescription,
    )

internal fun selectedOptionRow(label: String): RequestUserInputHistoryRowModel =
    RequestUserInputHistoryRowModel(
        value = label,
        role = RequestUserInputHistoryRowRole.Body,
        kind = HistoryFormValueKind.SelectedOption,
    )

internal fun freeFormRows(value: String): List<RequestUserInputHistoryRowModel> =
    listOf(
        RequestUserInputHistoryRowModel(
            value = value,
            role = RequestUserInputHistoryRowRole.Body,
            kind = HistoryFormValueKind.FreeText,
        ),
    )

public actual fun Duration.roundToMilliseconds(): Duration {
    if (!isFinite()) return this
    val ms = inWholeMilliseconds
    val remainder = this - ms.milliseconds
    return (ms + when {
        remainder >= 500.microseconds -> 1
        remainder <= (-500).microseconds -> -1
        else -> 0
    }).milliseconds
}

private const val UserNotePrefix: String = "user_note: "
