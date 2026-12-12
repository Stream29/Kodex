package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.acp.backend.AcpEnvironmentDescriptor
import io.github.stream29.kodex.acp.backend.AcpEnvironmentUsagePort
import io.github.stream29.kodex.acp.backend.AcpShellCommandResult
import io.github.stream29.kodex.acp.backend.AcpShellExecutionResult
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.NotDispatchedReason
import io.github.stream29.kodex.env.protocol.RemoteCallState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

private const val AcpUsageMaxOutputBytes: Int = 262_144

internal class HubAcpEnvironmentUsagePort(
    private val runtimeBridge: CloudEnvironmentRuntimeBridge,
) : AcpEnvironmentUsagePort {
    @OptIn(ExperimentalCoroutinesApi::class)
    override fun observeEnvironments() = runtimeBridge.hubs.flatMapLatest { hub ->
        hub?.environments?.map { environments ->
            environments.map { env ->
                val generation = hub.activeGeneration(env.environmentId)
                AcpEnvironmentDescriptor(
                    env.environmentId.value,
                    env.displayName,
                    env.status == EnvironmentStatus.Online && generation != null && generation == env.connectionGeneration,
                    env.capabilities.agyAcp,
                    generation?.value,
                )
            }
        } ?: flowOf(emptyList())
    }

    override fun isOnline(environmentId: String): Boolean =
        runtimeBridge.currentHub()?.activeGeneration(EnvironmentId(environmentId)) != null

    override suspend fun runExecutable(
        environmentId: String,
        executable: String,
        arguments: List<String>,
        timeoutMillis: Long,
    ): AcpShellExecutionResult {
        val id = EnvironmentId(environmentId)
        val hub = runtimeBridge.currentHub()
            ?: return AcpShellExecutionResult.EnvironmentOffline("Environment '$environmentId' is offline.")
        val environment = hub.listEnvironments().firstOrNull { it.environmentId == id }
        if (environment == null || hub.activeGeneration(id) == null) {
            return AcpShellExecutionResult.EnvironmentOffline("Environment '$environmentId' is offline.")
        }
        val words = listOf(executable) + arguments
        if (executable.isBlank() || words.any { word -> word.any { it == '\u0000' || it == '\r' || it == '\n' } }) {
            return AcpShellExecutionResult.Failed(
                "ACP usage executable must not be blank; arguments must not contain NUL, CR, or LF.",
            )
        }
        val gateway = RemoteEnvironmentExecutionGateway(hub, id, agentId = null)
        val result = gateway.runOneShotCommand(
            EnvironmentOperation.RunOneShotCommand(
                executable = executable,
                arguments = arguments,
                workingDirectory = "~",
                timeoutMillis = timeoutMillis,
                maxOutputBytes = AcpUsageMaxOutputBytes,
            ),
        )
        return when (result) {
            is RemoteExecutionResult.Success -> {
                val out = result.value
                AcpShellExecutionResult.Completed(
                    AcpShellCommandResult(
                        exitCode = out.exitCode,
                        output = out.output,
                        timedOut = out.timedOut,
                        outputTruncated = out.outputTruncated,
                    ),
                )
            }
            is RemoteExecutionResult.Failure -> when (val state = result.state) {
                is RemoteCallState.FailedDisconnectedUnknownOutcome ->
                    AcpShellExecutionResult.EnvironmentOffline(result.agentFacingMessage)
                is RemoteCallState.FailedNotDispatched -> if (state.reason == NotDispatchedReason.EnvironmentOffline) {
                    AcpShellExecutionResult.EnvironmentOffline(result.agentFacingMessage)
                } else {
                    AcpShellExecutionResult.Failed(result.agentFacingMessage)
                }
                else -> AcpShellExecutionResult.Failed(result.agentFacingMessage)
            }
        }
    }
}
