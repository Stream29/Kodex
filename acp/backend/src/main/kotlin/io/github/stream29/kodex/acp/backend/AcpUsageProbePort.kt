package io.github.stream29.kodex.acp.backend

import kotlinx.coroutines.flow.Flow

public data class AcpShellCommandResult(
    public val exitCode: Int?,
    public val output: String,
    public val timedOut: Boolean = false,
    public val outputTruncated: Boolean = false,
)

public sealed interface AcpShellExecutionResult {
    public data class Completed(public val result: AcpShellCommandResult) : AcpShellExecutionResult
    public data class EnvironmentOffline(public val diagnostic: String) : AcpShellExecutionResult
    public data class Failed(public val diagnostic: String) : AcpShellExecutionResult
}

public interface AcpEnvironmentUsagePort {
    public fun observeEnvironments(): Flow<List<AcpEnvironmentDescriptor>>
    public fun isOnline(environmentId: String): Boolean

    public suspend fun runExecutable(
        environmentId: String,
        executable: String,
        arguments: List<String>,
        timeoutMillis: Long,
    ): AcpShellExecutionResult
}
