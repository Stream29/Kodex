package io.github.stream29.kodex.tool.readmedia

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReadMediaResult
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingReadMedia
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.FileReadOutcome
import io.github.stream29.kodex.env.protocol.NotDispatchedReason
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.github.stream29.kodex.environment.host.EnvironmentFileSystem
import io.github.stream29.kodex.environment.host.RemoteExecutionResult
import io.github.stream29.kodex.environment.host.RemoteWorkspaceTarget
import io.github.stream29.kodex.environment.host.offlineGatewayFailureMessage
import io.github.stream29.kodex.tool.contract.Tool
import io.github.stream29.kodex.tool.contract.ToolDispatchResult
import io.github.stream29.kodex.tool.contract.ToolDispatchTarget
import io.github.stream29.kodex.tool.contract.typedTool
import io.github.stream29.kodex.utils.images.PromptImageMode
import io.github.stream29.kodex.utils.images.codec.HostPromptImageTransformer
import io.github.stream29.kodex.utils.images.toPromptImage
import kotlinx.coroutines.CancellationException

private const val ReadMediaMaxBytes = 64L * 1024 * 1024

public fun createRemoteReadMediaTool(
    targetProvider: suspend () -> RemoteWorkspaceTarget,
    canRequestOriginalImageDetail: Boolean = true,
): Tool = typedTool(
    spec = ReadMediaTools.spec,
    select = { it as? PendingReadMedia },
) { pending, permit ->
    val args = pending.arguments
    fun complete(result: StableReadMediaResult) = StableReadMedia(pending.callId, pending.itemId, args, result)
    fun fail(reason: String) = complete(StableReadMediaResult.Failure(reason))
    if (args.path.isBlank()) return@typedTool fail("`path` must not be blank")
    val (environmentId, cwd, gateway) = targetProvider()
    gateway ?: return@typedTool fail(offlineGatewayFailureMessage(environmentId) + " (Display name unavailable.)")
    val initialGateway = gateway
    var currentGateway = initialGateway
    var currentWorkingDirectory = cwd
    suspend fun revalidate(): Boolean {
        val (freshEnvironmentId, freshWorkingDirectory, freshGateway) = targetProvider()
        freshGateway ?: return false
        if (freshEnvironmentId != environmentId) return false
        if (freshWorkingDirectory != cwd) return false
        if (!freshGateway.sameDispatchBinding(initialGateway)) return false
        currentGateway = freshGateway
        currentWorkingDirectory = freshWorkingDirectory
        return true
    }
    suspend fun attempt(expectedGeneration: Long?): ToolDispatchResult {
        val generation = expectedGeneration?.let { ConnectionGeneration(it) }
        return when (val result = currentGateway.readFile(
            path = args.path,
            workingDirectory = currentWorkingDirectory,
            maxBytes = ReadMediaMaxBytes,
            expectedGeneration = generation,
        )) {
            is RemoteExecutionResult.Failure -> ToolDispatchResult(
                completion = fail(result.workspaceToolMessage(currentGateway.hub)),
                offlineBeforeDispatch = result.state.isOfflineNotDispatched(),
            )
            is RemoteExecutionResult.Success -> {
                val completed = try {
                    val bytes = result.value.bytes ?: when (val outcome = result.value.outcome) {
                        is FileReadOutcome.TooLarge -> error("Media file '${outcome.stat.canonicalPath}' exceeds the $ReadMediaMaxBytes-byte limit.")
                        is FileReadOutcome.RevisionMismatch -> error("Remote media file changed before it could be read.")
                        is FileReadOutcome.Completed -> error("Remote media body is missing.")
                    }
                    val original = canRequestOriginalImageDetail && args.detail == MediaDetail.Original
                    val mode = if (original) PromptImageMode.Original else PromptImageMode.ResizeToFit
                    val image = bytes.toPromptImage(mode, HostPromptImageTransformer)
                    complete(StableReadMediaResult.Success(ReadMediaToolOutput(
                        imageUrl = image.toDataUrl(), detail = if (original) MediaDetail.Original else MediaDetail.High,
                    )))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    fail(error.message ?: "failed to decode remote media file: ${args.path}")
                }
                ToolDispatchResult(completion = completed, offlineBeforeDispatch = false)
            }
        }
    }
    val target = ToolDispatchTarget(
        environmentId = environmentId.value,
        workingDirectory = cwd,
        channelIdentity = initialGateway.hub,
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

private fun EnvironmentFileSystem.sameDispatchBinding(other: EnvironmentFileSystem): Boolean =
    hub === other.hub &&
        environmentId == other.environmentId &&
        agentId == other.agentId &&
        invocationId == other.invocationId

private fun RemoteCallState.isOfflineNotDispatched(): Boolean =
    this is RemoteCallState.FailedNotDispatched && reason == NotDispatchedReason.EnvironmentOffline
