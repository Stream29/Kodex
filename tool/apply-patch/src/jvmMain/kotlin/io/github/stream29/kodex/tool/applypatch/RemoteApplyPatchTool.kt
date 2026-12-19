package io.github.stream29.kodex.tool.applypatch

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatch
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatchToolExecutionResult
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPatch
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.environment.host.*
import io.github.stream29.kodex.tool.contract.Tool
import io.github.stream29.kodex.tool.contract.typedTool
import io.github.stream29.kodex.utils.applypatch.*

public fun createRemoteApplyPatchTool(targetProvider: suspend () -> RemoteWorkspaceTarget): Tool = typedTool(
    spec = ApplyPatchTools.spec,
    select = { it as? PendingPatch ?: error("apply_patch requires a parsed pending patch event.") },
) { pending ->
    val diff = pending.diff
    fun complete(result: StablePatchToolExecutionResult) = StablePatch(pending.callId, pending.itemId, diff, result)
    fun fail(message: String) = complete(StablePatchToolExecutionResult.Failure(message))
    val (boundId, cwd, bound) = targetProvider()
    val requested = diff.environmentId?.trim()?.takeIf(String::isNotEmpty)
    if (bound == null) return@typedTool fail(
        if (requested == null) offlineGatewayFailureMessage(boundId)
        else "FAILED_NOT_DISPATCHED: EnvironmentConnectionHub is not attached or environment '$requested' is offline; " +
            "command was NOT dispatched and no side effects occurred.",
    )
    val target = requested?.let {
        when (val match = bound.hub.inventory.list().resolveRequestedEnvironment(it)) {
            is RequestedEnvironmentResolution.Failure -> return@typedTool fail(match.message)
            is RequestedEnvironmentResolution.Matched -> match.descriptor
        }
    }
    val (gateway, workdir) = if (target == null || target.environmentId == boundId) {
        bound to resolveRemoteSubpath(cwd, diff.workdir)
    } else {
        val override = diff.workdir?.trim()?.takeIf(String::isNotEmpty)
        if (override == null) diff.firstNonAbsolutePath(target.osPlatform)?.let { relative ->
            return@typedTool fail(
                "FAILED_NOT_DISPATCHED: Cross-environment apply_patch targeting '${target.environmentId.value}' " +
                    "requires absolute file paths (got relative path '$relative'); " +
                    "command was NOT dispatched and no side effects occurred.",
            )
        }
        EnvironmentFileSystem(bound.hub, target.environmentId, bound.agentId, bound.invocationId) to (override ?: ".")
    }
    when (val result = gateway.applyPatch(EnvironmentOperation.ApplyPatch(workingDirectory = workdir, patch = diff.patch))) {
        is RemoteExecutionResult.Failure -> fail(result.agentFacingMessage)
        is RemoteExecutionResult.Success -> complete(StablePatchToolExecutionResult.Success(PatchApplyResult(diff.toAffectedPaths())))
    }
}

private fun Patch.firstNonAbsolutePath(platform: OsPlatform): String? {
    for (hunk in hunks) {
        if (!isAbsolutePathForPlatform(hunk.path, platform)) return hunk.path
        if (hunk is UpdateFileHunk) {
            val movePath = hunk.movePath
            if (movePath != null && !isAbsolutePathForPlatform(movePath, platform)) return movePath
        }
    }
    return null
}

private fun Patch.toAffectedPaths(): PatchAffectedPaths {
    val added = mutableListOf<String>()
    val modified = mutableListOf<String>()
    val deleted = mutableListOf<String>()
    for (hunk in hunks) {
        when (hunk) {
            is AddFileHunk -> added += hunk.path
            is DeleteFileHunk -> deleted += hunk.path
            is UpdateFileHunk -> modified += (hunk.movePath ?: hunk.path)
        }
    }
    return PatchAffectedPaths(
        added = added,
        modified = modified,
        deleted = deleted,
    )
}
