package io.github.stream29.kodex.cli.history

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentLifecycleCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.InvalidToolInvocation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.PlanCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentCompleted
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwaitEventResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableDeveloperMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableFallbackJsonTool
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableGeminiModelSteps
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableImageGenerationCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableInvalidToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableMessageCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatch
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReadMediaResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReasoning
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableResponsesObservation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableRetry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableServerToolSearch
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentAskEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCreatedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSwitchHandoff
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSummaryCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTurnAborted
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableWebSearchCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.TurnAbortReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingInvalidToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingInvalidToolInvocation
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPatch
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingServerToolSearch
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.app.history.contract.item.historyTitle
import io.github.stream29.kodex.cli.components.formatPopupTimestamp
import io.github.stream29.kodex.cli.history.HistoryTextStyle as TextStyle
import io.github.stream29.kodex.openai.SearchCommands
import io.github.stream29.kodex.tool.awaitevent.AwaitEventInput
import io.github.stream29.kodex.tool.readmedia.MediaDetail
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolArguments
import kotlinx.coroutines.CancellationException
import kotlinx.datetime.TimeZone
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlin.time.Duration
import kotlin.time.Instant

@Composable
public actual fun HistoryEventContent(
    event: AgentCommit, renderer: HistoryContentRenderer,
    elapsed: Duration?,
) {
    CompositionLocalProvider(
        LocalHistoryRenderer provides renderer,
    ) {
        with(event) { when (this) {
            is StableUserMessage,
            is StableAssistantMessage,
            is StableDeveloperMessage,
            is StableAgentMessage,
            is StableScheduleEvent,
            is StableSubagentCreatedEvent,
            is StableSubagentCompletedEvent,
            is StableSubagentAskEvent,
                ->
                HistoryMessageContentInternal(
                    this,
                    heading = { text, role -> renderer.Heading(text, TextStyle.Bold, role) },
                    body = { text, supporting -> DetailText(text, if (supporting) TextStyle.Dim else TextStyle.Normal) },
                    assistantBody = { renderer.AssistantText(it) },
                    renderer = renderer,
                    creationIndex = null,
                    childName = null,
                    elapsed = elapsed,
                )
            is StableTerminalExitedEvent -> renderer.TerminalExit(
                summary = terminalExitSummary(),
                status = terminalExitHistoryStatus(),
                expansionKey = this,
            ) {
                renderer.Text(name, TextStyle.Dim)
                renderer.Text("Terminal: ${terminalHistoryId()}", TextStyle.Dim)
                renderer.Text("Status: ${terminalExitOutcome()}", TextStyle.Dim)
                renderer.Text(command, TextStyle.Normal)
            }
            is StableAskUserEvent -> renderer.RequestUserInput(this, elapsed)
            is StableReasoning -> renderReasoning()
            is StableInvalidToolCall -> renderInvalidToolCall()
            is StableServerToolSearch -> renderServerToolSearch()
            is StableWebSearchCall -> renderHostedWebSearch()
            is StableImageGenerationCall -> renderHostedImageGeneration()
            is StableContextCompaction -> ContextCompactionEvent(summary = null)
            is StableSummaryCompaction -> ContextCompactionEvent(summary = summary)
            is StableTurnAborted -> renderTurnAborted()
            is AgentLifecycleCommit -> {
                if (this is StableAgentCompleted && outcome == AgentCompletionOutcome.Failure) {
                    renderer.Alert(historyTitle, isError = true) {
                        reason?.let { renderer.Text(it, TextStyle.Normal) }
                    }
                } else {
                    renderer.Heading(historyTitle, TextStyle.Dim)
                    (this as? StableAgentCompleted)?.reason?.let { renderer.Text(it, TextStyle.Normal) }
                }
            }
            is StableError -> renderer.Alert("Execution error", isError = true) {
                renderer.Text(message, TextStyle.Normal)
            }
            is StableRetry -> renderer.RetryObservation("Retry $attempt", message)
            is StableMessageCommit -> renderer.Text(message, TextStyle.Normal)
            is StablePatch -> renderer.StablePatch(this)
            is StableAwait -> renderAwaitEvent()
            is StableSpawnTerminal -> HistorySpawnTerminalContent(this, renderer)
            is StableFallbackJsonTool -> renderFallbackJsonTool()
            is StableAcpToolCall -> renderAcpToolCall()
            is StableReadMedia -> renderReadMedia()
            is PlanCommit -> HistoryPlanContent(this, renderer)
            is KodexAgentSettings, is LlmRequestMeta, is UnstableSnapshot, is AskUserSnapshot,
            is ContinuationCommit, is StableSwitchHandoff, is StableResponsesObservation, is StableGeminiModelSteps ->
                throw IllegalArgumentException("Commit ${commitType.wireName} is not a history row.")
        } }
    }
}

