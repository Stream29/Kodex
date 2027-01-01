package io.github.stream29.kodex.agentstorage.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentLifecycleCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ArchivedLog
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionRetainedItem
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Continuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.InvalidToolInvocation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Snapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwaitEventResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableFallbackJsonTool
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableGeminiModelSteps
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableImageGenerationCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableInvalidToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatch
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatchToolExecutionResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReadMediaResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReasoning
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableResponsesObservation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableRetry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScriptRunExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableServerToolSearch
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminalResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentAskEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableWebSearchCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ToolIntentTitle
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.TurnAbortReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnknownWork
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Work
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.estimateSanitizedTextTokens
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.formatRetainedProgressNote
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.render
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.resolveContextTextBlockOrNull
import io.github.stream29.kodex.openai.AgentMessageInputContent
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.ImageDetail
import io.github.stream29.kodex.openai.LoadableToolSpec
import io.github.stream29.kodex.openai.ResponsesApiNamespace
import io.github.stream29.kodex.openai.ResponsesApiTool
import io.github.stream29.kodex.openai.WebSearchAction
import io.github.stream29.kodex.tool.awaitevent.AwaitEventInput
import io.github.stream29.kodex.tool.awaitevent.AwaitEventTrigger
import io.github.stream29.kodex.tool.readmedia.MediaDetail
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalDefaultMaxOutputTokens
import io.github.stream29.kodex.tool.spawnterminal.TerminalExecutionStatus
import io.github.stream29.kodex.tool.spawnterminal.publicScriptEventId
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private const val LegacyUserNotePrefix: String = "user_note: "

/**
 * Single sanitized projection outcome for one logical history leaf part, shared by A68
 * `context_axis` (weight/status) and `context_hover` (progressive UTF-16 block slicing).
 *
 * Only allowlisted public text fields are passed to [sanitizeContextInspectionText].
 * [Restricted], [Media], and [Unknown] never sanitize private/raw payloads or infer token weight.
 */
internal sealed interface ContextPublicLeafPayload {
    /** Allowlisted text already sanitized once via [sanitizeContextInspectionText]. */
    data class Text(val sanitizedText: String) : ContextPublicLeafPayload {
        override fun toString(): String = "Text(length=${sanitizedText.length})"
    }

    /** Withheld under public visibility rules; carries only a closed safe reason. */
    data class Restricted(val reason: ContextRestrictedReason) : ContextPublicLeafPayload

    /** Non-text media item carrying only its closed category and optional sanitized safe detail. */
    data class Media(
        val category: ContextMediaCategory,
        val safeDetail: String?,
    ) : ContextPublicLeafPayload {
        init {
            require(safeDetail == null || safeDetail.isNotBlank()) {
                "ContextPublicLeafPayload.Media safeDetail must be null or non-blank."
            }
        }

        override fun toString(): String =
            "Media(category=$category, hasSafeDetail=${safeDetail != null})"
    }

    /** Opaque `Work.Unknown` leaf; carries no payload text or length. */
    data object Unknown : ContextPublicLeafPayload

    /** Derives the axis measure/status from this sanitized fact without exposing `safeDetail`. */
    fun toMeasure(): ContextItemMeasure = when (this) {
        is Text -> ContextItemMeasure.Measured(estimateSanitizedTextTokens(sanitizedText))
        is Restricted -> ContextItemMeasure.Restricted(reason)
        is Media -> ContextItemMeasure.Media(category)
        Unknown -> ContextItemMeasure.Unknown
    }

    /**
     * Resolves the hover body at progressive UTF-16 [block] (`null` = last block), returning
     * `null` when [block] is negative or out of bounds.
     *
     * Empty text, [Restricted], [Media], and [Unknown] permit only `block == 0` or `block == null`.
     */
    fun toHoverBodyOrNull(block: Int?): ContextHoverBody? = when (this) {
        is Text -> sliceSanitizedContextTextOrNull(sanitizedText, block)
        is Restricted -> if (block == null || block == 0) ContextTextBody.Restricted(reason) else null
        is Media -> if (block == null || block == 0) ContextHoverBody.Media(category, safeDetail) else null
        Unknown -> if (block == null || block == 0) ContextHoverBody.Unknown else null
    }

    /** Strict variant of [toHoverBodyOrNull], throwing [IllegalArgumentException] on invalid [block]. */
    fun toHoverBody(block: Int?): ContextHoverBody =
        toHoverBodyOrNull(block) ?: throw IllegalArgumentException(
            "Context hover block $block is out of bounds for ${payloadKindLabel()} payload.",
        )
}

private fun ContextPublicLeafPayload.payloadKindLabel(): String = when (this) {
    is ContextPublicLeafPayload.Text -> "text"
    is ContextPublicLeafPayload.Restricted -> "restricted"
    is ContextPublicLeafPayload.Media -> "media"
    ContextPublicLeafPayload.Unknown -> "unknown"
}

