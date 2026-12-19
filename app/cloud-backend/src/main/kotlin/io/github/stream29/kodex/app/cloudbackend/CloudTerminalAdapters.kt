@file:OptIn(kotlin.time.ExperimentalTime::class, kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessErrorCode.*
import io.github.stream29.kodex.backend.http.BusinessRejected
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.backend.http.singleLineDiagnostic
import io.github.stream29.kodex.env.protocol.CwdEnvironmentMatch
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.github.stream29.kodex.env.protocol.matchEnvironment
import io.github.stream29.kodex.env.protocol.normalizeOptionalEnvironmentDisplayName
import io.github.stream29.kodex.environment.host.EnvironmentFileSystem
import io.github.stream29.kodex.environment.host.RemoteExecutionResult
import io.github.stream29.kodex.environment.host.protectEnvironmentDiagnostic
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.terminal.*
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

private val terminalRoutesLogger = KotlinLogging.logger {}
private val BestEffortKillTimeout = 3.seconds

internal fun EnvironmentConnectionHub.terminalService(store: TerminalStore, events: TerminalEventPort? = null): TerminalService =
    TerminalService(HubTerminalEnvironment(this), TerminalShellPort(shellCatalog.resolver::lowerLaunch), store, events)

private class HubTerminalEnvironment(private val hub: EnvironmentConnectionHub) : TerminalEnvironmentPort {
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

private suspend fun EnvironmentConnectionHub.dispatchTerminalKill(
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

internal sealed interface RequestedEnvironmentResolution {
    data class Matched(val descriptor: EnvironmentDescriptor) : RequestedEnvironmentResolution
    data class Failure(val message: String) : RequestedEnvironmentResolution
}

/** CLI and tools accept an exact ID first, then a unique display name, then a unique hostname. */
internal fun Iterable<EnvironmentDescriptor>.resolveRequestedEnvironment(requested: String): RequestedEnvironmentResolution {
    fun failure(reason: String) = RequestedEnvironmentResolution.Failure(
        "FAILED_NOT_DISPATCHED: $reason; command was NOT dispatched and no side effects occurred.",
    )
    val query = try {
        normalizeOptionalEnvironmentDisplayName(requested)
    } catch (_: IllegalArgumentException) {
        null
    } ?: return failure("Environment is invalid")
    var revoked = false
    fun EnvironmentDescriptor.alias(value: String): String? {
        if (status != EnvironmentStatus.Revoked) return value.trim()
        if (value.trim().equals(query, ignoreCase = true)) revoked = true
        return null
    }
    val byName = matchEnvironment(query, id = { it.environmentId.value }, ignoreCase = true) { it.alias(it.displayName) }
    val match = when (byName) {
        is CwdEnvironmentMatch.Unique -> byName.environment
        CwdEnvironmentMatch.Ambiguous -> return failure("Environment name '$query' is ambiguous; specify an exact environment ID")
        CwdEnvironmentMatch.Unknown -> when (val host = matchEnvironment(query, ignoreCase = true) { it.alias(it.hostname) }) {
            is CwdEnvironmentMatch.Unique -> host.environment
            CwdEnvironmentMatch.Ambiguous -> return failure("Environment hostname '$query' is ambiguous; specify an exact environment ID")
            CwdEnvironmentMatch.Unknown -> null
        }
    }
    return when {
        match == null && !revoked -> failure("Unknown environment '$query'")
        match == null || match.status == EnvironmentStatus.Revoked -> failure("Environment '$query' is revoked")
        else -> RequestedEnvironmentResolution.Matched(match)
    }
}

private fun List<EnvironmentDescriptor>.resolveEnvironmentDescriptor(
    requestedName: String?,
    host: AgentCliHostKey?,
    requireOnline: Boolean,
): EnvironmentDescriptor {
    val match = when {
        requestedName != null -> (resolveRequestedEnvironment(requestedName) as? RequestedEnvironmentResolution.Matched)?.descriptor
        host != null -> firstOrNull { it.environmentId == host.environmentId && it.status != EnvironmentStatus.Revoked }
        else -> singleOrNull { it.status == EnvironmentStatus.Online }
    } ?: rejectBusiness(INVALID_ENVIRONMENT_OR_DIRECTORY)
    if (requireOnline && match.status != EnvironmentStatus.Online) rejectBusiness(UNAVAILABLE)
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

internal fun startEnvironmentTerminalLeaseReaper(
    scope: CoroutineScope,
    hub: EnvironmentConnectionHub,
    terminalStore: RedisEnvironmentTerminalStore,
    events: TerminalEventPort,
    database: PostgresDatabase? = null,
    clock: Clock = Clock.System,
) = scope.launch(CoroutineName("cloud-env-terminal-lease-reaper")) {
    val drainRequests = Channel<Unit>(Channel.CONFLATED)
    if (database != null) {
        terminalStore.triggerTerminalEventDrain = { drainRequests.trySend(Unit) }
        drainRequests.trySend(Unit)
        launch(CoroutineName("cloud-env-terminal-outbox-fast-path")) {
            try {
                for (ignored in drainRequests) {
                    try {
                        terminalStore.drainTerminalExitOutbox(events)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        terminalRoutesLogger.warn(failure) { "Terminal outbox fast drain failed" }
                    }
                }
            } finally {
                terminalStore.triggerTerminalEventDrain = {}
            }
        }
    }
    while (isActive) {
        delay(1.seconds)
        try {
            val due = terminalStore.reapHardDeadlines(clock.now())
            coroutineScope {
                for ((ref, env) in due) launch { hub.dispatchTerminalKill(env, ref) }
            }
            if (database != null) {
                terminalStore.reapExpiredTerminals(events) { env, ref -> hub.dispatchTerminalKill(env, ref) }
                terminalStore.scanExpiredPreparingTickets(database)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            terminalRoutesLogger.warn(failure) { "Environment terminal lease reaper failed" }
        }
    }
}