internal fun StableTerminalExitedEvent.terminalExitSummary(): String =
    "$name (terminal ${terminalHistoryId()}: ${terminalExitOutcome()})"

internal fun StableTerminalExitedEvent.terminalExitHistoryStatus(): String =
    if (status == StableTerminalExitedEvent.Status.Exited && exitCode == 0) "completed" else "failed"

private fun StableTerminalExitedEvent.terminalHistoryId(): String = terminalId?.value ?: "#$sessionId"

private fun StableTerminalExitedEvent.terminalExitOutcome(): String = when (status) {
    StableTerminalExitedEvent.Status.Killed -> "killed"
    StableTerminalExitedEvent.Status.Disconnected -> "disconnected (exit code unknown)"
    StableTerminalExitedEvent.Status.Exited -> exitCode?.let { "exit $it" } ?: "exited (exit code unknown)"
}

internal val LocalHistoryRenderer = staticCompositionLocalOf<HistoryContentRenderer> {
    error("History content requires a renderer")
}

@Composable
public actual fun HistoryEventContent(
    event: PendingRecord, renderer: HistoryContentRenderer,
) {
    CompositionLocalProvider(LocalHistoryRenderer provides renderer) { with(event) { when (this) {
        is PendingAcpToolCall -> ToolEvent(
            summary = acpHistoryTitle(title, kind, summary, rawInput, locations).display(LocalHistoryCwd.current),
            rawName = null,
            status = acpHistoryStatus(status, summary, "in_progress"),
            expansionKey = toolCallId,
        ) {
            acpDetails(rawInput, rawOutput, content, locations)
        }

        is PendingPatch -> renderer.PendingPatch(diff)
        is PendingPlanUpdate -> HistoryPlanContent(this, renderer)
        is PendingAwait -> BuiltInToolEvent(
            summary = arguments.displayMessage,
            firstLine = "await_event",
            status = "running",
            expansionKey = callId,
        ) {
            arguments.timeoutSeconds?.let { RecordedField("timeout", "$it seconds") }
            if (arguments.events.isNotEmpty()) RecordedField("events", arguments.events.joinToString("\n") { it.description() })
            timeoutAt?.let { RecordedField("deadline", it.formatHistoryTimestamp()) }
        }

        is PendingSpawnTerminal -> BuiltInToolEvent(
            summary = arguments.name,
            firstLine = arguments.expandedCommandContext(),
            status = "running",
            expansionKey = callId,
        ) {
            LocalHistoryRenderer.current.RecordedMetadata("cmd:", TextStyle.Normal)
            WrappedHistoryText(arguments.cmd)
        }
        is PendingSpawnTerminalAwait -> BuiltInToolEvent(
            summary = arguments.name,
            firstLine = arguments.expandedCommandContext(),
            status = "running",
            expansionKey = callId,
        ) {
            LocalHistoryRenderer.current.RecordedMetadata("cmd:", TextStyle.Normal)
            WrappedHistoryText(arguments.cmd)
            RecordedField("terminal_id", terminalId.value)
            RecordedField("deadline", timeoutAt.formatHistoryTimestamp())
        }

        is PendingReadMedia -> BuiltInToolEvent(
            summary = arguments.ongoingToolSummary(),
            firstLine = compactToolLine(
                "read_media",
                "detail" to arguments.detail?.takeUnless { it == MediaDetail.High }?.name?.lowercase(),
            ),
            status = "running",
            expansionKey = callId,
        ) {
            arguments.path.takeIf(String::isNotBlank)?.let { RecordedField("path", it) }
        }

        is PendingInvalidToolCall -> renderInvalidToolCall()
        is PendingServerToolSearch -> BuiltInToolEvent(
            summary = call.arguments.ongoingServerToolSearchSummary(),
            firstLine = call.arguments.toolSearchContext("server_tool_search"),
            status = call.status ?: "running",
            expansionKey = call.id?.value ?: "server_tool_search",
        )
    } } }
}