/**
 * One enumerable logical part produced from a commit, retained item, or checkpoint artifact.
 *
 * The 0-based position in the returned list is its [ContextHistoryKey.part]. Both `context_axis`
 * and `context_hover` consume this same fact so enumeration order, kind, sanitization, and sizing
 * cannot diverge.
 */
internal data class ContextPublicLeafPart(
    val kind: ContextItemKind,
    val payload: ContextPublicLeafPayload,
    val toolCallFormat: ContextToolCallFormat? = null,
) {
    init {
        if (kind == ContextItemKind.CompactionNative ||
            kind == ContextItemKind.Reasoning ||
            kind == ContextItemKind.LegacyDeveloperMessage
        ) {
            require(payload is ContextPublicLeafPayload.Restricted) {
                "Kind $kind must always carry ContextPublicLeafPayload.Restricted."
            }
        }
        if (kind == ContextItemKind.Unknown) {
            require(payload == ContextPublicLeafPayload.Unknown) {
                "Kind Unknown must always carry ContextPublicLeafPayload.Unknown."
            }
        }
        require(toolCallFormat == null || (kind == ContextItemKind.ToolCall && payload is ContextPublicLeafPayload.Text)) {
            "ContextPublicLeafPart toolCallFormat=$toolCallFormat is only valid for ToolCall with Text payload."
        }
    }

    fun toMeasure(): ContextItemMeasure = payload.toMeasure()

    fun toHoverBodyOrNull(block: Int?): ContextHoverBody? = payload.toHoverBodyOrNull(block)

    fun toHoverBody(block: Int?): ContextHoverBody = payload.toHoverBody(block)

    fun toAxisItem(
        position: HistoryPosition,
        section: ContextAxisSection,
        slot: Int,
        part: Int,
    ): ContextAxisItem = ContextAxisItem(
        commitIndex = position.commitIndex,
        partIndex = position.partIndex,
        section = section,
        slot = slot,
        part = part,
        kind = kind,
        measure = toMeasure(),
    )

    fun toHoverFoundOrNull(
        key: ContextHistoryKey,
        block: Int?,
    ): ContextHoverFound.History? {
        val body = toHoverBodyOrNull(block) ?: return null
        return ContextHoverFound.History(
            key = key,
            kind = kind,
            body = body,
            toolCallFormat = toolCallFormat,
        )
    }

    fun toHoverFound(
        key: ContextHistoryKey,
        block: Int?,
    ): ContextHoverFound.History = ContextHoverFound.History(
        key = key,
        kind = kind,
        body = toHoverBody(block),
        toolCallFormat = toolCallFormat,
    )
}

/**
 * Single sanitized projection outcome for a saved-setting field (`instructions` or `cwd`), shared
 * by `ContextSavedPrefix` and `ContextHoverTarget.Setting`.
 */
internal sealed interface ContextPublicSettingFieldFact {
    data object Absent : ContextPublicSettingFieldFact

    data class Readable(val sanitizedText: String) : ContextPublicSettingFieldFact {
        override fun toString(): String = "Readable(length=${sanitizedText.length})"
    }

    fun toFieldStatus(): ContextFieldStatus = when (this) {
        Absent -> ContextFieldStatus.Absent
        is Readable -> ContextFieldStatus.Readable(estimateSanitizedTextTokens(sanitizedText))
    }

    fun toHoverBodyOrNull(block: Int?): ContextTextBody? = when (this) {
        Absent -> null
        is Readable -> sliceSanitizedContextTextOrNull(sanitizedText, block)
    }

    fun toHoverFoundOrNull(
        position: HistoryPosition,
        field: ContextSettingField,
        block: Int?,
    ): ContextHoverFound.Setting? {
        val body = toHoverBodyOrNull(block) ?: return null
        return ContextHoverFound.Setting(position = position, field = field, body = body)
    }
}

private fun sliceSanitizedContextTextOrNull(
    sanitizedText: String,
    block: Int?,
): ContextTextBody.Content? {
    val range = resolveContextTextBlockOrNull(sanitizedText, block) ?: return null
    return ContextTextBody.Content(
        block = range.block,
        start = range.start,
        total = range.total,
        text = sanitizedText.substring(range.start, range.endExclusive),
    )
}

/**
 * Projects one ordinary commit in `Active` or `Direct` into its ordered public leaf parts.
 *
 * Non-conversation commits (logs, continuations, lifecycle decisions, snapshots, checkpoints,
 * active-section progress notes, failure/rejection notices) return an empty list.
 * [UnknownWork] returns one opaque [ContextItemKind.Unknown] part.
 */
