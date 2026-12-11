package io.github.stream29.kodex.cli.history

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.PlanCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableCommandExecutionAction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableCommandExecutionResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableCommandExecution
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePlanUpdateResult
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPlanUpdate
import io.github.stream29.kodex.openai.PlanItemArg
import io.github.stream29.kodex.tool.unifiedexec.ExecCommandArguments
import io.github.stream29.kodex.tool.unifiedexec.SpawnTerminalArguments
import io.github.stream29.kodex.tool.unifiedexec.TerminalExecutionStatus
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecDefaultMaxOutputTokens
import io.github.stream29.kodex.tool.unifiedexec.WriteStdinArguments
import kotlin.time.Duration

internal const val UnnamedCommandHistoryTitle = "Run a command"

@Composable
public actual fun HistoryPlanContent(event: PlanCommit, renderer: HistoryContentRenderer) {
    PlanContent(event.arguments.explanation, event.arguments.plan, false, renderer)
    if (event is StablePlanUpdate) {
        val failure = event.result as? StablePlanUpdateResult.Failure
        failure?.message?.takeIf(String::isNotBlank)?.let { message ->
            renderer.RecordedError(message, HistoryTextStyle.Dim)
        }
    }
}

@Composable
public actual fun HistoryPlanContent(event: PendingPlanUpdate, renderer: HistoryContentRenderer) {
    PlanContent(event.arguments.explanation, event.arguments.plan, true, renderer)
}

@Composable
private fun PlanContent(
    explanation: String?, plan: List<PlanItemArg>, pending: Boolean, renderer: HistoryContentRenderer,
) {
    val note = explanation?.trim()?.takeIf(String::isNotEmpty)
    renderer.Plan(HistoryPlanModel(note, plan, pending, "(no steps provided)"))
}

@Composable
public actual fun HistoryCommandContent(event: StableCommandExecution, renderer: HistoryContentRenderer) {
    val action = event.action
    val summary = when (action) {
        is StableCommandExecutionAction.ExecCommand -> action.arguments.name
        is StableCommandExecutionAction.SpawnTerminal -> action.arguments.name
        is StableCommandExecutionAction.WriteStdin -> if (action.arguments.chars.isEmpty()) "Poll terminal output" else "Write to terminal"
    }
    val firstLine = when (action) {
        is StableCommandExecutionAction.ExecCommand -> action.arguments.expandedCommandContext()
        is StableCommandExecutionAction.SpawnTerminal -> action.arguments.expandedCommandContext()
        is StableCommandExecutionAction.WriteStdin -> action.arguments.expandedCommandContext()
    }
    val outcome = event.result
    val status = when (outcome) {
        is StableCommandExecutionResult.Failure -> "failed"
        is StableCommandExecutionResult.Output -> when {
            outcome.value.status == TerminalExecutionStatus.Disconnected -> "failed"
            outcome.value.exitCode == null -> "completed"
            outcome.value.exitCode == 0 -> "succeeded"
            else -> "failed"
        }
    }
    val rawName = "spawn_terminal".takeIf { action is StableCommandExecutionAction.SpawnTerminal }
    renderer.Tool(summary, rawName, status, event.callId, HistoryTextStyle.Normal, summary) { details ->
        details.RecordedMetadata(firstLine, HistoryTextStyle.Normal)
        if (action is StableCommandExecutionAction.ExecCommand) {
            details.RecordedMetadata("cmd:", HistoryTextStyle.Normal)
            details.Text(action.arguments.command, HistoryTextStyle.Normal)
        }
        if (action is StableCommandExecutionAction.SpawnTerminal) {
            details.RecordedMetadata("cmd:", HistoryTextStyle.Normal)
            details.Text(action.arguments.cmd, HistoryTextStyle.Normal)
        }
        if (action is StableCommandExecutionAction.WriteStdin && action.arguments.chars.isNotEmpty()) {
            details.Text("chars: ${action.arguments.chars}", HistoryTextStyle.Normal)
        }
        when (outcome) {
            is StableCommandExecutionResult.Failure -> details.Text("error: ${outcome.message}", HistoryTextStyle.Normal)
            is StableCommandExecutionResult.Output -> {
                val output = outcome.value
                val metadata = buildList {
                    output.terminalId?.let { add("terminal_id=${it.value}") }
                    output.status?.let { add("status=${it.name.lowercase()}") }
                    if (output.timedOut) add("timed_out=true")
                    output.exitCode?.let { add("exit_code=$it") }
                    add("wall_time=${output.wallTimeSeconds}s")
                    add("original_token_count=${output.originalTokenCount}")
                }.joinToString("; ")
                details.RecordedMetadata("output($metadata):", HistoryTextStyle.Normal)
                details.RecordedOutput(output.output, HistoryTextStyle.Normal)
            }
        }
    }
}

internal fun SpawnTerminalArguments.expandedCommandContext(): String = compactToolLine(
    "spawn_terminal", "cwd" to workdir?.takeIf(String::isNotEmpty), "shell" to shell?.path?.toString(),
    "timeout" to "$timeout seconds", "notify_on_exit" to notifyOnExit,
    "max_output_tokens" to maxOutputTokens.takeUnless { it == UnifiedExecDefaultMaxOutputTokens },
)

public actual fun ExecCommandArguments.expandedCommandContext(): String = compactToolLine(
    "exec_command", "cwd" to workdir?.takeIf(String::isNotEmpty), "shell" to shell?.path?.toString(),
    "yield_time_ms" to yieldTimeMillis,
    "max_output_tokens" to maxOutputTokens.takeUnless { it == UnifiedExecDefaultMaxOutputTokens },
)

public actual fun WriteStdinArguments.expandedCommandContext(): String = compactToolLine(
    "write_stdin", "yield_time_ms" to yieldTimeMillis,
    "max_output_tokens" to maxOutputTokens.takeUnless { it == UnifiedExecDefaultMaxOutputTokens },
)

internal fun compactToolLine(name: String, vararg fields: Pair<String, Any?>): String = buildString {
    append(name)
    fields.forEach { (key, value) -> if (value != null) append("; $key=$value") }
}

public actual fun Duration.historyElapsedSuffix(): String = " +${roundToMilliseconds()}"