@Composable
private fun StableInvalidToolCall.renderInvalidToolCall() {
    if (isRedesignedInternalCall(invocation.displayName())) {
        BuiltInToolEvent(
            summary = invalidToolTitle(invocation.displayName(), invocation is InvalidToolInvocation.Function),
            firstLine = invocation.displayName(),
            status = "failed",
            expansionKey = callId,
        ) {
            when (val input = invocation) {
                is InvalidToolInvocation.Function -> RecordedField("arguments", input.arguments)
                is InvalidToolInvocation.Custom -> RecordedField("input", input.input)
            }
            RecordedErrorField("error", message)
        }
        return
    }
    ToolEvent(
        summary = "Model emitted an invalid tool call",
        rawName = invocation.displayName(),
        status = "failed",
        expansionKey = callId,
    ) {
        section("Invocation") { invocation.renderDetails() }
        section("Error") { DetailRecordedError("Error", message) }
    }
}

@Composable
private fun StableServerToolSearch.renderServerToolSearch() {
    val normalizedStatus = output.status.trim().lowercase().ifEmpty { "completed" }
    BuiltInToolEvent(
        summary = functionToolSummary("server_tool_search", null, failed = normalizedStatus == "failed"),
        firstLine = call.arguments.toolSearchContext("server_tool_search"),
        status = normalizedStatus,
        expansionKey = call.id?.value ?: "server_tool_search",
    ) {
        when (normalizedStatus) {
            "failed" -> RecordedErrorField("status", "failed")
            "incomplete" -> RecordedField("status", "incomplete")
        }
        DiscoveredTools(output.tools) {
            LocalHistoryRenderer.current.RecordedJson(it, TextStyle.Normal)
        }
    }
}

@Composable
private fun StableWebSearchCall.renderHostedWebSearch() {
    val titles = item.action.operationTitles()
    BuiltInToolEvent(
        summary = titles.firstOrNull() ?: "Search the web",
        expandedSummary = titles.joinToString("\n").ifEmpty { "Search the web" },
        firstLine = "hosted_web_search",
        status = item.status ?: "completed",
        expansionKey = item.id?.value ?: "hosted_web_search",
    )
}

@Composable
private fun StableImageGenerationCall.renderHostedImageGeneration() {
    BuiltInToolEvent(
        summary = "Generate image",
        firstLine = "hosted_image_generation",
        status = item.status,
        expansionKey = item.id?.value ?: "hosted_image_generation",
    ) {
        item.revisedPrompt?.takeIf(String::isNotEmpty)?.let { RecordedField("revised_prompt", it) }
        item.result.readableHostedImageReference()?.let { RecordedField("result", it) }
    }
}

@Composable
private fun StableReasoning.renderReasoning() {
    LocalHistoryRenderer.current.Heading("Think", TextStyle.Dim, HistoryHeadingRole.Reasoning)
}

@Composable
private fun ContextCompactionEvent(summary: String?) {
    Header("Context compacted", TextStyle.Dim)
    summary?.takeIf(String::isNotBlank)?.let { DetailText(it, TextStyle.Dim) }
}

@Composable
private fun StableTurnAborted.renderTurnAborted() {
    val renderer = LocalHistoryRenderer.current
    val detail = historyDetail()
    if (isHistoryAlert()) renderer.Alert(historyTitle(), isError = false) { detail?.let { renderer.Text(it, TextStyle.Normal) } }
    else {
        Header(historyTitle(), TextStyle.Dim)
        detail?.let { if (reason == TurnAbortReason.Failed) renderer.RecordedError(it, TextStyle.Dim) else DetailText(it, TextStyle.Dim) }
    }
}

private fun StableTurnAborted.isHistoryCancellation(): Boolean =
    reason == TurnAbortReason.Cancelled || message?.trim()?.trimEnd('.')?.equals("Job was cancelled", ignoreCase = true) == true

internal fun StableTurnAborted.isHistoryAlert(): Boolean = rawStopReason in setOf("max_tokens", "max_turn_requests", "refusal")

internal fun StableTurnAborted.historyDetail(): String? = message?.takeIf { value ->
    value.isNotBlank() && (!isHistoryCancellation() ||
        !value.trim().trimEnd('.').equals("ACP turn cancelled", ignoreCase = true) &&
        !value.trim().trimEnd('.').equals("Job was cancelled", ignoreCase = true) &&
        !value.trim().trimEnd('.').equals("Turn cancelled", ignoreCase = true))
}

