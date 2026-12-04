package io.github.stream29.kodex.cli.history

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SetCwdWorkspace
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableJsonTool
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.readSetCwdRecord
import io.github.stream29.kodex.env.protocol.formatWorkspaceDirectory
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

public actual fun StableJsonTool.setCwdHistoryPresentation(
    environmentNames: Map<String, String>,
): SetCwdHistoryPresentation? {
    val record = readSetCwdRecord() ?: return null

    val fields = result as? JsonObject
    if (success == false) {
        val reason = record.failure?.description ?: fields.recordedString("error")?.let { error ->
            val legacyIds = listOfNotNull(
                fields.recordedString("previous_environment_id"),
                fields.recordedString("environment_id"),
                (arguments as? JsonObject).recordedString("environment_id")?.trim(),
            )
            publicFailureReason(error, legacyIds)
        }
        val summary = "Failed to change working directory"
        val brief = reason?.lineSequence()?.firstOrNull { it.isNotBlank() }?.trim()
        return SetCwdHistoryPresentation(
            summary = if (brief == null) summary else "$summary: ${if (brief.length > 160) brief.take(159) + "…" else brief}",
            failureReason = reason,
        )
    }

    fun resolveCwd(
        workspace: SetCwdWorkspace?,
        pathKey: String,
        nameKey: String,
    ): String? {
        if (!record.legacy) {
            return workspace?.let {
                formatWorkspaceDirectory(environmentNames[it.environmentId], it.path)
            }
        }
        val path = workspace?.path ?: fields.recordedString(pathKey) ?: return null
        val name = workspace?.environmentId?.let { environmentNames[it] } ?: fields.recordedString(nameKey)
        return formatWorkspaceDirectory(name, path)
    }

    // Only recorded or registered labels can describe committed environments.
    // Invocation arguments describe a request and IDs are never a substitute for a label.
    val to = resolveCwd(record.updated, "cwd", "environment_name")
    return SetCwdHistoryPresentation(
        summary = if (to == null) "Changed working directory" else "Changed working directory to $to",
        from = resolveCwd(record.previous, "previous_cwd", "previous_environment_name"),
        to = to,
    )
}

private fun JsonObject?.recordedString(key: String): String? =
    (this?.get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf(String::isNotBlank)

private fun publicFailureReason(error: String, legacyIds: List<String>): String {
    // Older results interpolate an ID into these messages even if no ID was passed
    // by the caller. Keep the reason without displaying that environment reference.
    val legacyEnvironmentSuffix = if (error.startsWith("Environment '")) {
        LegacyEnvironmentFailureSuffixes.firstOrNull(error::endsWith)
    } else {
        null
    }
    val reason = when {
        legacyEnvironmentSuffix != null -> "Environment${legacyEnvironmentSuffix.removePrefix("'")}"
        error.startsWith("Cannot use '") && "' on '" in error && "': " in error ->
            "Cannot use the requested directory: ${error.substringAfterLast("': ")}"
        else -> error
    }
    return legacyIds.distinct().sortedByDescending(String::length).fold(reason) { text, id ->
        text.replace(id, "[environment]")
    }
}

private val LegacyEnvironmentFailureSuffixes = listOf(
    "' is offline.",
    "' has been revoked.",
    "' disconnected or reconnected during validation. Retry set_cwd.",
)
