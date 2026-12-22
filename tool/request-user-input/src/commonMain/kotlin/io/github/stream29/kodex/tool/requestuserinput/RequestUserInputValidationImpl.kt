package io.github.stream29.kodex.tool.requestuserinput

public actual fun requireValidRequestUserInputArgs(args: RequestUserInputArgs) {
    if (args.questions.isEmpty()) throw InvalidAskUserException("questions must contain at least one question.")
    val ids = HashSet<String>()
    args.questions.forEachIndexed { index, item ->
        val path = "questions[$index]"
        item.id.requireFormText("$path.id")
        item.header.requireFormText("$path.header", allowBlank = true)
        item.question.requireFormText("$path.question")
        if (!ids.add(item.id)) throw InvalidAskUserException("$path.id must be unique within the form.")

        val options = item.options
        if (options.isNullOrEmpty()) return@forEachIndexed
        val labels = HashSet<String>()
        options.forEachIndexed { optionIndex, option ->
            val optionPath = "$path.options[$optionIndex]"
            option.label.requireFormText("$optionPath.label")
            option.description.requireFormText("$optionPath.description", allowBlank = true)
            if (!labels.add(option.label)) {
                throw InvalidAskUserException("$optionPath.label must be unique within the question.")
            }
        }
    }
}

private fun String.requireFormText(path: String, allowBlank: Boolean = false) {
    if ('\u0000' in this) throw InvalidAskUserException("$path must not contain NUL (\\u0000).")
    if (!allowBlank && isBlank()) throw InvalidAskUserException("$path must not be blank.")
}

public actual fun requireValidRequestUserInputResponse(
    questions: RequestUserInputArgs,
    response: RequestUserInputResponse,
) {
    val expectedIds = questions.questions.mapTo(LinkedHashSet()) { it.id }
    for (id in expectedIds) {
        if (id !in response.answers) throw InvalidAskUserException("response.answers is missing question ID '$id'.")
    }
    // All expected keys are present. Report only the count: an unknown key may itself contain an answer.
    val extra = response.answers.size - expectedIds.size
    if (extra > 0) {
        throw InvalidAskUserException("response.answers has $extra extra key(s). Use only the declared question IDs.")
    }
    for (id in expectedIds) {
        val error = response.answers.getValue(id).validateForQuestion(id)
        if (error != null) throw InvalidAskUserException(error)
    }
}

private fun RequestUserInputAnswer.validateForQuestion(questionId: String): String? {
    val base = "response.answers['$questionId']"
    val note = userNote
    if (skipped) {
        if (answers.isNotEmpty()) return "$base.answers must be empty when skipped is true."
        if (note != null) return "$base.user_note must be absent or null when skipped is true."
        return null
    }
    if (answers.isEmpty() && note == null) {
        return "$base must contain at least one answer, a user_note, or skipped = true."
    }
    answers.forEachIndexed { index, value ->
        if (value.isBlank()) return "$base.answers[$index] must not be blank."
        if ('\u0000' in value) return "$base.answers[$index] must not contain NUL (\\u0000)."
    }
    if (note != null) {
        if (note.isBlank()) return "$base.user_note must not be blank."
        if ('\u0000' in note) return "$base.user_note must not contain NUL (\\u0000)."
    }
    return null
}