internal fun StableTurnAborted.historyTitle(): String = if (isHistoryCancellation()) "Turn cancelled" else when (reason) {
    TurnAbortReason.Cancelled -> "Turn cancelled"
    TurnAbortReason.Interrupted -> "Turn interrupted"
    TurnAbortReason.Failed -> "Turn failed"
    TurnAbortReason.NonMessageStop -> rawStopReason?.takeIf(String::isNotBlank)
        ?.let { "Turn stopped ($it)" }
        ?: "Turn stopped"
}

@Composable
private fun StableFallbackJsonTool.renderFallbackJsonTool() {
    val toolName = qualifiedName(name, namespace)
    if (isReadOnlyUtility(toolName)) {
        BuiltInToolEvent(functionToolSummary(name, namespace, failed = success == false), toolName, success.completedStatus(), callId) {
            val text = (result as? JsonPrimitive)?.contentOrNull ?: result.toString()
            WrappedHistoryText(text)
        }
        return
    }
    ToolEvent(
        summary = functionToolSummary(name, namespace, failed = success == false),
        rawName = toolName,
        status = success.completedStatus(),
        expansionKey = callId,
    ) {
        section("Arguments") { JsonDetail(arguments) }
        section("Result") { JsonDetail(result) }
    }
}

@Composable
private fun StableAcpToolCall.renderAcpToolCall() {
    ToolEvent(
        summary = acpHistoryTitle(title, kind, summary, rawInput, locations).display(LocalHistoryCwd.current),
        rawName = null,
        status = acpHistoryStatus(status, summary, "completed"),
        expansionKey = toolCallId,
    ) {
        acpDetails(rawInput, rawOutput, content, locations)
    }
}

@Composable
private fun HistoryContentDetailsScope.acpDetails(
    input: JsonElement?, output: JsonElement?, content: List<JsonElement>?, locations: List<JsonElement>?,
) {
    val renderer = LocalHistoryRenderer.current
    input?.takeUnless { it == JsonNull || it is JsonObject && it.isEmpty() || it is JsonArray && it.isEmpty() }
        ?.let { section("Input") { renderer.RecordedJson(it.acpRawDetail(), TextStyle.Normal) } }
    output?.takeUnless { it == JsonNull || it is JsonObject && it.isEmpty() || it is JsonArray && it.isEmpty() }
        ?.let { section("Output") { renderer.RecordedJson(it.acpRawDetail(), TextStyle.Normal) } }
    if (!content.isNullOrEmpty()) section("Content") {
        content.forEach { entry ->
            val obj = entry as? JsonObject
            when (obj?.stringOrNull("type")) {
                "content" -> obj["content"]?.let { DetailText(it.expandedJsonDetail()) }
                "text" -> obj.stringOrNull("text")?.let { DetailText(it) }
                "terminal" -> obj.stringOrNull("terminalId")?.let { DetailText("Terminal: $it") }
                    ?: DetailText(entry.expandedJsonDetail())
                "diff" -> {
                    obj.stringOrNull("path")?.let { DetailText(it, TextStyle.Bold) }
                    obj.stringOrNull("oldText")?.let { DetailText("Before:\n$it") }
                    obj.stringOrNull("newText")?.let { DetailText("After:\n$it") }
                }
                else -> DetailText(entry.expandedJsonDetail())
            }
        }
    }
    if (!locations.isNullOrEmpty()) section("Locations") {
        locations.forEach { entry ->
            val obj = entry as? JsonObject
            DetailText(obj?.stringOrNull("path")?.let { path ->
                path + obj.stringOrNull("line")?.let { ":$it" }.orEmpty()
            } ?: entry.expandedJsonDetail())
        }
    }
}

private fun JsonElement.acpRawDetail(): String = when {
    containsInlineMedia() -> expandedJsonDetail()
    this is JsonPrimitive -> contentOrNull.orEmpty().expandedMediaSafeText()
    else -> PrettyAcpHistoryJson.encodeToString(JsonElement.serializer(), this)
}

private val PrettyAcpHistoryJson = Json { prettyPrint = true }

