package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstate.contract.KodexAgentState
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SetCwdFailure
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.rpc.models.AgentWorkspaceRejection
import io.github.stream29.kodex.rpc.models.AgentWorkspaceUpdateResult
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryQueryFailure
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.server.BackendServices
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.Clock

internal data class WorkspaceChange(
    val previous: AgentCwd,
    val updated: AgentCwd,
)

internal class WorkspaceChangeRejected(
    val reason: SetCwdFailure,
    val details: String? = null,
    cause: Throwable? = null,
) : IllegalArgumentException(reason.description, cause) {
    fun diagnostic(): String? = details ?: cause?.businessDiagnostic()
}

private fun KodexAgentState.workspaceStorage(): PostgresAgentStorage =
    storage as? PostgresAgentStorage ?: throw WorkspaceChangeRejected(SetCwdFailure.Unsupported)

internal suspend fun KodexAgentState.captureWorkspace(): AgentCwd = workspaceStorage().getWorkspace()

/**
 * Apply an already authorized change using the workspace captured by the caller, not a fresh
 * baseline. A null [targetEnvironment] means the expected environment. The caller supplies the
 * affected live terminal registry's retirement hook; it runs only after a successful environment
 * switch while the target admission lock is still held. New operations route via durable storage.
 */
internal suspend fun CloudEnvironmentRuntimeBridge.changeWorkspace(
    state: KodexAgentState,
    expected: AgentCwd,
    path: String,
    targetEnvironment: EnvironmentId?,
    clock: Clock,
    hub: EnvironmentConnectionHub? = currentHub(),
    retireEnvironment: (EnvironmentId) -> Unit,
): WorkspaceChange = changeWorkspace(
    state.workspaceStorage(), expected, path, targetEnvironment, clock, hub, retireEnvironment,
)

private suspend fun CloudEnvironmentRuntimeBridge.changeWorkspace(
    storage: PostgresAgentStorage,
    expected: AgentCwd,
    path: String,
    targetEnvironment: EnvironmentId?,
    clock: Clock,
    hub: EnvironmentConnectionHub?,
    retireEnvironment: (EnvironmentId) -> Unit,
): WorkspaceChange {
    val previousEnvironment = try {
        EnvironmentId(expected.environmentId)
    } catch (failure: IllegalArgumentException) {
        throw WorkspaceChangeRejected(SetCwdFailure.Rejected, cause = failure)
    }
    val target = targetEnvironment ?: previousEnvironment
    val crossEnvironment = target != previousEnvironment
    if (hub == null) throw WorkspaceChangeRejected(SetCwdFailure.Offline)
    val generation = hub.activeGeneration(target)
    val validation = validateDirectory(
        hub,
        target.value,
        DirectoryQuery(path, if (crossEnvironment) "" else expected.path),
        requireAbsoluteOrHome = crossEnvironment,
    )
    val canonicalCwd = when (validation) {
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
            throw WorkspaceChangeRejected(reason, details = validation.details)
        }
    }

    val updated = AgentCwd(target.value, canonicalCwd)
    return hub.admissionLockFor(target).withLock {
        fun checkAdmission() {
            val targetDescriptor = hub.listEnvironments().firstOrNull { it.environmentId == target }
            if (targetDescriptor?.status == EnvironmentStatus.Revoked) throw WorkspaceChangeRejected(SetCwdFailure.Revoked)
            if (currentHub() !== hub || generation == null || hub.activeGeneration(target) != generation) {
                throw WorkspaceChangeRejected(
                    SetCwdFailure.ConnectionChanged,
                    details = "Environment '${target.value}' changed connection after directory validation " +
                        "(expected generation ${generation?.value}, current generation ${hub.activeGeneration(target)?.value}).",
                )
            }
        }
        currentCoroutineContext().ensureActive()
        checkAdmission()
        if (crossEnvironment) {
            storage.switchWorkspaceEnvironment(expected, updated, clock, ::checkAdmission) {
                retireEnvironment(previousEnvironment)
            }
        } else withContext(NonCancellable) {
            val committed = try {
                storage.compareAndSetWorkspace(expected, updated, clock.now())
            } catch (failure: IllegalArgumentException) {
                throw WorkspaceChangeRejected(SetCwdFailure.Rejected, cause = failure)
            }
            if (!committed) throw WorkspaceChangeRejected(SetCwdFailure.WorkspaceChanged)
        }
        WorkspaceChange(previous = expected, updated = updated)
    }
}