internal fun AgentCommit.projectContextPublicParts(): List<ContextPublicLeafPart> = when (this) {
    is StableUserMessage -> projectUserMessage()
    is AssistantMessage -> projectAssistantMessage()
    is StableAgentMessage -> projectAgentMessage()
    is IndexEvent.NoSteer.LegacyDeveloperMessage -> listOf(
        ContextPublicLeafPart(
            kind = ContextItemKind.LegacyDeveloperMessage,
            payload = ContextPublicLeafPayload.Restricted(ContextRestrictedReason.LegacyDeveloper),
        ),
    )
    is StableReasoning -> listOf(
        ContextPublicLeafPart(
            kind = ContextItemKind.Reasoning,
            payload = ContextPublicLeafPayload.Restricted(ContextRestrictedReason.Reasoning),
        ),
    )
    is StableAskUserEvent -> projectAskUserEvent()
    is StableScheduleEvent -> projectScheduleEvent()
    is IndexEvent.NoSteer.SubagentCreated -> projectSubagentCreated()
    is StableSubagentAskEvent -> listOf(textPart(ContextItemKind.SubagentEvent, notice))
    is StableSubagentCompletedEvent -> projectSubagentCompleted()
    is StableScriptRunExitedEvent -> listOf(textPart(ContextItemKind.SystemEvent, notice))
    is Work.Event.AwaitTimedOut -> listOf(textPart(ContextItemKind.SystemEvent, notice))
    is Work.Event.DynamicEventObserved -> listOf(textPart(ContextItemKind.SystemEvent, publicDynamicEventNotice()))
    is IndexEvent.Steer.TurnAborted -> listOf(textPart(ContextItemKind.SystemEvent, publicTurnAbortedNotice()))
    is StableSpawnTerminal -> projectSpawnTerminal()
    is StablePatch -> projectPatch()
    is StableAwait -> projectAwait()
    is StableReadMedia -> projectReadMedia()
    is StableFallbackJsonTool -> listOf(projectFallbackJsonTool())
    is StableInvalidToolCall -> listOf(projectInvalidToolCall())
    is StableServerToolSearch -> listOf(projectServerToolSearch())
    is StableWebSearchCall -> listOf(projectWebSearchCall())
    is StableImageGenerationCall -> listOf(projectImageGenerationCall())
    is StableAcpToolCall -> listOf(projectAcpToolCall())
    is UnknownWork -> listOf(
        ContextPublicLeafPart(
            kind = ContextItemKind.Unknown,
            payload = ContextPublicLeafPayload.Unknown,
        ),
    )
    is CompactionPoint,
    is IndexEvent.NoSteer.ProgressNote,
    is IndexEvent.NoSteer.FailureNotice,
    is IndexEvent.NoSteer.CompactionRejected,
    is Continuation,
    is AgentLifecycleCommit,
    is Snapshot,
    is LlmRequestMeta,
    is StableGeminiModelSteps,
    is StableRetry,
    is StableResponsesObservation,
    is ArchivedLog,
    -> emptyList()
}

/** Single-part lookup on [projectContextPublicParts] for `Active` and `Direct` hover reads. */
internal fun AgentCommit.projectContextPublicPartOrNull(part: Int): ContextPublicLeafPart? =
    if (part < 0) null else projectContextPublicParts().getOrNull(part)

/**
 * Projects one `Retained` item from an expanded compaction checkpoint (`window.history`),
 * preserving pre-filter slot indexing in the caller when an ineligible [IndexEvent.NoSteer.ProgressNote]
 * returns an empty list.
 *
 * Applies typed retained prefixes (`[Tool intent] `, `[Progress Note] `) exactly once here and
 * never on `Active` or `Direct` records.
 */
internal fun CompactionRetainedItem.projectContextRetainedParts(): List<ContextPublicLeafPart> = when (this) {
    is ToolIntentTitle -> listOf(textPart(ContextItemKind.ToolIntent, "[Tool intent] $title"))
    is IndexEvent.NoSteer.ProgressNote ->
        formatRetainedProgressNote()?.let { formatted ->
            listOf(textPart(ContextItemKind.ProgressNote, formatted))
        }.orEmpty()
    is StableSubagentAskEvent ->
        listOf(textPart(ContextItemKind.SubagentEvent, "Subagent #$childAgentId asked a question."))
    is StableUserMessage -> projectUserMessage()
    is AssistantMessage.Commentary -> projectAssistantMessage()
    is AssistantMessage.Final -> projectAssistantMessage()
    is StableAskUserEvent -> projectAskUserEvent()
    is StableScheduleEvent -> projectScheduleEvent()
    is IndexEvent.NoSteer.SubagentCreated -> projectSubagentCreated()
    is StableSubagentCompletedEvent -> projectSubagentCompleted()
}

/** Single-part lookup on [projectContextRetainedParts] for `Retained` hover reads. */
internal fun CompactionRetainedItem.projectContextRetainedPartOrNull(part: Int): ContextPublicLeafPart? =
    if (part < 0) null else projectContextRetainedParts().getOrNull(part)