@Composable
private fun StableReadMedia.renderReadMedia() {
    val path = arguments.path.singleLineSummary().takeIf(String::isNotBlank)
    BuiltInToolEvent(
        summary = path?.let { "Read media: $it" } ?: "Read media",
        firstLine = compactToolLine(
            "read_media",
            "detail" to arguments.detail?.takeUnless { it == MediaDetail.High }?.name?.lowercase(),
        ),
        status = result.status(),
        expansionKey = callId,
    ) {
        when (val outcome = result) {
            is StableReadMediaResult.Success -> {
                val requested = arguments.detail ?: MediaDetail.High
                if (outcome.output.detail != requested) {
                    RecordedField("output_detail", outcome.output.detail.name.lowercase())
                }
            }
            is StableReadMediaResult.Failure -> RecordedErrorField("error", outcome.message)
        }
    }
}

@Composable
private fun StableAwait.renderAwaitEvent() {
    BuiltInToolEvent(
        summary = arguments.displayMessage,
        firstLine = "await_event",
        status = when (result) {
            is StableAwaitEventResult.Output -> "succeeded"
            is StableAwaitEventResult.Failure -> "failed"
        },
        expansionKey = callId,
    ) {
        arguments.timeoutSeconds?.let { RecordedField("timeout", "$it seconds") }
        if (arguments.events.isNotEmpty()) RecordedField("events", arguments.events.joinToString("\n") { it.description() })
        when (val outcome = result) {
            is StableAwaitEventResult.Output -> RecordedField("timestamp", outcome.value.timestamp.toString())
            is StableAwaitEventResult.Failure -> RecordedErrorField("error", outcome.message)
        }
    }
}

@Composable
private fun PendingInvalidToolCall.renderInvalidToolCall() {
    if (isRedesignedInternalCall(invocation.displayName())) {
        BuiltInToolEvent(
            summary = invalidToolTitle(invocation.displayName(), invocation is PendingInvalidToolInvocation.Function),
            firstLine = invocation.displayName(),
            status = "failed",
            expansionKey = callId,
        ) {
            when (val input = invocation) {
                is PendingInvalidToolInvocation.Function -> RecordedField("arguments", input.arguments)
                is PendingInvalidToolInvocation.Custom -> RecordedField("input", input.input)
            }
            RecordedErrorField("error", message)
        }
        return
    }
    ToolEvent(
        summary = "Model emitted an invalid tool call",
        rawName = invocation.displayName(),
        status = "failed",
        expansionKey = callId,
        detailStyle = TextStyle.Dim,
    ) {
        section("Invocation") { invocation.renderDetails(TextStyle.Dim) }
        section("Error") { DetailRecordedError("Error", message, TextStyle.Dim) }
    }
}

private fun invalidToolTitle(displayName: String, function: Boolean): String = when {
    function && displayName in setOf("spawn_terminal", "exec_command", "await_event") ->
        functionToolSummary(displayName, null, failed = false)
    else -> "Model emitted an invalid tool call"
}

@Composable
internal fun ToolEvent(
    summary: String,
    rawName: String?,
    status: String,
    expansionKey: Any,
    detailStyle: TextStyle = TextStyle.Normal,
    expandedSummary: String? = null,
    content: @Composable HistoryContentDetailsScope.() -> Unit,
) {
    LocalHistoryRenderer.current.Tool(
        summary, rawName, status, expansionKey, detailStyle, expandedSummary,
    ) { details ->
        HistoryContentDetailsScope(details).content()
    }
}

internal class HistoryContentDetailsScope(
    private val details: HistoryToolDetails,
) {
    @Composable
    internal fun section(
        label: String,
        content: @Composable () -> Unit,
    ) {
        details.Section(label, content)
    }
}

@Composable
private fun Header(
    value: String,
    textStyle: TextStyle,
) {
    LocalHistoryRenderer.current.Heading(value, textStyle)
}

@Composable
internal fun WrappedHistoryText(value: String, textStyle: TextStyle = TextStyle.Normal) {
    LocalHistoryRenderer.current.Text(value, textStyle)
}

@Composable
private fun Detail(
    label: String,
    value: String,
    textStyle: TextStyle = TextStyle.Normal,
) {
    if (value.isNotBlank()) DetailText("$label: $value", textStyle)
}

@Composable
private fun DetailRecordedError(label: String, value: String, fallback: TextStyle = TextStyle.Normal) {
    if (value.isNotBlank()) LocalHistoryRenderer.current.RecordedError("$label: $value", fallback)
}

