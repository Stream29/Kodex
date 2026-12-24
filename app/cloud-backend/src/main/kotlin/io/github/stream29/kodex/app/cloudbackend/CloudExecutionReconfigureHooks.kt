package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentruntime.contract.AcpBridgeRegistry
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.agentruntime.contract.ExecutionReconfigureHooks
import io.github.stream29.kodex.agentsession.AcpClientBinding
import io.github.stream29.kodex.agentsession.resolveAcpClientBinding
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRejection
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.environment.host.EnvironmentFileSystem
import io.github.stream29.kodex.provider.ProviderManager
import io.github.stream29.kodex.provider.llm.ExecutionAdmission
import io.github.stream29.kodex.provider.llm.RejectedControl
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryQueryFailure
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import kotlinx.coroutines.CancellationException
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.select

private val reconfigureLogger = KotlinLogging.logger {}

internal fun cloudExecutionAdmission(
    bridge: CloudEnvironmentRuntimeBridge,
    providers: ProviderManager,
    findAcpClient: suspend (String) -> AcpClientConfig?,
): ExecutionAdmission = ExecutionAdmission(
    resolveResponses = providers.execution::resolveResponses,
    resolveGemini = providers.execution::resolveGemini,
    acpDefaultModel = { id, environment ->
        fun reject(message: String): Nothing = throw RejectedControl(SwitchLlmRejection.AcpEnvironmentMismatch.name, message)
        when (val binding = resolveAcpClientBinding(id, environment, findAcpClient(id))) {
            is AcpClientBinding.Valid -> binding.config.defaults["model"]
            is AcpClientBinding.Unknown -> reject(binding.message)
            is AcpClientBinding.EnvironmentMismatch -> reject(binding.message)
            AcpClientBinding.Unavailable -> reject(AcpClientBinding.Unavailable.message)
        }
    },
    guardDirectory = bridge::guardDirectory,
)

private suspend fun CloudEnvironmentRuntimeBridge.guardDirectory(
    previous: AgentCwd,
    target: AgentCwd,
): Pair<AgentCwd, () -> Unit> {
    val hub = currentHub()
        ?: throw RejectedControl(SwitchLlmRejection.TargetUnavailable.name, "No execution environment is connected.")
    val id = try {
        EnvironmentId(target.environmentId)
    } catch (_: IllegalArgumentException) {
        throw RejectedControl(SwitchLlmRejection.InvalidWorkspace.name, "Unknown target environment.")
    }
    val lock = hub.channel.admissionLockFor(id)
    lock.lock()
    var handoff = false
    try {
        val generation = hub.activeGeneration(id)
        val crossEnvironment = target.environmentId != previous.environmentId
        val validation = EnvironmentFileSystem.validateDirectory(
            hub.channel, id.value, DirectoryQuery(target.path, if (crossEnvironment) "" else previous.path),
            requireAbsoluteOrHome = crossEnvironment,
        )
        if (validation is DirectoryValidationResult.Failure) {
            val reason = when (validation.reason) {
                DirectoryQueryFailure.EnvironmentOffline, DirectoryQueryFailure.EnvironmentRevoked ->
                    SwitchLlmRejection.TargetUnavailable
                else -> SwitchLlmRejection.InvalidWorkspace
            }
            throw RejectedControl(reason.name, "Directory validation failed (${validation.reason}).")
        }
        if (currentHub() !== hub || generation == null || hub.activeGeneration(id) != generation ||
            hub.channel.inventory.list().none { it.environmentId == id && it.status == EnvironmentStatus.Online }
        ) {
            throw RejectedControl(SwitchLlmRejection.TargetUnavailable.name, "Target environment connection changed.")
        }
        val resolved = target.copy(path = (validation as DirectoryValidationResult.Directory).path)
        return (resolved to { lock.unlock() }).also { handoff = true }
    } finally {
        if (!handoff) lock.unlock()
    }
}

internal class CloudExecutionReconfigureHooks(
    private val database: PostgresDatabase,
    private val bridge: CloudEnvironmentRuntimeBridge,
    private val acpBridges: AcpBridgeRegistry,
) : ExecutionReconfigureHooks {
    private suspend fun revokeRetiredTerminalCredentialsBestEffort(agentId: AgentId) {
        try {
            val floor = database.suspendTransaction {
                AgentsTable.select(AgentsTable.terminalAuthFloor)
                    .where { AgentsTable.agentId eq agentId.value }
                    .singleOrNull()
                    ?.get(AgentsTable.terminalAuthFloor)
            } ?: return
            bridge.currentHub()?.agentCliRegistry?.revokeAgentTerminalsUpTo(agentId, floor)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            reconfigureLogger.warn(failure) {
                "Failed to revoke retired terminal credentials for agent ${agentId.value}."
            }
        }
    }

    override suspend fun onReconfigured(
        agentId: AgentId,
        previous: KodexAgentSettings,
        applied: KodexAgentSettings,
        continuationReused: Boolean,
    ) {
        try {
            if (applied.cwd.environmentId != previous.cwd.environmentId) {
                revokeRetiredTerminalCredentialsBestEffort(agentId)
                bridge.currentHub()?.retireAgentEnvironment(agentId, EnvironmentId(previous.cwd.environmentId))
            }
        } finally {
            if (previous.runner is AgentRunnerSettings.Acp && !continuationReused) acpBridges.closeAgent(agentId)
        }
    }

    override suspend fun onEnvironmentReverted(agentId: AgentId) {
        revokeRetiredTerminalCredentialsBestEffort(agentId)
    }
}
