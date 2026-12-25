package io.github.stream29.kodex.tool.applypatch.backend

import io.github.stream29.kodex.tool.applypatch.ApplyPatchTools

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatch
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatchToolExecutionResult
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPatch
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.NotDispatchedReason
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.github.stream29.kodex.environment.host.EnvironmentFileSystem
import io.github.stream29.kodex.environment.host.RemoteExecutionResult
import io.github.stream29.kodex.environment.host.RemoteWorkspaceTarget
import io.github.stream29.kodex.environment.host.RequestedEnvironmentResolution
import io.github.stream29.kodex.environment.host.isAbsolutePathForPlatform
import io.github.stream29.kodex.environment.host.offlineGatewayFailureMessage
import io.github.stream29.kodex.environment.host.protectEnvironmentDiagnostic
import io.github.stream29.kodex.environment.host.resolveRemoteSubpath
import io.github.stream29.kodex.environment.host.resolveRequestedEnvironment
import io.github.stream29.kodex.identity.currentUser
import io.github.stream29.kodex.tool.contract.Tool
import io.github.stream29.kodex.tool.contract.ToolDispatchResult
import io.github.stream29.kodex.tool.contract.ToolDispatchTarget
import io.github.stream29.kodex.tool.contract.typedTool
import io.github.stream29.kodex.utils.applypatch.*

private data class ResolvedApplyPatchTarget(
    val environmentId: EnvironmentId,
    val workingDirectory: String,
    val platform: OsPlatform?,
    val gateway: EnvironmentFileSystem,
    val crossEnvironment: Boolean,
)

private sealed interface ApplyPatchTargetResolution {
    data class Resolved(val target: ResolvedApplyPatchTarget) : ApplyPatchTargetResolution
    data class Rejected(val message: String) : ApplyPatchTargetResolution
}

public fun createRemoteApplyPatchTool(targetProvider: suspend () -> RemoteWorkspaceTarget): Tool = typedTool(
    spec = ApplyPatchTools.spec,
    select = { it as? PendingPatch ?: error("apply_patch requires a parsed pending patch event.") },
) { pending, permit ->
    val diff = pending.diff
    fun complete(result: StablePatchToolExecutionResult) = StablePatch(pending.callId, pending.itemId, diff, result)
    fun fail(message: String) = complete(StablePatchToolExecutionResult.Failure(message))
    val requested = diff.environmentId?.trim()?.takeIf(String::isNotEmpty)
    val initial = when (val resolution = resolveApplyPatchTarget(targetProvider, diff, requested)) {
        is ApplyPatchTargetResolution.Rejected -> return@typedTool fail(resolution.message)
        is ApplyPatchTargetResolution.Resolved -> resolution.target
    }
    var current = initial
    suspend fun revalidate(): Boolean {
        val fresh = when (val resolution = resolveApplyPatchTarget(targetProvider, diff, requested)) {
            is ApplyPatchTargetResolution.Rejected -> return false
            is ApplyPatchTargetResolution.Resolved -> resolution.target
        }
        if (!fresh.sameDispatchSemanticsAs(initial)) return false
        current = fresh
        return true
    }
    suspend fun attempt(expectedGeneration: Long?): ToolDispatchResult {
        val generation = expectedGeneration?.let { ConnectionGeneration(it) }
        return when (val result = current.gateway.applyPatch(
            operation = EnvironmentOperation.ApplyPatch(
                workingDirectory = current.workingDirectory,
                patch = diff.patch,
            ),
            expectedGeneration = generation,
        )) {
            is RemoteExecutionResult.Failure -> ToolDispatchResult(
                completion = fail(result.workspaceToolMessage(current.gateway.hub)),
                offlineBeforeDispatch = result.state.isOfflineNotDispatched(),
            )
            is RemoteExecutionResult.Success -> ToolDispatchResult(
                completion = complete(
                    StablePatchToolExecutionResult.Success(PatchApplyResult(diff.toAffectedPaths())),
                ),
                offlineBeforeDispatch = false,
            )
        }
    }
    val target = ToolDispatchTarget(
        environmentId = initial.environmentId.value,
        workingDirectory = initial.workingDirectory,
        channelIdentity = initial.gateway.hub,
        platform = initial.platform?.name,
    )
    if (permit == null) {
        attempt(expectedGeneration = null).completion
    } else {
        permit.dispatch(
            target = target,
            revalidate = { revalidate() },
            failure = { message -> fail(message) },
            attempt = { expectedGeneration -> attempt(expectedGeneration) },
        )
    }
}

