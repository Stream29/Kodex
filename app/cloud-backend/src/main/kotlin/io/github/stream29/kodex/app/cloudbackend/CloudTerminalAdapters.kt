@file:OptIn(kotlin.time.ExperimentalTime::class, kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessErrorCode.*
import io.github.stream29.kodex.backend.http.BusinessRejected
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.backend.http.singleLineDiagnostic
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentNameMatch
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.github.stream29.kodex.env.protocol.isTombstoneEnvironment
import io.github.stream29.kodex.env.protocol.matchEnvironmentName
import io.github.stream29.kodex.environment.host.EnvironmentFileSystem
import io.github.stream29.kodex.environment.host.RemoteExecutionResult
import io.github.stream29.kodex.environment.host.protectEnvironmentDiagnostic
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.terminal.*
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

private val terminalRoutesLogger = KotlinLogging.logger {}
private val BestEffortKillTimeout = 3.seconds

internal class HubTerminalEnvironment(private val hub: EnvironmentConnectionHub) : TerminalEnvironmentPort {
    override suspend fun resolve(name: String?, host: AgentCliHostKey?): EnvironmentId =
        hub.channel.inventory.list().resolveEnvironmentDescriptor(name, host, requireOnline = true).environmentId

    override fun lookup(name: String): EnvironmentId =
        hub.channel.inventory.environmentsFlow.value.resolveEnvironmentDescriptor(name, null, requireOnline = false).environmentId

    override suspend fun spawn(
        environmentId: EnvironmentId,
        host: AgentCliHostKey?,
        operation: EnvironmentOperation.SpawnTerminal,
    ): RemoteCallState? {
        val gateway = EnvironmentFileSystem(hub.channel, environmentId, host?.agentId, host?.invocationId)
        return (gateway.spawnTerminal(operation) as? RemoteExecutionResult.Failure)?.state
    }

    override suspend fun write(
        environmentId: EnvironmentId,
        agentId: AgentId?,
        invocationId: String?,
        operation: EnvironmentOperation.WriteTerminal,
    ) {
        val result = EnvironmentFileSystem(hub.channel, environmentId, agentId, invocationId).writeTerminal(operation)
        if (result is RemoteExecutionResult.Failure) throw mapShellFailure(result.state, defaultError = SHELL_STDIN_CLOSED)
    }

    override suspend fun kill(environmentId: EnvironmentId, ref: EnvironmentTerminalRef, agentId: AgentId?, invocationId: String?) {
        hub.dispatchTerminalKill(environmentId, ref, agentId, invocationId)
    }

    override fun failure(state: RemoteCallState): BusinessRejected = mapShellFailure(state)
}

internal suspend fun EnvironmentConnectionHub.dispatchTerminalKill(
    environmentId: EnvironmentId,
    ref: EnvironmentTerminalRef,
    agentId: AgentId? = null,
    invocationId: String? = null,
) {
    // The dispatcher owns generation selection and cross-replica routing. No local WS check here.
    val diagnostic = try {
        when (val result = withTimeoutOrNull(BestEffortKillTimeout) {
            EnvironmentFileSystem(this@dispatchTerminalKill.channel, environmentId, agentId, invocationId)
                .killTerminal(EnvironmentOperation.KillTerminal(ref))
        }) {
            is RemoteExecutionResult.Success -> return
            is RemoteExecutionResult.Failure -> result.agentFacingMessage.singleLineDiagnostic()
            null -> "timed out"
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        failure.javaClass.simpleName
    }
    terminalRoutesLogger.warn {
        "KillTerminal for ${ref.value} on ${environmentId.value} was not confirmed ($diagnostic); HTTP 410 fence remains active."
    }
}

private fun List<EnvironmentDescriptor>.resolveEnvironmentDescriptor(
    requestedName: String?,
    host: AgentCliHostKey?,
    requireOnline: Boolean,
): EnvironmentDescriptor {
    val match = when {
        requestedName != null -> {
            if (requestedName.isBlank()) {
                rejectBusiness(INVALID_ENVIRONMENT_OR_DIRECTORY, "Environment name must not be blank.")
            }
            when (val resolved = matchEnvironmentName(requestedName)) {
                is EnvironmentNameMatch.Unique -> resolved.environment
                EnvironmentNameMatch.Unknown -> rejectBusiness(
                    INVALID_ENVIRONMENT_OR_DIRECTORY,
                    "Unknown execution environment '$requestedName'. Run `kodex environment list` to inspect available environments.",
                )
                EnvironmentNameMatch.Ambiguous -> rejectBusiness(
                    INVALID_ENVIRONMENT_OR_DIRECTORY,
                    "Environment name '$requestedName' matches multiple environments; rename or remove duplicates in Settings first.",
                )
                EnvironmentNameMatch.Revoked -> rejectBusiness(
                    INVALID_ENVIRONMENT_OR_DIRECTORY,
                    "Execution environment '$requestedName' has been revoked. Run `kodex environment list` to inspect available environments.",
                )
            }
        }
        host != null -> {
            firstOrNull {
                it.environmentId == host.environmentId &&
                    it.status != EnvironmentStatus.Revoked &&
                    !isTombstoneEnvironment(it)
            } ?: run {
                val revoked = firstOrNull { it.environmentId == host.environmentId && it.status == EnvironmentStatus.Revoked }
                if (revoked != null) {
                    val label = revoked.displayName.takeIf { !isTombstoneEnvironment(revoked) && it.isNotBlank() }
                        ?.let { "'$it' (${host.environmentId.value})" }
                        ?: "'${host.environmentId.value}'"
                    rejectBusiness(
                        INVALID_ENVIRONMENT_OR_DIRECTORY,
                        "Host execution environment $label has been revoked. Specify --env <env_name> to target an active environment.",
                    )
                } else {
                    rejectBusiness(
                        INVALID_ENVIRONMENT_OR_DIRECTORY,
                        "Host execution environment '${host.environmentId.value}' is not registered. Specify --env <env_name>.",
                    )
                }
            }
        }
        else -> {
            val online = filter { it.status == EnvironmentStatus.Online && !isTombstoneEnvironment(it) }
            when (online.size) {
                1 -> online.single()
                0 -> rejectBusiness(
                    INVALID_ENVIRONMENT_OR_DIRECTORY,
                    "No online execution environment is available. Connect a daemon or specify --env <env_name>.",
                )
                else -> rejectBusiness(
                    INVALID_ENVIRONMENT_OR_DIRECTORY,
                    "Multiple execution environments are online; specify --env <env_name>.",
                )
            }
        }
    }
    if (requireOnline && match.status != EnvironmentStatus.Online) {
        val label = match.displayName.takeIf(String::isNotBlank) ?: match.environmentId.value
        rejectBusiness(
            UNAVAILABLE,
            "Execution environment '$label' is ${match.status.name.lowercase()}. Reconnect its daemon or select an online environment.",
        )
    }
    return match
}

internal fun mapShellFailure(
    state: RemoteCallState,
    defaultError: BusinessErrorCode = UNAVAILABLE,
): BusinessRejected {
    val code: BusinessErrorCode = when (state) {
        is RemoteCallState.FailedToolError -> when (state.code) {
            SHELL_NOT_REGISTERED.name -> SHELL_NOT_REGISTERED
            SHELL_STDIN_CLOSED.name -> SHELL_STDIN_CLOSED
            "SHELL_STDIN_INTERRUPTED" -> UNAVAILABLE
            else -> defaultError
        }
        else -> UNAVAILABLE
    }
    val message = when (state) {
        is RemoteCallState.FailedToolError ->
            state.code?.let { "[$it] " }.orEmpty() + state.message
        is RemoteCallState.FailedDisconnectedUnknownOutcome ->
            "Daemon disconnected after dispatch (generation ${state.generation.value}, reason=${state.reason}); " +
                "side effects may have occurred. ${state.message}"
        is RemoteCallState.FailedNotDispatched -> "Not dispatched (${state.reason}): ${state.message}"
        is RemoteCallState.CancelledByBackend -> "Daemon call cancelled${state.reason?.let { ": $it" }.orEmpty()}."
        else -> "Unexpected terminal call state: ${state::class.simpleName}."
    }
    return BusinessRejected(code, message = message.protectEnvironmentDiagnostic())
}