@Composable
private fun DetailText(
    value: String,
    textStyle: TextStyle = TextStyle.Normal,
) {
    if (value.isNotBlank()) WrappedHistoryText(value, textStyle)
}

@Composable
private fun JsonDetail(
    value: JsonElement,
    textStyle: TextStyle = TextStyle.Normal,
) {
    val detail = value.expandedJsonDetail()
    if (detail.isNotBlank()) {
        LocalHistoryRenderer.current.RecordedJson(detail, textStyle)
    }
}

@Composable
private fun InvalidToolInvocation.renderDetails(
    textStyle: TextStyle = TextStyle.Normal,
) {
    when (this) {
        is InvalidToolInvocation.Function -> Detail("Arguments", arguments, textStyle)
        is InvalidToolInvocation.Custom -> Detail("Input", input, textStyle)
    }
}

@Composable
private fun PendingInvalidToolInvocation.renderDetails(
    textStyle: TextStyle = TextStyle.Normal,
) {
    when (this) {
        is PendingInvalidToolInvocation.Function -> Detail("Arguments", arguments, textStyle)
        is PendingInvalidToolInvocation.Custom -> Detail("Input", input, textStyle)
    }
}

private fun Instant.formatHistoryTimestamp(): String = try {
    formatPopupTimestamp(this, TimeZone.currentSystemDefault())
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    toString()
}

internal fun AwaitEventInput.description(): String = when (this) {
    AwaitEventInput.UserMessage -> "User message"
    AwaitEventInput.AskUserAnswered -> "Ask user answered"
    AwaitEventInput.ScheduleTriggered -> "Schedule triggered"
    is AwaitEventInput.TerminalExited -> "Terminal ${terminalId?.value ?: "legacy session $sessionId"} exits"
    is AwaitEventInput.AgentStopped -> "Agent #$agentId stops"
    is AwaitEventInput.Timeout -> "Timeout after $durationMillis ms"
}

private fun StableReadMediaResult.status(): String = when (this) {
    is StableReadMediaResult.Success -> "succeeded"
    is StableReadMediaResult.Failure -> "failed"
}

private fun Boolean?.completedStatus(): String = when (this) {
    true -> "succeeded"
    false -> "failed"
    null -> "completed"
}

private fun InvalidToolInvocation.displayName(): String = when (this) {
    is InvalidToolInvocation.Function -> qualifiedName(name, namespace)
    is InvalidToolInvocation.Custom -> qualifiedName(name, namespace)
}

private fun PendingInvalidToolInvocation.displayName(): String = when (this) {
    is PendingInvalidToolInvocation.Function -> qualifiedName(name, namespace)
    is PendingInvalidToolInvocation.Custom -> qualifiedName(name, namespace)
}

private fun qualifiedName(
    name: String,
    namespace: String?,
): String = namespace?.takeIf(String::isNotBlank)?.let { "$it.$name" } ?: name

internal fun functionToolOngoingSummary(
    name: String,
    namespace: String?,
): String = when (qualifiedName(name, namespace)) {
    "await_event" -> "Waiting for events"
    "spawn_terminal", "exec_command", "shell.run" -> "Running a command"

    "write_stdin" -> "Interacting with a terminal session"
    "read_media" -> "Reading media"
    "view_image" -> "Viewing an image"
    "image_gen.imagegen",
    "hosted_image_generation",
        -> "Generating an image"

    "request_user_input" -> "Waiting for user input"
    "tool_search",
    "server_tool_search",
        -> "Searching available tools"

    "web.run",
    "hosted_web_search",
        -> "Searching the web"

    "spawn_agent" -> "Starting an agent"
    "send_message" -> "Sending a message to an agent"
    "followup_task" -> "Resuming an agent task"
    "wait_agent" -> "Waiting for an agent"
    "interrupt_agent" -> "Interrupting an agent"
    "list_agents" -> "Listing agents"
    "update_plan" -> "Updating the plan"
    "get_context_remaining" -> "Checking remaining context"
    "clock.curr_time" -> "Checking the current time"
    else -> "Running ${qualifiedName(name, namespace)}"
}

internal fun customToolOngoingSummary(
    name: String,
    namespace: String?,
    input: String,
): String {
    if (qualifiedName(name, namespace) != "web.run") {
        return functionToolOngoingSummary(name, namespace)
    }
    val commands = runCatching {
        HistoryViewJson.decodeFromString(SearchCommands.serializer(), input)
    }.getOrNull()
    return commands?.ongoingToolSummary() ?: "Searching the web"
}