private suspend fun resolveApplyPatchTarget(
    targetProvider: suspend () -> RemoteWorkspaceTarget,
    diff: Patch,
    requested: String?,
): ApplyPatchTargetResolution {
    val (boundId, cwd, bound) = targetProvider()
    if (bound == null) {
        return ApplyPatchTargetResolution.Rejected(
            if (requested == null) offlineGatewayFailureMessage(boundId) + " (Display name unavailable.)"
            else "FAILED_NOT_DISPATCHED: No gateway to resolve '${requested.protectEnvironmentDiagnostic()}' to an environment; " +
                "command was NOT dispatched and no side effects occurred.",
        )
    }
    val target = requested?.let {
        when (val match = bound.hub.inventory.list(currentUser()).resolveRequestedEnvironment(it)) {
            is RequestedEnvironmentResolution.Failure -> return ApplyPatchTargetResolution.Rejected(match.message)
            is RequestedEnvironmentResolution.Matched -> match.descriptor
        }
    }
    val resolved = if (target == null || target.environmentId == boundId) {
        ResolvedApplyPatchTarget(
            environmentId = bound.environmentId,
            workingDirectory = resolveRemoteSubpath(cwd, diff.workdir),
            platform = null,
            gateway = bound,
            crossEnvironment = false,
        )
    } else {
        val override = diff.workdir?.trim()?.takeIf(String::isNotEmpty)
        if (override == null) {
            diff.firstNonAbsolutePath(target.osPlatform)?.let { relative ->
                return ApplyPatchTargetResolution.Rejected(
                    "FAILED_NOT_DISPATCHED: Cross-environment apply_patch targeting ${target.diagnosticLabel()} " +
                        "requires absolute file paths (got relative path '$relative'); " +
                        "command was NOT dispatched and no side effects occurred.",
                )
            }
        }
        ResolvedApplyPatchTarget(
            environmentId = target.environmentId,
            workingDirectory = override ?: ".",
            platform = target.osPlatform,
            gateway = EnvironmentFileSystem(bound.hub, target.environmentId, bound.agentId, bound.invocationId),
            crossEnvironment = true,
        )
    }
    return ApplyPatchTargetResolution.Resolved(resolved)
}

private fun ResolvedApplyPatchTarget.sameDispatchSemanticsAs(initial: ResolvedApplyPatchTarget): Boolean =
    environmentId == initial.environmentId &&
        workingDirectory == initial.workingDirectory &&
        platform == initial.platform &&
        crossEnvironment == initial.crossEnvironment &&
        gateway.sameDispatchBinding(initial.gateway)

private fun EnvironmentFileSystem.sameDispatchBinding(other: EnvironmentFileSystem): Boolean =
    hub === other.hub &&
        environmentId == other.environmentId &&
        agentId == other.agentId &&
        invocationId == other.invocationId

private fun RemoteCallState.isOfflineNotDispatched(): Boolean =
    this is RemoteCallState.FailedNotDispatched && reason == NotDispatchedReason.EnvironmentOffline

private fun EnvironmentDescriptor.diagnosticLabel(): String {
    val id = environmentId.value
    val name = displayName.trim().takeIf(String::isNotEmpty)?.protectEnvironmentDiagnostic()
    return when {
        name == null -> "'$id' (display name unavailable)"
        name == id -> "'$id'"
        else -> "'$name' ($id)"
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