/**
 * Projects one leaf compaction artifact (`window.artifact` after `expandWindow()`) into `Artifact`
 * parts using the queried [agentId] and [revertClock] for [CompactionPoint.Handoff].
 *
 * [CompactionPoint.Handoff] requires a trusted non-null [agentId] and fails explicitly when
 * missing (never guesses or synthesizes an identity). Unexpanded containers
 * ([CompactionPoint.Pruned], [CompactionPoint.Repaired]) are rejected.
 */
internal fun CompactionPoint.projectContextArtifactParts(
    agentId: AgentId?,
    revertClock: Long,
): List<ContextPublicLeafPart> = when (this) {
    is CompactionPoint.Native -> listOf(
        ContextPublicLeafPart(
            kind = ContextItemKind.CompactionNative,
            payload = ContextPublicLeafPayload.Restricted(ContextRestrictedReason.NativeCompaction),
        ),
    )
    is CompactionPoint.Summary ->
        if (summary.isNotBlank()) listOf(textPart(ContextItemKind.CompactionSummary, summary))
        else emptyList()
    is CompactionPoint.Handoff -> {
        val resolvedAgentId = checkNotNull(agentId) {
            "Cannot project CompactionPoint.Handoff without storage.agentId."
        }
        listOf(textPart(ContextItemKind.CompactionHandoff, render(resolvedAgentId, revertClock)))
    }
    is CompactionPoint.Pruned,
    is CompactionPoint.Repaired,
    -> error("Unexpanded compaction container ${commitType.wireName} is not a leaf artifact.")
}

/** Single-part lookup on [projectContextArtifactParts] for `Artifact` hover reads. */
internal fun CompactionPoint.projectContextArtifactPartOrNull(
    agentId: AgentId?,
    revertClock: Long,
    part: Int,
): ContextPublicLeafPart? =
    if (part < 0) null else projectContextArtifactParts(agentId, revertClock).getOrNull(part)

/**
 * Projects one allowlisted saved-setting field from the latest `Snapshot.LlmSettings` commit.
 *
 * ACP keeps both fields [ContextPublicSettingFieldFact.Absent]. Built-in runners include
 * `instructions` only when the stored text is non-blank (a compliant non-blank field that
 * sanitizes to empty remains `Readable("")`, i.e., `Readable(0L)` rather than `Absent`) and expose
 * only `cwd.path` (never `cwd.environmentId`, historical session names, or provider config).
 */
internal fun KodexAgentSettings.projectContextSettingField(
    field: ContextSettingField,
): ContextPublicSettingFieldFact = when (runner) {
    is AgentRunnerSettings.Acp -> ContextPublicSettingFieldFact.Absent
    is AgentRunnerSettings.Responses, is AgentRunnerSettings.Gemini -> when (field) {
        ContextSettingField.Instructions ->
            if (instructions.isNotBlank()) {
                ContextPublicSettingFieldFact.Readable(sanitizeContextInspectionText(instructions))
            } else {
                ContextPublicSettingFieldFact.Absent
            }
        ContextSettingField.Cwd ->
            if (cwd.path.isNotBlank()) {
                ContextPublicSettingFieldFact.Readable(sanitizeContextInspectionText(cwd.path))
            } else {
                ContextPublicSettingFieldFact.Absent
            }
    }
}

/** Projects [ContextSavedPrefix] from the same allowlisted/sanitized setting facts used by hover. */
internal fun KodexAgentSettings.projectContextSavedPrefix(
    settingsPosition: HistoryPosition,
): ContextSavedPrefix = ContextSavedPrefix(
    settingsPosition = settingsPosition,
    runner = ContextRunnerKind.from(runner),
    instructions = projectContextSettingField(ContextSettingField.Instructions).toFieldStatus(),
    cwd = projectContextSettingField(ContextSettingField.Cwd).toFieldStatus(),
)

private fun textPart(
    kind: ContextItemKind,
    rawText: String,
    toolCallFormat: ContextToolCallFormat? = null,
): ContextPublicLeafPart =
    ContextPublicLeafPart(
        kind = kind,
        payload = ContextPublicLeafPayload.Text(sanitizeContextInspectionText(rawText)),
        toolCallFormat = toolCallFormat,
    )

private fun sanitizeSafeDetail(rawDetail: String): String? =
    sanitizeContextInspectionText(rawDetail).takeIf(String::isNotBlank)

private fun safeImageDetail(detail: ImageDetail?): String? =
    detail?.let { "detail=${it.name.lowercase()}" }

