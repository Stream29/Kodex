package io.github.stream29.kodex.cli.history

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SetCwdWorkspace
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSetCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSetCwdResult
import io.github.stream29.kodex.env.protocol.formatWorkspaceDirectory

public actual fun StableSetCwd.setCwdHistoryPresentation(
    environmentNames: Map<String, String>,
): SetCwdHistoryPresentation = when (val outcome = result) {
    is StableSetCwdResult.Failure -> {
        val reason = outcome.message?.takeIf(String::isNotBlank) ?: outcome.failure?.description
        val summary = "Failed to change working directory"
        val brief = reason?.lineSequence()?.firstOrNull { it.isNotBlank() }?.trim()
        SetCwdHistoryPresentation(
            summary = if (brief == null) summary else "$summary: $brief",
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
