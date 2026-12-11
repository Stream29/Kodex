@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessErrorCode.*
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.github.stream29.kodex.env.protocol.normalizeOptionalEnvironmentDisplayName
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes as G
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalOutputResult
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalSpawnRequest
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalStatus
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalWriteRequest
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agenteventbus.AgentControlSubmission
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecDefaultMaxOutputTokens
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecMaximumYieldTimeMillis
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

private val terminalRoutesLogger = KotlinLogging.logger {}

internal fun CloudBusinessRoutes.registerEnvironmentTerminalDomains(
    terminals: CloudTerminalOperations,
) {
    unary(G.spawnEnvironmentTerminal) { _, body ->
        daemon { terminals.spawn(identity.host, body) }
    }
    unary(G.listEnvironmentTerminals) { _, body -> terminals.list(body.environmentName, body.agentId) }
    stream(G.listEnvironmentTerminalsFlow) { _, body -> terminals.observeList(body.environmentName, body.agentId) }
    unary(G.getEnvironmentTerminalDetails) { p, _ -> terminals.details(p.ref) }
    unary(G.readEnvironmentTerminalOutput) { p, body -> terminals.read(p.ref, body.offset, body.limit) }
    stream(G.followEnvironmentTerminalOutput) { p, _ -> terminals.follow(p.ref, p.offset) }
    unary(G.writeEnvironmentTerminal) { p, body -> daemon { terminals.write(identity.host, p.ref, body) } }
    unary(G.killEnvironmentTerminal) { p, _ -> daemon { terminals.kill(identity.host, p.ref) } }
}

