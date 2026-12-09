package io.github.stream29.kodex.cli.history

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SetCwdWorkspace
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSetCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSetCwdResult
import io.github.stream29.kodex.env.protocol.formatWorkspaceDirectory

public actual fun StableSetCwd.setCwdHistoryPresentation(
    environmentNames: Map<String, String>,
): SetCwdHistoryPresentation = when (val outcome = result) {
    is StableSetCwdResult.Failure -> {
        val reason = outcome.failure?.description
            ?: outcome.message?.takeIf(String::isNotBlank)?.let { publicFailureReason(it, listOfNotNull(target?.environmentId)) }
        val summary = "Failed to change working directory"
        val brief = reason?.lineSequence()?.firstOrNull { it.isNotBlank() }?.trim()
        SetCwdHistoryPresentation(
            summary = if (brief == null) summary else "$summary: ${if (brief.length > 160) brief.take(159) + "…" else brief}",
            failureReason = reason,
        )
    }

    is StableSetCwdResult.Success -> {
        fun resolveCwd(workspace: SetCwdWorkspace?): String? =
            workspace?.let {
                formatWorkspaceDirectory(environmentNames[it.environmentId], it.path)
            }

        val to = resolveCwd(outcome.updated)
        SetCwdHistoryPresentation(
            summary = if (to == null) "Changed working directory" else "Changed working directory to $to",
            from = resolveCwd(outcome.previous),
            to = to,
        )
    }
}

private fun publicFailureReason(error: String, legacyIds: List<String>): String {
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
