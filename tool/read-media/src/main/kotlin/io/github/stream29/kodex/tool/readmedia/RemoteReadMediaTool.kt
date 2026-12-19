package io.github.stream29.kodex.tool.readmedia

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReadMediaResult
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingReadMedia
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.FileReadOutcome
import io.github.stream29.kodex.environment.host.RemoteExecutionResult
import io.github.stream29.kodex.environment.host.RemoteWorkspaceTarget
import io.github.stream29.kodex.environment.host.offlineGatewayFailureMessage
import io.github.stream29.kodex.tool.contract.Tool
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
) { pending ->
    val args = pending.arguments
    fun complete(result: StableReadMediaResult) = StableReadMedia(pending.callId, pending.itemId, args, result)
    fun fail(reason: String) = complete(StableReadMediaResult.Failure(reason))
    if (args.path.isBlank()) return@typedTool fail("`path` must not be blank")
    val (environmentId, cwd, gateway) = targetProvider()
    gateway ?: return@typedTool fail(offlineGatewayFailureMessage(environmentId))
    when (val result = gateway.readFile(path = args.path, workingDirectory = cwd, maxBytes = ReadMediaMaxBytes)) {
        is RemoteExecutionResult.Failure -> fail(result.agentFacingMessage)
        is RemoteExecutionResult.Success -> try {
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
    }
}