internal class CloudTerminalOperations(
    private val hub: EnvironmentConnectionHub,
    private val terminalStore: EnvironmentTerminalStore,
) {
    suspend fun spawn(host: AgentCliHostKey?, body: EnvironmentTerminalSpawnRequest): EnvironmentTerminalOutputResult {
        if (body.command.isBlank() || body.yieldTimeMs < 0L || (body.ttlSeconds != null && body.ttlSeconds!! <= 0L)) {
            rejectBusiness(INVALID_REQUEST)
        }
        val descriptor = resolveEnvironmentDescriptor(hub, body.environmentName, host, requireOnline = true)
        val gateway = RemoteEnvironmentExecutionGateway(hub, descriptor.environmentId, host?.agentId, host?.invocationId)
        val (result, ownerSession) = gateway.execCommandWithSession(
                EnvironmentOperation.ExecCommand(
                    command = body.command,
                    workingDirectory = body.cwd,
                    shell = body.shell,
                    login = body.login,
                    tty = body.tty,
                    yieldTimeMillis = body.yieldTimeMs.coerceIn(0L, UnifiedExecMaximumYieldTimeMillis),
                    maxOutputTokens = tokenBudget(body.maxOutputTokens),
                ),
        )
        val out = when (result) {
            is RemoteExecutionResult.Failure -> throw mapShellFailure(result.state)
            is RemoteExecutionResult.Success -> result.value
        }
        val initialBytes = out.initialTerminalSourceBytes()
        val totalBytes = out.totalBytes
        val isRunning = out.running
        val generation = ownerSession?.generation ?: descriptor.connectionGeneration ?: hub.activeGeneration(descriptor.environmentId) ?: ConnectionGeneration(1L)
        val sessionId = if (isRunning) out.sessionId
            ?: throw BusinessRejected(UNAVAILABLE, message = "Daemon reported a running terminal without a session ID (generation ${generation.value}).")
            else 0
        val nonce = if (isRunning) out.registrationNonce?.takeIf { it.isNotEmpty() }
            ?: throw BusinessRejected(UNAVAILABLE, message = "Daemon reported a running terminal without a registration nonce (generation ${generation.value}).")
            else ""
        if (isRunning && ownerSession == null) {
            throw BusinessRejected(UNAVAILABLE, message = "Running terminal has no owning daemon connection (generation ${generation.value}).")
        }
        val summary = terminalStore.register(
            EnvironmentTerminalRegistration(
                environmentId = descriptor.environmentId,
                environmentName = hub.resolveEnvironmentName(descriptor.environmentId),
                generation = generation,
                agentId = host?.agentId,
                sessionId = sessionId,
                registrationNonce = nonce,
                name = body.name?.takeIf { it.isNotBlank() } ?: body.command,
                command = body.command,
                cwd = body.cwd,
                shell = body.shell,
                initialBytes = initialBytes,
                initialTotalByteCount = totalBytes,
                ttlSeconds = if (isRunning) body.ttlSeconds else null,
                notifyOnExit = isRunning && body.notifyOnExit,
                alreadyExited = !isRunning,
                exitCode = out.exitCode,
            ),
        )
        return out.toTerminalResult(summary)
    }

    suspend fun list(environmentName: String?, agentId: AgentId? = null) =
        terminalStore.list(environmentName?.let { resolveEnvironmentDescriptor(hub, it, null, requireOnline = false).environmentId }, agentId)

    fun observeList(environmentName: String?, agentId: AgentId?) =
        terminalStore.observeList(environmentName?.let { resolveEnvironmentDescriptor(hub, it, null, requireOnline = false).environmentId }, agentId)

    suspend fun details(ref: EnvironmentTerminalRef) = terminalStore.get(ref) ?: rejectBusiness(SHELL_NOT_REGISTERED)

    suspend fun read(ref: EnvironmentTerminalRef, offset: ULong, limit: UInt) =
        when (val res = terminalStore.readOutput(ref, offset, limit)) {
            ReadTerminalResult.NotFound -> rejectBusiness(SHELL_NOT_REGISTERED)
            ReadTerminalResult.NotRetained -> rejectBusiness(OUTPUT_NOT_RETAINED)
            is ReadTerminalResult.OffsetOutOfRange -> rejectBusiness(OFFSET_OUT_OF_RANGE)
            is ReadTerminalResult.Chunk -> res.slice
        }

    suspend fun follow(ref: EnvironmentTerminalRef, offset: ULong): kotlinx.coroutines.flow.Flow<io.github.stream29.kodex.rpc.models.EnvironmentTerminalFollowChunk> {
        read(ref, offset, 0u)
        return terminalStore.followOutput(ref, offset)
    }

    suspend fun write(host: AgentCliHostKey?, ref: EnvironmentTerminalRef, body: EnvironmentTerminalWriteRequest): EnvironmentTerminalOutputResult {
        if (body.yieldTimeMs < 0L) rejectBusiness(INVALID_REQUEST)
        val summary = details(ref)
        if (summary.status != EnvironmentTerminalStatus.Running) rejectClosedStdin(ref)
        val binding = terminalStore.runningBinding(ref) ?: rejectClosedStdin(ref)
        val envId = binding.environmentId
        val live = hub.liveOwner(binding) ?: rejectMissingOwner(ref, binding)
        val gateway = RemoteEnvironmentExecutionGateway(hub, envId, summary.agentId ?: host?.agentId, host?.invocationId)
        val result = gateway.writeStdinOnSession(
                session = live,
                operation = EnvironmentOperation.WriteStdin(
                    sessionId = binding.sessionId,
                    registrationNonce = binding.registrationNonce,
                    chars = body.chars,
                    yieldTimeMillis = body.yieldTimeMs.coerceIn(0L, UnifiedExecMaximumYieldTimeMillis),
                    maxOutputTokens = tokenBudget(body.maxOutputTokens),
                    closeInput = body.closeInput,
                ),
        )
        val out = when (result) {
            is RemoteExecutionResult.Failure -> throw mapShellFailure(result.state, defaultError = SHELL_STDIN_CLOSED)
            is RemoteExecutionResult.Success -> result.value
        }
        if (body.closeInput) terminalStore.markStdinClosed(ref)
        val latest = if (!out.running && out.exitCode != null) {
            terminalStore.markExitedByRef(ref, out.exitCode!!) ?: summary
        } else {
            terminalStore.get(ref) ?: summary
        }
        return out.toTerminalResult(latest)
    }

    suspend fun kill(host: AgentCliHostKey?, ref: EnvironmentTerminalRef) {
        val summary = details(ref)
        if (summary.status != EnvironmentTerminalStatus.Running) return
        val binding = terminalStore.runningBinding(ref) ?: return
        val envId = binding.environmentId
        val live = hub.liveOwner(binding) ?: rejectMissingOwner(ref, binding)
        val gateway = RemoteEnvironmentExecutionGateway(hub, envId, summary.agentId ?: host?.agentId, host?.invocationId)
        val result = gateway.closeShellSessionOnSession(
                session = live,
                operation = EnvironmentOperation.CloseShellSession(binding.sessionId, binding.registrationNonce),
        )
        when (result) {
            is RemoteExecutionResult.Failure -> throw mapShellFailure(result.state)
            is RemoteExecutionResult.Success -> {
                val exitCode = result.value.exitCode
                if (exitCode != null) terminalStore.markExitedByRef(ref, exitCode)
                else terminalStore.markDisconnectedByRef(ref)
            }
        }
    }

    private suspend fun rejectClosedStdin(ref: EnvironmentTerminalRef): Nothing =
        rejectBusiness(SHELL_STDIN_CLOSED, terminalStore.disconnectDiagnostic(ref) ?: "Terminal ${ref.value} is not running.")

    private suspend fun rejectMissingOwner(ref: EnvironmentTerminalRef, binding: SessionLookupKey): Nothing =
        rejectBusiness(
            UNAVAILABLE,
            terminalStore.disconnectDiagnostic(ref) ?: "Environment '${binding.environmentId.value}' has no active " +
                "connection for terminal ${ref.value} (generation ${binding.generation.value}).",
        )
}

private fun tokenBudget(maxOutputTokens: UInt?): Int =
    (maxOutputTokens?.toLong() ?: UnifiedExecDefaultMaxOutputTokens).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