private fun List<ContentItem>.projectMessageContentParts(
    kind: ContextItemKind,
): List<ContextPublicLeafPart> = map { item ->
    when (item) {
        is ContentItem.InputText -> textPart(kind, item.text)
        is ContentItem.OutputText -> textPart(kind, item.text)
        is ContentItem.InputImage -> ContextPublicLeafPart(
            kind = kind,
            payload = ContextPublicLeafPayload.Media(
                category = ContextMediaCategory.Image,
                safeDetail = safeImageDetail(item.detail),
            ),
        )
    }
}

private fun StableUserMessage.projectUserMessage(): List<ContextPublicLeafPart> =
    content.projectMessageContentParts(ContextItemKind.UserMessage)

private fun AssistantMessage.projectAssistantMessage(): List<ContextPublicLeafPart> =
    content.projectMessageContentParts(ContextItemKind.AssistantMessage)

private fun StableAgentMessage.projectAgentMessage(): List<ContextPublicLeafPart> =
    content.map { item ->
        when (item) {
            is AgentMessageInputContent.InputText -> textPart(ContextItemKind.AgentMessage, item.text)
            is AgentMessageInputContent.EncryptedContent -> ContextPublicLeafPart(
                kind = ContextItemKind.AgentMessage,
                payload = ContextPublicLeafPayload.Restricted(ContextRestrictedReason.EncryptedContent),
            )
        }
    }

private fun StableAskUserEvent.projectAskUserEvent(): List<ContextPublicLeafPart> {
    val questions = arguments.questions
    if (questions.isEmpty()) {
        return listOf(restrictedAskPart())
    }
    val idCounts = HashMap<String, Int>(questions.size)
    for (question in questions) {
        idCounts[question.id] = (idCounts[question.id] ?: 0) + 1
    }
    val answers = response.answers
    return questions.map { question ->
        if (question.id.isBlank() || idCounts[question.id] != 1) {
            restrictedAskPart()
        } else {
            val answer = answers[question.id]
            if (answer == null) {
                restrictedAskPart()
            } else if (answer.skipped) {
                if (answer.answers.isNotEmpty() || answer.userNote != null) {
                    restrictedAskPart()
                } else {
                    val heading = formatAskHeading(question)
                    val skippedText = if (heading.isEmpty()) "Skipped" else "$heading\nSkipped"
                    textPart(ContextItemKind.AskUserEvent, skippedText)
                }
            } else if (question.isSecret) {
                restrictedAskPart()
            } else {
                textPart(ContextItemKind.AskUserEvent, formatPublicAskQuestion(question, answer))
            }
        }
    }
}

private fun restrictedAskPart(): ContextPublicLeafPart =
    ContextPublicLeafPart(
        kind = ContextItemKind.AskUserEvent,
        payload = ContextPublicLeafPayload.Restricted(ContextRestrictedReason.SecretOrAmbiguousAsk),
    )

private fun formatAskHeading(question: RequestUserInputQuestion): String = when {
    question.header.isBlank() -> question.question
    question.question.isBlank() -> question.header
    else -> "${question.header}: ${question.question}"
}

private fun formatPublicAskQuestion(
    question: RequestUserInputQuestion,
    answer: RequestUserInputAnswer,
): String {
    val lines = mutableListOf<String>()
    val heading = formatAskHeading(question)
    if (heading.isNotEmpty() || (answer.answers.isEmpty() && answer.userNote == null)) {
        lines.add(heading)
    }
    val options = question.options.orEmpty()
    val note = answer.userNote
    if (note != null) {
        if (options.isEmpty()) {
            answer.answers.forEach { lines.add(it) }
            lines.add(note)
        } else {
            answer.answers.forEach { lines.add(it) }
            lines.add("Other: $note")
        }
    } else if (options.isEmpty()) {
        answer.answers.forEach { lines.add(it.removePrefix(LegacyUserNotePrefix)) }
    } else {
        val optionLabels = options.mapTo(HashSet()) { it.label }
        for (value in answer.answers) {
            when {
                value in optionLabels -> lines.add(value)
                value.startsWith(LegacyUserNotePrefix) ->
                    lines.add("Other: ${value.removePrefix(LegacyUserNotePrefix)}")
                else -> lines.add(value)
            }
        }
    }
    return lines.joinToString("\n")
}

private fun StableScheduleEvent.projectScheduleEvent(): List<ContextPublicLeafPart> =
    listOf(textPart(ContextItemKind.ScheduleEvent, promptText))

private fun IndexEvent.NoSteer.SubagentCreated.projectSubagentCreated(): List<ContextPublicLeafPart> =
    listOf(textPart(ContextItemKind.SubagentEvent, "Subagent #$childAgentId created"))

private fun StableSubagentCompletedEvent.projectSubagentCompleted(): List<ContextPublicLeafPart> {
    val text = when (outcome) {
        AgentCompletionOutcome.Success -> "Subagent #$childAgentId completed (success)"
        AgentCompletionOutcome.Failure -> "Subagent #$childAgentId failed"
    }
    return listOf(textPart(ContextItemKind.SubagentEvent, text))
}

