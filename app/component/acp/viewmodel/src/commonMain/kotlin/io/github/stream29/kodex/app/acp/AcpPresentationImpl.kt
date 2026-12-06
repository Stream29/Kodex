package io.github.stream29.kodex.app.acp

import io.github.stream29.kodex.acp.contract.AcpAskUserEntry
import io.github.stream29.kodex.acp.contract.AcpPromptPart
import io.github.stream29.kodex.acp.contract.QueuedAcpPrompt

public actual fun acpAnsweredQuestions(entry: AcpAskUserEntry): List<AcpAnsweredQuestionPresentation> =
    entry.arguments.questions.map { question ->
        val values = entry.answer?.answers?.get(question.id)?.answers.orEmpty()
        val answers = if (question.isSecret && values.isNotEmpty()) {
            listOf(AcpAnsweredValuePresentation("[hidden]", description = null, isOther = false, isSecret = true))
        } else values.map { value ->
            val option = question.options?.firstOrNull { it.label == value }
            AcpAnsweredValuePresentation(
                value, option?.description, isOther = !question.options.isNullOrEmpty() && option == null, isSecret = false,
            )
        }
        AcpAnsweredQuestionPresentation(question.header, question.question, answers)
    }

public actual fun acpQueuedPromptPreview(prompt: QueuedAcpPrompt): String =
    prompt.parts.joinToString("\n") {
        when (it) {
            is AcpPromptPart.Text -> it.text
            is AcpPromptPart.Image -> "[image]"
        }
    }
