package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private const val AcpUsageMaxOutputBytes: Int = 262_144

public interface AcpUsageProbePort {
    public suspend fun isActive(id: EnvironmentId): Boolean
    public suspend fun execute(id: EnvironmentId, command: EnvironmentOperation.RunOneShotCommand): AcpShellExecutionResult
}

public class HubAcpEnvironmentUsagePort(
    private val environments: Flow<List<EnvironmentDescriptor>>,
    private val currentMount: () -> AcpEnvironmentMount?,
    private val currentProbe: () -> AcpUsageProbePort?,
) : AcpEnvironmentUsagePort {
    public override fun observeEnvironments(): Flow<List<AcpEnvironmentDescriptor>> =
        environments.map { descriptors -> descriptors.mapNotNull { it.acpDescriptor() } }

    public override fun isOnline(environmentId: String): Boolean = currentMount()?.environments?.any {
        it.environmentId.value == environmentId && it.connectionGeneration != null
    } == true

    public override suspend fun runExecutable(
        environmentId: String,
        executable: String,
        arguments: List<String>,
        timeoutMillis: Long,
    ): AcpShellExecutionResult {
        val id = EnvironmentId(environmentId)
        val probe = currentProbe()
            ?: return AcpShellExecutionResult.EnvironmentOffline("Environment '$environmentId' is offline.")
        if (!probe.isActive(id)) {
            return AcpShellExecutionResult.EnvironmentOffline("Environment '$environmentId' is offline.")
        }
        val words = listOf(executable) + arguments
        if (executable.isBlank() || words.any { word -> word.any { it == '\u0000' || it == '\r' || it == '\n' } }) {
            return AcpShellExecutionResult.Failed(
                "ACP usage executable must not be blank; arguments must not contain NUL, CR, or LF.",
            )
        }
        return probe.execute(
            id,
            EnvironmentOperation.RunOneShotCommand(
                executable = executable,
                arguments = arguments,
                workingDirectory = "~",
                timeoutMillis = timeoutMillis,
                maxOutputBytes = AcpUsageMaxOutputBytes,
            ),
        )
    }
}