private fun Work.Event.DynamicEventObserved.publicDynamicEventNotice(): String {
    val prefix = "[$eventId] "
    if (!notice.startsWith(prefix)) return notice
    val publicId = publicScriptEventId(eventId)
    return if (publicId == eventId) notice else "[$publicId] ${notice.removePrefix(prefix)}"
}

private fun IndexEvent.Steer.TurnAborted.publicTurnAbortedNotice(): String = when (abortReason) {
    TurnAbortReason.Cancelled -> "Turn cancelled"
    TurnAbortReason.Interrupted -> "Turn interrupted"
    TurnAbortReason.Failed -> "Turn failed"
    TurnAbortReason.NonMessageStop ->
        rawStopReason?.takeIf(String::isNotBlank)?.let { "Turn stopped ($it)" } ?: "Turn stopped"
}

private fun StableSpawnTerminal.projectSpawnTerminal(): List<ContextPublicLeafPart> =
    listOf(projectSpawnTerminalCall(), projectSpawnTerminalResult())

private fun StableSpawnTerminal.projectSpawnTerminalCall(): ContextPublicLeafPart {
    val header = buildString {
        append("spawn_script")
        arguments.workdir?.takeIf(String::isNotEmpty)?.let { append("; cwd=").append(it) }
        arguments.shell?.takeIf(String::isNotEmpty)?.let { append("; interpreter=").append(it) }
        append("; timeout=").append(arguments.timeout).append('s')
        if (!arguments.notifyOnExit) append("; notify_on_exit=false")
        if (arguments.maxOutputTokens != SpawnTerminalDefaultMaxOutputTokens) {
            append("; max_output_tokens=").append(arguments.maxOutputTokens)
        }
    }
    val text = buildString {
        append(arguments.name)
        append('\n').append(header)
        append('\n').append(arguments.cmd)
    }
    return textPart(ContextItemKind.ToolCall, text, toolCallFormat = ContextToolCallFormat.Script)
}

private fun StableSpawnTerminal.projectSpawnTerminalResult(): ContextPublicLeafPart {
    val text = when (val outcome = result) {
        is StableSpawnTerminalResult.Output -> {
            val value = outcome.value
            val metadata = buildList {
                value.terminalId?.let { add("run_id=${it.value}") }
                value.shell?.takeIf(String::isNotEmpty)?.let { add("interpreter=$it") }
                val statusLabel = value.status?.name?.lowercase()
                    ?: if (value.exitCode != null) TerminalExecutionStatus.Exited.name.lowercase() else null
                statusLabel?.let { add("status=$it") }
                value.exitCode?.let { add("exit_code=$it") }
                if (value.timedOut) add("timed_out=true")
                value.outputIssue?.let { add("output_issue=${it.name.lowercase()}") }
                add("original_token_count=${value.originalTokenCount}")
            }.joinToString("; ")
            if (value.output.isEmpty()) metadata else "$metadata\n${value.output}"
        }
        is StableSpawnTerminalResult.Failure ->
            if (outcome.message.isBlank()) "status=failed" else "status=failed\n${outcome.message}"
    }
    return textPart(ContextItemKind.ToolResult, text)
}

private fun StablePatch.projectPatch(): List<ContextPublicLeafPart> =
    listOf(
        textPart(ContextItemKind.ToolCall, diff.patch, toolCallFormat = ContextToolCallFormat.Patch),
        projectPatchResult(),
    )

private fun StablePatch.projectPatchResult(): ContextPublicLeafPart {
    val text = when (val outcome = result) {
        is StablePatchToolExecutionResult.Success -> buildString {
            append("Success. Patch applied.")
            val affected = outcome.applyResult.affectedPaths
            if (affected.added.isNotEmpty()) append("\nAdded: ").append(affected.added.joinToString(", "))
            if (affected.modified.isNotEmpty()) append("\nModified: ").append(affected.modified.joinToString(", "))
            if (affected.deleted.isNotEmpty()) append("\nDeleted: ").append(affected.deleted.joinToString(", "))
        }
        is StablePatchToolExecutionResult.Failure ->
            if (outcome.reason.isBlank()) "Failed" else "Failed: ${outcome.reason}"
    }
    return textPart(ContextItemKind.ToolResult, text)
}

private fun StableAwait.projectAwait(): List<ContextPublicLeafPart> =
    listOf(projectAwaitCall(), projectAwaitResult())

private fun StableAwait.projectAwaitCall(): ContextPublicLeafPart {
    val text = buildString {
        append(arguments.message)
        arguments.timeoutSeconds?.let { append("\ntimeout: ").append(it).append('s') }
        arguments.eventIds?.takeIf(List<String>::isNotEmpty)?.let { ids ->
            append("\nevent_ids: ").append(ids.joinToString(", ", transform = ::publicScriptEventId))
        }
        if (arguments.events.isNotEmpty()) {
            append("\nevents: ").append(arguments.events.joinToString(", ") { it.publicDescription() })
        }
    }
    return textPart(ContextItemKind.ToolCall, text)
}

