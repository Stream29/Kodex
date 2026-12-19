package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminalResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatch
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatchToolExecutionResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePlanUpdateResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableWebSearchCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPatch
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.mcp.contract.formatMcpDiagnostic
import io.github.stream29.kodex.mcp.contract.redactMcpDiagnostic
import io.github.stream29.kodex.openai.PlanItemArg
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.openai.StepStatus
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.progressNoteProblem
import io.github.stream29.kodex.openai.WebSearchAction
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalOutput
import io.github.stream29.kodex.utils.applypatch.AddFileHunk
import io.github.stream29.kodex.utils.applypatch.ApplyPatchException
import io.github.stream29.kodex.utils.applypatch.Patch
import io.github.stream29.kodex.utils.applypatch.PatchAffectedPaths
import io.github.stream29.kodex.utils.applypatch.PatchApplyResult
import io.github.stream29.kodex.utils.applypatch.UpdateFileHunk
import io.github.stream29.kodex.utils.applypatch.parsePatch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

internal fun String.withoutNul(): String = replace("\u0000", "")

internal fun JsonObject.stringField(name: String): String? = get(name).textOrNull()

private fun JsonElement?.textOrNull(): String? =
    (this as? JsonPrimitive)?.takeIf { it.isString }?.content

/** Clean decoded JSON strings, not the serialized escapes (which may occur literally in a tool result). */
internal fun JsonObject.withoutNul(): JsonObject =
    JsonObject(entries.associate { (key, value) -> key.withoutNul() to value.withoutNulValue() })

private fun JsonElement.withoutNulValue(): JsonElement = when (this) {
    is JsonObject -> withoutNul()
    is JsonArray -> JsonArray(map { it.withoutNulValue() })
    is JsonPrimitive -> if (isString) JsonPrimitive(content.withoutNul()) else this
}

internal class AcpToolProjection(private val callId: String, call: JsonObject) {
    private val nativePlan = call.isNativePlanTool()
    private val name = call.stringField("name")
    private val title = call.stringField("title") ?: name ?: callId
    private val kind = call.stringField("kind")
    private val summary = call.stringField("summary") ?: call.stringField("inputSummary")
    private val rawInput = call["rawInput"]?.takeUnless { it == JsonNull } ?: call["args"]
    private val rawOutput = (call["rawOutput"]?.takeUnless { it == JsonNull } ?: call["result"])
        ?.takeUnless { it is JsonObject && it.isEmpty() }
    private val content = call["content"] as? JsonArray
    private val locations = call["locations"] as? JsonArray
    private val input = rawInput as? JsonObject
    private val output = rawOutput as? JsonObject
    private val command = if (!nativePlan && (kind == "execute" || name == "run_command")) commandArgs() else null
    private val patchProjection = if (!nativePlan && (kind == "edit" || name in setOf("edit_file", "write_file") ||
        content.orEmpty().any { (it as? JsonObject)?.stringField("type") == "diff" }
    )) {
        try {
            Result.success(patch())
        } catch (failure: ApplyPatchException) {
            Result.failure(failure)
        }
    } else null
    private val patch = patchProjection?.getOrNull()
    private val projectedSummary = patchProjection?.exceptionOrNull()?.let { failure ->
        val diagnostic = "Could not parse the projected ACP patch: ${formatMcpDiagnostic(failure).withoutNul()}"
        summary?.takeIf(String::isNotBlank)?.let { "$it\n$diagnostic" } ?: diagnostic
    } ?: summary

    fun pending(status: String): PendingRecord = when {
        command != null -> PendingSpawnTerminal(callId, arguments = command)
        patch != null -> PendingPatch(callId, diff = patch)
        else -> PendingAcpToolCall(callId, title, kind, status, projectedSummary, rawInput, rawOutput, content, locations)
    }

