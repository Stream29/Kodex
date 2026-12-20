package io.github.stream29.kodex.cli.history

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePlanUpdateResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminalResult
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPlanUpdate
import io.github.stream29.kodex.openai.PlanItemArg
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalDefaultMaxOutputTokens
import io.github.stream29.kodex.tool.spawnterminal.TerminalExecutionStatus
import kotlin.time.Duration

@Composable
public actual fun HistoryPlanContent(event: IndexEvent.NoSteer.PlanUpdate, renderer: HistoryContentRenderer) {
    PlanContent(event.arguments.explanation, event.arguments.plan, false, renderer)
}

@Composable
internal fun LegacyToolPlanContent(event: StablePlanUpdate, renderer: HistoryContentRenderer) {
    val failureMessage = (event.result as? StablePlanUpdateResult.Failure)
        ?.message?.takeIf(String::isNotBlank)
    PlanContent(event.arguments.explanation, event.arguments.plan, false, renderer, failureMessage)
}

@Composable
public actual fun HistoryPlanContent(event: PendingPlanUpdate, renderer: HistoryContentRenderer) {
    PlanContent(event.arguments.explanation, event.arguments.plan, true, renderer)
}

@Composable
internal fun HistoryContentRenderer.InlineTodo(steps: List<PlanItemArg>) {
    if (steps.isEmpty()) return
    Plan(HistoryPlanModel(null, steps, pending = false, emptyLabel = null, inline = true))
}

@Composable
private fun PlanContent(
    explanation: String?, plan: List<PlanItemArg>, pending: Boolean, renderer: HistoryContentRenderer,
    failureMessage: String? = null,
) {
    val note = explanation?.trim()?.takeIf(String::isNotEmpty)
    renderer.Plan(HistoryPlanModel(note, plan, pending, "(no steps provided)", failureMessage = failureMessage))
}

@Composable
public actual fun HistorySpawnTerminalContent(event: StableSpawnTerminal, renderer: HistoryContentRenderer) {
    val summary = event.arguments.name
    val firstLine = event.arguments.expandedCommandContext()
    val outcome = event.result
    val status = when (outcome) {
        is StableSpawnTerminalResult.Failure -> "failed"
        is StableSpawnTerminalResult.Output -> when {
            outcome.value.status == TerminalExecutionStatus.Disconnected ||
                outcome.value.status == TerminalExecutionStatus.Killed -> "failed"
            outcome.value.exitCode == null || outcome.value.exitCode == 0 -> ""
            else -> "failed"
        }
    }
    renderer.Tool(summary, null, status, event.callId, HistoryTextStyle.Normal, summary) { details ->
        details.RecordedMetadata(firstLine, HistoryTextStyle.Normal)
        details.RecordedMetadata("cmd:", HistoryTextStyle.Normal)
        details.Text(event.arguments.cmd, HistoryTextStyle.Normal)
        when (outcome) {
            is StableSpawnTerminalResult.Failure ->
                renderer.RecordedError("error: ${outcome.message}", HistoryTextStyle.Normal)
            is StableSpawnTerminalResult.Output -> {
                val output = outcome.value
                val metadata = buildList {
                    output.terminalId?.let { add("terminal_id=${it.value}") }
                    output.shell?.takeIf(String::isNotEmpty)?.let { add("shell=$it") }
                    output.status?.takeUnless { it == TerminalExecutionStatus.Exited && output.exitCode != null }
                        ?.let { add("status=${it.name.lowercase()}") }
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

public actual fun SpawnTerminalArguments.expandedCommandContext(): String = compactToolLine(
    "spawn_terminal", "cwd" to workdir?.takeIf(String::isNotEmpty), "shell" to shell?.takeIf(String::isNotEmpty),
    "timeout" to "$timeout seconds",
    "notify_on_exit" to notifyOnExit.takeUnless { it },
    "max_output_tokens" to maxOutputTokens.takeUnless { it == SpawnTerminalDefaultMaxOutputTokens },
)

internal fun compactToolLine(name: String, vararg fields: Pair<String, Any?>): String = buildString {
    append(name)
    fields.forEach { (key, value) -> if (value != null) append("; $key=$value") }
}

public actual fun String.historyToolDisplayStatus(): String {
    val normalized = trim()
    return when (normalized.lowercase()) {
        "", "completed", "succeeded" -> ""
        else -> normalized
    }
}

public actual fun Duration.historyElapsedSuffix(): String = " +${roundToMilliseconds()}"