private fun StableAwait.projectAwaitResult(): ContextPublicLeafPart {
    val text = when (val outcome = result) {
        is StableAwaitEventResult.Failure -> "status: failed"
        is StableAwaitEventResult.Output -> {
            val value = outcome.value
            val eventId = value.eventId?.takeIf(String::isNotBlank)
            val retiredReason = value.retiredReason
            buildString {
                when {
                    value.timedOut -> append("status: timed_out")
                    value.interrupted -> {
                        append("status: interrupted")
                        eventId?.let { append("\nevent_id: ").append(publicScriptEventId(it)) }
                    }
                    value.deliveryFailedReason != null -> {
                        append("status: delivery_failed")
                        eventId?.let { append("\nevent_id: ").append(publicScriptEventId(it)) }
                    }
                    retiredReason != null -> {
                        append("status: retired")
                        eventId?.let { append("\nevent_id: ").append(publicScriptEventId(it)) }
                        retiredReason.takeIf(String::isNotBlank)?.let {
                            append("\nreason: ").append(it)
                        }
                    }
                    eventId != null -> {
                        append("status: occurred")
                        append("\nevent_id: ").append(publicScriptEventId(eventId))
                    }
                    value.triggered.isNotEmpty() -> {
                        append("status: triggered")
                        append("\ntriggered: ").append(value.triggered.joinToString(", ") { it.publicDescription() })
                    }
                    else -> append("status: completed")
                }
            }
        }
    }
    return textPart(ContextItemKind.ToolResult, text)
}

private fun AwaitEventInput.publicDescription(): String = when (this) {
    AwaitEventInput.UserMessage -> "user_message"
    AwaitEventInput.AskUserAnswered -> "ask_user_answered"
    AwaitEventInput.ScheduleTriggered -> "schedule_triggered"
    is AwaitEventInput.ScriptRunExited ->
        "script_run_exited(${terminalId?.value ?: "legacy#$sessionId"})"
    is AwaitEventInput.AgentStopped -> "agent_stopped(#$agentId)"
    is AwaitEventInput.Timeout -> "timeout(${durationMillis}ms)"
}

private fun AwaitEventTrigger.publicDescription(): String = when (this) {
    is AwaitEventTrigger.ScriptRunExited -> {
        val statusLabel = when (status) {
            AwaitEventTrigger.ScriptRunExited.Status.Exited ->
                exitCode?.let { "exited($it)" } ?: "exited"
            AwaitEventTrigger.ScriptRunExited.Status.Disconnected ->
                exitCode?.let { "disconnected($it)" } ?: "disconnected"
        }
        "script_run(${terminalId.value}): $statusLabel"
    }
    is AwaitEventTrigger.AgentStopped -> "agent_stopped(#$agentId)"
}

private fun StableReadMedia.projectReadMedia(): List<ContextPublicLeafPart> =
    listOf(projectReadMediaCall(), projectReadMediaResult())

private fun StableReadMedia.projectReadMediaCall(): ContextPublicLeafPart {
    val detail = (arguments.detail ?: MediaDetail.High).name.lowercase()
    val text = buildString {
        append("read_media; detail=").append(detail)
        arguments.path.takeIf(String::isNotBlank)?.let {
            append("\npath: ").append(it)
        }
    }
    return textPart(ContextItemKind.ToolCall, text)
}

private fun StableReadMedia.projectReadMediaResult(): ContextPublicLeafPart = when (val outcome = result) {
    is StableReadMediaResult.Success -> ContextPublicLeafPart(
        kind = ContextItemKind.ToolResult,
        payload = ContextPublicLeafPayload.Media(
            category = ContextMediaCategory.Image,
            safeDetail = "detail=${outcome.output.detail.name.lowercase()}",
        ),
    )
    is StableReadMediaResult.Failure -> textPart(ContextItemKind.ToolResult, "status: failed")
}

private fun StableFallbackJsonTool.projectFallbackJsonTool(): ContextPublicLeafPart {
    val toolName = qualifiedToolName(name, namespace)
    val status = when (success) {
        true -> "completed"
        false -> "failed"
        null -> "unknown"
    }
    return textPart(ContextItemKind.FallbackTool, "$toolName\nstatus: $status")
}

private fun StableInvalidToolCall.projectInvalidToolCall(): ContextPublicLeafPart {
    val toolName = when (val call = invocation) {
        is InvalidToolInvocation.Function -> qualifiedToolName(call.name, call.namespace)
        is InvalidToolInvocation.Custom -> qualifiedToolName(call.name, call.namespace)
    }
    val text = buildString {
        append(toolName)
        append("\nstatus: failed")
        message.takeIf(String::isNotBlank)?.let { append("\nreason: ").append(it) }
    }
    return textPart(ContextItemKind.InvalidToolCall, text)
}

