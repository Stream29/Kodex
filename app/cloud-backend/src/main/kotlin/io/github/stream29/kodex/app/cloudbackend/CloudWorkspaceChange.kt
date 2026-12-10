package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstate.contract.KodexAgentState
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SetCwdFailure
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.rpc.models.AgentWorkspaceRejection
import io.github.stream29.kodex.rpc.models.AgentWorkspaceUpdateResult
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryQueryFailure
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.server.BackendServices
import io.github.stream29.kodex.utils.rpcexception.AgentNotActive
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.Clock

internal data class WorkspaceChange(
    val previous: AgentCwd,
    val updated: AgentCwd,
)

internal class WorkspaceChangeRejected(val reason: SetCwdFailure) : IllegalArgumentException(reason.description)

private fun KodexAgentState.workspaceStorage(): PostgresAgentStorage =
    storage as? PostgresAgentStorage ?: throw WorkspaceChangeRejected(SetCwdFailure.Unsupported)

internal suspend fun KodexAgentState.captureWorkspace(): AgentCwd = workspaceStorage().getWorkspace()

/**
 * Apply an already authorized change using the workspace captured by the caller, not a fresh
 * baseline. A null [targetEnvironment] means the expected environment. The caller supplies the
 * affected live terminal registry's retirement hook; it runs only after a successful environment
 * switch, inside the Agent's write boundary. New operations route via the updated durable workspace.
 */
internal suspend fun CloudEnvironmentRuntimeBridge.changeWorkspace(
    state: KodexAgentState,
    expected: AgentCwd,
    path: String,
    targetEnvironment: EnvironmentId?,
    clock: Clock,
    hub: EnvironmentConnectionHub? = currentHub(),
    retireEnvironment: (EnvironmentId) -> Unit,
): WorkspaceChange {
    val storage = state.workspaceStorage()
    val previousEnvironment = try {
        EnvironmentId(expected.environmentId)
    } catch (_: IllegalArgumentException) {
        throw WorkspaceChangeRejected(SetCwdFailure.Rejected)
    }
    val target = targetEnvironment ?: previousEnvironment
    val crossEnvironment = target != previousEnvironment
    if (hub == null) throw WorkspaceChangeRejected(SetCwdFailure.Offline)
    val generation = hub.activeGeneration(target)
    val canonicalCwd = when (val validation = validateDirectory(
        hub,
        target.value,
        DirectoryQuery(path, if (crossEnvironment) "" else expected.path),
        requireAbsoluteOrHome = crossEnvironment,
    )) {
        is DirectoryValidationResult.Directory -> validation.path
        is DirectoryValidationResult.Failure -> {
            val reason = when (validation.reason) {
                DirectoryQueryFailure.EnvironmentOffline -> SetCwdFailure.Offline
                DirectoryQueryFailure.EnvironmentRevoked -> SetCwdFailure.Revoked
                DirectoryQueryFailure.UnknownEnvironment -> SetCwdFailure.UnknownEnvironment
                DirectoryQueryFailure.InvalidPath -> SetCwdFailure.InvalidPath
                DirectoryQueryFailure.InvalidLaunchBase -> if (crossEnvironment) {
                    SetCwdFailure.InvalidCrossEnvironmentPath
                } else {
                    SetCwdFailure.InvalidRelativeBase
                }
                DirectoryQueryFailure.NotDirectory -> SetCwdFailure.NotDirectory
                else -> SetCwdFailure.DirectoryUnavailable
            }
            throw WorkspaceChangeRejected(reason)
        }
    }

    return hub.admissionLockFor(target).withLock {
        state.modify {
            currentCoroutineContext().ensureActive()
            val targetDescriptor = hub.listEnvironments().firstOrNull { it.environmentId == target }
            if (targetDescriptor?.status == EnvironmentStatus.Revoked) {
                throw WorkspaceChangeRejected(SetCwdFailure.Revoked)
            }
            if (currentHub() !== hub || generation == null || hub.activeGeneration(target) != generation) {
                throw WorkspaceChangeRejected(SetCwdFailure.ConnectionChanged)
            }
            if (storage.getWorkspace() != expected) throw WorkspaceChangeRejected(SetCwdFailure.WorkspaceChanged)
            // A workspace-only operation cannot move an ACP profile to another host.
            // Use A38 to switch both the workspace and the execution provider atomically.
            if (crossEnvironment && storage.getSettingsAt(storage.latestIndex()).runner.providerConfig is AgentProviderConfig.Acp) {
                throw WorkspaceChangeRejected(SetCwdFailure.Rejected)
            }
            withContext(NonCancellable) {
                val updated = AgentCwd(target.value, canonicalCwd)
                val committed = try {
                    storage.compareAndSetWorkspace(expected, updated, clock.now())
                } catch (_: IllegalArgumentException) {
                    throw WorkspaceChangeRejected(SetCwdFailure.Rejected)
                }
                if (!committed) throw WorkspaceChangeRejected(SetCwdFailure.WorkspaceChanged)
                if (crossEnvironment) retireEnvironment(previousEnvironment)
                WorkspaceChange(previous = expected, updated = updated)
            }
        }
    }
}

