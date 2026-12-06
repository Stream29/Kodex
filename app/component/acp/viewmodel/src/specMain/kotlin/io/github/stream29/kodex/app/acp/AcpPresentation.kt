package io.github.stream29.kodex.app.acp

import io.github.stream29.kodex.acp.contract.AcpAskUserEntry
import io.github.stream29.kodex.acp.contract.AcpAskUserQuestion
import io.github.stream29.kodex.acp.contract.QueuedAcpPrompt

public data class AcpAnsweredValuePresentation(
    public val label: String,
    public val description: String?,
    public val isOther: Boolean,
    public val isSecret: Boolean,
)

public data class AcpAnsweredQuestionPresentation(
    public val header: String,
    public val question: String,
    public val answers: List<AcpAnsweredValuePresentation>,
)

/** Answers to secret questions contain no original value or option metadata. */
public expect fun acpAnsweredQuestions(entry: AcpAskUserEntry): List<AcpAnsweredQuestionPresentation>

/** Ordered text and image placeholders; no encoded attachment data. */
public expect fun acpQueuedPromptPreview(prompt: QueuedAcpPrompt): String

/** A question with no advertised options always accepts free text. */
public inline val AcpAskUserQuestion.allowsOtherAnswer: Boolean get() = options.isNullOrEmpty() || isOther