private fun StableServerToolSearch.projectServerToolSearch(): ContextPublicLeafPart {
    val normalizedStatus = output.status.trim().ifBlank { "completed" }
    val queries = call.arguments.extractPublicToolSearchQueries()
    val toolNames = output.tools.extractPublicToolNames()
    val text = buildString {
        append("server_tool_search")
        append("\nstatus: ").append(normalizedStatus)
        if (queries.isNotEmpty()) {
            append("\nquery: ").append(queries.joinToString(", "))
        }
        if (toolNames.isNotEmpty()) {
            append("\ntools: ").append(toolNames.joinToString(", "))
        }
    }
    return textPart(ContextItemKind.HostedTool, text)
}

private fun JsonElement.extractPublicToolSearchQueries(): List<String> {
    val obj = this as? JsonObject ?: return emptyList()
    val queries = mutableListOf<String>()
    fun addStrings(key: String) {
        when (val value = obj[key]) {
            is JsonPrimitive -> if (value.isString && value.content.isNotBlank()) queries.add(value.content)
            is JsonArray -> {
                for (element in value) {
                    val primitive = element as? JsonPrimitive
                    if (primitive != null && primitive.isString && primitive.content.isNotBlank()) {
                        queries.add(primitive.content)
                    }
                }
            }
            else -> Unit
        }
    }
    addStrings("query")
    addStrings("q")
    addStrings("queries")
    addStrings("paths")
    return queries
}

private fun List<LoadableToolSpec>.extractPublicToolNames(): List<String> = buildList {
    for (spec in this@extractPublicToolNames) {
        when (spec) {
            is ResponsesApiTool -> if (spec.name.isNotBlank()) add(spec.name)
            is ResponsesApiNamespace -> {
                if (spec.tools.isEmpty()) {
                    if (spec.name.isNotBlank()) add(spec.name)
                } else {
                    for (member in spec.tools) {
                        when (member) {
                            is ResponsesApiTool -> {
                                val qualified = qualifiedToolName(member.name, spec.name)
                                if (qualified.isNotBlank()) add(qualified)
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun StableWebSearchCall.projectWebSearchCall(): ContextPublicLeafPart {
    val normalizedStatus = item.status?.trim()?.takeIf(String::isNotBlank) ?: "completed"
    val text = buildString {
        append("web_search")
        append("\nstatus: ").append(normalizedStatus)
        when (val action = item.action) {
            is WebSearchAction.Search -> {
                val queries = buildList {
                    action.query?.takeIf(String::isNotBlank)?.let { add(it) }
                    action.queries.orEmpty().filterTo(this, String::isNotBlank)
                }
                if (queries.isNotEmpty()) {
                    append("\nquery: ").append(queries.joinToString("\n"))
                }
            }
            is WebSearchAction.OpenPage -> append("\naction: open_page")
            is WebSearchAction.FindInPage -> {
                append("\naction: find_in_page")
                action.pattern?.takeIf(String::isNotBlank)?.let { append("\nquery: ").append(it) }
            }
            WebSearchAction.Other, null -> Unit
        }
    }
    return textPart(ContextItemKind.HostedTool, text)
}

private fun StableImageGenerationCall.projectImageGenerationCall(): ContextPublicLeafPart {
    val detail = item.status.trim().takeIf(String::isNotBlank)?.let { sanitizeSafeDetail("status=$it") }
    return ContextPublicLeafPart(
        kind = ContextItemKind.HostedTool,
        payload = ContextPublicLeafPayload.Media(
            category = ContextMediaCategory.GeneratedImage,
            safeDetail = detail,
        ),
    )
}

private fun StableAcpToolCall.projectAcpToolCall(): ContextPublicLeafPart {
    val publicTitle = title.ifBlank { kind?.takeIf(String::isNotBlank) ?: "External tool" }
    val normalizedStatus =
        if (status == "failed" && summary?.trim()?.equals("cancelled", ignoreCase = true) == true) {
            "cancelled"
        } else {
            status.ifBlank { "completed" }
        }
    val publicSummary = summary?.takeIf {
        it.isNotBlank() && !it.trim().equals(normalizedStatus, ignoreCase = true)
    }
    val text = buildString {
        append(publicTitle)
        append("\nstatus: ").append(normalizedStatus)
        publicSummary?.let { append('\n').append(it) }
    }
    return textPart(ContextItemKind.ExternalTool, text)
}

private fun qualifiedToolName(name: String, namespace: String?): String =
    namespace?.takeIf(String::isNotBlank)?.let { "$it.$name" } ?: name