private fun EnvironmentOperationResult.ShellOutput.toTerminalResult(
    summary: io.github.stream29.kodex.rpc.models.EnvironmentTerminalSummary,
): EnvironmentTerminalOutputResult = EnvironmentTerminalOutputResult(
    ref = summary.ref,
    environmentId = summary.environmentId,
    environmentName = summary.environmentName,
    status = summary.status,
    exitCode = summary.exitCode,
    output = output,
    nextOffset = maxOf(summary.totalByteCount, totalBytes),
    totalByteCount = maxOf(summary.totalByteCount, totalBytes),
    originalTokenCount = originalTokenCount?.toUInt(),
    truncated = totalBytes != output.encodeToByteArray().size.toULong(),
)

private fun EnvironmentConnectionHub.liveOwner(binding: SessionLookupKey): LiveAgentSession? =
    synchronized(stateLock) {
        liveSessions[binding.environmentId]?.takeIf { !it.closed && it.generation == binding.generation }
    }

private fun resolveEnvironmentDescriptor(
    hub: EnvironmentConnectionHub,
    requestedName: String?,
    host: AgentCliHostKey?,
    requireOnline: Boolean,
): EnvironmentDescriptor {
    val all = hub.refreshEnvironments()
    if (requestedName != null) {
        val query = normalizeOptionalEnvironmentDisplayName(requestedName) ?: rejectBusiness(INVALID_ENVIRONMENT_OR_DIRECTORY)
        val active = all.filter { it.status != EnvironmentStatus.Revoked }
        val match = active.firstOrNull { it.environmentId.value == query }
            ?: active.singleOrNull { normalizeOptionalEnvironmentDisplayName(it.displayName)?.equals(query, ignoreCase = true) == true }
            ?: active.singleOrNull { normalizeOptionalEnvironmentDisplayName(it.hostname)?.equals(query, ignoreCase = true) == true }
            ?: rejectBusiness(INVALID_ENVIRONMENT_OR_DIRECTORY)
        if (requireOnline && match.status != EnvironmentStatus.Online) rejectBusiness(UNAVAILABLE)
        return match
    }
    host?.environmentId?.let { boundEnv ->
        val bound = all.firstOrNull { it.environmentId == boundEnv && it.status != EnvironmentStatus.Revoked }
            ?: rejectBusiness(INVALID_ENVIRONMENT_OR_DIRECTORY)
        if (requireOnline && bound.status != EnvironmentStatus.Online) rejectBusiness(UNAVAILABLE)
        return bound
    }
    return all.singleOrNull { it.status == EnvironmentStatus.Online } ?: rejectBusiness(INVALID_ENVIRONMENT_OR_DIRECTORY)
}

internal fun mapShellFailure(
    state: RemoteCallState,
    defaultError: BusinessErrorCode = UNAVAILABLE,
): BusinessRejected {
    val code = when ((state as? RemoteCallState.FailedToolError)?.code) {
        "SHELL_NOT_REGISTERED", "SESSION_NOT_FOUND" -> SHELL_NOT_REGISTERED
        "SHELL_STDIN_CLOSED", "STDIN_CLOSED" -> SHELL_STDIN_CLOSED
        "INVALID_DIRECTORY", "NOT_DIRECTORY", "INVALID_ENVIRONMENT_OR_DIRECTORY" -> INVALID_ENVIRONMENT_OR_DIRECTORY
        else -> if (state is RemoteCallState.FailedToolError) defaultError else UNAVAILABLE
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
    terminalStore: EnvironmentTerminalStore,
    clock: Clock = Clock.System,
    submission: AgentControlSubmission? = null,
) = scope.launch(CoroutineName("cloud-env-terminal-lease-reaper")) {
    val drainRequests = Channel<Unit>(Channel.CONFLATED)
    if (submission != null) {
        terminalStore.triggerTerminalEventDrain = { drainRequests.trySend(Unit) }
        launch(CoroutineName("cloud-env-terminal-outbox-fast-path")) {
            try {
                for (ignored in drainRequests) {
                    try {
                        terminalStore.deliverPendingTerminalEvents(submission)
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
            if (submission != null) terminalStore.deliverPendingTerminalEvents(submission)
            for (summary in terminalStore.dueExpiredLeases(clock.now())) {
                val binding = terminalStore.runningBinding(summary.ref)
                val live = binding?.let { hub.liveOwner(it) }
                if (binding == null || live == null) {
                    terminalStore.markDisconnectedByRef(summary.ref)
                    continue
                }
                val result = RemoteEnvironmentExecutionGateway(hub, binding.environmentId).closeShellSessionOnSession(
                    live,
                    EnvironmentOperation.CloseShellSession(binding.sessionId, binding.registrationNonce),
                )
                if (result is RemoteExecutionResult.Failure) {
                    terminalRoutesLogger.warn { "Terminal ${summary.ref.value} lease close failed: ${result.agentFacingMessage.singleLineDiagnostic()}" }
                    continue
                }
                check(result is RemoteExecutionResult.Success)
                val exitCode = result.value.exitCode
                if (exitCode != null) terminalStore.markExitedByRef(summary.ref, exitCode)
                else terminalStore.markDisconnectedByRef(summary.ref)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            terminalRoutesLogger.warn(failure) { "Environment terminal lease reaper failed" }
        }
    }
}