    fun completed(status: String): AgentCommit {
        val failed = status == "failed"
        if (command != null) commandResult(failed)?.let {
            return StableSpawnTerminal(callId, arguments = command, result = it)
        }
        if (patch != null) return StablePatch(
            callId, diff = patch,
            result = if (failed) StablePatchToolExecutionResult.Failure(failureMessage())
            else StablePatchToolExecutionResult.Success(PatchApplyResult(PatchAffectedPaths(
                added = patch.hunks.filterIsInstance<AddFileHunk>().map { it.path },
                modified = patch.hunks.filterIsInstance<UpdateFileHunk>().map { it.path },
                deleted = emptyList(),
            ))),
        )
        if (nativePlan) {
            val diagnostic = if (failed) failureMessage() else "Could not parse ACP plan; todo unchanged."
            return StableAcpToolCall(callId, title, kind, status,
                listOfNotNull(summary, diagnostic).distinct().joinToString("\n"), rawInput, rawOutput, content, locations)
        }
        if (kind == "search" || name == "search_web") searchAction()?.let {
            return StableWebSearchCall(ResponseItem.WebSearchCall(ResponseItemId(callId), status, it))
        }
        return StableAcpToolCall(callId, title, kind, status, projectedSummary, rawInput, rawOutput, content, locations)
    }

    private fun commandArgs(): SpawnTerminalArguments? {
        val cmd = (input?.stringField("CommandLine") ?: input?.stringField("command") ?: input?.stringField("cmd")
            ?: rawInput.textOrNull())?.takeIf { it.isNotBlank() } ?: return null
        val label = sequenceOf(summary, input?.stringField("toolSummary"), title, "Run command")
            .filterNotNull()
            .map { value -> value.replace(Regex("[\\x00-\\x1f\\x7f-\\x9f\\u2028\\u2029]+"), " ").trim() }
            .first { it.isNotBlank() }
        return SpawnTerminalArguments(
            cmd = cmd,
            name = label,
            timeout = 0L,
            notifyOnExit = false,
            workdir = input?.stringField("Cwd") ?: input?.stringField("cwd") ?: input?.stringField("workdir"),
        )
    }

    private fun commandResult(failed: Boolean): StableSpawnTerminalResult? {
        val exitField = output?.get("exit_code") ?: output?.get("exitCode")
        val exit = (exitField as? JsonPrimitive)?.intOrNull
        val text = output?.stringField("output") ?: output?.stringField("stdout") ?: rawOutput.textOrNull() ?: textContent()
        val stderr = output?.stringField("stderr")
        val details = if (failed || (exit != null && exit != 0)) {
            listOfNotNull(output?.stringField("message"), output?.get("error")?.takeUnless { it == JsonNull }?.let {
                it.textOrNull() ?: it.toString()
            })
        } else emptyList()
        val combined = (listOfNotNull(text, stderr) + details)
            .filterNot(String::isBlank).distinct().joinToString("\n").let { redactMcpDiagnostic(it) }
        // Native Output renders non-zero as failed while retaining both streams and peer details.
        if (exit != null && (exit != 0 || !failed)) return StableSpawnTerminalResult.Output(
            SpawnTerminalOutput(
                chunkId = callId,
                wallTimeSeconds = (output?.get("wall_time_seconds") as? JsonPrimitive)?.doubleOrNull
                    ?.takeIf { it.isFinite() && it >= 0 } ?: 0.0,
                exitCode = exit,
                originalTokenCount = (output?.get("original_token_count") as? JsonPrimitive)?.longOrNull ?: 0L,
                output = combined.ifEmpty { text.orEmpty() },
            ),
        )
        if (failed) return StableSpawnTerminalResult.Failure(combined.ifBlank { failureMessage() })
        // An unknown exit code isn't a running native terminal or a successful exit.
        return null
    }

    private fun textContent(): String? = content?.mapNotNull {
        val block = it as? JsonObject ?: return@mapNotNull null
        val value = block["content"] as? JsonObject ?: return@mapNotNull null
        if (block.stringField("type") == "content" && value.stringField("type") == "text") value.stringField("text")
        else null
    }?.takeIf { it.isNotEmpty() }?.joinToString("\n")

