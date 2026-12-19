@file:OptIn(kotlin.time.ExperimentalTime::class, kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.terminal

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.backend.http.BusinessRejected
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.github.stream29.kodex.rpc.models.AgentCliHostKey
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.TerminalLifecycle
import io.github.stream29.kodex.utils.shellclient.LoweredShellLaunch

public data class PreparedTerminalSpawn(
    public val ref: EnvironmentTerminalRef,
    public val rootAgentId: AgentId?,
    public val prepareDeadlineEpochMs: Long,
)

public fun interface TerminalShellPort {
    public suspend fun lowerLaunch(envId: EnvironmentId, requestedShell: String?, rawCommand: String): LoweredShellLaunch
}

public interface TerminalEnvironmentPort {
    public suspend fun resolve(name: String?, host: AgentCliHostKey?): EnvironmentId
    public fun lookup(name: String): EnvironmentId
    public suspend fun spawn(
        environmentId: EnvironmentId,
        host: AgentCliHostKey?,
        operation: EnvironmentOperation.SpawnTerminal,
    ): RemoteCallState?
    public suspend fun write(
        environmentId: EnvironmentId,
        agentId: AgentId?,
        invocationId: String?,
        operation: EnvironmentOperation.WriteTerminal,
    ): Unit
    public suspend fun kill(environmentId: EnvironmentId, ref: EnvironmentTerminalRef, agentId: AgentId?, invocationId: String?): Unit
    public fun failure(state: RemoteCallState): BusinessRejected
}

public interface TerminalEventPort {
    /** Allocate the reference, prepare Exited and register owner interest atomically. */
    public suspend fun prepare(
        environmentId: EnvironmentId,
        owner: AgentId?,
        notifyOnExit: Boolean,
        ticket: String,
    ): PreparedTerminalSpawn
    public suspend fun confirm(ref: EnvironmentTerminalRef, ticket: String): Boolean
    public suspend fun retire(ref: EnvironmentTerminalRef, ticket: String, reason: String): Boolean
    public suspend fun awaitExit(ref: EnvironmentTerminalRef, timeoutSeconds: Long): TerminalLifecycle
    /** False means the ticket mismatched; never clear provenance in that case. */
    public suspend fun publish(event: TerminalOutboxEvent): Boolean
}