private fun ReadMediaToolArguments.ongoingToolSummary(): String =
    path.singleLineSummary()
        .takeIf(String::isNotBlank)
        ?.let { path -> "Reading media: $path" }
        ?: "Reading media"

internal fun JsonElement.ongoingServerToolSearchSummary(): String {
    val paths = ((this as? JsonObject)?.get("paths") as? JsonArray)
        ?.mapNotNull { value -> (value as? JsonPrimitive)?.contentOrNull }
        ?.map(String::singleLineSummary)
        ?.filter(String::isNotBlank)
        .orEmpty()
    return paths.takeIf(List<String>::isNotEmpty)
        ?.joinToString(prefix = "Searching cloud tools: ")
        ?: "Searching cloud tools"
}

private fun SearchCommands.ongoingToolSummary(): String = when {
    !searchQuery.isNullOrEmpty() -> searchQuery.orEmpty().first().q.singleLineSummary()
        .takeIf(String::isNotBlank)
        ?.let { query -> "Searching the web: $query" }
        ?: "Searching the web"

    !open.isNullOrEmpty() -> "Opening a web page"
    !find.isNullOrEmpty() -> "Searching a web page for text"
    else -> "Using web search"
}

private fun String.singleLineSummary(): String =
    lineSequence()
        .map { line -> line.trim() }
        .filter(String::isNotEmpty)
        .joinToString(" ")

private val HistoryViewJson = Json {
    ignoreUnknownKeys = true
}

internal fun JsonElement.expandedJsonDetail(): String = when (this) {
    is JsonObject -> when {
        isInlineMediaObject() -> binaryReference()
        containsInlineMedia() -> "[structured data with inline media]"
        stringOrNull("type") == "text" -> stringOrNull("text").orEmpty().expandedMediaSafeText()
        else -> toString()
    }

    is JsonArray ->
        if (containsInlineMedia()) {
            "[list with inline media]"
        } else {
            toString()
        }

    is JsonPrimitive -> contentOrNull?.expandedMediaSafeText() ?: toString().expandedMediaSafeText()
}

private val InlineMediaTypes = setOf("image", "audio", "video", "image_url", "input_image", "input_audio")

private fun JsonObject.isInlineMediaObject(): Boolean {
    val type = stringOrNull("type")?.lowercase()
    val mime = (stringOrNull("mimeType") ?: stringOrNull("mime_type"))?.lowercase()
    val hasBinaryPayload = stringOrNull("data") != null || stringOrNull("blob") != null
    val hasDataUri = stringOrNull("image_url")?.startsWith("data:", ignoreCase = true) == true ||
        stringOrNull("imageUrl")?.startsWith("data:", ignoreCase = true) == true
    return type in InlineMediaTypes ||
        (mime != null && (mime.startsWith("image/") || mime.startsWith("audio/") || mime.startsWith("video/")) && hasBinaryPayload) ||
        hasDataUri
}

internal fun JsonElement.containsInlineMedia(): Boolean = when (this) {
    is JsonObject -> isInlineMediaObject() || values.any(JsonElement::containsInlineMedia)
    is JsonArray -> any(JsonElement::containsInlineMedia)
    is JsonPrimitive -> contentOrNull?.startsWith("data:", ignoreCase = true) == true
}

private fun JsonObject.binaryReference(): String {
    val type = stringOrNull("type")?.lowercase()
    val mime = (stringOrNull("mimeType") ?: stringOrNull("mime_type"))?.lowercase()
    val isImage = type == "image" || type == "image_url" || type == "input_image" ||
        mime?.startsWith("image/") == true ||
        stringOrNull("image_url")?.startsWith("data:", ignoreCase = true) == true ||
        stringOrNull("imageUrl")?.startsWith("data:", ignoreCase = true) == true
    val kind = if (isImage) "image" else "media"
    val data = stringOrNull("data")
        ?: stringOrNull("blob")
        ?: stringOrNull("image_url")
        ?: stringOrNull("imageUrl")
    return data?.let { "[inline $kind, ${it.length} characters]" } ?: "[$kind]"
}

private fun JsonObject.stringOrNull(name: String): String? =
    (this[name] as? JsonPrimitive)?.contentOrNull

private fun String.expandedMediaSafeText(): String =
    if (startsWith("data:", ignoreCase = true)) "[inline data, $length characters]" else this