    private fun failureMessage(): String =
        output?.stringField("message") ?: output?.stringField("error") ?: rawOutput.textOrNull() ?: textContent()
        ?: "ACP tool failed: $title"

    private fun searchAction(): WebSearchAction.Search? {
        val query = (input?.stringField("query") ?: input?.stringField("Query") ?: rawInput.textOrNull())
            ?.takeIf { it.isNotBlank() }
        val queries = ((input?.get("queries") ?: input?.get("Queries")) as? JsonArray)
            ?.mapNotNull { it.textOrNull()?.takeIf(String::isNotBlank) }?.takeIf { it.isNotEmpty() }
        return if (query == null && queries == null) null else WebSearchAction.Search(query, queries)
    }

    private fun patch(): Patch? {
        val diffs = content.orEmpty().filterIsInstance<JsonObject>().filter { it.stringField("type") == "diff" }
        val patchText = buildString {
            appendLine("*** Begin Patch")
            if (diffs.isNotEmpty()) {
                // Prefer the actual ACP before/after snapshots to the requested edits.
                if (diffs.size != content?.size) return null
                for (diff in diffs) {
                    val path = diff.stringField("path")?.takeIf(::validPatchPath) ?: return null
                    val after = diff.stringField("newText") ?: return null
                    val before = diff.stringField("oldText")
                    if (before == null) {
                        if (diff["oldText"] != null && diff["oldText"] != JsonNull) return null
                        if (!appendAddition(path, after)) return null
                    } else {
                        if (before == after) return null
                        appendLine("*** Update File: $path")
                        if (!appendChange(before, after, wholeFile = true)) return null
                    }
                }
            } else {
                val obj = input ?: return null
                val path = obj.stringField("Path")?.takeIf(::validPatchPath) ?: return null
                val replacement = obj.stringField("Content")
                if (replacement != null) {
                    val before = obj.stringField("OldContent")
                    if (before != null) {
                        if (before == replacement) return null
                        appendLine("*** Update File: $path")
                        if (!appendChange(before, replacement, wholeFile = true)) return null
                    } else {
                        // Overwriting an existing file without its prior bytes is not an add.
                        if ((obj["Overwrite"] as? JsonPrimitive)?.booleanOrNull != false) return null
                        if (!appendAddition(path, replacement)) return null
                    }
                } else {
                    val edits = (obj["Edits"] as? JsonArray) ?: if ("Edits" in obj) return null else listOf(obj)
                    if (edits.isEmpty() || (obj["AllowMultiple"] as? JsonPrimitive)?.booleanOrNull == true) return null
                    appendLine("*** Update File: $path")
                    for (entry in edits) {
                        val edit = entry as? JsonObject ?: return null
                        if ((edit["AllowMultiple"] as? JsonPrimitive)?.booleanOrNull == true) return null
                        val before = edit.stringField("Target")?.takeIf { it.isNotEmpty() } ?: return null
                        val after = edit.stringField("Replacement") ?: return null
                        if (before == after || !appendChange(before, after, wholeFile = false)) return null
                    }
                }
            }
            append("*** End Patch")
        }
        return patchText.parsePatch().takeIf { it.hunks.isNotEmpty() }
    }
}

private fun validPatchPath(path: String): Boolean =
    path.isNotBlank() && path == path.trim() && '\n' !in path && '\r' !in path

private fun StringBuilder.appendAddition(path: String, text: String): Boolean {
    // Native add hunks have an implicit final LF when nonempty.
    if ('\r' in text || (text.isNotEmpty() && !text.endsWith('\n'))) return false
    appendLine("*** Add File: $path")
    appendDiffLines('+', text)
    return true
}

private fun StringBuilder.appendChange(before: String, after: String, wholeFile: Boolean): Boolean {
    if ('\r' in before || '\r' in after) {
        throw ApplyPatchException("Native patch hunks cannot preserve CR or CRLF line endings.")
    }
    // Line hunks cannot encode a change in the final-LF bit.
    if (wholeFile && listOf(before, after).any { it.isNotEmpty() && !it.endsWith('\n') }) return false
    if (!wholeFile && after.isNotEmpty() && before.endsWith('\n') != after.endsWith('\n')) return false
    appendLine("@@")
    appendDiffLines('-', before)
    appendDiffLines('+', after)
    if (wholeFile) appendLine("*** End of File")
    return true
}