internal fun SetCwdFailure.toAgentWorkspaceRejection(): AgentWorkspaceRejection = when (this) {
    SetCwdFailure.WorkspaceChanged -> AgentWorkspaceRejection.BaselineMismatch
    SetCwdFailure.Rejected -> AgentWorkspaceRejection.Unsupported
    SetCwdFailure.InvalidCrossEnvironmentPath -> AgentWorkspaceRejection.InvalidCrossEnvironmentPath
    SetCwdFailure.InvalidRelativeBase -> AgentWorkspaceRejection.InvalidRelativeBase
    SetCwdFailure.InvalidSyntax, SetCwdFailure.InvalidPath -> AgentWorkspaceRejection.InvalidPath
    SetCwdFailure.NotDirectory -> AgentWorkspaceRejection.NotDirectory
    SetCwdFailure.DirectoryUnavailable -> AgentWorkspaceRejection.DirectoryUnavailable
    SetCwdFailure.UnknownEnvironment, SetCwdFailure.AmbiguousEnvironment -> AgentWorkspaceRejection.UnknownEnvironment
    SetCwdFailure.Offline -> AgentWorkspaceRejection.EnvironmentOffline
    SetCwdFailure.Revoked -> AgentWorkspaceRejection.EnvironmentRevoked
    SetCwdFailure.ConnectionChanged -> AgentWorkspaceRejection.ConnectionChanged
    SetCwdFailure.Unsupported -> AgentWorkspaceRejection.Unsupported
}

/** Coordinates atomic workspace snapshot reads and CAS updates for HTTP routes. */
internal class CloudAgentWorkspaceService(
    private val services: BackendServices,
    private val environmentBridge: CloudEnvironmentRuntimeBridge? = null,
    private val clock: Clock = Clock.System,
) {
    suspend fun getWorkspace(agentId: AgentId): AgentCwd =
        services.sessionRepository.getAgentCwd(agentId) ?: throw AgentNotFound()

    suspend fun compareAndSetWorkspace(
        agentId: AgentId,
        expect: AgentCwd,
        update: AgentCwd,
    ): AgentWorkspaceUpdateResult {
        val open = services.sessionRepository.openSessions.value[agentId]?.takeIf { it.runtime.isActive }
        services.sessionRepository.getAgentRecord(agentId) ?: throw AgentNotFound()
        if (open == null) throw AgentNotActive()
        val targetEnv = try {
            EnvironmentId(update.environmentId)
        } catch (_: IllegalArgumentException) {
            return AgentWorkspaceUpdateResult.Rejected(AgentWorkspaceRejection.UnknownEnvironment)
        }
        val bridge = environmentBridge
            ?: return AgentWorkspaceUpdateResult.Rejected(AgentWorkspaceRejection.Unsupported)
        val current = try {
            open.runtime.captureWorkspace()
        } catch (rejected: WorkspaceChangeRejected) {
            return AgentWorkspaceUpdateResult.Rejected(rejected.reason.toAgentWorkspaceRejection())
        }
        if (current != expect) {
            return AgentWorkspaceUpdateResult.Rejected(AgentWorkspaceRejection.BaselineMismatch)
        }
        return try {
            val change = bridge.changeWorkspace(
                state = open.runtime,
                expected = expect,
                path = update.path,
                targetEnvironment = targetEnv,
                clock = clock,
                retireEnvironment = { prev -> (open.runtime.unifiedExecToolClient as? RemoteUnifiedExecClient)?.retireEnvironment(prev) },
            )
            AgentWorkspaceUpdateResult.Updated(change.updated)
        } catch (rejected: WorkspaceChangeRejected) {
            AgentWorkspaceUpdateResult.Rejected(rejected.reason.toAgentWorkspaceRejection())
        }
    }
}