private suspend fun PostgresAgentStorage.switchWorkspaceEnvironment(
    expected: AgentCwd,
    updated: AgentCwd,
    clock: Clock,
    checkAdmission: () -> Unit,
    retireEnvironment: () -> Unit,
) {
    while (true) {
        val frontier = currentMainTrackFrontier()
        try {
            val settings = getLastCommitsIn(
                0..frontier.mainTrackIndex, AgentCommitType.SettingsTypes, limit = 1,
                expectedRevertClock = frontier.revertClock,
            ).lastOrNull()?.commit as? KodexAgentSettings
                ?: throw WorkspaceChangeRejected(SetCwdFailure.WorkspaceChanged)
            if (settings.cwd != expected) throw WorkspaceChangeRejected(SetCwdFailure.WorkspaceChanged)
            // A workspace-only change cannot move an ACP profile to another host. Fence this check
            // and the cwd write together so a concurrent SwitchLlm cannot change the binding between them.
            if (settings.runner.providerConfig is AgentProviderConfig.Acp) {
                throw WorkspaceChangeRejected(SetCwdFailure.Rejected, details = "A workspace-only change cannot move an ACP profile to another host.")
            }
            currentCoroutineContext().ensureActive()
            checkAdmission()
            withContext(NonCancellable) {
                try {
                    commitIfAt(
                        frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex,
                        listOf(settings.copy(cwd = updated)), clock.now(),
                    )
                } catch (failure: IllegalArgumentException) {
                    throw WorkspaceChangeRejected(SetCwdFailure.Rejected, cause = failure)
                }
                retireEnvironment()
            }
            return
        } catch (_: RevertClockMismatchException) {
            // Reread the binding, but keep the caller's baseline.
        } catch (_: MainTrackFrontierMismatchException) {
            // Unrelated commits may advance the frontier without changing cwd.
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
        val storage = services.sessionRepository.getAgentStorage(agentId) ?: throw AgentNotFound()
        val targetEnv = try {
            EnvironmentId(update.environmentId)
        } catch (failure: IllegalArgumentException) {
            return AgentWorkspaceUpdateResult.Rejected(
                AgentWorkspaceRejection.UnknownEnvironment,
                details = failure.businessDiagnostic(),
            )
        }
        val bridge = environmentBridge
            ?: return AgentWorkspaceUpdateResult.Rejected(AgentWorkspaceRejection.Unsupported)
        if (storage !is PostgresAgentStorage) {
            return AgentWorkspaceUpdateResult.Rejected(AgentWorkspaceRejection.Unsupported)
        }
        if (storage.getWorkspace() != expect) {
            return AgentWorkspaceUpdateResult.Rejected(AgentWorkspaceRejection.BaselineMismatch)
        }
        val hub = bridge.currentHub()
        return try {
            val change = bridge.changeWorkspace(
                storage = storage,
                expected = expect,
                path = update.path,
                targetEnvironment = targetEnv,
                clock = clock,
                hub = hub,
                retireEnvironment = { previous -> hub?.retireAgentEnvironment(agentId, previous) },
            )
            AgentWorkspaceUpdateResult.Updated(change.updated)
        } catch (rejected: WorkspaceChangeRejected) {
            AgentWorkspaceUpdateResult.Rejected(
                rejected.reason.toAgentWorkspaceRejection(),
                details = rejected.diagnostic(),
            )
        }
    }
}