private fun StringBuilder.appendDiffLines(prefix: Char, text: String) {
    if (text.isNotEmpty()) text.removeSuffix("\n").split('\n').forEach { appendLine("$prefix$it") }
}

/** Native pending records here are remote observations, never queued for local tool dispatch. */
internal fun PendingRecord.failAcpTool(message: String): AgentCommit? = when (this) {
    is PendingAcpToolCall -> toFailedStableToolCall(message)
    is PendingSpawnTerminal -> StableSpawnTerminal(
        callId, itemId, arguments, StableSpawnTerminalResult.Failure(message),
    )
    is PendingPatch -> StablePatch(callId, itemId, diff, StablePatchToolExecutionResult.Failure(message))
    is PendingPlanUpdate -> StablePlanUpdate(callId, itemId, arguments, StablePlanUpdateResult.Failure(message))
    else -> null
}

internal fun JsonObject.isNativePlanTool(): Boolean = when (stringField("name")) {
    "update_plan", "update_steps" -> true
    else -> false
}

internal fun JsonObject.toNativeTodoCommitOrNull(): IndexEvent.NoSteer.ProgressNote? {
    val entries = (get("entries") ?: get("plan") ?: get("steps")) as? JsonArray ?: return null
    val lines = mutableListOf(stringField("explanation")?.withoutNul()?.takeIf(String::isNotBlank) ?: "Update todo")
    val items = entries.map { entry ->
        val obj = entry as? JsonObject ?: return null
        val step = (obj.stringField("content") ?: obj.stringField("step") ?: obj.stringField("title"))
            ?.withoutNul()?.takeIf(String::isNotBlank) ?: return null
        val rawStatus = when (obj["status"]) {
            null, JsonNull -> "pending"
            else -> obj.stringField("status")?.withoutNul()?.lowercase() ?: return null
        }
        val status = when (rawStatus) {
            "pending" -> StepStatus.Pending
            "in_progress", "inprogress", "running" -> StepStatus.InProgress
            "completed", "done" -> StepStatus.Completed
            "skipped", "failed" -> {
                lines += "$step: $rawStatus"
                StepStatus.Completed
            }
            else -> return null
        }
        PlanItemArg(step = step, status = status)
    }
    val message = lines.joinToString("\n")
    if (progressNoteProblem(message, items, acpNative = true) != null) return null
    return IndexEvent.NoSteer.ProgressNote(message, todo = items)
}

/** Match one adjacent pair only; a repeated update from the same source is a real occurrence. */
internal class NativeTodoMirrors {
    private var previous: IndexEvent.NoSteer.ProgressNote? = null
    private var previousId: String? = null
    private var previousTool = false

    fun reset() { previous = null }

    fun accept(note: IndexEvent.NoSteer.ProgressNote, tool: Boolean, id: String?): Boolean {
        if (previous == note && previousTool != tool && (id == null || previousId == null || previousId == id)) {
            reset()
            return false
        }
        previous = note
        previousTool = tool
        previousId = id
        return true
    }
}

/** A plan tool owns no durable pending record unless its name was supplied late. */
internal suspend fun JsonObject.handleNativePlanTool(
    status: String,
    cache: () -> Unit,
    complete: suspend (IndexEvent.NoSteer.ProgressNote) -> Unit,
): Boolean {
    if (!isNativePlanTool()) return false
    when (status) {
        "pending", "in_progress", "running" -> cache()
        "completed" -> {
            val input = get("rawInput")?.takeUnless { it == JsonNull } ?: get("args")
            val note = (input as? JsonObject)?.toNativeTodoCommitOrNull() ?: return false
            complete(note)
        }
        else -> return false
    }
    return true
}
